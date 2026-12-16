'use strict';

const $ = id => document.getElementById(id);
const api = '/v1/report-agent';
const blockPageSize = 16;
const states = {plan:'方案待确认',draft:'草稿待确认',confirmed:'已确认'};
const icons = {
  home:'M3 10l9-7 9 7v10h-6v-7H9v7H3z', history:'M3 5v5h5 M4 9a9 9 0 1 1 0 6 M12 6v6l4 2',
  plus:'M12 4v16 M4 12h16', settings:'M3 6h7 M15 6h6 M3 17h12 M19 17h2 M10 4h5v4h-5z M15 15h4v4h-4z',
  panel:'M3 4h18v16H3z M9 4v16', folder:'M3 19V5h6l2 3h9v3 M3 19l3-8h16l-3 8z',
  clip:'M8 13l7-7a3 3 0 0 1 4 4l-9 9a5 5 0 0 1-7-7l9-9 M6 14l8-8', database:'M3 6c0-4 18-4 18 0s-18 4-18 0v12c0 4 18 4 18 0V6 M3 12c0 4 18 4 18 0',
  sparkles:'M10 3l1.6 6.3L18 11l-6.4 1.8L10 19l-1.7-6.2L2 11l6.3-1.7z M19 2v5 M16.5 4.5h5 M4 16v4 M2 18h4',
  wand:'M4 20l13-13 3 3L7 23z M14 10l3 3 M6 3v6 M3 6h6 M18 1v4 M16 3h4', close:'M5 5l14 14 M19 5L5 19',
  edit:'M4 16L16 4l4 4L8 20l-5 1z M13 7l4 4', save:'M4 3h13l4 4v14H3V3z M7 3v7h9V3 M7 21v-7h10v7',
  download:'M12 3v12 M7 10l5 5 5-5 M3 16v5h18v-5', check:'M3 12l6 6L21 6',
  up:'M12 19V5 M5 12l7-7 7 7',down:'M12 5v14 M5 12l7 7 7-7',
  trash:'M3 6h18 M9 6V3h6v3 M5 6l1 15h12l1-15 M10 10v7 M14 10v7'
};
function icon(name){
  const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
  svg.setAttribute('viewBox','0 0 24 24');svg.setAttribute('class','icon');svg.setAttribute('aria-hidden','true');
  const line=document.createElementNS(svg.namespaceURI,'path');line.setAttribute('d',icons[name]);
  svg.append(line);return svg;
}
for(const node of document.querySelectorAll('[data-icon]'))node.prepend(icon(node.dataset.icon));

const selected = new Set();
const automaticMaterials = new Set();
const changed = new Set();
const welcome = $('welcome'), work = $('work'), drawer = $('drawer');
let materials = [], templates = [], report = null, tab = 'plan', editing = false, pageNumber = 0;
let busy = false, drawerKind = '', notifyTimer, preferredTemplate = '';
let currentSection = 0, defaultMaterials = [];
let exerciseDefaults=[];
function el(tag,text,cls) {
  const n=document.createElement(tag);
  if(text!=null)n.textContent=text;
  if(cls)n.className=cls;
  return n;
}
function button(label,handler,cls) {
  const b=el('button',label,cls);b.type='button';b.onclick=handler;return b;
}
function notice(text,error=false) {
  clearTimeout(notifyTimer);
  const n=$('toast');n.hidden=!text;n.textContent=text;n.dataset.error=String(error);
  if($('template-admin').open){$('admin-status').textContent=text;$('admin-status').hidden=!text;}
  if(drawer.open) {
    let status=drawer.querySelector('[data-notice]');
    if(!status) {status=el('p',null,'drawer-notice');status.dataset.notice='';status.setAttribute('role','status');$('drawer-actions').prepend(status);}
    status.textContent=text;
  }
  if(text)notifyTimer=setTimeout(()=>{n.hidden=true;},error?12000:4500);
}
async function request(url,options={}) {
  const response=await fetch(url,options);
  if(response.ok)return response;
  let detail='';
  if(response.headers.get('Content-Type')?.includes('json')) {
    const p=await response.json().catch(()=>({}));detail=p.detail || p.message || p.error || '';
  }
  const e=new Error(detail || '请求失败（HTTP '+response.status+'）');e.status=response.status;throw e;
}
async function get(url) {return (await request(url)).json();}
async function send(url,method,body) {
  return (await request(url,{method,headers:{'Content-Type':'application/json'},body:JSON.stringify(body)})).json();
}
function endpoint() {return api+'/reports/'+encodeURIComponent(report.id);}
async function run(message,action) {
  if(busy)return;
  busy=true;document.body.setAttribute('aria-busy','true');
  for(const n of [welcome,work,document.querySelector('.toolbar')])n.inert=true;
  if($('template-admin').open)$('template-admin').inert=true;
  if(drawer.open)$('drawer-content').inert=true;
  if(message)notice(message);
  try {await action();}
  catch(e) {
    const conflict=e.status===409?' 文档版本已更新，本页修改仍保留。可从历史对话重新载入。':'';
    notice(e.message+conflict,true);
  } finally {
    busy=false;document.body.removeAttribute('aria-busy');
    for(const n of [welcome,work,document.querySelector('.toolbar'),$('drawer-content'),$('template-admin')])n.inert=false;
  }
}
function openDrawer(kind,title,sub='') {
  drawerKind=kind;drawer.dataset.kind=kind;$('drawer-title').textContent=title;$('drawer-sub').textContent=sub;
  $('drawer-content').replaceChildren();$('drawer-actions').replaceChildren();
  if(!drawer.open)drawer.showModal();
}
function closeDrawer() {if(drawer.open)drawer.close();drawerKind='';}
$('close-dialog').onclick=()=>{if(!busy)closeDrawer();};
drawer.addEventListener('cancel',e=>{if(busy)e.preventDefault();});
drawer.addEventListener('click',e=>{
  if(busy || e.target!==drawer)return;
  const r=drawer.getBoundingClientRect();if(e.clientX<r.left || e.clientX>r.right)closeDrawer();
});

