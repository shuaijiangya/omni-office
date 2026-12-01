'use strict';

let contentTemplates=[],activeLibrary='style',libraryRequest=0,standardRequest=0;
let editorSelection;
let activeLibraryItem={style:null,content:null};
const styleDetails=new Map();
let formatCatalog;
const paths={style:'/word-style-templates',content:'/word-content-templates'};

async function refreshContentTemplates(){
  contentTemplates=(await get('/v1'+paths.content)).templates;
  const select=$('content-template'),last=select.value;
  select.querySelector('optgroup')?.remove();
  if(contentTemplates.length){
    const group=el('optgroup');group.label='已导入的内容模板';
    for(const t of contentTemplates)group.append(new Option(t.name,'import:'+t.templateId));
    select.append(group);
  }
  if([...select.options].some(o=>o.value===last))select.value=last;
}
function populateWelcomeStyles(){
  const select=$('welcome-style');
  select.replaceChildren(new Option('使用报告默认样式',''),...templates.map(t=>new Option(t.name,t.id)));
  select.value=templates.some(t=>t.id===preferredTemplate)?preferredTemplate:'';
}
function getStyleConfiguration(id){
  if(!formatCatalog)formatCatalog=get('/v1/document-specs/word-styles').then(d=>d.formFormat).catch(e=>{formatCatalog=null;throw e;});
  if(!styleDetails.has(id))styleDetails.set(id,get('/v1'+paths.style+'/'+encodeURIComponent(id)).catch(e=>{styleDetails.delete(id);throw e;}));
  return Promise.all([styleDetails.get(id),formatCatalog]);
}
function formatSetting(key,value,catalog){
  if(typeof value==='boolean')return value?'是':'否';
  if(key==='sizePt')return Object.entries(catalog.options.namedSizesPt).find(([,pt])=>pt===value)?.[0] || value+' 磅';
  if(value!==null && typeof value==='object'){
    const labels={points:'磅',valuePt:'磅',chars:'字符',characters:'字符',multiple:'倍',valueLines:'倍'};
    return Object.entries(value).map(([k,v])=>k==='mode'?v:labels[k]?v+' '+labels[k]:k+' '+v).join(' ');
  }
  return /space(Before|After)Pt/.test(key)?value+' 磅':String(value);
}
function fillStyleFacts(list,style,catalog){
  list.replaceChildren();
  function add(label,text){const row=el('div');row.append(el('dt',label),el('dd',text));list.append(row);}
  const layout=style.wordImport?.layout;
  if(layout){
    const page=[layout.paperSize,{PORTRAIT:'纵向',LANDSCAPE:'横向'}[String(layout.orientation).toUpperCase()]];
    for(const [k,label] of [['top','上'],['bottom','下'],['left','左'],['right','右']]){
      const points=layout[k+'MarginPoints'];if(Number.isFinite(points))page.push(label+' '+Number((points*2.54/72).toFixed(2))+' cm');
    }
    if(page.some(Boolean))add('页面',page.filter(Boolean).join(' · '));
    const captionPosition={ABOVE:'表题置于表上',BELOW:'表题置于表下'}[layout.tableCaptionPosition];
    const numbering=typeof layout.captionChapterNumbering==='boolean'?(layout.captionChapterNumbering?'按章编号':'连续编号'):'';
    if(captionPosition||numbering)add('题注 · Word 配置',[captionPosition,numbering].filter(Boolean).join(' · '));
  }
  const title=style.wordImport?.templateStyles?.title;
  if(title?.font)add('主标题 · Word 基础样式',[title.font.eastAsia,title.font.latin,title.font.sizePt && formatSetting('sizePt',title.font.sizePt,catalog)].filter(Boolean).join(' · '));
  const names={tocTitle:'目录标题',toc:'目录',tocEntry:'目录条目',headings:'标题层级',body:'正文',tableHeader:'表头文字',tableBody:'表格内文字',figure:'图',tableCaption:'表注',figureCaption:'图注'};
  const numerals=['一','二','三','四','五','六','七','八','九','十'];
  function rules(fields,labels){
    return Object.entries(fields||{}).map(([key,rule])=>{
      const name=labels[key]||key;
      return rule.enabled?name+' '+formatSetting(key,rule.value,catalog):name+'（未启用）';
    }).join('；');
  }
  for(const roles of Object.values(catalog.groups))for(const role of roles){
    if(!style.rules?.[role])continue;
    const heading=role.match(/^heading(\d+)$/);
    add(heading?numerals[Number(heading[1])-1]+'级标题':names[role]||role,rules(style.rules[role],catalog.fields[role]||{}));
  }
  const regionLabels=Object.fromEntries(Object.entries(catalog.supplementalRegions.fields).map(([label,key])=>[key,label]));
  for(const r of style.regions||[])add([r.area,r.scope,r.name].filter(Boolean).join(' · '),rules(r.fields,regionLabels));
  if(!list.children.length)add('基础格式','使用此 Word 模板的原生样式');
}
async function drawDocumentStandard(){
  const serial=++standardRequest,id=report?.templateId;
  const list=$('document-standard');list.replaceChildren();
  $('format-disclosure').hidden=false;
  $('standard-version').textContent=selectedTemplate()?.name||id||'请选择 Word 样式模板';
  if(!id){list.append(el('p','选择样式模板后，这里显示该模板的配置。'));return;}
  try{
    const [style,catalog]=await getStyleConfiguration(id);
    if(serial!==standardRequest)return;
    $('standard-version').textContent=style.name+' · '+(style.imported?'Word 导入样式':'模板配置');
    fillStyleFacts(list,style,catalog);
  }catch(e){if(serial===standardRequest)list.replaceChildren(el('p','读取样式配置失败：'+e.message));}
}
function openLibraryEditor(kind,id){
  run('正在打开编辑器…',async()=>{
    await savePending();
    const url=new URL(paths[kind],location.origin);
    url.searchParams.set('from','report-agent');
    if(id)url.searchParams.set('id',id);
    if(report)url.searchParams.set('returnReport',report.id);
    else sessionStorage.setItem('report-agent-library-return',JSON.stringify({kind:$('content-template').value,style:preferredTemplate,prompt:$('prompt').value,ids:[...selected],automatic:[...automaticMaterials]}));
    location.assign(url);
  });
}
async function applyPlanTemplate(kind,id){
  if(report?.generation||report?.pendingInstruction){notice('请先完成当前生成或处理待确认的修改。',true);return;}
  const key=kind==='content'?'contentTemplateId':'templateId';
  if(report&&kind==='content'&&report[key]!==id && !window.confirm('采用新内容模板将替换本方案的章节与逐章材料设置，继续吗？'))return;
  await run('正在应用模板…',async()=>{
    if(report){
      await savePending();
      if(report[key]!==id){
        const data=await send(endpoint(),'PUT',{revision:report.revision,[key]:id});
        if(kind==='content')currentSection=0;
        updateReport(data);
      }else drawOutline();
      viewTab('plan');$(kind==='content'?'review-plan':'format-disclosure').open=true;
    }else if(kind==='content'){
      const wanted='import:'+id;
      if($('content-template').value!==wanted){$('content-template').value=wanted;await changeWelcomeContent();}
    }else{preferredTemplate=id;$('welcome-style').value=id;}
    $('template-admin').close();notice('已选用'+(kind==='content'?'内容':'样式')+'模板');
  });
}
async function openAdmin(kind=activeLibrary,preferredId){
  if(!Object.hasOwn(paths,kind))return;
  const dialog=$('template-admin'),serial=++libraryRequest;activeLibrary=kind;
  const tabs=[...dialog.querySelectorAll('[role=tab]')];
  for(const item of tabs){
    const active=item.dataset.library===kind;
    item.setAttribute('aria-selected',String(active));item.tabIndex=active?0:-1;
    $(item.getAttribute('aria-controls')).hidden=!active;
  }
  if(!dialog.open)dialog.showModal();
  $('admin-'+kind).focus();$('admin-status').hidden=true;
  const url=new URL(location.href);url.searchParams.set('manage',kind);history.replaceState(null,'',url);
  const panel=$('admin-'+kind+'-panel');panel.replaceChildren(el('p','正在读取模板库…'));
  try{
    if(kind==='style'){styleDetails.clear();await refreshTemplates();}else await refreshContentTemplates();
    if(serial!==libraryRequest)return;
    const library=kind==='style'?templates:contentTemplates;
    const idOf=t=>kind==='style'?t.id:t.templateId;
    const current=kind==='style'?(report?.templateId||preferredTemplate):(report?.contentTemplateId||$('content-template').value.replace(/^import:/,''));
    const sidebar=el('section',null,'agent-library-list'),search=el('input'),entries=el('div');
    search.type='search';search.placeholder='搜索模板名称';search.setAttribute('aria-label',search.placeholder);
    const editor=button('打开'+(kind==='content'?'内容':'样式')+'编辑器',()=>openLibraryEditor(kind,activeLibraryItem[kind]));
    sidebar.append(search,entries,editor);
    const preview=el('section',null,'agent-library-preview');panel.replaceChildren(sidebar,preview);
    async function select(item){
      const id=idOf(item);activeLibraryItem[kind]=id;
      for(const b of entries.children)b.setAttribute('aria-pressed',String(b.dataset.id===id));
      const title=el('h3',item.name),actions=el('div',null,'outline-tools'),detail=el('div');
      const apply=button(report?'用于当前方案':'用于新报告',()=>applyPlanTemplate(kind,id),'primary');
      apply.disabled=!!(report?.generation||report?.pendingInstruction);
      actions.append(apply,button('编辑模板',()=>openLibraryEditor(kind,id)));
      preview.replaceChildren(title,actions,detail);detail.textContent='正在读取配置…';
      try{
        if(kind==='content'){
          const doc=await get('/v1'+paths.content+'/'+encodeURIComponent(id));
          const outline=el('ol',null,'library-outline');
          for(const s of doc.sections.filter(s=>s.sourceAnchor)){
            const li=el('li',[s.numberLabel,s.title].filter(Boolean).join(' '));
            li.style.paddingInlineStart=(Math.max(0,(s.level||1)-1)*.85)+'rem';outline.append(li);
          }
          if(outline.children.length)detail.replaceChildren(el('h4','章节目录'),outline);
          else{detail.textContent='此文档未识别到章节标题。';apply.disabled=true;}
        }else{
          const [style,catalog]=await getStyleConfiguration(id),facts=el('dl',null,'style-facts');
          fillStyleFacts(facts,style,catalog);detail.replaceChildren(facts);
        }
      }catch(e){detail.textContent='读取模板失败：'+e.message;apply.disabled=true;}
    }
    for(const item of library){const b=button(item.name,()=>select(item));b.dataset.id=idOf(item);entries.append(b);}
    const empty=el('p','没有匹配的模板。');empty.hidden=true;sidebar.append(empty);
    search.oninput=()=>{for(const b of entries.children)b.hidden=!b.textContent.toLowerCase().includes(search.value.trim().toLowerCase());empty.hidden=[...entries.children].some(b=>!b.hidden);};
    const first=[preferredId,current,activeLibraryItem[kind]].map(id=>library.find(t=>idOf(t)===id)).find(Boolean)||library[0];
    if(first)await select(first);else{activeLibraryItem[kind]=null;preview.textContent='暂无模板，可在编辑器中导入 Word。';}
  }catch(e){if(serial===libraryRequest)panel.replaceChildren(el('p','读取模板库失败：'+e.message));}
}
function setupTemplateLibraries(){
  const dialog=$('template-admin'),tabs=[...dialog.querySelectorAll('[role=tab]')];
  tabs.forEach((tab,index)=>{
    tab.onclick=()=>openAdmin(tab.dataset.library);
    tab.onkeydown=e=>{
      const next={Home:0,End:tabs.length-1,ArrowLeft:(index+tabs.length-1)%tabs.length,ArrowRight:(index+1)%tabs.length}[e.key];
      if(next!==undefined){e.preventDefault();openAdmin(tabs[next].dataset.library);}
    };
  });
  $('templates').onclick=()=>openAdmin();$('leave-admin').onclick=()=>dialog.close();
  $('refresh-admin').onclick=()=>openAdmin(activeLibrary,activeLibraryItem[activeLibrary]);
  dialog.addEventListener('close',()=>{
    if(dialog.open)return;
    const url=new URL(location.href);url.searchParams.delete('manage');history.replaceState(null,'',url);
    if(report)drawDocumentStandard();
  });
  $('welcome-style').onchange=e=>{preferredTemplate=e.target.value;};
}

function pickChapterMaterials(sectionId){
  const s=report.sections.find(section=>section.id===sectionId);
  if(!s)return;
  openDrawer('chapter-materials',s.title+' · 选材料','未勾选时沿用上级章节的材料，一级标题沿用本报告的材料。');
  const selection=new Set(s.materialIds);
  for(const id of report.materialIds){
    const label=el('label',null,'choice'),box=el('input');box.type='checkbox';box.value=id;box.checked=selection.has(id);
    box.onchange=()=>{if(box.checked)selection.add(id);else selection.delete(id);};
    label.append(box,document.createTextNode(materialName(id)));$('drawer-content').append(label);
  }
  $('drawer-actions').append(button('取消',closeDrawer),button('保存本章材料',()=>run('正在保存本章材料…',async()=>{
    s.materialIds=[...selection];mark('sections');await savePending();closeDrawer();notice('本章材料已保存');
  }),'primary'));
}
