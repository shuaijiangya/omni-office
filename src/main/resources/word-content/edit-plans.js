'use strict';

/** 编辑提案独立于撰写草稿。任务、候选文档和采纳结果都从服务端恢复。 */
function createWordEditPanel({getReport, save, run, accept, locate, feedback, request}) {
  const $ = id => document.getElementById(id);
  const source = $('plan-source'), sourceSection = $('plan-source-section');
  const targetSection = $('plan-target-section'), targetTable = $('plan-target-table');
  const history = $('plan-history'), prompt = $('plan-prompt'), status = $('plan-status');
  const states = {queued:'排队中', running:'正在分析', needsInput:'待确认范围', ready:'可审阅', applied:'已采纳', failed:'生成失败'};
  const stages = {extract:'提取来源需求',compare:'核对目标内容',propose:'整理修改建议'};
  const coverageLabels = {covered:'已覆盖', partial:'部分覆盖', missing:'缺失', conflict:'冲突', insufficient:'资料不足'};
  const opNames = {insertParagraphAfter:'插入段落', replaceParagraph:'修改段落', setCell:'填写单元格', appendRow:'追加样表行', setStyle:'修改样式'};
  let owner = '', active = false, epoch = 0, sourceSeq = 0, timer, current, selected = new Set(), sourceLoading = false;
  let targetOutline = [], sourceOutline = [], tables = [], scopeLoaded = false;

  const endpoint = () => '/v1/word-reports/'+encodeURIComponent(owner)+'/edit-plans';
  const planPath = id => endpoint()+'/'+encodeURIComponent(id);
  const pending = plan => plan && ['queued','running'].includes(plan.status);
  const isCurrent = token => active && token===epoch && getReport()?.id===owner;
  function node(tag, text) {
    const e = document.createElement(tag);
    if (text!==undefined) e.textContent = text;
    return e;
  }
  function action(label, handler) {
    const e = node('button',label); e.type='button'; e.onclick=handler; return e;
  }
  function options(select, label, items, old='') {
    select.replaceChildren(new Option(label,''), ...items.map(x=>new Option(x.label,x.value)));
    if (old && items.some(x=>x.value===old)) select.value = old;
  }
  function outline(sections) {
    const path = [];
    return sections.map(s=>{
      const level = s.level || 1, anchor = s.anchor || s.sourceAnchor;
      while (path.length && path[path.length-1].level >= level) path.pop();
      const title=s.numberLabel && !s.title.startsWith(s.numberLabel)?s.numberLabel+' '+s.title:s.title;
      path.push({level,anchor,title});
      return {value:anchor,label:s.path || path.map(p=>p.title).join(' / '),parents:path.map(p=>p.anchor)};
    });
  }
  function renderTables(old='') {
    const id = targetSection.value, descendants = $('plan-descendants').checked;
    const valid = new Set(targetOutline.filter(s=>!id || s.value===id || (descendants && s.parents.includes(id))).map(s=>s.value));
    const items = tables.filter(t=>valid.has(t.section)).map(t=>({value:t.anchor,label:t.label}));
    options(targetTable, '按提示词定位（可选）', items, old);
  }
  targetSection.onchange = () => renderTables(targetTable.value);
  $('plan-descendants').onchange = () => renderTables(targetTable.value);
  targetTable.onchange = () => {
    if (targetTable.value && !targetSection.value) {
      const table = tables.find(t=>t.anchor===targetTable.value);
      if (table) { targetSection.value=table.section; renderTables(table.anchor); }
    }
  };
  function updateSourceControls() {
    sourceSection.disabled=sourceLoading || source.value==='prompt';
    $('plan-create').disabled=sourceLoading || !scopeLoaded;
  }
  async function loadSource(section='') {
    const seq = ++sourceSeq, id = source.value, report = getReport();
    sourceLoading=true; sourceOutline=[];
    options(sourceSection,id==='prompt'?'使用提示词内的信息':'正在读取章节…',[]);
    updateSourceControls();
    try {
      if (id!=='prompt') {
        const record = id==='current' ? null : await json('/v1/word-content-templates/'+encodeURIComponent(id));
        if (seq!==sourceSeq || getReport()?.id!==report.id) return;
        sourceOutline=record ? outline([...(record.frontMatter?.length?[{sourceAnchor:'frontMatter',level:1,title:'正文前内容'}]:[]),...record.sections]) : targetOutline;
        options(sourceSection,'按提示词定位（可选）',sourceOutline,section);
      }
      sourceLoading=false;
    } catch (error) {
      if (seq!==sourceSeq) return;
      options(sourceSection,'读取失败，请重新选择来源',[]); status.textContent=error.message;
    } finally { if (seq===sourceSeq) updateSourceControls(); }
  }
  source.onchange=()=>loadSource();
  function configure(report) {
    current=null; selected.clear(); history.replaceChildren(); prompt.value='';
    $('plan-results').hidden=true; $('plan-descendants').checked=true; status.textContent='';
    const docs=[...$('library').options].filter(o=>o.value && o.value!==report.sourceId);
    source.replaceChildren(new Option('当前报告草稿','current'),new Option('仅使用提示词','prompt'),
      ...docs.map(o=>new Option(o.text,o.value)));
    targetOutline=[]; tables=[]; scopeLoaded=false;
    options(targetSection,'正在读取当前草稿…',[]); options(sourceSection,'正在读取章节…',[]); renderTables(); updateSourceControls();
  }
  async function loadScope(token) {
    const scope=await json('/v1/word-reports/'+encodeURIComponent(owner)+'/edit-scope');
    if (!isCurrent(token)) return;
    const previous = targetSection.value, previousTable=targetTable.value;
    targetOutline=outline(scope.sections);
    tables=scope.sections.flatMap((section,i)=>(section.tables || []).map((t,j)=>{
      const shortLabel='第 '+(j+1)+' 张表'+(t.title?' · '+t.title:'');
      return {...t,section:section.anchor,shortLabel,label:targetOutline[i].label+' · '+shortLabel};
    }));
    options(targetSection,'按提示词定位（可选）',targetOutline,previous);
    renderTables(previousTable);
    scopeLoaded=true;
    if (source.value==='current') await loadSource(sourceSection.value);
    else updateSourceControls();
  }
  function requestBody() {
    const body={expectedRevision:getReport().revision,prompt:prompt.value.trim(),
      sourceMode:source.value==='prompt'?'prompt':'document',includeDescendants:$('plan-descendants').checked};
    if (!['current','prompt'].includes(source.value)) body.sourceDocumentId=source.value;
    if (body.sourceMode==='document' && sourceSection.value) body.sourceSection=sourceSection.value;
    if (targetSection.value) body.targetSection=targetSection.value;
    if (targetTable.value) body.targetTable=targetTable.value;
    return body;
  }
  function describe(plan) {
    const stamp=plan.createdAt || '';
    const date=stamp && new Date(stamp);
    const time=date && !isNaN(date.getTime()) ? date.toLocaleString('zh-CN',{hour12:false}) : '';
    return [states[plan.status] || plan.status,time,(plan.prompt || plan.request?.prompt || '').slice(0,48)].filter(Boolean).join(' · ');
  }
  function addHistory(plan) {
    let option=[...history.options].find(o=>o.value===plan.id);
    if (!option) {
      if (!history.options[0]?.value) history.replaceChildren();
      option=new Option('',plan.id); history.prepend(option);
    }
    option.text=describe(plan); history.value=plan.id;
  }
  function updateButtons() {
    const canApply=current?.status==='ready' && current.expectedRevision===getReport()?.revision;
    const count=(current?.operations || []).length;
    $('plan-select-label').hidden=!canApply || !count;
    $('plan-select-all').checked=count>0 && selected.size===count;
    $('plan-select-all').indeterminate=selected.size>0 && selected.size<count;
    $('plan-apply').disabled=!canApply || !selected.size;
    $('plan-apply').textContent=selected.size?'采纳所选修改（'+selected.size+'）':'采纳所选修改';
  }
  function evidenceLink(anchor, text, isSource, position={}) {
    if (!anchor || (isSource && current.scope?.sourceMode==='prompt')) return node('p',text);
    const external=isSource && (current.sourceDocumentId || current.request?.sourceDocumentId);
    if (external && external!==getReport().sourceId) {
      const url=new URL('/word-content-templates',location.origin);
      url.searchParams.set('id',external);
      if (Number.isInteger(position.row)) {
        url.searchParams.set('table',anchor); url.searchParams.set('row',position.row); url.searchParams.set('column',position.column || 0);
      } else url.searchParams.set('anchor',anchor);
      if (current.scope?.sourceSection) url.searchParams.set('section',current.scope.sourceSection);
      url.hash='paragraph-style';
      const a=node('a',text); a.href=url.href; a.target='_blank'; a.rel='noopener'; return a;
    }
    return action(text,()=>locate(anchor,position));
  }
  function renderCoverage(plan) {
    const items=plan.coverage || [], host=$('plan-coverage');
    host.replaceChildren(); $('plan-coverage-details').hidden=!items.length;
    $('plan-coverage-title').textContent='需求核对（'+items.length+' 项）';
    for (const item of items) {
      const row=node('article'); row.className='plan-item';
      row.append(node('h4',(coverageLabels[item.status] || item.status)+' · '+item.text));
      if (item.quote) row.append(evidenceLink(item.sourceAnchor,'来源原文　'+item.quote,true,item.source));
      for (const e of item.targetEvidence || []) row.append(evidenceLink(e.anchor,'现有内容　'+e.quote,false,e));
      if (item.reason) row.append(node('p',(item.needsReview?'待人工核对　':'')+item.reason)); host.append(row);
    }
  }
  function styleText(style) {
    const labels={eastAsiaFont:'中文字体',latinFont:'西文字体',namedSize:'字号',sizePt:'字号（磅）',bold:'粗体',italic:'斜体',alignment:'对齐'};
    return Object.entries(style || {}).map(([k,v])=>(labels[k] || k)+' '+(v===true?'是':v===false?'否':v)).join('，');
  }
  function renderOperations(plan) {
    const host=$('plan-operations'), ops=plan.operations || [], applied=new Set(plan.appliedIds || []);
    host.replaceChildren();
    if (!ops.length && plan.status==='ready') host.append(node('p','本次没有可采纳的修改。'));
    for (const op of ops) {
      const row=node('article'); row.className='plan-item'; const label=node('label'); label.className='plan-check';
      const checkbox=node('input'); checkbox.type='checkbox'; checkbox.checked=selected.has(op.id) || applied.has(op.id);
      checkbox.disabled=plan.status!=='ready' || plan.expectedRevision!==getReport().revision;
      checkbox.onchange=()=>{
        if (checkbox.checked) selected.add(op.id); else selected.delete(op.id);
        updateButtons();
      };
      let title=opNames[op.type] || op.type;
      if (op.type==='setCell') title+=' · 第 '+(op.row+1)+' 行第 '+(op.column+1)+' 列';
      if (op.type==='appendRow' && Number.isInteger(op.prototypeRow)) title+=' · 沿用第 '+(op.prototypeRow+1)+' 行样式';
      label.append(checkbox,node('strong',title)); row.append(label);
      if (op.anchor) row.append(evidenceLink(op.anchor,'定位目标',false,{row:op.row ?? op.prototypeRow,column:op.column}));
      if (op.expectedText!==undefined) row.append(node('p','原文　'+(op.expectedText || '（空白）')));
      if (op.text!==undefined) row.append(node('p','建议　'+op.text));
      if (op.values) {
        const table=node('table'), tr=table.insertRow(); for (const value of op.values) tr.append(node('td',value));
        const wrap=node('div'); wrap.className='table-scroll'; wrap.append(table); row.append(wrap);
      }
      if (op.style) row.append(node('p',styleText(op.style)));
      if (op.evidence?.quote) row.append(evidenceLink(op.evidence.sourceAnchor,'依据　'+op.evidence.quote,true));
      host.append(row);
    }
    updateButtons();
  }
  function showChoices(plan) {
    const host=$('plan-choices'); host.replaceChildren();
    if (plan.status!=='needsInput') return;
    const keys={sourceSections:sourceSection,targetSections:targetSection,targetTables:targetTable};
    for (const [key,items] of Object.entries(plan.choices || {})) {
      if (!keys[key]) continue;
      for (const item of items) {
        const option=[...keys[key].options].find(o=>o.value===item.anchor);
        const pick=action(option?.text || item.path || item.title || item.anchor,async ()=>{
          await usePlanRequest(plan);
          const control=keys[key];
          if (control===targetTable && ![...control.options].some(o=>o.value===item.anchor)) {
            targetSection.value=''; renderTables();
          }
          if (![...control.options].some(o=>o.value===item.anchor)) {
            status.textContent='原文中已找不到该位置，请重新选择范围。'; return;
          }
          control.value=item.anchor; control.dispatchEvent(new Event('change'));
          status.textContent='已选定范围，点击「生成编辑提案」继续。'; $('plan-create').focus();
        });
        host.append(pick);
      }
    }
  }
  async function usePlanRequest(plan) {
    const input=plan.request || plan;
    if (typeof input.prompt==='string') prompt.value=input.prompt;
    const src=(input.sourceMode || plan.scope?.sourceMode)==='prompt'?'prompt':
      (input.sourceDocumentId && input.sourceDocumentId!==getReport().sourceId?input.sourceDocumentId:'current');
    if (![...source.options].some(o=>o.value===src)) source.add(new Option('原提案的来源文档',src));
    if (source.value===src && !sourceLoading) sourceSection.value=input.sourceSection || '';
    else { source.value=src; await loadSource(input.sourceSection || ''); }
    $('plan-descendants').checked=input.includeDescendants!==false;
    targetSection.value=input.targetSection || ''; renderTables(input.targetTable || '');
  }
  function display(plan) {
    if (!plan?.id) throw new Error('服务未返回编辑提案编号。');
    if (current?.id!==plan.id || (current.status!=='ready' && plan.status==='ready')) {
      selected=new Set(plan.status==='ready'?(plan.operations || []).map(x=>x.id):[]);
    }
    if (plan.status!=='ready') selected.clear();
    current=plan; addHistory(plan);
    const url=new URL(location.href); url.searchParams.set('editPlan',plan.id);
    window.history.replaceState(null,'',url);
    const p=(pending(plan) || plan.status==='failed')?plan.progress || {}:{}, stale=plan.status==='ready' && plan.expectedRevision!==getReport().revision;
    const message=plan.status==='applied'?'共 '+(plan.operations || []).length+' 项建议，其中 '+(plan.appliedIds || []).length+' 项已写入草稿。':plan.message;
    status.textContent=[states[plan.status] || plan.status,stages[p.stage] || p.stage,p.total ? '已完成 '+(p.done || 0)+' / '+p.total+' 批' : '',
      pending(plan)?p.message:'',message,stale?'报告草稿已变更，请按当前版本重新生成提案。':''].filter(Boolean).join(' · ');
    const scope=plan.scope || {};
    const tableName=tables.find(t=>t.anchor===scope.targetTable)?.shortLabel || scope.tableTitle || scope.targetTable;
    $('plan-scope').textContent=[scope.sourceMode==='prompt'?'来源　提示词':scope.sourcePath && '来源　'+scope.sourcePath,
      scope.targetPath && '目标　'+scope.targetPath,tableName && '样表　'+tableName].filter(Boolean).join('　→　');
    $('plan-results').hidden=pending(plan) || plan.status==='failed';
    for (const [id,suffix] of [['plan-download','document.docx'],['plan-preview','preview.pdf']]) {
      const link=$(id); link.hidden=!plan.candidateAvailable;
      if (plan.candidateAvailable) link.href=planPath(plan.id)+'/'+suffix; else link.removeAttribute('href');
    }
    showChoices(plan); renderCoverage(plan); renderOperations(plan);
  }
  function schedule(token) {
    clearTimeout(timer);
    if (isCurrent(token) && pending(current)) timer=setTimeout(()=>read(current.id,token),1400);
  }
  async function read(id,token,restoreInput=false) {
    try {
      const plan=await json(planPath(id));
      if (!isCurrent(token)) return;
      display(plan);
      if (restoreInput) await usePlanRequest(plan);
      schedule(token);
    } catch (error) {
      if (isCurrent(token)) { status.textContent=error.message; schedule(token); }
    }
  }
  history.onchange=()=>{
    clearTimeout(timer); current=null; selected.clear(); $('plan-results').hidden=true;
    status.textContent='正在读取所选编辑记录…'; read(history.value,++epoch,true);
  };
  function leave() { active=false; epoch++; clearTimeout(timer); }
  function reset() { leave(); owner=''; sourceSeq++; current=null; }
  async function open() {
    leave(); active=true; const token=epoch, report=getReport();
    if (owner!==report.id) { owner=report.id; configure(report); }
    if (current) {
      const url=new URL(location.href); url.searchParams.set('editPlan',current.id);
      window.history.replaceState(null,'',url);
    }
    $('plan-results').hidden=true; status.textContent='正在读取编辑记录…';
    try {
      scopeLoaded=false; updateSourceControls();
      const [list]=await Promise.all([json(endpoint()),loadScope(token)]);
      if (!isCurrent(token)) return;
      const plans=Array.isArray(list)?list:list.plans || [];
      if (!plans.length) {
        history.replaceChildren(new Option('暂无提案','')); current=null; $('plan-results').hidden=true;
        status.textContent=''; return;
      }
      const linkId=new URL(location.href).searchParams.get('editPlan');
      const preferred=current?.id || linkId;
      const wanted=plans.some(x=>x.id===preferred)?preferred:plans[0].id;
      history.replaceChildren(...plans.map(x=>new Option(describe(x),x.id))); history.value=wanted;
      await read(wanted,token,!prompt.value);
    } catch (e) { if (isCurrent(token)) status.textContent=e.message; }
  }
  $('plan-refresh').onclick=open;
  $('plan-create').onclick=()=>run('正在创建编辑提案…',async ()=>{
    if (!prompt.value.trim()) { prompt.focus(); throw new Error('请填写编辑要求。'); }
    await save(); clearTimeout(timer); const token=++epoch;
    try {
      const plan=await json(endpoint(),request('POST',requestBody()));
      if (isCurrent(token)) { display(plan); schedule(token); feedback('已提交编辑提案。'); }
    } catch (error) { schedule(token); throw error; }
  });
  $('plan-select-all').onchange=()=>{
    selected=new Set($('plan-select-all').checked?current.operations.map(x=>x.id):[]);
    renderOperations(current);
  };
  $('plan-apply').onclick=()=>run('正在采纳所选修改…',async ()=>{
    const plan=current, ids=[...selected];
    if (!plan || !ids.length) return;
    await save();
    if (plan.expectedRevision!==getReport().revision) {
      display(plan); throw new Error('草稿已更新，请按当前修订重新生成提案。');
    }
    try {
      const report=await json(planPath(plan.id)+'/apply',request('POST',{expectedRevision:plan.expectedRevision,operationIds:ids}));
      accept(report,'agent'); feedback('已采纳 '+ids.length+' 项修改。可在「审阅方案」定版并导出 Word。');
    } catch (e) {
      if (e.status===409) {
        $('plan-apply').disabled=true; status.textContent='采纳时发现版本冲突，请载入服务器版本并重新生成提案。';
      }
      throw e;
    }
  });
  return {open,leave,reset};
}
