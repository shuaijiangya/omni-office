import { $, el, icon, btn, link, request, guard, note, spinner, dialog, closeDialog, time,
  API, STYLES, MATERIALS, scopes, scopeValues, turnSender, shortcut, setModelRevision } from './ui.js'
import { createLibrary } from './library.js'
import { openDocument } from './editor.js'
import { openPreflight } from './preflight.js'
import { openModelSettings } from './model-settings.js'

let templates = [], selected, style, mode = 'generate', posting = false, ready = false
let documents = [], model = '', pendingOutline = 0, outlineRevision
const attachments = new Map()
const createReport=turnSender()
const chosenScopes=new Map()
const id = new URLSearchParams(location.search).get('id')
const mobile = matchMedia('(max-width: 980px)')
const app = $('app')
app.classList.toggle('compact', !!id)
requestAnimationFrame(()=>requestAnimationFrame(()=>app.classList.add('loaded')))
for (const toggle of document.querySelectorAll('.toggleSide, #veil')) {
  toggle.onclick = () => mobile.matches ? app.classList.toggle('expanded') : app.classList.toggle('compact')
}
function hideSide() { app.classList.remove('expanded') }
function showModel(info){
  setModelRevision(info.modelRevision || info.revision)
  model=info.needsKey?'':info.model
  const label=info.needsKey?'请重新填写密钥':model || '设置生成模型'
  $('model').textContent=label
  $('signal').classList.toggle('ok',!!model)
  $('signal').title=model?'已配置模型':'尚未配置模型'
  for(const name of ['modelSwitch','modelSettings','editorModel'])$(name).title='模型设置 · '+label
  syncButton()
}
for(const name of ['modelSwitch','modelSettings','editorModel'])$(name).onclick=guard(async()=>{
  hideSide()
  await openModelSettings(showModel,showModel)
})
$('newDoc').onclick = () => {
  if (id) return location.assign('/')
  if (!$('manager').hidden) show('')
  else {hideSide();$('prompt').focus()}
}
function historyRow(entry) {
  const row = link('', '/?id='+encodeURIComponent(entry.id),'recent'+(entry.id===id?' active':''),'doc')
  row.title = entry.title
  const text = el('div')
  const label = {running:'生成中',failed:'需重试',pending:'待确认',cancelled:'已取消'}[entry.status]
  text.append(el('span',entry.title),el('small',[label || entry.currentVersion, time(entry.updatedAt)].filter(Boolean).join('  ·  ')))
  row.append(text)
  return row
}
async function refresh() {
  try{
    documents = (await request(API)).documents.sort((a,b)=>b.updatedAt.localeCompare(a.updatedAt))
  }catch(error){
    $('history').replaceChildren(el('small','最近报告加载失败','muted'),btn('重试',refresh,'link'))
    return
  }
  $('history').replaceChildren(...documents.slice(0,18).map(historyRow))
  if (!documents.length) $('history').append(el('small','还没有报告','muted'))
}
function search() {
  hideSide()
  const box = dialog('搜索报告')
  const q = el('input',null,'search')
  q.type = 'search'
  q.placeholder = '输入报告名称'
  const rows = el('div')
  box.append(q,rows)
  q.oninput = () => {
    const found = documents.filter(t=>t.title.toLowerCase().includes(q.value.trim().toLowerCase()))
    rows.replaceChildren(...found.map(historyRow))
    if (!found.length) rows.append(el('p','没有匹配的报告','muted'))
  }
  q.oninput()
  q.focus()
}
$('search').onclick = search
document.addEventListener('keydown',e=>{
  if ($('templateEditor')) return
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase()==='k' && !$('modal').open) {
    e.preventDefault()
    search()
  }
  if (e.key==='Escape') hideSide()
})
function cards() {
  const shown = templates.slice(0,3)
  if (selected && !shown.includes(selected)) shown.splice(2,1,selected)
  const wrap = $('cards')
  wrap.replaceChildren()
  for (const entry of shown) {
    const active = selected === entry
    const card = btn('',()=>choose(entry),'card '+entry.kind)
    card.setAttribute('aria-pressed',active)
    const art = el('div',null,'art')
    if (entry.kind==='custom') art.append(icon('doc'))
    else {
      const pic = el('img')
      pic.src = '/' + entry.kind + '.svg'
      pic.alt = ''
      art.append(pic)
    }
    if (active) {
      const check = el('i',null,'selected')
      check.append(icon('check'))
      art.append(check)
    }
    const label = el('span',entry.name)
    label.title = entry.name
    card.append(art,label)
    wrap.append(card)
  }
  const plus = btn('',()=>$('file').click(),'card upload')
  const glyph = el('i')
  glyph.append(icon('plus'))
  plus.append(glyph,el('strong','上传模板'),el('small','Word · .docx'))
  plus.ondragover = e=>{ e.preventDefault(); plus.classList.add('over') }
  plus.ondragleave = ()=>plus.classList.remove('over')
  plus.ondrop = guard(async e=>{
    e.preventDefault()
    plus.classList.remove('over')
    await library.uploadContent(e.dataTransfer.files[0])
  })
  wrap.append(plus)
}
function syncButton() {
  $('start').disabled = posting || !ready || !model
  $('start').title = model ? '⌘ / Ctrl + Enter' : '请先打开「模型设置」配置生成模型'
  $('preflight').disabled=posting || !selected || !ready
  $('preflight').querySelector('span').textContent=mode==='edit'?'修改前检查':'生成前检查'
}
async function choose(entry) {
  if(selected && $('scope').querySelector('select'))chosenScopes.set(selected.templateId,scopeValues($('scope')))
  selected = entry
  const seq = ++pendingOutline
  outlineRevision=undefined
  ready = false
  syncButton()
  cards()
  $('chosen').textContent = entry.name
  $('scope').replaceChildren()
  $('scope').hidden = mode!=='edit'
  if (mode==='edit') {
    $('scope').append(spinner(),el('small','正在读取目录…'))
    let outline
    try{
      outline=await request(API + '/templates/' + entry.templateId + '/outline')
    }catch(error){
      if(pendingOutline===seq)$('scope').replaceChildren(el('small',error.message),
        btn('重新读取目录',()=>choose(entry),'link'))
      return
    }
    if (pendingOutline!==seq) return
    if (!outline.sections.length) {
      $('scope').replaceChildren(el('small','没有识别到章节，请检查 Word 标题样式。'))
      return
    }
    outlineRevision=outline.revision
    scopes($('scope'),outline.sections,chosenScopes.get(entry.templateId))
  }
  ready = true
  syncButton()
}
const examples = {
 edit:'请在所选章节补充适用范围与异常情况下的处理方式，删除重复表述，保留其他内容。',
 design:'为会议室预约系统编写软件设计说明。同一会议室的预约时段不能重叠，仅发起人可以取消。概述用一段话说明业务规则。类设计表填写 BookingService 和 BookingRepository 的核心方法与职责，接口表填写 createBooking、cancelBooking 的输入、输出和异常处理。后两章只填表。',
 requirements:'编写图书借阅系统的需求规格说明。读者可查询馆藏、借书和归还，每人最多同时借 5 本，借期 30 天。按功能编号列出处理规则和通过标准，覆盖库存不足与超额借阅的情况。',
 analysis:'分析线上商店两个月的经营表现。4 月访问 8,000 次、订单 320 笔、收入 48,000 元。5 月访问 10,000 次、订单 450 笔、收入 72,000 元。比较转化率、客单价和收入变化，给出有数据依据的建议，避免推断因果。',
 custom:'根据我选择的参考资料，按原有章节填写报告。保留每张表的表头，逐行补齐有依据的内容。缺少数据的地方注明待确认。'
}
const placeholders = {generate:$('prompt').placeholder,edit:'描述要修改的章节和内容，例如，补充异常处理，删除重复说明，保留原有表格…'}
const drafts = {generate:'',edit:''}
let submitted=false
window.addEventListener('beforeunload',e=>{
  if(submitted)return
  const unsent=id?[$('instruction').value]:[$('prompt').value,drafts[mode==='generate'?'edit':'generate']]
  if(unsent.some(text=>text.trim() && !Object.values(examples).includes(text))){
    e.preventDefault()
    e.returnValue=''
  }
})
function switchMode(value) {
  if (mode===value) return
  drafts[mode] = $('prompt').value
  mode = value
  $('stylePick').hidden=mode==='edit'
  for (const key of Object.keys(drafts)) $(key).setAttribute('aria-pressed',key===mode)
  $('prompt').value = drafts[mode]
  $('prompt').placeholder = placeholders[mode]
  $('start').querySelector('span').textContent = mode==='edit'?'生成修改建议':'开始生成'
  $('home').querySelector('h1').textContent = mode==='edit'?'想修改哪些内容？':'今天想写什么报告？'
  if (selected) return choose(selected)
}
$('generate').onclick = guard(()=>switchMode('generate'))
$('edit').onclick = guard(()=>switchMode('edit'))
$('example').onclick = () => {
  if (!selected) return
  if ($('prompt').value.trim() && !Object.values(examples).includes($('prompt').value)) {
    const body=dialog('填入示例')
    body.append(el('p','填入示例会替换当前输入的报告需求。'),
      btn('替换为示例',()=>{closeDialog();$('prompt').value='';$('example').click()},'primary done'))
    return
  }
  $('prompt').value = examples[mode==='edit'?'edit':selected.kind]
  if (mode==='edit') {
    const scope=$('scope').querySelector('select')
    if (scope && !scope.value) { scope.selectedIndex = 1; scope.onchange() }
  }
  $('prompt').focus()
}
function show(page) {
  const path = page ? '#/'+page : '#/'
  if (id) return location.assign('/'+path)
  if (location.hash!==path) location.hash=path
  else hideSide()
}
$('template').onclick=$('library').onclick=$('all').onclick=()=>show('templates/content')
$('stylePick').onclick=()=>show('templates/styles')
$('materials').onclick=$('attach').onclick=()=>show('materials')
function updateSelection() {
  cards()
  chips()
  $('chosen').textContent=selected?.name || '选择模板'
  $('styleName').textContent=style?.name || '原生样式'
  $('stylePick').title='样式模板 · '+(style?.name || '沿用内容模板排版')
  $('stylePick').classList.toggle('hasStyle',!!style)
}
const library = createLibrary({
  show, attachments,
  current:()=>({selected,style,mode}),
  update:async data=>{
    if(data.templates) {
      templates=data.templates
      const current=templates.find(t=>t.templateId===selected?.templateId)
      if (current) selected=current
      else if (templates.length) await choose(templates[0])
    }
    if(data.styles) style=data.styles.find(t=>t.id===style?.id)
    if(data.content) await choose(data.content)
    if('style' in data) style=data.style
    updateSelection()
  }
})
function view() {
  hideSide()
  closeDialog()
  const hash=location.hash.slice(2)
  const page=!id && ['templates/content','templates/styles','materials'].includes(hash) ? hash : ''
  $('home').hidden=!!id || !!page
  $('editor').hidden=!id
  $('manager').hidden=!page
  const active=page==='materials'?'materials':page?'library':id?'':'newDoc'
  for(const key of ['newDoc','library','materials']){
    $(key).classList.toggle('new',key===active)
    if (key===active) $(key).setAttribute('aria-current','page')
    else $(key).removeAttribute('aria-current')
  }
  document.querySelector('main').scrollTop=0
  if(!id) document.title=({library:'模板库',materials:'参考资料'}[active]||'报告工作台')+' · Omni Office'
  return library.open(page)
}
function chips() {
  $('chips').replaceChildren()
  for (const [key,entry] of attachments) {
    const b=btn('',()=>{attachments.delete(key);chips()},'chip')
    b.append(el('span',entry.name),icon('close'))
    b.title='移除 '+entry.name
    $('chips').append(b)
  }
}
function attach(item) {
  if (attachments.size>=6 && !attachments.has(item.id)) throw new Error('最多选择 6 份资料。')
  attachments.set(item.id,item)
  chips()
}
$('prompt').onkeydown=shortcut
function reportInput(){
  return {
    templateMode:mode,templateId:selected.templateId,templateRevision:outlineRevision,
    documentType:({design:'design',requirements:'srs'})[selected.kind]||'report',
    ...(mode==='generate' && style ? {styleTemplateId:style.id,styleTemplateRevision:style.revision} : {}),
    materialIds:[...attachments.keys()],prompt:$('prompt').value.trim(),...scopeValues($('scope'))
  }
}
async function reloadOutline(){
  chosenScopes.delete(selected.templateId)
  $('scope').replaceChildren()
  await choose(selected)
  $('scope').querySelector('select')?.focus()
}
let inspected
$('preflight').onclick=guard(async()=>{
  if($('preflight').disabled || submitted)return
  const input=reportInput()
  await openPreflight(input,{show,model,reload:reloadOutline,submit:async result=>{
    const key=JSON.stringify(input)
    if(key!==JSON.stringify(reportInput()))throw new Error('创作内容已变化，请重新检查。')
    inspected={key,revision:result.templateRevision,styleRevision:result.styleTemplateRevision}
    await submitReport()
  }})
})
$('create').onsubmit=guard(async e=>{
  e.preventDefault()
  await submitReport()
})
async function submitReport(){
  if ($('start').disabled || !selected || submitted) return
  const input=reportInput()
  if (!input.prompt) throw new Error('请填写报告需求。')
  if(inspected?.key===JSON.stringify(input)){
    input.templateRevision=inspected.revision
    if(inspected.styleRevision!=null)input.styleTemplateRevision=inspected.styleRevision
  }else inspected=null
  posting=true
  syncButton()
  $('create').setAttribute('aria-busy','true')
  $('create').inert=true
  $('start').prepend(spinner())
  try {
    const doc=await createReport(API,input)
    submitted=true
    location.assign('/?id='+doc.id)
  } catch(error) {
    if(error.status===409)inspected=null
    if(error.status===409 && mode==='edit'){
      await reloadOutline()
      throw new Error('原稿已更新，请核对最新目录并重新选择修改范围。当前输入已保留。')
    }
    if(error.status===409)throw new Error('模板已更新，请到模板库核对并重新选用。当前输入已保留。')
    throw error
  } finally {
    posting=false
    $('create').inert=false
    $('create').removeAttribute('aria-busy')
    syncButton()
    $('start').querySelector('.activity-indicator')?.remove()
  }
}
$('help').onclick=()=>{
  const body=dialog('使用指南')
  for (const [heading,text] of [
    ['模型设置','在右上角或侧栏底部切换模型。先测试地址和结构化输出，保存后从下一轮任务开始生效。手填密钥仅保留到服务重启。'],
    ['按模板生成','选用内置模板，或上传设置了标题样式的 DOCX。填写需求和可核实的事实，添加参考资料，按 ⌘ / Ctrl + Enter 生成。'],
    ['生成前检查','查看需要填写的章节、样表和受保护内容，核对实际使用的资料摘录。检查在本机完成，不会创建报告或调用模型。'],
    ['搭配样式','内容模板确定章节和表格。生成报告时可另选样式模板，覆盖标题、正文、表头和表内文字的字体、字号、颜色、粗细与对齐方式。修改章节时保留原稿的样式。'],
    ['修改指定章节','上传现有 Word，切换到「修改章节」并选定范围。可选择另一章作为只读参考。核对修改建议后，确认生成新版本。'],
    ['重新生成章节','在助手下方点击「重新生成章节」，选择目标和可选的参考章。重新撰写包含子章节，可补充新要求，差异经你确认后才写入。'],
    ['资料溯源','在「核对」页查看报告片段和对应原文。也可点正文或表格中的可编辑位置，查看资料依据。引文来自创建时选定的摘录。'],
    ['导出前检查','点击「导出 Word」查看当前版本的检查清单。有待复核项可下载审阅稿，文件回读失败时请先处理提示。'],
    ['核对与导出','在「核对」中点击引文定位原文，点「带入修订」补充修改要求，核对后再发送。保存新版本后可「对照初稿引文」，查看发生变化的段落和单元格。点击正文或单元格也可手动修订。'],
    ['资料使用','文档保存在本机。生成或修订时，提示词、相关模板内容及所选资料摘录会发送给已配置的模型。请复核模型提供的事实和结论。']
  ]) body.append(el('h3',heading),el('p',text,'muted'))
}
async function connect(){
  const query = new URLSearchParams(location.search)
  $('home').hidden=!!id
  $('editor').hidden=!id
  const warning=$('connection')
  const retry=btn('重新连接',connect,'link')
  let info,formats,files
  $('model').textContent='正在连接…'
  warning.hidden=true
  try{
    [info,formats,files]=await Promise.all([
      request('/v1/studio'),
      !id && query.has('style')?request(STYLES):null,
      !id && query.has('material')?request(MATERIALS):null
    ])
  }catch(error){
    $('model').textContent='连接失败'
    warning.replaceChildren(el('span',error.message),retry)
    warning.hidden=false
    return
  }
  templates=info.templates
  $('runtime').textContent=info.runtime
  showModel(info)
  if (id) await openDocument(id,refresh)
  else {
    await choose(templates.find(t=>t.templateId===query.get('template')) || templates[0])
    if(formats){
      style=formats.templates.find(t=>t.id===query.get('style'))
      updateSelection()
    }
    if (files) {
      const ids=query.get('material').split(',')
      for (const entry of files.materials) if (ids.includes(entry.id)) attach(entry)
    }
  }
  window.addEventListener('hashchange',guard(view))
  await Promise.all([view(),refresh()])
}
guard(connect)()
window.addEventListener('pageshow',e=>{if(e.persisted) location.reload()})