function materialName(id) {return materials.find(m=>m.id===id)?.name || '材料 '+id;}
function updateSelection() {
  const names=[...selected].map(materialName);
  $('selected-summary').textContent=names.length?(names.length===1?names[0]:'已选择 '+names.length+' 份材料'):'选择评估材料';
  $('selected-summary').title=names.join('、');
}
async function refreshMaterials() {
  const data=await get(api+'/materials');materials=data.materials || [];updateSelection();
}
async function refreshTemplates() {
  const data=await get('/v1/word-style-templates');templates=data.templates || [];
  populateWelcomeStyles();
}
function selectedTemplate() {return templates.find(t=>t.id===(report?.templateId || preferredTemplate));}
function materialDescription(m) {
  const origin=m.source ? m.source.library+(m.source.simulated?'（模拟）':'')+' · ' : '';
  return origin+(m.summary || (m.blockCount ?? 0)+' 个内容块');
}
function materialPicker() {
  openDrawer('materials','选择评估材料','选择已导入的材料，或从外部资料库选取文件。');
  const content=$('drawer-content');
  const filters=el('div',null,'source-filters'), year=el('select'),origin=el('select'),query=el('input');
  year.setAttribute('aria-label','材料年度');origin.setAttribute('aria-label','来源范围');query.type='search';query.placeholder='搜索材料名称';query.setAttribute('aria-label',query.placeholder);
  const yearOf=m=>(m.createdAt||'').slice(0,4),originOf=m=>m.source?.library||'本地上传';
  function options(select,all,values){select.add(new Option(all,''));[...new Set(values.filter(Boolean))].sort().forEach(v=>select.add(new Option(v,v)));}
  options(year,'全部年度',materials.map(yearOf));options(origin,'全部来源',materials.map(originOf));filters.append(year,origin,query);content.append(filters);
  function filter(){for(const row of content.querySelectorAll('.choice')){
    row.hidden=!!(year.value && year.value!==row.dataset.year || origin.value && origin.value!==row.dataset.origin || !row.textContent.toLowerCase().includes(query.value.trim().toLowerCase()));
  }}
  year.onchange=origin.onchange=query.oninput=filter;
  if(!materials.length)content.append(el('p','暂无已导入材料。','empty'));
  for(const m of materials) {
    const row=el('div',null,'choice');
    row.dataset.year=yearOf(m);row.dataset.origin=originOf(m);
    const box=el('input');box.type='checkbox';box.checked=selected.has(m.id);box.dataset.materialId=m.id;
    box.setAttribute('aria-label','选择 '+m.name);
    box.onchange=()=>{automaticMaterials.delete(m.id);if(box.checked)selected.add(m.id);else selected.delete(m.id);updateSelection();};
    const desc=el('span');desc.append(el('b',m.name),el('small',materialDescription(m)));
    row.append(box,desc,button('预览',()=>showMaterial(m.id,'materials')));
    content.append(row);
  }
  $('drawer-actions').append(button('外部资料库',openDocumentLibrary),button('上传材料',chooseFiles),button('使用所选材料',closeDrawer,'primary'));
}
function openDocumentLibrary() {
  return run('正在读取资料清单…',async()=>{
    const catalog=await get(api+'/document-library');
    const source=catalog.name+(catalog.simulated?'（模拟资料）':'');
    openDrawer('document-library','外部资料库',source);
    const area=$('drawer-content'),chosen=new Map();
    const submit=button('导入并选用',()=>run('正在导入文档…',async()=>{
      const failures=[];
      for(const [id,doc] of chosen) {
        try {
          const material=await send(api+'/document-library/import','POST',{id,sha256:doc.sha256});
          if(!materials.some(m=>m.id===material.id))materials.unshift(material);
          selected.add(material.id);chosen.delete(id);
          const checkbox=area.querySelector('[data-external-id="'+id+'"]');
          checkbox.checked=false;checkbox.disabled=true;
        } catch(error){failures.push(doc.name+'：'+error.message);}
      }
      updateSelection();submit.disabled=!chosen.size;
      if(failures.length){notice(failures.join('；'),true);return;}
      materialPicker();notice('所选外部文档已加入本次报告');
    }),'primary');
    submit.disabled=true;
    if(catalog.documents.length)filterList(area,'搜索外部文档','.choice');
    else area.append(el('p','外部资料库暂无文档。','empty'));
    for(const doc of catalog.documents){
      const row=el('label',null,'choice'),box=el('input');box.type='checkbox';box.dataset.externalId=doc.id;
      box.setAttribute('aria-label',doc.name);
      box.onchange=()=>{if(box.checked)chosen.set(doc.id,doc);else chosen.delete(doc.id);submit.disabled=!chosen.size;};
      row.append(box,el('span',doc.name));area.append(row);
    }
    $('drawer-actions').append(button('返回',()=>{if(!busy)materialPicker();}),button('刷新清单',openDocumentLibrary),submit);
    notice('');
  });
}
async function showMaterial(id,back,position=0) {
  await run('正在读取材料…',async()=>{
    const m=await get(api+'/materials/'+encodeURIComponent(id));
    openDrawer('preview',m.name,materialDescription(m));
    const blocks=m.blocks || [];
    let offset=Number.isInteger(position) && position>=0 && position<blocks.length ? position:0;
    if(position>0)$('drawer-content').append(el('p','定位至原件第 '+(offset+1)+' 个内容块'));
    const pages=el('select'),items=el('div');pages.setAttribute('aria-label','跳至页码或工作表');
    blocks.forEach((b,i)=>{if(b.page || b.sheet)pages.add(new Option(b.sheet||'第 '+b.page+' 页',String(i)));});
    if(pages.length)$('drawer-content').append(pages);$('drawer-content').append(items);
    const more=button('继续查看',()=>{
      const previous=offset;offset=Math.min(offset+8,blocks.length);
      for(const b of blocks.slice(previous,offset)){if(b.page)items.append(el('h3','第 '+b.page+' 页'));items.append(blockView(b,false));}
      more.hidden=offset>=blocks.length;
    });
    pages.onchange=()=>{items.replaceChildren();offset=Number(pages.value);more.click();};
    $('drawer-actions').append(button('返回',back==='materials'?materialPicker:sourceList),more);more.click();notice('');
  });
}
function sourceList(){
  if(!report)return;
  openDrawer('sources','评估材料','本报告使用的材料');
  for(const id of report.materialIds || []) {
    const row=button(materialName(id),()=>showMaterial(id,'sources'),'history-row');row.append(el('small','查看原文'));$('drawer-content').append(row);
  }
}
function chooseFiles() {$('file-input').click();}
$('file-input').accept='.docx,.doc,.pdf,.xlsx,.json,.txt,.md,.csv,.png,.jpg,.jpeg';
$('file-input').onchange=e=>{
  const files=[...e.target.files];e.target.value='';if(!files.length)return;
  run('正在上传评估材料…',async()=>{
    const failed=[];let count=0;
    for(const file of files) {
      try {
        const m=await (await request(api+'/materials?filename='+encodeURIComponent(file.name),{method:'POST',
          headers:{'Content-Type':file.type || 'application/octet-stream'},body:file})).json();
        if(!materials.some(old=>old.id===m.id)) materials.unshift(m);selected.add(m.id);count++;
      } catch(e){failed.push(file.name+'：'+e.message);}
    }
    updateSelection();if(drawerKind==='materials')materialPicker();
    const msg='已上传 '+count+' 份材料'+(failed.length?'。'+failed.join('；'):'');
    $('welcome-hint').textContent=msg;notice(msg,!!failed.length);
  });
};
$('pick-materials').onclick=()=>run('',async()=>{await refreshMaterials();materialPicker();});
$('extend-materials').onclick=()=>$('pick-materials').click();
$('upload-materials').onclick=chooseFiles;
$('show-sources').onclick=sourceList;
let lastIntent=null;
$('choose-prompt').onclick=()=>{
  const prompt=$('prompt'), previous=lastIntent?.text===prompt.value?lastIntent:null;
  const base=previous?previous.base:prompt.value;
  const chosen=new Set(selected), checks=new Set(previous?.checks);
  let structure=previous?.structure || '按原文章节';
  openDrawer('prompts','智能输入','选择材料和整理要求后，可在右侧预览提示词。');
  const fields=el('div',null,'intent-fields');
  const preview=el('textarea');preview.readOnly=true;preview.id='intent-preview';
  const label=el('label','意图提示词预览');label.htmlFor=preview.id;label.append(preview);
  $('drawer-content').append(fields,label);
  function update(){
    const lines=[structure+'编排报告。'];
    if(checks.size)lines.push([...checks].join('，')+'。');
    preview.value=[base.trimEnd(),...lines].filter(Boolean).join('\n');
  }
  const list=el('div',null,'intent-materials');list.hidden=true;
  const count=el('small'),pick=button('选择材料',()=>{
    list.hidden=!list.hidden;pick.setAttribute('aria-expanded',String(!list.hidden));
  });
  const updateCount=()=>{count.textContent='已选 '+chosen.size+' 份';};
  pick.setAttribute('aria-expanded','false');updateCount();
  const source=el('fieldset');source.append(el('legend','评估材料'),pick,count,list);fields.append(source);
  if(!materials.length)list.append(el('p','请先在主页上传材料。','empty'));
  for(const material of materials){
    const row=el('label'),box=el('input');box.type='checkbox';box.checked=chosen.has(material.id);
    box.onchange=()=>{if(box.checked)chosen.add(material.id);else chosen.delete(material.id);updateCount();};
    row.append(box,document.createTextNode(material.name));list.append(row);
  }
  const arrangement=el('fieldset');arrangement.append(el('legend','章节编排'));fields.append(arrangement);
  for(const name of ['按原文章节','按材料来源','按主题']){
    const chip=button(name,()=>{
      structure=name;
      for(const other of arrangement.querySelectorAll('button'))other.setAttribute('aria-pressed',String(other===chip));
      update();
    });chip.setAttribute('aria-pressed',String(name===structure));arrangement.append(chip);
  }
  const requirements=el('fieldset');requirements.append(el('legend','内容要求'));fields.append(requirements);
  for(const name of ['保留原表格','保留原图','沿用原文数字']){
    const chip=button(name,()=>{
      if(checks.has(name))checks.delete(name);else checks.add(name);
      chip.setAttribute('aria-pressed',String(checks.has(name)));update();
    });chip.setAttribute('aria-pressed',String(checks.has(name)));requirements.append(chip);
  }
  update();
  $('drawer-actions').append(button('取消',closeDrawer),button('生成意图提示词',()=>{
    selected.clear();for(const id of chosen)selected.add(id);updateSelection();
    prompt.value=preview.value;lastIntent={base,structure,checks:[...checks],text:prompt.value};
    closeDrawer();prompt.focus();
  },'primary'));
};
function mark(key) {changed.add(key);refreshState();}
function generationMode() {
  return report.generationPreference || report.mode || (report.prompt?.trim() ? 'prompt' : 'source');
}
function refreshState(){
  if(!report)return;
  for(const input of document.querySelectorAll('[name=generation]')) input.checked=input.value===generationMode();
  const status=states[report.status] || report.status;
  $('step-indicator').textContent='当前步骤　'+status;
  $('revision').textContent='修订 '+report.revision+' · '+(changed.size?'有未保存修改':'已保存');
  $('canvas-state').textContent=tab==='plan'?'方案 · '+status:(editing?'编辑':'预览')+' · '+(report.blocks?.length || 0)+' 个内容块';
  $('save-report').disabled=!changed.size;$('save-prompt').disabled=!changed.has('prompt');
  $('export').hidden=report.status!=='confirmed' || tab!=='document';
  $('export').disabled=!!changed.size;
  $('export').lastChild.textContent=report.status==='confirmed'&&!report.pendingInstruction&&!report.generation&&!report.versions?.at(-1)?.relativeCellWidths?'重排表格并导出 Word':'导出 Word';
  $('confirm').hidden=report.status==='confirmed' && !changed.size;
  const needsGeneration=report.needsGeneration || (report.contentTemplate==='review' && ['sections','materialIds','prompt'].some(k=>changed.has(k)));
  $('confirm').disabled=Boolean(needsGeneration || report.generation || report.pendingInstruction);
  if(needsGeneration && report.blocks?.length)$('canvas-state').textContent='方案已调整 · 需重新生成';
  $('template-name').textContent=selectedTemplate()?.name || report.templateId || '未选择模板';
  $('plan-format-name').textContent=$('template-name').textContent;
  $('plan-content-name').textContent=report.contentTemplateName||(report.exercise?'读者服务演练':report.outlinePreset==='prototype-outline'?'原型复盘目录':report.contentTemplate==='review'?'内置复盘目录':'根据材料整理');
  $('generate').disabled=Boolean(report.generation || report.pendingInstruction || report.exercise && report.exercise.covered<report.sections.length);
  $('plan-canvas').inert=!!report.generation;
  $('edit-mode').disabled=!!report.generation;
  $('show-sources').disabled=!!report.generation;
  $('select-template').disabled=!!report.generation;
}
function updateReport(data,replaceEditors=true) {
  report=data;changed.clear();
  if(replaceEditors){
    $('plan-title').value=report.title || '';$('plan-lines').value=(report.plan || []).join('\n');
    drawOutline();
    $('work-prompt').value=report.prompt || '';renderBlocks();
  }
  drawExercisePlan();
  renderConversation();refreshState();
}
async function savePending() {
  if(!report || !changed.size)return;
  const body={revision:report.revision,title:report.title};
  for(const key of changed)body[key]=report[key];
  const data=await send(endpoint(),'PUT',body);updateReport(data);
}
const save=()=>run('正在保存…',async()=>{await savePending();notice('当前修改已保存');});
$('save-report').onclick=save;$('save-prompt').onclick=save;
$('plan-title').oninput=e=>{report.title=e.target.value;mark('title');};
$('plan-lines').oninput=e=>{report.plan=e.target.value.split(/\r?\n/).filter(t=>t.trim());mark('plan');};
$('work-prompt').oninput=e=>{report.prompt=e.target.value;mark('prompt');};
for(const input of document.querySelectorAll('[name=generation]'))input.onchange=()=>{
  report.generationPreference=input.value;mark('generationPreference');
};
function canvasVisible(visible) {
  $('canvas-divider').hidden=!visible;
  $('canvas').hidden=!visible;$('toggle-canvas').setAttribute('aria-expanded',String(visible));
  $('toggle-canvas').lastChild.textContent=visible?'收起成果':'查看成果';
}
function flowVisible(visible) {
  $('workflow').hidden=!visible;$('toggle-flow').setAttribute('aria-expanded',String(visible));
  $('toggle-flow').lastChild.textContent=visible?'收起流程':'查看流程';
}
$('toggle-flow').onclick=()=>flowVisible($('workflow').hidden);
$('toggle-canvas').onclick=()=>canvasVisible($('canvas').hidden);
const divider=$('canvas-divider'),canvas=$('canvas');
function resizeCanvas(width) {
  work.style.setProperty('--canvas-width', 100 * width / work.clientWidth + '%');
}
let dividerOffset=0;
divider.onpointerdown=e=>{
  if(e.button!==0 || !e.isPrimary)return;
  dividerOffset=canvas.getBoundingClientRect().left-e.clientX;
  divider.setPointerCapture(e.pointerId);divider.classList.add('dragging');
};
divider.onpointermove=e=>{
  if(divider.hasPointerCapture(e.pointerId))
    resizeCanvas(work.getBoundingClientRect().right-e.clientX-dividerOffset);
};
divider.onlostpointercapture=()=>divider.classList.remove('dragging');
divider.onkeydown=e=>{
  const width=canvas.getBoundingClientRect().width;
  const next={ArrowLeft:width+24,ArrowRight:width-24,Home:0,End:work.clientWidth}[e.key];
  if(next!==undefined){e.preventDefault();resizeCanvas(next);}
};
new ResizeObserver(()=>{
  if(!divider.getClientRects().length || !work.clientWidth)return;
  divider.setAttribute('aria-valuemin',String(Math.round(Math.max(340,work.clientWidth*.24))));
  const flow=$('workflow');
  const available=work.clientWidth-285-(getComputedStyle(flow).position==='absolute'?0:flow.offsetWidth);
  divider.setAttribute('aria-valuemax',String(Math.round(Math.min(work.clientWidth*.58,available))));
  divider.setAttribute('aria-valuenow',String(Math.round(canvas.getBoundingClientRect().width)));
}).observe(canvas);
function viewTab(name) {
  tab=name;canvasVisible(true);flowVisible(false);
  $('command-target').value=name==='document'?'document':'plan';
  $('plan-tab').setAttribute('aria-selected',String(name==='plan'));$('draft-tab').setAttribute('aria-selected',String(name==='document'));
  $('draft-tab').disabled=report.status==='plan';$('plan-canvas').hidden=name!=='plan';$('doc-canvas').hidden=name!=='document';
  $('edit-mode').hidden=name!=='document';$('edit-mode').setAttribute('aria-pressed',String(editing));
  $('edit-mode').lastChild.textContent=editing?'预览':'编辑';
  refreshState();
}
$('plan-tab').onclick=()=>viewTab('plan');$('draft-tab').onclick=()=>viewTab('document');
$('edit-mode').onclick=()=>{documentPages(false);editing=!editing;viewTab('document');renderBlocks();};
function showReport(data) {
  if(report?.id!==data.id){
    currentSection=0;
    $('review-plan').open=false;$('format-disclosure').open=false;
    $('section-settings').hidden=true;$('open-section-settings').setAttribute('aria-expanded','false');
  }
  if(report?.id!==data.id)$('instruction-text').value='';
  closeDrawer();report=data;tab=data.status==='plan'?'plan':'document';editing=false;pageNumber=0;
  welcome.hidden=true;work.hidden=false;document.querySelector('.toolbar').classList.add('in-work');
  for(const id of ['step-indicator','toggle-flow','toggle-canvas'])$(id).hidden=false;
  updateReport(data);viewTab(tab);
  const loc=new URL(location.href);loc.searchParams.set('id',data.id);history.replaceState(null,'',loc);
}
$('create-report').onsubmit=e=>{
  e.preventDefault();if(!selected.size){$('welcome-hint').textContent='请先上传或选择评估材料。';return;}
  run('正在整理报告方案…',async()=>{
    const ids=[...selected],m=materials.find(item=>item.id===ids[0]);
    const title=(m?.title || m?.name || '评估报告').replace(/\.(docx?|txt|md|csv|png|jpe?g)$/i,'');
    const kind=$('content-template').value;
    const imported=kind.startsWith('import:');
    const plan=imported?{contentTemplateId:kind.slice(7)}:kind==='materials'?{}:{contentTemplate:kind,planFromPrompt:true};
    const name=imported?$('content-template').selectedOptions[0].text:kind==='exercise'?'读者服务演练评估报告（模拟）':kind==='materials'?title:'复盘评估报告';
    const data=await send(api+'/reports','POST',{title:name,prompt:$('prompt').value,materialIds:ids,...plan,
      ...(preferredTemplate?{templateId:preferredTemplate}:{})});
    currentSection=0;
    showReport(data);canvasVisible(imported);if(imported)$('review-plan').open=true;notice('报告方案已生成');
  });
};

