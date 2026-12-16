'use strict';

let chapterRun=null;
function documentPages(on){
  const frame=$('pages-frame');frame.hidden=!on;$('doc-canvas').classList.toggle('physical-pages',on);
  $('zoom-controls').hidden=on;
  $('pages-mode').textContent=on?'查看内容与依据':'按页查看';
  if(on)frame.src=$('page-preview').href+'#view=FitH';else frame.removeAttribute('src');
}

function chapterCoverage(){
  const coverage=new Map(),ancestors=[{level:0,ids:report.materialIds}];
  if(report.exercise){
    const mapping=new Map(report.exercise.mapping.map(m=>[m.sectionId,m]));
    for(const section of report.sections){
      const m=mapping.get(section.id);
      if(m)coverage.set(section.id,{missing:!!m.gap,details:m});
    }
    return coverage;
  }
  report.sections.forEach(s=>{
    while(ancestors.at(-1).level>=s.level)ancestors.pop();
    const ids=s.materialIds.length?s.materialIds:ancestors.at(-1).ids;
    ancestors.push({level:s.level,ids});
    const gaps=s.fixture?[]:(s.requiredSources || []).filter(name=>!ids.some(id=>materialName(id)===name));
    coverage.set(s.id,{missing:!!gaps.length,gaps,ids});
  });
  return coverage;
}
function drawCoverage(){
  const status=$('coverage-status');status.replaceChildren();
  const gapPanel=$('plan-coverage-gaps');gapPanel.replaceChildren();gapPanel.hidden=true;
  const coverage=chapterCoverage();
  if(report.exercise){
    const m=coverage.get(report.sections[currentSection].id)?.details;
    status.textContent=m?[m.reason,m.gap||'材料已覆盖',m.sources.map(materialName).join('、')].join('　'):'请保存章节后核对材料。';return;
  }
  const gaps=[];
  report.sections.forEach((s,index)=>{
    const {gaps:names,ids}=coverage.get(s.id);for(const name of names)gaps.push({index,name,ids});
  });
  if(!gaps.length){status.textContent='章节材料已绑定 · 当前无缺少的指定文件';return;}
  status.textContent=gaps.length+' 项材料待补充';
  gapPanel.hidden=false;gapPanel.append(el('strong',status.textContent));
  for(const gap of gaps){
    const row=el('div',null,'outline-tools'),s=report.sections[gap.index];
    row.append(el('span',s.title+' · '+gap.name),button('定位章节',()=>locateSection(s.id)));
    const matches=materials.filter(m=>m.name===gap.name);
    if(matches.length===1)row.append(button('使用库中材料',()=>{
      const id=matches[0].id;
      if(!report.materialIds.includes(id)){report.materialIds=[...report.materialIds,id];mark('materialIds');}
      s.materialIds=[...new Set([...gap.ids,id])];outlineChanged();
    }));else row.append(button('补充材料',materialActions));
    gapPanel.append(row);
  }
}

function materialActions(){
  sourceList();
  const file=el('input');file.type='file';file.multiple=true;file.accept=$('file-input').accept;file.hidden=true;
  async function attach(files){
    await run('正在解析补充材料…',async()=>{
      await savePending();
      if(report.materialIds.length+files.length>25)throw new Error('每份报告最多可选用 25 份材料');
      const ids=[...report.materialIds];
      for(const f of files){
        const response=await request(api+'/materials?filename='+encodeURIComponent(f.name),{method:'POST',body:f});
        const material=await response.json();ids.push(material.id);
      }
      const saved=await send(endpoint(),'PUT',{revision:report.revision,materialIds:ids});
      await refreshMaterials();updateReport(saved);closeDrawer();notice('已解析并加入本次报告');
    });
  }
  file.onchange=()=>{if(file.files.length)attach([...file.files]);};
  const note=el('textarea');note.rows=3;note.placeholder='补充文字说明及来源';note.setAttribute('aria-label','补充文字说明');
  $('drawer-content').append(note);
  $('drawer-actions').append(file,button('上传本地材料',()=>file.click()),button('添加文字说明',()=>{
    if(!note.value.trim()){note.focus();return;}
    attach([new File([note.value.trim()],'补充说明-'+Date.now()+'.txt',{type:'text/plain'})]);
  }));
}

