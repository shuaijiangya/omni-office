'use strict';

/** 报告实例的草稿、选中的样表和定版记录；原件阅读器有独立状态。 */
const reportWorkspace = (() => {
  const api = '/v1/word-reports', $ = id => document.getElementById(id);
  const dialog = $('report-workspace'), controls = $('report-controls');
  const tabs = {
    agent: ['edit-plans-tab','report-edit-plans'],
    writing: ['edit-report', 'report-writing'], tables: ['edit-tables', 'report-tables'],
    materials: ['check-materials', 'report-material-review'], review: ['review-report', 'report-review'], versions: ['view-versions', 'report-versions']
  };
  const modeLabels = {original:'沿用原文', rewrite:'按材料改写', fill:'按材料填表', repeat:'按样表重复'};
  let source, report, sections = [], slots = new Map(), tables = [], dirty = false, busy = false;
  let materialReview, materialTarget, contextMarker, highlighted, sourceCellText, visibleItems = 60;
  const materialStatuses = {missing:'缺项',matched:'已匹配材料',manual:'手工补录',unverified:'待核实'};
  let selectedTab = 'writing', savedGenerationInput = '', savedPending = false;
  let entryTab = 'writing';
  const editPanel = createWordEditPanel({ getReport: () => report, save, run, accept, locate:locateEdit, feedback, request });
  const draft = () => report.draft;
  const path = () => api+'/'+encodeURIComponent(report.id);
  const groups = () => report.sourceRecord.format?.sectionTextGroups || {};
  const sectionKey = () => $('report-section').value;
  const sectionName = key => sections.find(s => s.key === key)?.title || key || '首章前内容';
  const sectionTables = key => tables.filter(t => t.section === key);
  const currentTable = () => tables.find(t => t.anchor === $('table-select').value);
  const tablePlan = anchor => draft().tablePlans.find(p => p.tableAnchor === anchor);
  let groupByAnchor = new Map(), slotsBySection = new Map(), groupsBySection = new Map(), renderedSample;
  const groupOf = anchor => groupByAnchor.get(anchor);
  const textOf = anchor => draft().paragraphEdits[anchor] ?? slots.get(anchor)?.text ?? '';
  function feedback(message, error = false) {
    $('report-feedback').textContent = message;
    $('report-feedback').dataset.error = String(error);
  }
  function updateAddress(id) {
    const url = new URL(location.href);
    if (id!==url.searchParams.get('report')) url.searchParams.delete('editPlan');
    if (id) { url.searchParams.set('report', id); url.hash = 'report'; }
    else { url.searchParams.delete('report'); url.searchParams.delete('tab'); url.searchParams.delete('table'); if (['#report','#manual-edit'].includes(url.hash)) url.hash = ''; }
    history.replaceState(null, '', url);
  }
  function appendOptions(select, entries, preferred) {
    select.replaceChildren(...entries.map(([value,label]) => new Option(label,value)));
    if (entries.some(([value]) => String(value) === preferred)) select.value = preferred;
  }
  function button(text, action, className = '') {
    const node = element('button', text);
    node.type = 'button'; node.className = className; node.onclick = action;
    return node;
  }
  function input(value, label, handler, className = '') {
    const node = element('input');
    node.type = 'text'; node.value = value ?? ''; node.setAttribute('aria-label',label);
    node.className = className;
    node.oninput = () => { handler(node.value); changed(); };
    return node;
  }
  function request(method, body) {
    return {method, headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)};
  }
  function generationInput() {
    const {prompt, materials, strategies, tablePlans} = draft();
    const samples = tablePlans.map(p=>[p.tableAnchor,p.templateRow,p.endRow,p.mode]);
    return JSON.stringify([prompt, materials, strategies, samples]);
  }
  function pending() {
    if (savedGenerationInput === generationInput()) return savedPending;
    return !!(draft().prompt.trim() || draft().materials.trim() ||
      Object.keys(draft().strategies).length || draft().tablePlans.length);
  }
  function changed() {
    dirty = true;
    feedback('当前报告有未保存的修改。');
    $('save-report').disabled = false;
  }
  window.addEventListener('beforeunload', event => {
    if (dirty || hasSupplementInput()) { event.preventDefault(); event.returnValue = ''; }
  });

  /**
   * 执行一次报告操作，等待请求期间锁定编辑控件，失败后保留本地草稿并显示原因。
   * @param {string} progress 等待时显示的操作名。
   * @param {Function} action 返回 Promise 的读取或写入操作；写操作必须检查草稿修订号。
   * @returns {Promise<void>} 请求结束并恢复控件后完成；冲突由界面提示重新载入。
   */
  async function run(progress, action) {
    if (busy) return;
    busy = true; controls.disabled = true; $('close-reports').disabled = true;
    dialog.setAttribute('aria-busy','true'); feedback(progress);
    try { await action(); }
    catch (error) {
      feedback(error.message + (error.status === 409 ? '。本地编辑仍保留，可复制内容后载入服务器版本。' : ''), true);
      if (error.status === 409) {
        $('reload-report').hidden = false;
        if (materialTarget) {
          materialTarget.stale = true; $('material-apply').disabled = true;
          $('material-notice').textContent = '草稿修订已变更。已保留输入，请复制补录内容，载入服务器版本后重新选中缺项。';
        }
      }
    } finally {
      busy = false; controls.disabled = false; $('close-reports').disabled = false;
      dialog.removeAttribute('aria-busy');
      $('report-library').value = report?.id || '';
      $('save-report').disabled = !dirty;
    }
  }

  /**
   * 首次进入某个报告时索引其冻结原件。后续保存和生成只更新草稿。
   * @param {object} record 当前报告的完整原件快照。
   * @returns {void} 更新章节、样表、段落与正文组索引及对应选择器。
   */
  function indexSource(record) {
    slots = indexWordParagraphs(record);
    groupByAnchor = new Map();
    slotsBySection = new Map();
    for (const [anchor,p] of slots) {
      if (!slotsBySection.has(p.section)) slotsBySection.set(p.section,[]);
      slotsBySection.get(p.section).push([anchor,p.label+' · '+(p.text.slice(0,50) || '空白')]);
    }
    groupsBySection = new Map();
    for (const [key,g] of Object.entries(groups())) {
      if (!groupsBySection.has(g.section)) groupsBySection.set(g.section,[]);
      groupsBySection.get(g.section).push([key,g]);
      for (const anchor of g.anchors) groupByAnchor.set(anchor,key);
    }
    sections = record.sections.map(s => ({key:s.sourceAnchor,title:[s.numberLabel,s.title].filter(Boolean).join(' '),blocks:s.blocks}));
    if (record.frontMatter.length || !sections.length) {
      sections.unshift({key:'',title:sections.length?'首章前内容':'全文',blocks:record.frontMatter});
    }
    tables = sections.flatMap(s => s.blocks.filter(b => b.type === 'table').map((b,i) => ({
      section:s.key, anchor:b.sourceAnchor, block:b, label:s.title+' · 表 '+(i+1)+' · '+(b.rows[0]?.cells.map(c=>c.text).join(' / ').slice(0,48) || '空表')
    })));
    const selected = new URL(location.href).searchParams.get('section');
    appendOptions($('report-section'),sections.map(s=>[s.key,s.title]),selected);
    appendOptions($('table-select'),tables.map(t=>[t.anchor,t.label]));
    const address = new URL(location.href);
    const requested = address.searchParams.get('report')===report.id && address.searchParams.get('tab')==='tables'
      ? address.searchParams.get('table') : '';
    const first = sectionTables(sectionKey())[0];
    if (requested || first) $('table-select').value = requested || first.anchor;
    renderedSample = undefined;
    $('table-original').replaceChildren(); $('table-copies').replaceChildren();
  }
  function syncRevision(data) {
    report.revision = data.revision;
    report.versions = data.versions;
    savedGenerationInput = generationInput(); savedPending = data.pendingGeneration === true;
    dirty = false; $('reload-report').hidden = true; $('save-report').disabled = true;
    $('report-meta').textContent = '来源文档　'+data.sourceRecord.name+'　·　草稿修订 '+data.revision;
  }
  /**
   * 用服务端详情恢复草稿和版本，基于该实例的原件快照构建章节和样表索引。
   * @param {object} data 含 id、revision、draft、versions 和完整 sourceRecord 的报告详情。
   * @param {string} [tab] 收到新草稿后直接显示的工作区。
   * @returns {void} 更新当前可见编辑区、未生成状态和可恢复的报告地址。
   * @throws {Error} 响应缺失草稿或原件时终止载入。
   */
  function accept(data,tab) {
    releaseMaterial(); materialReview = undefined;
    if (!data?.id || !data.sourceRecord || !data.draft) throw new Error('报告详情缺少原件或草稿，无法载入。');
    const same = data.id === report?.id;
    // 同一实例的原件不可变，复用索引引用的快照，让新响应中的副本可被回收。
    if (same) data.sourceRecord = report.sourceRecord;
    report = data;
    const d = draft();
    d.prompt ??= ''; d.materials ??= ''; d.strategies ??= {};
    d.paragraphEdits ??= {}; d.sectionEdits ??= {}; d.addedChapters ??= []; d.tablePlans ??= [];
    d.paragraphStyles ??= {}; d.paragraphStyles.byAnchor ??= {};
    if (!same) { indexSource(data.sourceRecord); $('material-search').value = ''; }
    syncRevision(data);
    $('save-report').hidden = false; $('report-body').hidden = false; $('report-title').textContent = data.name;
    $('report-prompt').value = d.prompt; $('report-materials').value = d.materials;
    $('report-create-box').open = false;
    $('report-library').value = data.id;
    updateAddress(data.id);
    showTab(tab || (same ? selectedTab : 'writing'));
  }

  /**
   * 将当前草稿提交至该报告的修订号；保存、生成和定版按钮共用此写入顺序。
   * @returns {Promise<void>} 保存成功后界面的修订号与服务端一致。
   * @throws {Error} 校验失败、修订冲突或请求失败时拒绝，调用方保留本地改动。
   */
  async function save() {
    if (!report || !dirty) return;
    for (const style of Object.values(draft().paragraphStyles.byAnchor)) {
      const size = style.sizePt;
      if (size!==undefined && (!Number.isFinite(size) || size<1 || size>1638 || !Number.isInteger(size*2))) {
        throw new Error('字号应介于 1 至 1638 磅之间，以半磅递增。');
      }
    }
    // PUT 按原样保存提交的草稿。保留输入控件及其焦点，只接收已确认的修订状态。
    syncRevision(await json(path(),request('PUT',{expectedRevision:report.revision,draft:draft()})));
  }
  async function list(selected = '') {
    const response = await json(api);
    appendOptions($('report-library'),[['','选择已保存的报告'],...response.reports.map(r=>[r.id,r.name+' · '+(r.versionCount ?? r.versions?.length ?? 0)+' 个版本'])],selected);
  }
  /**
   * 打开报告库或从当前文档新建报告，只有点击创建按钮才创建独立实例。
   * @param {object|undefined} record 阅读器当前显示的原件，空文档库允许仅浏览报告。
   * @param {boolean} create 是否直接展示创建表单。
   * @returns {Promise<void>} 已显示报告列表、指定的已有报告或服务端错误。
   */
  async function open(record, create = false, initialTab = 'writing') {
    if (dialog.open) return;
    editPanel.reset();
    entryTab = initialTab; source = record; report = null; dirty = false;
    $('report-library').replaceChildren(); $('report-body').hidden = true; $('save-report').hidden = true;
    $('report-title').textContent = initialTab === 'agent' ? '用提示词编辑 Word' : '报告实例';
    $('report-meta').textContent = initialTab === 'agent' ? '选择已有报告，或从当前文档创建一份可编辑的报告。' : '';
    $('report-create-box').hidden = !source; $('report-create-box').open = !!source && create;
    $('report-source').textContent = source ? '来源文档　'+source.name : '';
    $('report-name').value = source ? (source.name+'报告').slice(0,120) : ''; $('reload-report').hidden = true;
    dialog.showModal();
    const id = new URL(location.href).searchParams.get('report');
    await run('正在读取报告…',async () => {
      await list(id);
      if (id) {
        const params = new URL(location.href).searchParams, tab=params.get('tab');
        accept(await json(api+'/'+encodeURIComponent(id)),['materials','tables','agent'].includes(tab)?tab:entryTab);
        if (tab==='materials') await loadMaterials();
        if (tab==='tables' && params.get('table') && !currentTable()) {
          feedback('链接中的样表不存在，请重新选择原文样表。',true); return;
        }
      }
      feedback(!id && $('report-library').options.length===1 ? '暂无报告实例。请从文档记录创建第一份报告。' : '');
    });
  }
  function close() {
    if (busy || !leaveMaterial()) return;
    return run('正在保存并关闭…',async () => {
      await save(); editPanel.reset(); updateAddress(null); dialog.close();
    });
  }
  $('close-reports').onclick = close;
  dialog.addEventListener('cancel', e => { e.preventDefault(); close(); });
  $('report-create').onclick = () => run('正在创建报告…',async () => {
    if (!leaveMaterial()) return;
    const name = $('report-name').value.trim();
    if (!name || !source) throw new Error('请填写报告名称并选择来源文档。');
    await save();
    const data = await json(api,request('POST',{sourceId:source.templateId,name}));
    accept(data,entryTab); $('report-library').add(new Option(data.name+' · 0 个版本',data.id));
    $('report-library').value = data.id; feedback('已创建独立报告。');
  });
  $('report-library').onchange = () => {
    const id = $('report-library').value;
    if (!id || !leaveMaterial()) { $('report-library').value = report?.id || ''; return; }
    run('正在载入报告…',async () => {
      await save(); accept(await json(api+'/'+encodeURIComponent(id)),entryTab); feedback('');
    });
  };
  $('reload-report').onclick = () => {
    if ((dirty || hasSupplementInput()) && !confirm('载入服务器版本会替换当前未保存的编辑，确定继续吗？')) return;
    run('正在重新载入…',async () => {
      accept(await json(path()));
      if (selectedTab==='materials') await loadMaterials();
      feedback('已载入服务器版本。');
    });
  };
  $('save-report').onclick = () => run('正在保存草稿…',async () => { await save(); feedback('已保存草稿。'); });
  $('make-draft').onclick = () => run('正在生成待审方案…',async () => {
    await save();
    accept(await json(path()+'/generate',request('POST',{expectedRevision:report.revision})),'review'); feedback('生成结果已保存，可逐项核对和修改。');
  });
  $('finalize-report').onclick = () => run('正在按当前草稿定版…',async () => {
    await save();
    accept(await json(path()+'/versions',request('POST',{expectedRevision:report.revision})),'versions');
    const option = $('report-library').selectedOptions[0];
    if (option) option.text = report.name+' · '+report.versions.length+' 个版本';
    feedback('已生成版本，请核对本版预览及检查结果。');
  });

  function updateTabAddress(name) {
    const address = new URL(location.href);
    if (['materials','tables','agent'].includes(name)) address.searchParams.set('tab',name);
    else address.searchParams.delete('tab');
    if (name==='tables' && currentTable()) address.searchParams.set('table',currentTable().anchor);
    else address.searchParams.delete('table');
    if (name!=='agent') address.searchParams.delete('editPlan');
    history.replaceState(null,'',address);
  }
  function showTab(name) {
    if (selectedTab!==name) dialog.scrollTop = 0;
    selectedTab = name;
    updateTabAddress(name);
    for (const [key,[trigger,panel]] of Object.entries(tabs)) {
      $(panel).hidden = key !== name; $(trigger).setAttribute('aria-pressed',String(key===name));
    }
    if (name==='agent') editPanel.open(); else editPanel.leave();
    if (name==='writing') renderSection();
    if (name==='tables') renderTable();
    if (name==='review') renderReview();
    if (name==='versions') renderVersions();
    if (name==='materials') renderMaterials();
  }
  for (const [key,[trigger]] of Object.entries(tabs)) $(trigger).onclick = () => {
    if (!leaveMaterial()) return;
    if (key==='agent' && dirty) {
      run('正在保存编辑范围…',async ()=>{ await save(); showTab(key); feedback(''); });
    } else if (key==='materials') openMaterials(); else showTab(key);
  };
  for (const [id,key] of [['report-prompt','prompt'],['report-materials','materials']]) {
    $(id).oninput = () => { draft()[key] = $(id).value; updateStrategyHelp(); changed(); };
  }
  function strategy() {
    draft().strategies[sectionKey()] = {mode:$('report-strategy').value,material:$('report-material').value};
    updateStrategyHelp(); changed();
  }
  $('report-strategy').onchange = strategy; $('report-material').oninput = strategy;
  $('report-section').onchange = () => {
    renderSection();
    const t = sectionTables(sectionKey())[0];
    if (t) $('table-select').value = t.anchor;
  };

  function updateStrategyHelp() {
    const mode = $('report-strategy').value, selected = sectionKey();
    const instructions = {
      original:'本章默认沿用原文。可直接编辑下方正文，再点「审阅当前修改」定版。',
      rewrite:'填写提示词和本章材料，点击「生成待审方案」后核对改写的正文。',
      fill:'填写本章资料，点击「生成待审方案」后可核对各单元格填入的内容。',
      repeat:sectionTables(selected).length ? '先配置本章样表和重复行，再填入资料生成方案；也可直接在样表中手工增减行。' : '本章没有可重复的正文样表，请更换章节或生成策略。'
    };
    $('strategy-help').textContent = instructions[mode] || '';
    $('strategy-table').hidden = mode!=='repeat' || !sectionTables(selected).length;
    $('make-draft').disabled = !draft().prompt.trim() || !Object.values(draft().strategies).some(s=>s.mode!=='original');
  }
  $('strategy-table').onclick = () => {
    const t = sectionTables(sectionKey())[0];
    if (t) { $('table-select').value = t.anchor; showTab('tables'); }
  };
  $('review-manual').onclick = () => showTab('review');

  /** 根据选中章节载入其专属材料和正文组。空白标题前内容仅供手工编辑。 */
  function renderSection() {
    const section = sectionKey(), policy = draft().strategies[section];
    $('report-strategy').value = policy?.mode || 'original';
    $('report-material').value = policy?.material || '';
    $('report-strategy').disabled = !section; $('report-material').disabled = !section;
    $('report-add-chapter').disabled = !section;
    updateStrategyHelp();
    const host = $('section-editors'); host.replaceChildren();
    const entries = groupsBySection.get(section) || [];
    if (entries.length) host.append(element('p','每行对应一个 Word 段落。按回车新增段落，删除整行可移除该段。'));
    else host.append(element('p','本节可编辑的标题及表格文字列在下方。'));
    entries.forEach(([key,g],i) => {
      const baseline = g.anchors.map(anchor=>({anchor,text:textOf(anchor)}));
      const original = baseline.map(l=>l.text).join('\n');
      const priorParagraphEdits = Object.fromEntries(g.anchors.filter(a=>a in draft().paragraphEdits)
        .map(a=>[a,draft().paragraphEdits[a]]));
      let lines = draft().sectionEdits[key] || baseline;
      const undo = button('恢复本组原文',()=>{
        delete draft().sectionEdits[key];
        for (const anchor of g.anchors) delete draft().paragraphEdits[anchor];
        renderSection(); changed();
      });
      undo.className = 'report-undo'; undo.hidden = !draft().sectionEdits[key] && !g.anchors.some(a=>a in draft().paragraphEdits);
      const label = element('label',entries.length>1 ? '正文 '+(i+1) : '正文段落');
      const box = element('textarea'); box.rows = Math.min(12,Math.max(3,lines.length+1));
      box.dataset.group = key; box.value = lines.map(l=>l.text).join('\n'); label.append(box);
      box.oninput = () => {
        lines = alignParagraphs(lines.length ? lines : baseline,box.value ? box.value.split('\n') : []);
        if (box.value === original && lines.length===baseline.length &&
            lines.every((line,i)=>line.anchor===baseline[i].anchor && !line.style)) {
          delete draft().sectionEdits[key]; lines = baseline;
          Object.assign(draft().paragraphEdits,priorParagraphEdits);
        } else {
          draft().sectionEdits[key] = lines;
          // 整组修改已包含这些段落的实际文字，避免向后端提交重叠的编辑。
          for (const anchor of g.anchors) delete draft().paragraphEdits[anchor];
        }
        undo.hidden = !draft().sectionEdits[key] && !g.anchors.some(a=>a in draft().paragraphEdits);
        renderSlot(); changed();
      };
      host.append(label,undo);
    });
    const select = $('report-slot'), preferred = select.value;
    appendOptions(select,slotsBySection.get(section) || [],preferred);
    renderSlot(); renderAdditions();
  }
  function renderSlot() {
    const key = $('report-slot').value, group = groupOf(key), covered = draft().sectionEdits[group];
    const style = draft().paragraphStyles.byAnchor[key] || {};
    $('report-text').value = covered ? (covered.find(l=>l.anchor===key)?.text ?? '') : textOf(key);
    $('report-text').disabled = !key || !!covered;
    $('report-text').title = covered ? '请在上方章节正文中编辑此段' : '';
    $('report-alignment').value = style.alignment ?? ''; $('report-font-size').value = style.sizePt ?? '';
    $('report-alignment').disabled = !key; $('report-font-size').disabled = !key;
  }
  $('report-slot').onchange = renderSlot;
  $('report-text').oninput = () => {
    const key = $('report-slot').value, value = $('report-text').value;
    if (value === slots.get(key).text) delete draft().paragraphEdits[key];
    else draft().paragraphEdits[key] = value;
    if (groupOf(key)) renderSection();
    changed();
  };
  for (const [id,prop] of [['report-alignment','alignment'],['report-font-size','sizePt']]) {
    $(id).oninput = () => {
      const key = $('report-slot').value, styles = draft().paragraphStyles.byAnchor;
      const style = {...styles[key]}, value = $(id).value;
      if (value) style[prop] = prop==='sizePt' ? Number(value) : value;
      else delete style[prop];
      if (Object.keys(style).length) styles[key] = style;
      else delete styles[key];
      changed();
    };
  }
  function renderAdditions() {
    const host = $('report-added-list'); host.replaceChildren();
    for (const [index,chapter] of draft().addedChapters.entries()) {
      if (chapter.afterSection !== sectionKey()) continue;
      const card = element('div'); card.className = 'report-card';
      card.dataset.chapterIndex=String(index);
      const title = element('label','新增章节标题');
      title.append(input(chapter.title,'新增章节标题',value=>chapter.title=value));
      const body = element('label','新增章节正文（每行一段）'), box = element('textarea');
      box.rows = 3; box.value = chapter.paragraphs.join('\n');
      box.oninput = () => {
        const texts=box.value.split('\n');
        if (chapter.paragraphIds) {
          const old=chapter.paragraphs.map((text,i)=>({text,anchor:chapter.paragraphIds[i]}));
          const updated=alignParagraphs(old,texts);
          chapter.paragraphIds=updated.map(line=>line.anchor || 'manual-'+crypto.getRandomValues(new Uint32Array(4)).join('-'));
          const kept=new Set(chapter.paragraphIds);
          for (const metadata of [chapter.paragraphStyleById,chapter.paragraphAfter]) {
            for (const id of Object.keys(metadata || {})) if (!kept.has(id)) delete metadata[id];
          }
        }
        chapter.paragraphs=texts; changed();
      };
      body.append(box);
      card.append(title,body,button('移除新增章节',()=>{draft().addedChapters.splice(index,1); renderAdditions(); changed();}));
      host.append(card);
    }
  }
  $('report-add-chapter').onclick = () => {
    draft().addedChapters.push({afterSection:sectionKey(),title:'',paragraphs:['']});
    renderAdditions(); changed(); $('report-added-list').lastElementChild.querySelector('input').focus();
  };

  function cellValues(row) { return row.cells.map(c => c.text || ''); }
  function rowLabel(row,index) { return '第 '+(index+1)+' 行 · '+(cellValues(row).join(' / ').slice(0,45) || '空行'); }
  function sourceTable(table) {
    const view = element('table');
    for (const [r,row] of table.rows.entries()) {
      const tr = view.insertRow(); tr.append(element('th',r+1));
      for (const [column,c] of row.cells.entries()) {
        const td = element(row.role==='header'?'th':'td',c.text);
        td.dataset.row=String(r); td.dataset.column=String(column);
        td.colSpan = c.colSpan || 1; td.rowSpan = c.rowSpan || 1; tr.append(td);
      }
    }
    return view;
  }
  /**
   * 展示所选样表及其已保存的方案。重复区按原件的零基行号保存，界面行号从 1 开始。
   * @returns {void} 为每一张目标表分别展示固定单元格和可增减的明细行。
   */
  function renderTable() {
    const t = currentTable(), host = $('table-copies');
    host.replaceChildren();
    $('table-column-requirements').hidden = true;
    $('table-select').disabled = !tables.length;
    $('table-options').hidden = !t || !t.block.rows.length;
    $('table-source').textContent = t ? '原件位置　'+t.label : (tables.length?'请选择原文样表。':'原件中没有可选择的正文样表。');
    if (!t || !t.block.rows.length) return;
    const plan = tablePlan(t.anchor), rows = t.block.rows;
    if (renderedSample!==t.block) {
      $('table-original').replaceChildren(sourceTable(t.block)); renderedSample=t.block;
    }
    const choices = rows.map((r,i) => [i,rowLabel(r,i)]);
    const first = plan?.templateRow ?? Math.max(0,rows.findLastIndex(r=>r.role!=='header' && r.cells.length));
    const last = plan?.endRow ?? rows.length-1;
    appendOptions($('table-template-row'),choices,String(first));
    appendOptions($('table-end-row'),choices.filter(([i])=>i>=first),String(last));
    $('table-mode').value = plan?.mode || 'rows';
    for (const id of ['table-mode','table-template-row','table-end-row']) $(id).disabled = !!plan;
    if (plan) renderColumnRequirements(plan,t.block);
    $('table-enable').hidden = !!plan; $('table-remove').hidden = !plan;
    $('table-add-copy').hidden = plan?.mode !== 'tables';
    if (plan && !plan.tables.length) host.append(element('p','此方案为零张表，定版时将移除原表。'));
    if (plan) plan.tables.forEach((copy,i)=>host.append(copyEditor(plan,copy,i,t.block)));
  }
  $('table-select').onchange = () => { renderTable(); updateTabAddress('tables'); };
  $('table-template-row').onchange = () => {
    const rows = currentTable().block.rows, first = Number($('table-template-row').value);
    const end = Math.max(first,Number($('table-end-row').value));
    appendOptions($('table-end-row'),rows.map((r,i)=>[i,rowLabel(r,i)]).slice(first),String(end));
  };

  /**
   * 从原件表头定位当前样行对应的标题，合并格按 Word 逻辑列覆盖范围匹配。
   * @param {object} block 含 rows 和原生网格列号的原表。
   * @param {number} start 重复区起始行的零基序号。
   * @param {object} cell 起始样行中的可见单元格。
   * @returns {string} 原文表头路径及从 1 开始的 Word 逻辑列或列范围。
   */
  function columnLabel(block,start,cell) {
    const left=cell.columnIndex, right=left+(cell.colSpan || 1);
    const above=block.rows.slice(0,start), headers=above.filter(row=>row.role==='header');
    const names = [];
    for (const row of headers.length?headers:above.slice().reverse()) {
      const titles=row.cells.filter(c=>c.columnIndex<right && c.columnIndex+(c.colSpan || 1)>left)
        .map(c=>c.text?.trim()).filter(Boolean);
      if (titles.length) {
        const title=[...new Set(titles)].join(' / ');
        if (!names.includes(title)) names.push(title);
        if (!headers.length) break;
      }
    }
    const range='Word 第 '+(left+1)+(right>left+1?'–'+right:'')+' 列';
    return names.length ? names.join(' › ')+' · '+range : range;
  }

  /**
   * 将列规则绑定到原样行的逻辑列，多个副本共用同一组要求。
   * @param {object} plan 当前已加入草稿的样表方案。
   * @param {object} block 与方案锚点相同的原件表格。
   * @returns {void} 更新规则选择器；修改仅进入草稿，等待保存。
   */
  function renderColumnRequirements(plan,block) {
    const cells=block.rows[plan.templateRow]?.cells || [], host=$('table-column-fields');
    host.replaceChildren(); $('table-column-requirements').hidden = !cells.length;
    for (const cell of cells) {
      const key=String(cell.columnIndex), title=columnLabel(block,plan.templateRow,cell);
      const label=element('label',title), select=element('select');
      select.dataset.logicalColumn=key;
      appendOptions(select,[['','未设置'],['required','必填'],['optional','选填']],plan.columnRequirements?.[key] || '');
      select.onchange=()=>{
        if (select.value) {
          plan.columnRequirements ??= {};
          plan.columnRequirements[key]=select.value;
        } else if (plan.columnRequirements) {
          delete plan.columnRequirements[key];
          if (!Object.keys(plan.columnRequirements).length) delete plan.columnRequirements;
        }
        changed();
      };
      label.append(select); host.append(label);
    }
  }

  /**
   * 以所选起始行的可见列数初始化一个表副本。同形的原始明细行保留初值。
   * @param {object} plan 包含重复区起止行号及生成方式的表格方案。
   * @param {object} block 已解析的 Word 原表，必须含指定样行。
   * @returns {object} 可在界面调整表题、固定单元格与明细行的新副本。
   */
  function newCopy(plan,block) {
    const model = block.rows[plan.templateRow];
    const rows = block.rows.slice(plan.templateRow,(plan.endRow ?? block.rows.length-1)+1)
      .filter(row=>row.cells.length===model.cells.length).map(cellValues);
    return {values:{},rows};
  }
  $('table-enable').onclick = () => {
    const t = currentTable(), plan = {tableAnchor:t.anchor,mode:$('table-mode').value,
      templateRow:Number($('table-template-row').value),endRow:Number($('table-end-row').value),tables:[]};
    plan.tables.push(newCopy(plan,t.block)); draft().tablePlans.push(plan);
    renderTable(); changed();
  };
  $('table-remove').onclick = () => {
    const t = currentTable();
    if (!confirm('撤销此样表的全部副本及行编辑，恢复为原表吗？')) return;
    draft().tablePlans = draft().tablePlans.filter(p=>p.tableAnchor!==t.anchor); renderTable(); changed();
  };
  $('table-add-copy').onclick = () => {
    const t = currentTable(), plan = tablePlan(t.anchor);
    const host = $('table-copies'), copy = newCopy(plan,t.block);
    if (!plan.tables.length) host.replaceChildren();
    plan.manuallyEdited = true; plan.tables.push(copy);
    host.append(copyEditor(plan,copy,plan.tables.length-1,t.block)); changed();
    host.lastElementChild.querySelector('.copy-title').focus();
  };
  /**
   * 为同一个方案中的一张表建立独立控件，修改直接写回该副本。
   * @param {object} plan 样表方案，含重复区边界。
   * @param {object} copy 本表的标题、固定格覆盖值以及明细行数组。
   * @param {number} index 副本在方案内的零基位置。
   * @param {object} block 已解析的原表，须包含 plan.templateRow。
   * @returns {HTMLElement} 可独立编辑、增减明细行的表格卡片。
   */
  function copyEditor(plan,copy,index,block) {
    const card = element('section'), head = element('div');
    card.className = 'report-card report-table-copy'; head.className = 'report-card-head';
    // 文本控件只在用户输入时标记。仅展示原件样行仍允许模型首次填充。
    card.addEventListener('input',()=>{ plan.manuallyEdited = true; });
    head.append(element('h3','表 '+(index+1)));
    if (plan.mode==='tables') head.append(button('移除此表',()=>{
      plan.manuallyEdited = true; plan.tables.splice(index,1); renderTable(); changed();
    }));
    card.append(head);
    const title = element('label','表题');
    const titleField = input(copy.title,'表 '+(index+1)+' 表题',value=>{
      if (value) copy.title=value; else delete copy.title;
    },'copy-title');
    titleField.placeholder = '沿用原表题'; title.append(titleField);
    card.append(title);
    const end = plan.endRow ?? block.rows.length-1, fixed = element('div');
    fixed.className = 'report-fixed';
    for (const [rowIndex,row] of block.rows.entries()) {
      if (rowIndex>=plan.templateRow && rowIndex<=end) continue;
      for (const [column,cell] of row.cells.entries()) {
        const key = 'r'+rowIndex+'c'+cell.columnIndex, label = '第 '+(rowIndex+1)+' 行第 '+(cell.columnIndex+1)+' 列';
        const field = element('label',label);
        const control = input(copy.values?.[key] ?? cell.text,label,value=>{
          copy.values ??= {};
          if (value===cell.text) delete copy.values[key]; else copy.values[key]=value;
        },'fixed-value');
        control.dataset.row=String(rowIndex); control.dataset.column=String(column); field.append(control); fixed.append(field);
      }
    }
    if (fixed.childElementCount) card.append(element('h4','固定单元格'),fixed);
    const model = block.rows[plan.templateRow], wrap = element('div'), grid = element('table');
    wrap.className = 'table-scroll'; grid.className = 'report-grid';
    const header = grid.createTHead().insertRow();
    for (const c of model.cells) {
      header.append(element('th',columnLabel(block,plan.templateRow,c)));
    }
    header.append(element('th','操作'));
    const body = grid.createTBody();
    copy.rows.forEach((row,r)=>{
      const tr = body.insertRow();
      model.cells.forEach((cell,c)=>{
        const label = '表 '+(index+1)+' 第 '+(r+1)+' 条第 '+(c+1)+' 列';
        tr.insertCell().append(input(row[c],label,value=>{
          while (row.length<c) row.push('');
          row[c]=value;
        },'row-value'));
      });
      tr.insertCell().append(button('删除行',()=>{
        plan.manuallyEdited = true; removeCopyRow(copy,r,plan.templateRow);
        card.replaceWith(copyEditor(plan,copy,index,block)); changed();
      }));
    });
    wrap.append(grid); card.append(element('h4','重复行（'+copy.rows.length+'）'),wrap);
    if (!copy.rows.length) card.append(element('p','当前表没有明细行。'));
    card.append(button('新增一行',()=>{
      plan.manuallyEdited = true; copy.rows.push(model.cells.map(()=>''));
      const replacement = copyEditor(plan,copy,index,block); card.replaceWith(replacement); changed();
      replacement.querySelector('tbody tr:last-child input')?.focus();
    },'row-add'));
    return card;
  }
  function removeCopyRow(copy,index,templateRow) {
    copy.rows.splice(index,1);
    if (copy.rowOrigins) {
      const shifted={};
      for (const [key,origin] of Object.entries(copy.rowOrigins)) {
        const row=Number(key);
        if (row!==index) shifted[row>index?row-1:row]=origin;
      }
      copy.rowOrigins=shifted;
    }
    if (copy.cellStyles) {
      const shifted={}, removed=templateRow+index;
      for (const [key,style] of Object.entries(copy.cellStyles)) {
        const match=/^r(\d+)c(\d+)$/.exec(key);
        if (!match) { shifted[key]=style; continue; }
        const row=Number(match[1]);
        if (row!==removed) shifted['r'+(row>removed?row-1:row)+'c'+match[2]]=style;
      }
      copy.cellStyles=shifted;
    }
  }

  function hasSupplementInput() {
    return !!materialTarget && !!($('material-value').value || $('material-evidence').value);
  }
  function releaseMaterial() {
    if (contextMarker) {
      const panel = $('material-frame').firstElementChild;
      panel.hidden = true; contextMarker.replaceWith(panel); contextMarker = undefined;
    }
    if (highlighted) {
      highlighted.closest('.report-table-copy')?.removeAttribute('data-material-copy');
      highlighted.closest('label')?.removeAttribute('data-material-label');
      if (materialTarget?.preview) highlighted[materialTarget.preview.prop]=materialTarget.preview.original;
      if (sourceCellText!==undefined) { highlighted.textContent=sourceCellText; sourceCellText=undefined; }
      highlighted.removeAttribute('data-material-target'); highlighted = undefined;
    }
    materialTarget = undefined;
    $('material-value').value = ''; $('material-evidence').value = '';
    $('material-edit').hidden = true; $('material-list').hidden = false;
  }
  function leaveMaterial() {
    if (hasSupplementInput() && !confirm('离开此项将舍弃未保存的补录内容和依据，确定离开吗？')) return false;
    releaseMaterial(); return true;
  }
  function revisionConflict() {
    const error = new Error('资料核对结果与当前草稿修订不一致，请重新载入后定位。');
    error.status = 409; return error;
  }

  /**
   * 读取已保存草稿的核对清单，修订号与本地报告一致时才展示可写的缺项。
   * @returns {Promise<void>} 服务端返回的缺项、匹配证据及人工来源已经显示。
   * @throws {Error} 网络失败、清单格式错误或报告已被其他用户更新。
   */
  async function loadMaterials() {
    const previous = materialReview;
    materialReview = undefined; renderMaterials();
    const review = await json(path()+'/material-review');
    if (review.revision !== report.revision) throw revisionConflict();
    if (!Array.isArray(review.items)) throw new Error('资料核对清单格式无效。');
    materialReview = review;
    if (!previous) $('material-filter').value = review.missingCount ? 'missing' : 'all';
    renderMaterials();
  }
  function openMaterials(filter) {
    return run('正在核对草稿和材料…',async () => {
      await save();
      showTab('materials');
      await loadMaterials();
      if (filter) { $('material-filter').value=filter; filterMaterials(); }
      feedback('');
    });
  }
  $('material-refresh').onclick = () => {
    materialReview = undefined; renderMaterials(); openMaterials();
  };
  function filterMaterials() { visibleItems=60; renderMaterials(); }
  $('material-filter').onchange = filterMaterials; $('material-search').oninput = filterMaterials;

  function evidenceList(entries) {
    const host = element('div'); host.className = 'material-quotes';
    for (const e of entries || []) {
      const quote = element('blockquote'), source = {chapter:'本章材料',shared:'全篇材料',supplement:'手工补录'}[e.source];
      const label = e.label && !['本章资料','全篇资料','人工补录',source].includes(e.label) ? e.label : source;
      quote.append(element('strong',label),
        element('p',e.quote || '未填写依据')); host.append(quote);
    }
    return host;
  }
  function materialPosition(item) {
    const parts = [sectionName(item.section)];
    if (Number.isInteger(item.tableIndex)) parts.push('第 '+(item.tableIndex+1)+' 张表');
    if (Number.isInteger(item.rowIndex)) parts.push((item.kind==='tableCell'?'数据行 ':'原表行 ')+(item.rowIndex+1));
    if (Number.isInteger(item.columnIndex)) parts.push('第 '+(item.columnIndex+1)+' 列');
    if (Number.isInteger(item.chapterIndex)) parts.push('新增章节 '+(item.chapterIndex+1));
    if (Number.isInteger(item.lineIndex)) parts.push('正文第 '+(item.lineIndex+1)+' 段');
    return parts.join(' · ');
  }
  function renderMaterials() {
    const list = $('material-items'), filter = $('material-filter').value;
    list.replaceChildren(); $('material-filter').disabled = !materialReview;
    if (!materialReview || materialReview.revision!==report.revision) {
      $('material-count').textContent = '点击刷新获取当前草稿的资料核对结果。'; return;
    }
    const {items,missingCount,defectCount} = materialReview;
    $('material-count').textContent = '草稿修订 '+report.revision+' · 共 '+items.length+' 项 · 缺项 '+missingCount+
      (Number.isInteger(defectCount)?' · 必填缺陷 '+defectCount:'');
    const query=$('material-search').value.trim().toLocaleLowerCase();
    const matches=items.filter(item=>(filter==='all' || filter===item.status || (filter==='defect' && item.status==='missing' && item.isDefect===true)) &&
      (!query || [item.label,item.entity,sectionName(item.section),item.value].join(' ').toLocaleLowerCase().includes(query)));
    for (const item of matches.slice(0,visibleItems)) {
      const article = element('article'); article.className = 'report-card material-item';
      const head = element('div'); head.className = 'material-item-head';
      head.append(element('h4',[item.entity,item.label].filter(Boolean).join(' · ')),
        element('span',materialStatuses[item.status] || item.status));
      const position=element('small',materialPosition(item));
      if (item.kind==='tableCell' || item.columnRequirement) {
        const requirement={required:'必填',optional:'选填'}[item.columnRequirement] || '未设置';
        const rule=element('span',requirement); rule.dataset.columnRequirement=item.columnRequirement || 'unset';
        position.append(document.createTextNode(' · '),rule);
      }
      if (item.isDefect===true) article.dataset.defect='true';
      article.append(head,position);
      if (item.value) article.append(element('p','当前内容　'+item.value));
      if (item.evidence?.length) article.append(evidenceList(item.evidence));
      if (item.status==='missing') article.append(button('补齐资料',()=>selectMaterial(item)));
      list.append(article);
    }
    if (matches.length>visibleItems) list.append(button('显示更多（还有 '+(matches.length-visibleItems)+' 项）',()=>{
      visibleItems+=60; renderMaterials();
    }));
    if (!list.childElementCount) list.append(element('p',query?'没有匹配当前搜索条件的核对项。':filter==='defect'?'当前报告没有必填列缺陷。':filter==='missing'?'当前报告没有待补缺项。':'此状态下没有核对项。'));
  }

  /**
   * 在已有草稿编辑器内解析服务端给出的精确位置。序号均为零基，表格列指可见列。
   * @param {object} item 当前修订的核对项，id 是补录接口使用的不透明标识。
   * @returns {{panel:HTMLElement,field:HTMLElement}} 含真实控件的工作区及目标格或段落。
   * @throws {Error} 锚点、副本或行列不存在时拒绝定位，避免落在相邻的字段。
   */
  function materialPositionControl(item) {
    const fail = () => { throw new Error('当前草稿无法定位此字段。请刷新资料核对清单。'); };
    if (['tableCell','tableTitle','fixedCell','sourceCell'].includes(item.kind)) {
      const anchor = item.kind==='sourceCell' ? item.tableAnchor : item.anchor;
      const t = tables.find(t=>t.anchor===anchor && t.section===item.section);
      if (item.kind==='sourceCell' && !t && slots.has(item.anchor)) {
        // 嵌套表可以按其原始段落绑定定位，表格方案仅选择正文中的顶层样表。
        return paragraphControl(item,fail);
      }
      if (!t) return fail();
      $('table-select').value = t.anchor; renderTable();
      const cellAt = (root,selector) => [...root.querySelectorAll(selector)].find(n=>
        Number(n.dataset.row)===item.rowIndex && Number(n.dataset.column)===item.columnIndex);
      let field;
      if (item.kind==='sourceCell') field=cellAt($('table-original'),'[data-row][data-column]');
      else {
        const copy = $('table-copies').children[item.tableIndex];
        if (!copy?.classList.contains('report-table-copy')) return fail();
        if (item.kind==='tableTitle') field=copy.querySelector('.copy-title');
        if (item.kind==='fixedCell') field=cellAt(copy,'.fixed-value');
        if (item.kind==='tableCell') field=copy.querySelector('tbody')?.rows[item.rowIndex]?.cells[item.columnIndex]?.querySelector('.row-value');
      }
      if (!field) return fail();
      return {panel:$('report-tables'),field};
    }
    return paragraphControl(item,fail);
  }
  function selectLine(field,index,fail) {
    const lines=field?.value.split('\n') || [];
    if (!Number.isInteger(index) || index<0 || index>=lines.length) return fail();
    const offset=lines.slice(0,index).reduce((n,line)=>n+line.length+1,0);
    field.setSelectionRange(offset,offset+lines[index].length);
  }
  function paragraphControl(item,fail) {
    if (!sections.some(s=>s.key===item.section)) return fail();
    $('report-section').value=item.section; renderSection();
    let field;
    if (item.kind==='sectionLine') {
      const group = groups()[item.anchor];
      if (group?.section!==item.section) return fail();
      field = [...$('section-editors').querySelectorAll('textarea')].find(n=>n.dataset.group===item.anchor);
      selectLine(field,item.lineIndex,fail);
    } else if (['addedTitle','addedParagraph'].includes(item.kind)) {
      const chapter=draft().addedChapters[item.chapterIndex];
      if (!chapter || chapter.afterSection!==item.section) return fail();
      const card=[...$('report-added-list').children].find(n=>Number(n.dataset.chapterIndex)===item.chapterIndex);
      $('report-additions').open=true;
      field=card?.querySelector(item.kind==='addedTitle'?'input':'textarea');
      if (item.kind==='addedParagraph') selectLine(field,item.lineIndex,fail);
    } else if (['paragraph','sourceCell'].includes(item.kind) && slots.get(item.anchor)?.section===item.section) {
      $('report-paragraph').open=true; $('report-slot').value=item.anchor; renderSlot(); field=$('report-text');
    }
    if (!field) return fail();
    return {panel:$('report-writing'),field};
  }

  /**
   * 从目标控件提取本地展示用的替换区间。出现相同占位文字时保留原文展示，由服务端按目标 id 精确补录。
   * @param {HTMLElement} field 已定位的实际段落输入框、单元格或表题控件。
   * @param {object} item 服务端返回的缺项和值；多段正文可提供 lineIndex。
   * @returns {object|undefined} 仅供界面显示的替换范围，不参与请求或草稿持久化。
   */
  function fieldPreview(field,item) {
    const prop='value' in field?'value':'textContent', original=field[prop];
    const multiline=['sectionLine','addedParagraph'].includes(item.kind);
    const start=multiline ? field.selectionStart : 0, end=multiline ? field.selectionEnd : original.length;
    const scope=original.slice(start,end), marker=item.value || '';
    if (scope===marker) return {prop,original,start,end};
    const offset=scope.indexOf(marker);
    if (marker && offset>=0 && offset===scope.lastIndexOf(marker)) {
      return {prop,original,start:start+offset,end:start+offset+marker.length};
    }
  }

  /**
   * 将实际章节或表格编辑区挂入只读定位框，原输入节点保留在同一工作台。
   * 补录时只提交选中字段和文字，已有草稿编辑在进入核对页时已按修订保存。
   * @param {object} item 当前缺项列表中的条目。
   * @returns {void} 同一格高亮显示，并记录发起补录时的报告、目标和修订号。
   */
  function selectMaterial(item) {
    if (!materialReview || materialReview.revision!==report.revision || dirty || item.status!=='missing') {
      feedback('草稿已改变，请刷新资料核对清单后选择缺项。',true); return;
    }
    try {
      const {panel,field}=materialPositionControl(item);
      contextMarker=document.createComment('草稿编辑区原位置'); panel.before(contextMarker);
      $('material-frame').append(panel); panel.hidden=false;
      highlighted=field; field.dataset.materialTarget='';
      if (item.kind==='sourceCell' && field.matches('td,th')) {
        sourceCellText=field.textContent;
        const base=item.anchor.slice(0,item.anchor.lastIndexOf('-b')+2);
        field.textContent=sourceCellText.split('\n').map((text,i)=>draft().paragraphEdits[base+i] ?? text).join('\n');
      }
      field.closest('.report-table-copy')?.setAttribute('data-material-copy','');
      field.closest('label')?.setAttribute('data-material-label','');
      $('material-frame').dataset.kind=item.kind;
      materialTarget={reportId:report.id,id:item.id,revision:materialReview.revision,stale:false,preview:fieldPreview(field,item)};
      $('material-heading').textContent=[item.entity,item.label].filter(Boolean).join(' · ');
      $('material-location').textContent=materialPosition(item)+(item.value?'　当前内容　'+item.value:'');
      const excerpts=$('material-evidence-list'); excerpts.replaceChildren();
      if (item.evidence?.length) excerpts.append(element('h4','该字段的依据'),evidenceList(item.evidence));
      if (item.contextEvidence?.length) excerpts.append(element('h4','相关材料原文'),evidenceList(item.contextEvidence));
      $('material-list').hidden=true; $('material-edit').hidden=false;
      $('material-notice').textContent=''; $('material-value').value=''; $('material-evidence').value='';
      $('material-apply').disabled=true; feedback('');
      field.scrollIntoView({block:'center',inline:'nearest'}); $('material-value').focus({preventScroll:true});
    } catch (error) { releaseMaterial(); feedback(error.message,true); }
  }
  $('material-back').onclick=()=>{
    if (leaveMaterial()) { renderMaterials(); $('material-filter').focus(); }
  };
  $('material-value').oninput=()=>{
    const value=$('material-value').value, preview=materialTarget?.preview;
    $('material-apply').disabled=!value.trim() || !materialTarget || materialTarget.stale;
    if (preview) {
      highlighted[preview.prop]=value ? preview.original.slice(0,preview.start)+value+preview.original.slice(preview.end) : preview.original;
    }
  };
  $('material-apply').onclick=()=>run('正在保存此项补录…',async ()=>{
    const target=materialTarget, value=$('material-value').value.trim(), evidence=$('material-evidence').value.trim();
    if (!value || !target) throw new Error('请先选中缺项并填写补录内容。');
    if (dirty || target.stale || report.id!==target.reportId || report.revision!==target.revision) throw revisionConflict();
    const body={expectedRevision:target.revision,targetId:target.id,value};
    if (evidence) body.evidence=evidence;
    const response=await json(path()+'/material-review',request('POST',body));
    if (response.report?.id!==target.reportId || response.report.revision!==response.review?.revision) throw revisionConflict();
    const filter=$('material-filter').value;
    accept(response.report,'materials'); materialReview=response.review; $('material-filter').value=filter;
    renderMaterials(); feedback('已保存本项补录并更新核对结果。');
  });

  function reviewItem(host,title,lines,key,anchor) {
    const item = element('article'); item.className = 'report-card';
    item.append(element('h4',title));
    lines.forEach(line=>item.append(element('p',line)));
    if (key !== undefined) item.append(button('返回编辑',()=>locate(key,anchor)));
    host.append(item);
    return item;
  }
  /**
   * 将工作草稿整理为可核对的章节、正文、样表与新增章节清单，包括生成后人工修订的值。
   * @returns {void} 更新审阅页及是否存在尚未生成的输入。
   */
  function renderReview() {
    const host = $('review-content'), d = draft(); host.replaceChildren();
    const hasInput = d.prompt.trim() || d.materials.trim() || Object.keys(d.strategies).length;
    $('pending-note').textContent = pending()
      ? '当前提示词或材料尚未生成。定版仅采用下方已编辑的内容。如需应用本轮要求，请返回「撰写与材料」点击「生成待审方案」。'
      : hasInput ? '本次定版采用当前草稿中列出的改动。' : '当前草稿可以手工定版。';
    $('draft-note').textContent = d.note ? '生成说明　'+d.note : '';
    for (const [key,s] of Object.entries(d.strategies)) {
      reviewItem(host,sectionName(key)+' · '+(modeLabels[s.mode] || s.mode),s.material?[s.material]:[],key);
    }
    for (const [key,lines] of Object.entries(d.sectionEdits)) {
      const group = groups()[key], section = group?.section;
      const item = reviewItem(host,sectionName(section)+' · 正文 '+lines.length+' 段',
        lines.length ? lines.map(l=>l.text || '（空段）') : ['删除该段组全部正文'],section,key);
      const before = element('details'); before.append(element('summary','对照原文'));
      for (const anchor of group?.anchors || []) before.append(element('p',slots.get(anchor)?.text || '（空段）'));
      item.append(before);
    }
    for (const [key,text] of Object.entries(d.paragraphEdits)) {
      const slot = slots.get(key);
      reviewItem(host,sectionName(slot?.section)+' · '+(slot?.label || key),['原文　'+(slot?.text||'（空白）'),'改为　'+(text||'（空白）')],slot?.section,key);
    }
    for (const chapter of d.addedChapters) {
      reviewItem(host,'新增章节 · '+chapter.title,['接在「'+sectionName(chapter.afterSection)+'」之后',...chapter.paragraphs],chapter.afterSection,'addedChapter');
    }
    for (const plan of d.tablePlans) {
      const t = tables.find(t=>t.anchor===plan.tableAnchor);
      if (!plan.tables.length) reviewItem(host,(t?.label || plan.tableAnchor)+' · 移除样表',['本版不输出该表。'],t?.section,plan.tableAnchor);
      for (const [i,copy] of plan.tables.entries()) {
        const fixed = Object.entries(copy.values || {}).map(([pos,text])=>{
          const match = /^r(\d+)c(\d+)$/.exec(pos);
          return (match?'第 '+(Number(match[1])+1)+' 行第 '+(Number(match[2])+1)+' 列':pos)+'　'+text;
        });
        reviewItem(host,(t?.label || plan.tableAnchor)+' · 第 '+(i+1)+' 张',
          ['表题　'+(copy.title ?? '沿用原表'),...fixed,'明细 '+copy.rows.length+' 行',...copy.rows.map(row=>row.join(' ｜ '))],t?.section,plan.tableAnchor);
      }
    }
    const propNames = {alignment:'对齐',sizePt:'字号',eastAsia:'中文字体',latin:'西文字体',bold:'加粗',italic:'斜体',
      leftIndentChars:'左缩进',rightIndentChars:'右缩进',specialIndent:'特殊缩进',lineSpacing:'行距',spaceBeforePt:'段前',spaceAfterPt:'段后',
      widowControl:'孤行控制',keepLines:'段中不分页',keepNext:'与下段同页',pageBreakBefore:'段前分页'};
    for (const [key,style] of Object.entries(d.paragraphStyles.byAnchor)) {
      const slot = slots.get(key);
      reviewItem(host,sectionName(slot?.section)+' · '+(slot?.label || key)+'样式',
        Object.entries(style).map(([k,v])=>(propNames[k] || k)+'　'+(typeof v==='object'?Object.values(v).join(' '):String(v))),slot?.section,key);
    }
    if (!host.childElementCount) host.append(element('p','当前没有正文或表格改动，定版将采用原件内容。'));
  }
  function renderVersions() {
    const versions = [...report.versions].sort((a,b)=>b.number-a.number);
    appendOptions($('report-version'),versions.map(v=>[v.number,'版本 '+v.number]));
    $('report-version').disabled = !versions.length; renderVersion();
  }
  function renderVersion() {
    const v = report.versions.find(v=>String(v.number)===$('report-version').value);
    const host = $('version-detail'); host.replaceChildren();
    if (!v) { host.append(element('p','尚无定版记录。审阅当前草稿后，可在「审阅方案」中定版。')); return; }
    const changes = (v.changedSections || []).map(s=>typeof s==='string'?sectionName(s):(s.title || sectionName(s.section)));
    host.append(element('h3','版本 '+v.number+' · 本机排版 '+(v.pageCount ?? '未知')+' 页'),
      element('p','变更章节　'+(changes.join('、') || '沿用原文')),
      element('p','Word 文件 SHA-256　'+v.sha256));
    if (Number.isInteger(v.columnDefectCount)) {
      const count=element('p','本版必填缺陷 '+v.columnDefectCount);
      count.dataset.columnDefectCount=String(v.columnDefectCount); host.append(count);
    }
    const links = element('div'); links.className = 'actions report-version-links';
    const base = path()+'/versions/'+encodeURIComponent(v.number);
    const preview = element('a','逐页预览本版 PDF'); preview.href = base+'/preview.pdf'; preview.target='_blank'; preview.rel='noopener';
    links.append(preview);
    if (v.downloadable!==false) {
      const download = element('a','下载本版 Word');
      download.href = base+'/document.docx'; download.id = 'version-download'; download.download = report.name+'-v'+v.number+'.docx'; links.append(download);
    } else links.append(element('span','本版存在新增错误，请定位修订后重新定版。'));
    host.append(links,element('h3','版本检查'));
    if (!v.issues?.length) host.append(element('p','未发现版本问题。'));
    for (const issue of v.issues || []) {
      const item = element('article'); item.className = 'report-card'; item.dataset.severity = issue.severity;
      const severity = {error:'错误',warning:'警告',info:'提示'}[issue.severity] || issue.severity || '提示';
      const origin = {source:'原件已有',original:'原件已有',introduced:'本版新增',generated:'本版新增',report:'报告'}[issue.origin] || issue.origin;
      item.append(element('h4',[severity,issue.code==='REQUIRED_COLUMN_MISSING'?'必填列缺项':'',origin,issue.section && sectionName(issue.section)].filter(Boolean).join(' · ')),
        element('p',issue.message));
      if (issue.code==='REQUIRED_COLUMN_MISSING') item.append(button('查看当前草稿缺陷',()=>openMaterials('defect')));
      else if (issue.section || issue.anchor) item.append(button('定位问题',()=>locate(issue.section,issue.anchor)));
      host.append(item);
    }
  }
  $('report-version').onchange = renderVersion;

  /**
   * 从审阅项或版本检查跳到当前草稿中对应的段组、普通段落或动态表。
   * @param {string} section 服务端返回的章节锚点或标题。
   * @param {string} [anchor] 更具体的段落、表或单元格位置。
   * @returns {void} 匹配位置获焦；无匹配时在原页面给出反馈。
   */
  function locate(section,anchor) {
    // 定版后的块序号可能因增段、扩表而移动。优先保留检查结果返回的原始章节身份。
    const explicit = sections.find(s=>s.key===section || s.title===section || s.title.endsWith(' '+section))?.key;
    const matches = key => explicit===undefined || explicit===key;
    const table = tables.find(t=>matches(t.section) && (anchor===t.anchor || anchor?.startsWith(t.anchor+'-r')));
    const candidate = slots.get(anchor), slot = candidate && matches(candidate.section) ? candidate : undefined;
    const groupKey = groups()[anchor] ? anchor : groupOf(anchor);
    const group = groupKey && matches(groups()[groupKey]?.section) ? groupKey : undefined;
    const key = explicit ?? table?.section ?? groups()[group]?.section ?? slot?.section;
    if (key===undefined) { feedback('此问题未定位到原件章节，可打开对应版本的 PDF 核对。'); return; }
    $('report-section').value = key;
    if (table) {
      $('table-select').value = table.anchor; showTab('tables');
      $('table-select').focus(); return;
    }
    showTab('writing');
    if (anchor==='addedChapter') {
      $('report-additions').open = true; $('report-added-list').querySelector('input')?.focus(); return;
    }
    if (group) {
      const box = [...$('section-editors').querySelectorAll('textarea')].find(b=>b.dataset.group===group);
      if (box) { box.focus(); return; }
    }
    if (slot) {
      $('report-paragraph').open = true; $('report-slot').value = anchor; renderSlot(); $('report-text').focus(); return;
    }
    $('report-section').focus();
  }
  // 编辑提案中的位置属于当前草稿，包含扩表副本和手工新增的章节、段落。
  function locateEdit(anchor,position={}) {
    const appended=/^chapter~(\d+)(?:~p(\d+))?$/.exec(anchor);
    let item;
    const owner=draft().addedChapters.findIndex(chapter=>chapter.paragraphIds?.includes(anchor));
    if (appended || owner>=0) {
      const chapterIndex=owner>=0?owner:Number(appended[1]), chapter=draft().addedChapters[chapterIndex];
      const lineIndex=owner>=0?chapter.paragraphIds.indexOf(anchor):Number(appended[2]);
      if (chapter) item={kind:Number.isInteger(lineIndex)?'addedParagraph':'addedTitle',section:chapter.afterSection,
        chapterIndex,lineIndex};
    } else {
      for (const [group,lines] of Object.entries(draft().sectionEdits)) {
        const index=lines.findIndex((line,i)=>(line.anchor || line.editAnchor || group+'~line'+i)===anchor);
        if (index>=0 && groups()[group]) { item={kind:'sectionLine',section:groups()[group].section,anchor:group,lineIndex:index}; break; }
      }
    }
    if (item) {
      showTab('writing');
      paragraphControl(item,()=>feedback('此段落已更新，请查看当前章节。'))?.field.focus();
      return;
    }
    const instance=/^(.*)@(\d+)$/.exec(anchor);
    const table=tables.find(t=>t.anchor===(instance?.[1] || anchor));
    if (!table) { locate(undefined,anchor); return; }
    locate(table.section,table.anchor);
    const index=instance?Number(instance[2])-1:0, config=tablePlan(table.anchor), copy=config?.tables[index];
    const {row,column=0}=position;
    let field;
    if (copy) {
      const card=$('table-copies').children[index];
      const dataIndex=row-config.templateRow;
      if (Number.isInteger(row) && dataIndex>=0 && dataIndex<copy.rows.length)
        field=card?.querySelector('tbody')?.rows[dataIndex]?.cells[column]?.querySelector('input');
      else if (Number.isInteger(row)) {
        const original=row<config.templateRow?row:(config.endRow ?? table.block.rows.length-1)+1+dataIndex-copy.rows.length;
        field=card?.querySelector('.fixed-value[data-row="'+original+'"][data-column="'+column+'"]');
      }
      field ??= card?.querySelector('.copy-title');
    } else if (Number.isInteger(row)) {
      field=$('table-original').querySelector('[data-row="'+row+'"][data-column="'+column+'"]');
      if (field) field.tabIndex=-1;
    }
    field?.focus();
  }
  return {open};
})();