function imagePreview(block) {
  if(!['image/png','image/jpeg'].includes(String(block.mime).toLowerCase()) || typeof block.data!=='string')return null;
  const img=el('img');img.loading='lazy';img.decoding='async';img.alt=block.alt || '评估材料插图';
  img.src='data:'+block.mime+';base64,'+block.data;return img;
}
function localEdit(label,value,handler,lines=false) {
  const wrap=el('label',label),field=el(lines?'textarea':'input');
  if(lines)field.rows=3;else field.type='text';field.value=value ?? '';
  field.oninput=()=>handler(field.value);wrap.append(field);return wrap;
}
function tableView(block,editable) {
  const container=el('div'),scroll=el('div',null,'table-wrap'),controls=el('div',null,'paging');
  container.append(scroll,controls);const rows=block.rows || [];
  const width=rows.reduce((max,r)=>Math.max(max,Array.isArray(r)?r.length:0),0);
  let firstRow=0,firstCol=0;
  let selectedRow=-1,selectedCol=-1;
  if(block.sheet && !editable){
    const address=el('input');address.placeholder='例如 C7';address.setAttribute('aria-label','工作表单元格地址');
    const go=button('定位单元格',()=>{
      const match=/^([A-Z]{1,3})([1-9][0-9]{0,6})$/.exec(address.value.trim().toUpperCase());
      if(!match){notice('请输入单元格地址，例如 C7。',true);return;}
      const c=[...match[1]].reduce((n,ch)=>26*n+ch.charCodeAt(0)-64,0)-1;
      const r=block.sheetRows?block.sheetRows.indexOf(Number(match[2])):Number(match[2])-1;
      if(r<0 || r>=rows.length || c>=rows[r].length){notice('该地址没有已导入的单元格。',true);return;}
      selectedRow=r;selectedCol=c;firstRow=Math.floor(r/18)*18;firstCol=Math.floor(c/12)*12;draw();
      scroll.querySelector('[aria-current]')?.scrollIntoView({block:'nearest'});
    });
    address.onkeydown=e=>{if(e.key==='Enter')go.click();};
    const tools=el('div',null,'outline-tools');tools.append(address,go);container.prepend(tools);
  }
  function draw() {
    const table=el('table'),body=el('tbody');table.setAttribute('aria-label','报告表格');table.append(body);
    for(let r=firstRow;r<Math.min(rows.length,firstRow+18);r++) {
      const tr=el('tr');body.append(tr);
      for(let c=firstCol;c<Math.min(rows[r].length,firstCol+12);c++) {
        const td=el('td');tr.append(td);
        if(r===selectedRow && c===selectedCol)td.setAttribute('aria-current','true');
        if(editable){
          const input=el('textarea');input.rows=1;input.value=rows[r][c] ?? '';
          input.setAttribute('aria-label','第 '+(r+1)+' 行第 '+(c+1)+' 列');input.dataset.cell=r+','+c;
          input.oninput=()=>{rows[r][c]=input.value;mark('blocks');};td.append(input);
        } else td.textContent=rows[r][c];
        const nested=block.cellBlocks?.[r+','+c];
        if(Array.isArray(nested) && nested.some(item=>item.type==='image' || item.type==='table')) {
          const details=el('details'),summary=el('summary','查看单元格内的图片和表格');
          details.append(summary);td.append(details);
          details.ontoggle=()=>{
            if(!details.open || details.childElementCount>1)return;
            for(const item of nested)if(item.type==='table' || item.type==='image')
              details.append(blockView(item,editable,null,nested));
          };
        }
      }
    }
    scroll.replaceChildren(table);controls.replaceChildren();
    function axis(total,limit,start,set,label) {
      if(total<=limit)return;
      const prev=button('上组'+label,()=>{set(start-limit);draw();}),next=button('下组'+label,()=>{set(start+limit);draw();});
      prev.disabled=start===0;next.disabled=start+limit>=total;
      controls.append(prev,el('span',(start+1)+'–'+Math.min(start+limit,total)+' / '+total+' '+label),next);
    }
    axis(rows.length,18,firstRow,v=>firstRow=v,'行');axis(width,12,firstCol,v=>firstCol=v,'列');
    controls.hidden=!controls.childElementCount;
  }
  draw();return container;
}
function blockView(block,editable,index=null,siblings=report?.blocks) {
  const container=el('div',null,'block');container.dataset.type=block.type || '';
  if(index!=null)container.dataset.block=String(index);
  if(block.type==='table')container.append(tableView(block,editable));
  else if(block.type==='image') {
    const figure=el('figure'),img=imagePreview(block);
    figure.append(img || el('p','图片预览不可用。','empty'));
    if(!editable && index!=null && block.fixture){
      const options=el('div',null,'chart-options');
      for(const [value,label] of Object.entries({bar:'条形',radar:'雷达',line:'折线',donut:'环形'})){
        const control=button(label,()=>{
          $('command-target').value='document';$('command-scope').value=block.sectionId||'';
          $('instruction-text').value='将所选章节中的这幅固定模拟图改为'+label+'图，保持数据和题注。';
          $('send-command').click();
        });
        control.setAttribute('aria-pressed',String((block.chartStyle||'bar')===value));options.append(control);
      }
      figure.append(options);
    }
    if(editable) {
      const position=index ?? siblings.indexOf(block);
      const hasCaptionParagraph=[siblings[position-1],siblings[position+1]]
        .some(n=>n?.role==='figureCaption' && n.sourceId===block.sourceId);
      if(block.caption || !hasCaptionParagraph) {
        figure.append(localEdit('图注',block.caption,caption=>{block.caption=caption;mark('blocks');}));
      }
      figure.append(localEdit('替代文字',block.alt,alt=>{block.alt=alt;if(img)img.alt=alt;mark('blocks');}));
    } else if(block.caption)figure.append(el('figcaption',block.caption));
    container.append(figure);
  } else if(block.type==='heading' || block.type==='paragraph') {
    const heading=block.type==='heading',level=Math.min(6,Math.max(1,Number(block.level)||1));
    const label=heading?'章节标题':block.role==='figureCaption'?'图注':block.role==='tableCaption'?'表注':'正文';
    if(editable)container.append(localEdit(label,block.text,text=>{block.text=text;mark('blocks');},!heading));
    else container.append(el(heading?'h'+Math.min(6,level+1):'p',block.text || ''));
  } else container.append(el('p',block.text || '已保留此材料内容块。'));
  if(editable && index!=null)container.append(paragraphActions(block,index));
  if(index!=null && !editable && block.role!=='toc' && (block.sourceId || block.materialIds?.length || block.fixture)){
    container.append(button('材料依据',()=>{
      openDrawer('evidence','材料依据',block.fixture?'固定模拟数据 · '+block.fixture:'本段引用的资料');
      if(block.sourceId)$('drawer-content').append(button(materialName(block.sourceId),()=>showMaterial(block.sourceId,'sources',block.sourceBlock)));
      else for(const id of block.materialIds||[])$('drawer-content').append(button(materialName(id),()=>showMaterial(id,'sources')));
    },'evidence-link'));
  }
  return container;
}