function openVersionList(){
  openDrawer('versions','报告版本','每次确认报告后保留一份定稿 Word。');
  const content=$('drawer-content');
  if(!report.versions?.length){content.append(el('p','暂无已确认版本。'));return;}
  const list=el('ul',null,'version-list');
  for(const v of [...(report.versions||[])].reverse()){
    const title=v.title||report.title,revision='修订 '+v.revision;
    const row=el('li'),meta=el('div',null,'version-meta'),actions=el('div',null,'version-actions');
    meta.append(el('span',revision));
    const date=new Date(v.createdAt);
    if(v.createdAt && Number.isFinite(date.getTime())){
      const time=el('time',date.toLocaleString('zh-CN',{hour12:false}));
      time.dateTime=date.toISOString();meta.append(time);
    }
    const base=endpoint()+'/versions/'+v.revision+'/document';
    const word=el('a','下载 Word');word.href=base+'.docx';word.download=title+' - '+revision+'.docx';
    const preview=el('a','查看此版分页');preview.href=base+'.pdf';preview.target='_blank';preview.rel='noopener';
    for(const link of [word,preview])link.setAttribute('aria-label',link.textContent+'（'+revision+'）');
    actions.append(word,preview);row.append(el('strong',title),meta,actions);list.append(row);
  }
  content.append(list);
}
function describeValue(v){
  if(Array.isArray(v))return v.join('\n') || '删除此段';
  return ({line:'折线图',bar:'条形图',radar:'雷达图',donut:'环形图'})[v] || String(v || '（空）');
}
function showChanges(entry){
  openDrawer('proposal','调整结果',entry.instruction);
  $('drawer-content').append(el('p',entry.summary));
  for(const c of entry.changes||[]){
    const part=el('article',null,'diff-entry');
    part.append(el('h3',c.label),el('small','当前内容'),el('p',describeValue(c.before),'diff-before'),el('small','调整后'),el('p',describeValue(c.after),'diff-after'));
    if(Number.isInteger(c.block) && !report.generation && entry===report.pendingInstruction)part.append(button('定位原文',()=>{
      closeDrawer();viewTab('document');pageNumber=Math.floor(c.block/blockPageSize);renderBlocks();
      $('blocks').querySelector('[data-block="'+c.block+'"]')?.scrollIntoView({block:'center'});
    }));
    $('drawer-content').append(part);
  }
  if(entry===report.pendingInstruction)addDecisionButtons($('drawer-actions'));
}
function resolveCommand(adopt){
  run('正在保存处理结果…',async()=>{
    await savePending();
    const res=await send(endpoint()+'/instructions/'+(adopt?'apply':'discard'),'POST',{revision:report.revision});
    closeDrawer();updateReport(res);notice(adopt?'已采用调整':'已放弃调整');
    if(adopt)viewTab(res.needsGeneration||res.status==='plan'?'plan':'document');
  });
}
function addDecisionButtons(parent){
  const stale=report.pendingInstruction.revision!==report.revision || changed.size;
  const apply=button('确认采用调整',()=>resolveCommand(true),'primary');apply.disabled=Boolean(stale);
  parent.append(button('放弃调整',()=>resolveCommand(false)),apply);
  if(stale)parent.append(el('small','报告已有新修改，请放弃旧建议后重新发送。'));
}
function messageCard(parent,title,summary,details,action,onclick){
  const box=el('article',null,'message');
  const disclosure=el('details'),label=el('summary');
  label.append(el('strong',title),el('small','展开'));disclosure.append(label);
  disclosure.ontoggle=()=>{label.lastChild.textContent=disclosure.open?'收起':'展开';};
  for(const text of details)disclosure.append(el('p',text));
  if(action)disclosure.append(button(action,onclick));
  box.append(disclosure,el('p',summary));parent.append(box);
}
function reportCounts(blocks){
  const counts={heading:0,paragraph:0,table:0,image:0,toc:0};
  for(const b of blocks){counts[b.type]++;if(b.type==='table'&&b.role==='toc')counts.toc++;}
  return counts;
}
function renderConversation(){
  if(!report)return;
  const t=$('transcript'),steps=$('steps'),files=$('process-files'),hasDraft=!!report.blocks?.length;
  const secs=report.sections||[], roots=secs.filter(x=>x.level===1),counts=reportCounts(report.blocks||[]);
  const materialIds=report.materialIds||[], names=materialIds.map(materialName);
  const infos=materialIds.map(id=>materials.find(m=>m.id===id));
  const total=infos.reduce((n,m)=>n+(m?.blockCount||0),0);
  t.replaceChildren(el('p','我','speaker'),el('div',report.prompt||'请根据本次选用的材料整理报告。','user-message'));
  const active=report.status==='confirmed'?3:hasDraft||report.generation?2:1;
  $('page-preview').href=endpoint()+'/preview.pdf?revision='+report.revision;
  $('page-preview').hidden=!report.templateId;
  $('pages-mode').hidden=!report.templateId;
  if(!$('pages-frame').hidden && $('pages-frame').src.split('#')[0]!==$('page-preview').href)documentPages(false);
  steps.replaceChildren();files.replaceChildren();
  const viewSources=()=>sourceList(),viewPlan=()=>viewTab('plan'),viewDocument=()=>viewTab('document');
  for(const [i,[name,fn]] of [['材料解析',viewSources],['报告方案',viewPlan],['报告生成',viewDocument],['确认与导出',openVersionList]].entries()){
    const b=button(null,fn,'step');b.append(el('i',String(i+1)),el('span',name));b.disabled=i===2&&!hasDraft||i===3&&!report.versions?.length;
    if(i===active)b.setAttribute('aria-current','step');steps.append(b);
  }
  materialIds.forEach(id=>files.append(button(materialName(id),()=>showMaterial(id,'sources'))));
  files.append(button('报告目录方案',viewPlan));if(hasDraft)files.append(button('报告草稿',viewDocument));
  files.append(button('定稿版本',openVersionList));const checklist=el('a','功能验收清单');checklist.href='/report-agent/acceptance.html';checklist.target='_blank';files.append(checklist);
  if(report.exercise)renderExerciseStages(t,files);
  else {
  messageCard(t,'材料智能解析',names.length+' 份材料，共识别 '+total+' 个内容块。'+names.join('、'),
    infos.map((m,i)=>names[i]+'　'+(m?.summary||'已选入报告')),'查看材料',viewSources);
  const planNames=roots.length?roots.map(s=>s.title):report.plan||[];
  messageCard(t,'报告方案智能策划',(selectedTemplate()?.name||'报告方案')+' · '+(roots.length?roots.length+' 个一级章节，':'')+
    (report.plan||[]).length+' 个标题。'+(report.planningNote||planNames.slice(0,3).join('、')),
    [report.prompt?'生成要求　'+report.prompt:'采用模板默认生成要求',...planNames],'查看方案',viewPlan);
  }
  if(report.generation){
    const job=report.generation,own=chapterRun?.id===report.id;
    const state=own?(chapterRun.pausing?'正在保存本批次，随后暂停':'正在逐章起草'):'生成进度已保存';
    const box=el('article',null,'message');box.append(el('h3',state),el('p','已生成 '+job.done+' / '+job.total+' 个材料撰写小节'));
    const progress=el('progress');progress.max=Math.max(1,job.total);progress.value=job.done;box.append(progress);
    const control=button(own?'暂停执行':'继续执行',own?()=>{chapterRun.pausing=true;renderConversation();}:startChapterLoop);
    control.disabled=!!(own&&chapterRun.pausing);box.append(control);
    if(!own)box.append(button('返回并调整方案',()=>{
      if(!window.confirm('放弃本次尚未完成的生成进度，返回方案？此前已保存的草稿和定稿会保留。'))return;
      run('正在返回方案…',async()=>{updateReport(await send(endpoint()+'/generation/cancel','POST',{revision:report.revision}));viewTab('plan');});
    }));t.append(box);
  }else if(hasDraft)messageCard(t,'评估报告智能生成','已生成 '+counts.heading+' 个标题、'+counts.paragraph+' 个段落、'+counts.table+' 张表和 '+counts.image+' 幅图。',
    ['正文表格 '+(counts.table-counts.toc)+' 张，目录表 '+counts.toc+' 张。',report.needsGeneration?'方案已更新，需要按新方案起草。':'当前草稿可编辑。'],'查看报告',viewDocument);
  for(const entry of [...(report.conversation||[]),...(report.pendingInstruction?[report.pendingInstruction]:[])]){
    t.append(el('p','我','speaker'),el('div',entry.instruction,'user-message'));
    const box=el('article',null,'message'),state=({applied:'已采用调整',answered:'查询结果',discarded:'已放弃调整'})[entry.status]||'调整结果待确认';
    box.append(el('h3',state),el('p',entry.summary));
    if(entry.changes.length)box.append(button('查看调整结果 · '+entry.changes.length+' 处',()=>showChanges(entry)));
    if(entry===report.pendingInstruction)addDecisionButtons(box);
    t.append(box);
  }
  if(!report.generation && !report.pendingInstruction){
    const box=el('div',null,'conversation-action');const confirmed=report.status==='confirmed';
    box.append(el('strong',confirmed?'报告已完成，可查看并导出。':hasDraft?'草稿已生成，请审阅。':'报告方案已形成，请确认。'),
      button(hasDraft?'查看报告':'打开报告方案',hasDraft?viewDocument:viewPlan));
    if(confirmed)box.append(button('版本记录',openVersionList));t.append(box);
  }
  const scope=$('command-scope'),old=scope.value;scope.replaceChildren(new Option('全部章节',''));
  for(const s of secs)scope.add(new Option('　'.repeat(s.level-1)+s.title,s.id));
  if(Array.from(scope.options).some(o=>o.value===old))scope.value=old;
  $('command-target').options[1].disabled=!hasDraft;
  $('send-command').disabled=!!(report.pendingInstruction||report.generation);
  const samples=hasDraft?['精简选中章节','查看表格数量','将第一幅模拟图改为折线图']:['调整编写重点','增加附录章节','说明材料来源'];
  const quick=$('quick-instructions');quick.replaceChildren();
  for(const sample of samples)quick.append(button(sample,()=>fillInstruction(sample)));
}
const commandExamples={
  '精简选中章节':'请精简所选章节中的第一段正文，保留原有事实和数字。',
  '查看表格数量':'请列出本次报告的目录表、正文表格和插图数量。',
  '将第一幅模拟图改为折线图':'请将第一幅固定模拟数据图改为折线图，保留原始数值。',
  '调整编写重点':'请把阅读说明的编写重点改为：交代资料来源、登记日期和复核范围。',
  '增加附录章节':'请在最后增加同级章节“附录 归档说明”。',
  '说明材料来源':'请说明本次采用了哪些材料。'
};
function fillInstruction(name){$('instruction-text').value=commandExamples[name]||name;$('instruction-text').focus();}
function setupInstructions(){
  let zoom=100;
  for(const [id,delta] of [['zoom-in',10],['zoom-out',-10]])$(id).onclick=()=>{
    zoom=Math.max(60,Math.min(160,zoom+delta));$('canvas-zoom').textContent=zoom+'%';
    document.querySelector('#doc-canvas .paper').style.zoom=String(zoom/100);
  };
  $('canvas-fullscreen').onclick=async()=>{
    try{if(document.fullscreenElement)await document.exitFullscreen();else await $('canvas').requestFullscreen();}
    catch(e){notice('浏览器未启用全屏显示。',true);}
  };
  document.addEventListener('fullscreenchange',()=>{$('canvas-fullscreen').textContent=document.fullscreenElement?'退出全屏':'全屏';});
  $('pages-mode').onclick=()=>{if(changed.size){notice('请先保存修改以预览最新排版。',true);return;}documentPages($('pages-frame').hidden);};
  $('find-content').onclick=()=>{
    openDrawer('find','查找与定位','搜索标题、正文、表格或图题。');const field=el('input');field.type='search';field.placeholder='输入关键词或选择标题';
    const results=el('div');$('drawer-content').append(field,results);
    const search=()=>{results.replaceChildren();const term=field.value.trim().toLocaleLowerCase();
      report.blocks.forEach((b,i)=>{if(!term&&b.type!=='heading'||b.role==='toc')return;
        const text=b.text||b.caption||(b.rows||[]).map(row=>row.join('　')).join('　');
        const match=text.toLocaleLowerCase().indexOf(term);if(match<0)return;
        const start=Math.max(0,match-15);results.append(button(text.slice(start,start+90),()=>{
          closeDrawer();documentPages(false);viewTab('document');pageNumber=Math.floor(i/blockPageSize);renderBlocks();
          $('blocks').querySelector('[data-block="'+i+'"]')?.scrollIntoView({block:'center'});
        },'history-row'));});
      if(!results.childElementCount)results.append(el('p','未找到匹配内容。'));
    };field.oninput=search;search();field.focus();
  };
  $('show-sources').onclick=materialActions;
  $('send-command').onclick=()=>run('正在读取当前上下文并处理指令…',async()=>{
    const value=$('instruction-text').value.trim();if(!value)throw new Error('请先输入问题或修改指令');
    const target=$('command-target').value,scope=$('command-scope').value;
    await savePending();const result=await send(endpoint()+'/instructions','POST',{revision:report.revision,instruction:value,target,scope});
    $('instruction-text').value='';updateReport(result);$('transcript').scrollTop=$('transcript').scrollHeight;
    notice(result.pendingInstruction?'调整结果已生成，请核对后采用。':'已答复');
  });
  $('instruction-text').onkeydown=e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing){e.preventDefault();$('send-command').click();}};
  $('instruction-examples').onclick=()=>{
    openDrawer('examples','报告可调整内容','选择示例后可继续修改指令。');
    for(const name of Object.keys(commandExamples))$('drawer-content').append(button(name,()=>{closeDrawer();fillInstruction(name);}));
  };
}

async function startChapterLoop(){
  if(!report?.generation || chapterRun?.id===report.id)return;
  const job={id:report.id,pausing:false},url=endpoint();chapterRun=job;renderConversation();
  try{
    if(report.generation.state==='paused')updateReport(await send(url+'/generation/resume','POST',{revision:report.revision}));
    while(report?.id===job.id && report.generation){
      const action=job.pausing?'pause':'next';
      const result=await send(url+'/generation/'+action,'POST',{revision:report.revision});
      if(report?.id!==job.id)return;
      updateReport(result);
      if(action==='pause'){notice('生成进度已保存');return;}
      if(!result.generation){editing=false;pageNumber=0;viewTab('document');notice('报告草稿已生成');return;}
    }
  }catch(e){
    if(report?.id===job.id){
      const current=await get(url).catch(()=>null);if(current && !changed.size)updateReport(current);
      notice(e.message,true);
    }
  }finally{if(chapterRun===job)chapterRun=null;if(report?.id===job.id)renderConversation();}
}