function paragraphActions(block,index) {
  const menu=el('details',null,'paragraph-actions');
  menu.append(el('summary','段落操作'));
  const actions=el('div');
  function insert(at) {
    if(report.blocks.length>=12000){notice('正文已达到 12000 个内容块上限。',true);return;}
    const added={type:'paragraph',text:''};
    if(block.sectionId)added.sectionId=block.sectionId;
    if(block.materialIds)added.materialIds=[...block.materialIds];
    report.blocks.splice(at,0,added);
    showParagraphEdit(at);
  }
  actions.append(button('在前面插入正文',()=>insert(index)),button('在后面插入正文',()=>insert(index+1)));
  if(block.type==='paragraph' && (!block.role || block.role==='body')){
    const remove=button('删除这段正文',()=>{
      if(block.text && !window.confirm('从当前草稿删除这段正文？'))return;
      report.blocks.splice(index,1);
      showParagraphEdit(Math.min(index,report.blocks.length-1));
    });
    remove.disabled=report.blocks.length===1;
    if(remove.disabled)remove.title='报告至少需要保留一个内容块';
    actions.append(remove);
  }
  menu.append(actions);return menu;
}

function showParagraphEdit(index) {
  mark('blocks');pageNumber=Math.floor(index/blockPageSize);
  renderBlocks();
  const block=$('blocks').querySelector('[data-block="'+index+'"]');
  block.querySelector(':scope > label > textarea, :scope > label > input, :scope > .paragraph-actions > summary')?.focus();
}

function renderBlocks() {
  if(!report)return;
  const h=$('doc-heading'),blocks=report.blocks || [],host=$('blocks');h.replaceChildren();
  if(editing)h.append(localEdit('报告标题',report.title,title=>{report.title=title;$('plan-title').value=title;mark('title');}));
  else h.append(el('h1',report.title));
  const pages=Math.max(1,Math.ceil(blocks.length/blockPageSize));
  pageNumber=Math.max(0,Math.min(pages-1,pageNumber));const first=pageNumber*blockPageSize;
  const fragment=document.createDocumentFragment();
  for(let i=first;i<Math.min(first+blockPageSize,blocks.length);i++){
    if(!editing && blocks[i].role==='title' && blocks[i].text===report.title)continue;
    fragment.append(blockView(blocks[i],editing,i));
  }
  if(!blocks.length)fragment.append(el('p','暂无报告内容。','empty'));
  host.replaceChildren(fragment);$('paging').hidden=pages<=1;
  $('previous').disabled=pageNumber===0;$('next').disabled=pageNumber===pages-1;
  $('range').textContent='第 '+(first+1)+'–'+Math.min(blocks.length,first+blockPageSize)+' 块 / 共 '+blocks.length+' 块';
}
function changePage(delta) {pageNumber+=delta;renderBlocks();$('canvas-scroll').scrollTop=0;}
$('previous').onclick=()=>changePage(-1);$('next').onclick=()=>changePage(1);
$('generate').onclick=()=>{
  if(!report)return;
  if(report.status!=='plan' && !window.confirm('重新生成会替换当前草稿内容，继续吗？'))return;
  run('正在生成报告草稿…',async()=>{
    await savePending();
    if(generationMode()==='review'){
      const job=await send(endpoint()+'/generation/start','POST',{revision:report.revision});
      updateReport(job);canvasVisible(false);startChapterLoop();return;
    }
    const data=await send(endpoint()+'/generate','POST',{revision:report.revision,mode:generationMode()});
    pageNumber=0;editing=false;updateReport(data);viewTab('document');notice('报告草稿已生成');
  });
};
function filterList(container,label,selector) {
  const input=el('input');input.type='search';input.placeholder=label;input.setAttribute('aria-label',label);
  const empty=el('p','没有匹配的结果。','empty');empty.hidden=true;
  input.oninput=()=>{
    const term=input.value.trim().toLocaleLowerCase();
    const rows=container.querySelectorAll(selector);
    for(const row of rows)row.hidden=!(row.dataset.search ?? row.textContent).toLocaleLowerCase().includes(term);
    for(const group of container.querySelectorAll('[data-filter-group]'))
      group.hidden=![...group.querySelectorAll(selector)].some(row=>!row.hidden);
    empty.hidden=!term || [...rows].some(row=>!row.hidden);
  };
  container.append(input,empty);
  return input;
}
function openTemplates(){return openAdmin('style');}
$('select-template').onclick=openTemplates;$('plan-format').onclick=openTemplates;
$('plan-content').onclick=()=>openAdmin('content');
$('confirm').onclick=()=>{
  const id=report?.templateId || preferredTemplate;
  if(!id){openTemplates();return;}
  run('正在确认报告…',async()=>{
    await savePending();
    const data=await send(endpoint()+'/confirm','POST',{revision:report.revision,templateId:id});
    editing=false;updateReport(data);viewTab('document');notice('报告已确认，可以导出 Word');
  });
};
$('export').onclick=()=>run('正在导出 Word…',async()=>{
  if(report?.status!=='confirmed' || changed.size)throw new Error('请先保存修改并重新确认报告。');
  if(!report.pendingInstruction&&!report.generation&&!report.versions?.at(-1)?.relativeCellWidths){
    const current=await send(endpoint()+'/confirm','POST',{revision:report.revision,templateId:report.templateId,refreshLayout:true});
    updateReport(current);
  }
  const response=await request(endpoint()+'/export',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({revision:report.revision,templateId:report.templateId})});
  const url=URL.createObjectURL(await response.blob()),link=el('a');
  link.href=url;link.download=(report.title || '评估报告').replace(/[/\\:*?"<>|]+/g,'-')+'.docx';
  document.body.append(link);link.click();link.remove();setTimeout(()=>URL.revokeObjectURL(url),30000);
  notice('Word 文档已导出');
});
function showWelcome(clear) {
  closeDrawer();report=null;changed.clear();work.hidden=true;welcome.hidden=false;document.querySelector('.toolbar').classList.remove('in-work');
  for(const id of ['step-indicator','toggle-flow','toggle-canvas'])$(id).hidden=true;
  if(clear){selected.clear();automaticMaterials.clear();$('prompt').value='';$('welcome-hint').textContent='';preferredTemplate='';$('welcome-style').value='';updateSelection();}
  const loc=new URL(location.href);loc.searchParams.delete('id');history.replaceState(null,'',loc);
}
function goHome(clear) {
  run('',async()=>{await savePending();showWelcome(clear);await selectDefaults();});
}
$('home').onclick=()=>goHome(false);$('new-chat').onclick=()=>goHome(true);
async function openHistoryItem(id) {
  return run('正在读取报告…',async()=>{
    if(report?.id===id && changed.size) {
      if(!window.confirm('重新载入已保存版本将放弃本页未保存的修改，继续吗？')){notice('保留了本页修改');return;}
    } else await savePending();
    showReport(await get(api+'/reports/'+encodeURIComponent(id)));canvasVisible(false);notice('已恢复对话');
  });
}
async function renameHistory(r) {
  const name=window.prompt('对话名称',r.conversationName || r.title);
  if(name==null)return;
  await run('正在保存对话名称…',async()=>{
    const changedName=await send(api+'/reports/'+encodeURIComponent(r.id)+'/name','PUT',{revision:r.revision,name});
    if(report?.id===r.id && report.revision===r.revision){
      report.conversationName=changedName.conversationName;report.revision=changedName.revision;refreshState();
    }
    await historyList();notice('对话名称已保存');
  });
}
async function deleteHistory(r) {
  const name=r.conversationName || r.title;
  if(!window.confirm('删除对话「'+name+'」及其中的草稿和所有定稿 Word？此操作无法撤销。'))return;
  await run('正在删除对话…',async()=>{
    await send(api+'/reports/'+encodeURIComponent(r.id),'DELETE',{revision:r.revision});
    if(report?.id===r.id)showWelcome(true);
    await historyList();notice('对话已删除');
  });
}
async function historyList() {
  const data=await get(api+'/reports');
  const query=drawerKind==='history'?$('drawer-content').querySelector('input[type=search]')?.value:'';
  openDrawer('history','历史对话');
  const container=$('drawer-content');
  const search=filterList(container,'搜索对话、报告或状态','.history-item');
  const today=new Date();today.setHours(0,0,0,0);
  const yesterday=new Date(today);yesterday.setDate(today.getDate()-1);
  const groups=new Map();
  for(const r of data.reports || []) {
    const updated=new Date(r.updatedAt || r.createdAt);
    const when=updated>=today?'今天':updated>=yesterday?'昨天':'更早';
    if(!groups.has(when)){
      const group=el('section');group.dataset.filterGroup='';group.append(el('h3',when));
      container.append(group);groups.set(when,group);
    }
    const name=r.conversationName || r.title,status=states[r.status] || r.status;
    const item=el('div',null,'history-item');item.dataset.search=[name,r.title,status].join(' ');
    const row=button(null,()=>openHistoryItem(r.id),'history-row');row.dataset.reportId=r.id;
    const info=el('span');info.append(el('strong',name));
    if(!Number.isNaN(updated.getTime())) info.append(el('time',updated.toLocaleString('zh-CN',{dateStyle:'short',timeStyle:'short'})));
    row.append(info,el('small',status+' · 修订 '+r.revision));
    const actions=el('details',null,'history-actions');actions.setAttribute('name','history-actions');
    const toggle=el('summary','⋯');toggle.setAttribute('aria-label',name+'的更多操作');
    const menu=el('div');menu.append(button('重命名',()=>renameHistory(r)),button('删除',()=>deleteHistory(r),'danger'));
    actions.append(toggle,menu);item.append(row,actions);groups.get(when).append(item);
  }
  if(!data.reports?.length)container.append(el('p','暂无历史对话。','empty'));
  if(query){search.value=query;search.dispatchEvent(new Event('input'));}
  $('drawer-actions').append(button('新建对话',()=>goHome(true)));
}
$('history').onclick=()=>run('正在读取历史对话…',async()=>{await historyList();notice('');});
window.addEventListener('beforeunload',e=>{if(changed.size){e.preventDefault();e.returnValue='';}});
async function selectReviewDefaults() {
  if (!defaultMaterials.length) {
    const result=await send(api+'/review-template/materials','POST',{});
    defaultMaterials=result.materials.map(m=>m.id);
    await refreshMaterials();
  }
  if(!selected.size)defaultMaterials.forEach(id=>{selected.add(id);automaticMaterials.add(id);});
  updateSelection();
}
async function selectDefaults(){
  const kind=$('content-template').value;
  if(['review','prototype-outline'].includes(kind))return selectReviewDefaults();
  if(kind==='exercise' && !selected.size){
    if(!exerciseDefaults.length){
      const data=await send(api+'/exercise/materials','POST',{});
      exerciseDefaults=data.materials.map(m=>m.id);await refreshMaterials();
    }
    exerciseDefaults.forEach(id=>{selected.add(id);automaticMaterials.add(id);});updateSelection();
  }
}
async function changeWelcomeContent(){
  for(const id of automaticMaterials)selected.delete(id);
  automaticMaterials.clear();
  await selectDefaults();updateSelection();
}
$('content-template').onchange=()=>run('',changeWelcomeContent);
function sectionEnd(start) {
  const sections=report.sections;
  let end=start+1;
  while(end<sections.length && sections[end].level>sections[start].level)end++;
  return end;
}
function previousSibling(start) {
  const level=report.sections[start].level;
  let i=start-1;
  while(i>=0 && report.sections[i].level>level)i--;
  return i>=0 && report.sections[i].level===level?i:-1;
}
function outlineChanged(){report.plan=report.sections.map(s=>s.title);mark('sections');drawOutline();}
function renameSection(index,title){
  report.sections[index].title=title;report.plan[index]=title;
  $('outline-section').options[index].text=title;
  mark('sections');
}
function locateSection(id){
  const index=report.sections.findIndex(section=>section.id===id);
  if(index<0)return;
  $('review-plan').open=true;
  const row=$('chapter-material-rows').children[index];
  row.scrollIntoView({block:'center'});row.querySelector('input').focus({preventScroll:true});
}
function drawChapterRows(coverage){
  const rows=$('chapter-material-rows'),chapterRows=[];
  report.sections.forEach((s,index)=>{
    const row=el('article',null,'chapter-material-row');
    row.dataset.sectionId=s.id;
    const origin=s.origin || 'manual',checked=coverage.get(s.id),missing=checked?.missing;
    row.classList.toggle('agent-suggested',origin==='agent');
    const label=el('label'),input=el('input');input.type='text';input.maxLength=512;input.required=true;
    input.setAttribute('aria-label','第 '+(index+1)+' 项章节标题');input.value=s.title;
    input.onfocus=()=>{
      if(currentSection!==index){currentSection=index;drawSectionSettings();}
    };
    input.oninput=()=>{renameSection(index,input.value);$('section-title').value=input.value;};
    input.onkeydown=event=>{if(event.key==='Enter'&&!event.isComposing){event.preventDefault();save();}};
    const note=el('small');note.classList.toggle('missing',missing);
    const kind=origin==='agent'?'Agent建议':origin==='template'?'模板章节':'手工新增';
    note.textContent=kind+(missing?' · 材料待补充，请在上方处理':!checked?' · 材料待校验':origin==='template'?'':' · 材料已覆盖');
    if(origin==='agent')note.prepend(icon('sparkles'));
    label.append(input,note);row.append(el('span',String(index+1),'chapter-number'),label);
    const controls=[
      ['上移章节','up',previousSibling(index)<0,()=>moveSection(index,-1)],
      ['下移章节','down',report.sections[sectionEnd(index)]?.level!==s.level,()=>moveSection(index,1)],
      ['删除章节','trash',index===0&&sectionEnd(0)===report.sections.length,()=>removeSection(index)]
    ];
    for(const [name,symbol,disabled,action] of controls){
      const b=button(null,()=>{if(action())save();});b.append(icon(symbol));b.title=name;b.setAttribute('aria-label',name);b.disabled=disabled;row.append(b);
    }
    if(!s.fixture){
      const assignment=el('div',null,'chapter-assignment');
      const bound=checked?.details?.sources||checked?.ids||s.materialIds;
      const names=bound.map(materialName).join('、');
      const hint=el('small',(s.materialIds.length?'已选材料':'沿用材料')+' · '+(names||'尚未绑定'));hint.title=names;
      assignment.append(button('选材料',()=>pickChapterMaterials(s.id)),hint);row.append(assignment);
    }
    chapterRows.push(row);
  });
  rows.replaceChildren(...chapterRows);
  const covered=[...coverage.values()].filter(c=>!c.missing).length;
  $('coverage-hint').textContent=report.sections.length+'章 · '+covered+'章材料已覆盖 · 按需展开调整';
}
function drawOutline() {
  const review=report.contentTemplate==='review';
  drawDocumentStandard();
  $('review-plan').hidden=!review;
  if(!review)$('plan-coverage-gaps').hidden=true;
  $('open-section-settings').hidden=!review;
  if(!review)$('section-settings').hidden=true;
  $('plan-lines').hidden=review;document.querySelector('[for=plan-lines]').hidden=review;
  document.querySelector('.mode-options').hidden=review;
  if(!review)return;
  currentSection=Math.min(currentSection,report.sections.length-1);
  drawChapterRows(chapterCoverage());drawSectionSettings();
}
function drawSectionSettings(){
  const s=report.sections[currentSection], list=$('outline-section');
  list.replaceChildren(...report.sections.map((n,i)=>new Option('　'.repeat(n.level-1)+n.title+(n.fixture?' · 固定模拟':''),String(i))));
  list.selectedIndex=currentSection;
  $('outline-summary').textContent=report.sections.length+' 个标题 · '+report.materialIds.length+' 份材料';
  $('section-title').value=s.title;
  const levels=$('section-level'),prev=report.sections[currentSection-1]?.level || 0;
  const choices=Array.from({length:Math.min(9,prev+1)},(_,i)=>i+1);
  if(!choices.includes(s.level))choices.push(s.level);
  levels.replaceChildren(...choices.map(i=>new Option(i+' 级标题',String(i))));
  levels.value=String(s.level);
  $('section-up').disabled=previousSibling(currentSection)<0;
  $('section-down').disabled=report.sections[sectionEnd(currentSection)]?.level!==s.level;
  $('section-delete').disabled=currentSection===0 && sectionEnd(0)===report.sections.length;
  $('section-fixture').hidden=!s.fixture;
  $('required-sources').hidden=!!s.fixture;document.querySelector('[for=required-sources]').hidden=!!s.fixture;
  $('required-sources').value=(s.requiredSources||[]).join('\n');drawCoverage();
  for(const n of [$('section-focus'),$('section-materials'),document.querySelector('[for=section-focus]')])n.hidden=!!s.fixture;
  $('section-focus').value=s.focus || '';
  const fields=$('section-materials');fields.replaceChildren(el('legend','本节使用的材料'));
  fields.append(el('small','未勾选时沿用上级章节的材料；一级标题沿用本次全部材料。'));
  for(const id of report.materialIds){
    const label=el('label'),box=el('input');box.type='checkbox';box.checked=s.materialIds.includes(id);
    box.onchange=()=>{s.materialIds=box.checked?[...s.materialIds,id]:s.materialIds.filter(x=>x!==id);mark('sections');drawCoverage();drawChapterRows(chapterCoverage());};
    label.append(box,document.createTextNode(materialName(id)));fields.append(label);
  }
}
$('open-section-settings').onclick=()=>{
  const settings=$('section-settings');settings.hidden=!settings.hidden;
  $('open-section-settings').setAttribute('aria-expanded',String(!settings.hidden));
};
$('outline-section').onchange=e=>{currentSection=e.target.selectedIndex;drawSectionSettings();};
$('section-title').oninput=e=>{
  renameSection(currentSection,e.target.value);
  $('chapter-material-rows').children[currentSection].querySelector('input').value=e.target.value;
};
$('section-focus').oninput=e=>{report.sections[currentSection].focus=e.target.value;mark('sections');};
$('required-sources').oninput=e=>{report.sections[currentSection].requiredSources=[...new Set(e.target.value.split(/\r?\n/).map(s=>s.trim()).filter(Boolean))];mark('sections');drawCoverage();drawChapterRows(chapterCoverage());};
$('section-level').onchange=e=>{
  const sections=report.sections,level=Number(e.target.value),end=sectionEnd(currentSection),delta=level-sections[currentSection].level;
  if(sections.slice(currentSection,end).some(s=>s.level+delta>9) || (end<sections.length && sections[end].level>level+1)){
    notice('调整后层级会跳级，请先调整相邻章节。',true);drawOutline();return;
  }
  sections.slice(currentSection,end).forEach(s=>{s.level+=delta;});outlineChanged();
};
function moveSection(index,direction){
  const end=sectionEnd(index);
  if(direction>0 && report.sections[end]?.level!==report.sections[index].level)return false;
  const next=direction<0?previousSibling(index):sectionEnd(end)-(end-index);
  if(next<0)return false;
  const items=report.sections.splice(index,end-index);report.sections.splice(next,0,...items);
  currentSection=next;outlineChanged();return true;
}
$('section-up').onclick=()=>moveSection(currentSection,-1);
$('section-down').onclick=()=>moveSection(currentSection,1);
$('section-add').onclick=()=>{
  const s=report.sections[currentSection],pos=sectionEnd(currentSection);
  report.sections.splice(pos,0,{id:'custom-'+Date.now().toString(36)+'-'+Math.random().toString(36).slice(2,10),
    title:'新增章节',level:s.level,focus:'整理所选材料中的文档记录',materialIds:[]});
  currentSection=pos;outlineChanged();$('section-title').select();
};
function removeSection(index){
  const count=sectionEnd(index)-index;
  if(count===report.sections.length || !window.confirm('从本报告移除「'+report.sections[index].title+'」'+(count>1?'及其子章节':'')+'？'))return false;
  report.sections.splice(index,count);currentSection=Math.min(index,report.sections.length-1);
  outlineChanged();return true;
}
$('section-delete').onclick=()=>removeSection(currentSection);
$('report-materials').onclick=()=>run('正在读取材料…',async()=>{
  await refreshMaterials();openDrawer('report-materials','更换本次材料','章节可单独选用其中一份或多份材料。');
  const chosen=new Set(report.materialIds);
  for(const m of materials){
    const label=el('label',null,'choice'),box=el('input');box.type='checkbox';box.checked=chosen.has(m.id);
    box.onchange=()=>{if(box.checked)chosen.add(m.id);else chosen.delete(m.id);};
    label.append(box,document.createTextNode(m.name));$('drawer-content').append(label);
  }
  $('drawer-actions').append(button('使用所选材料',()=>{
    if(!chosen.size){notice('请至少选择一份材料',true);return;}
    report.materialIds=[...chosen];report.sections.forEach(s=>{s.materialIds=s.materialIds.filter(id=>chosen.has(id));});
    mark('materialIds');outlineChanged();closeDrawer();
  },'primary'));
});
async function initialize() {
  setupInstructions();setupTemplateLibraries();
  const params=new URL(location.href).searchParams,id=params.get('id');
  const lists=await Promise.allSettled([refreshMaterials(),refreshTemplates(),refreshContentTemplates()]);
  if(id)showReport(await get(api+'/reports/'+encodeURIComponent(id)));
  else {
    const kind=new URL(location.href).searchParams.get('template');
    if(['exercise','review','prototype-outline','materials'].includes(kind))$('content-template').value=kind;
    const back=sessionStorage.getItem('report-agent-library-return');
    if(back){
      sessionStorage.removeItem('report-agent-library-return');
      const draft=JSON.parse(back);
      if([...$('content-template').options].some(o=>o.value===draft.kind))$('content-template').value=draft.kind;
      preferredTemplate=draft.style||'';populateWelcomeStyles();$('prompt').value=draft.prompt||'';
      for(const mid of draft.ids||[])if(materials.some(m=>m.id===mid))selected.add(mid);
      for(const mid of draft.automatic||[])if(selected.has(mid))automaticMaterials.add(mid);
      updateSelection();
    }
    if(params.has('applyContent')&&contentTemplates.some(t=>t.templateId===params.get('applyContent'))){
      const wanted='import:'+params.get('applyContent');
      if($('content-template').value!==wanted){$('content-template').value=wanted;await changeWelcomeContent();}
    }
    if(params.has('applyStyle')&&templates.some(t=>t.id===params.get('applyStyle'))){preferredTemplate=params.get('applyStyle');populateWelcomeStyles();}
    await selectDefaults();
  }
  const apply=params.has('applyContent')?'content':params.has('applyStyle')?'style':null;
  const fromEditor=sessionStorage.getItem('report-agent-apply')===location.pathname+location.search;
  sessionStorage.removeItem('report-agent-apply');
  const url=new URL(location.href);url.searchParams.delete('applyContent');url.searchParams.delete('applyStyle');history.replaceState(null,'',url);
  if(apply&&id){
    const requested=params.get(apply==='content'?'applyContent':'applyStyle');
    if(fromEditor)editorSelection={kind:apply,id:requested};
    else await openAdmin(apply,requested);
  }
  else if(params.has('manage'))await openAdmin(params.get('manage'));
  else if(params.get('view')==='plan'&&id)viewTab('plan');
  const failure=lists.find(r=>r.status==='rejected');
  if(failure)notice(failure.reason.message,true);
}
run('',initialize).then(()=>{if(editorSelection&&report)return applyPlanTemplate(editorSelection.kind,editorSelection.id);});
