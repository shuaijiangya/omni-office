import { $, el, btn, link, icon, guard, request, note, dialog, closeDialog, spinner,
  API, TEMPLATES, STYLES, MATERIALS } from './ui.js'
import { samplePage, enabled } from './style-editor.js'
import { openTemplateEditor } from './template-editor.js'

const pages={content:TEMPLATES,styles:STYLES,materials:MATERIALS}
const labels={content:'内容模板',styles:'样式模板',materials:'参考资料'}
const fileType=item=>item.name.split('.').pop().toLowerCase()
const typeGroup=item=>({doc:'Word',docx:'Word',pdf:'PDF',xlsx:'表格',csv:'表格'})[fileType(item)] || '文本'
const key=item=>item.templateId || item.id
const builtin=item=>item.kind ? item.kind!=='custom' : item.builtin
const symbol=(title,action,glyph,extra='')=>{
  const b=btn('',action,'icon '+extra,glyph)
  b.title=title
  b.setAttribute('aria-label',title)
  return b
}
function source(item,base,full=false) {
  const a=link(full?'下载原件':'',base+'/'+key(item)+'/source',full?'secondary':'icon','download')
  a.title='下载 '+item.name
  a.setAttribute('aria-label',a.title)
  return a
}
function validate(file,word) {
  if(!file?.size || file.size>25*1024*1024) throw new Error('请选择非空且不超过 25 MiB 的文件。')
  if(word && !/\.docx$/i.test(file.name)) throw new Error('请上传 DOCX 格式的 Word 文件。')
  if(!word && !/\.(docx?|xlsx|pdf|csv|md|txt|json)$/i.test(file.name)) throw new Error('暂不支持此资料格式。')
}
function empty(title,text,action) {
  const box=el('div',null,'emptyCollection')
  box.append(icon('folder'),el('h3',title),el('p',text,'muted'))
  if(action) box.append(action)
  return box
}
function setLabel(b,title) {
  b.title=title
  b.setAttribute('aria-label',title)
  return b
}
function fileIcon(item) {
  const glyph=el('span',null,'fileBadge')
  glyph.dataset.group=typeGroup(item)
  glyph.append(el('b',fileType(item).toUpperCase()))
  return glyph
}
function setFocus(el) {el?.focus({preventScroll:true})}

export function createLibrary({show,attachments,current,update}) {
  let page='', entries=[], sizes={}, filter='', layout='grid', epoch=0
  const results=$('collection'), search=$('findItem'), manager=$('manager')
  const material=()=>page==='materials', styles=()=>page==='styles'
  const isEditing=()=>current().mode==='edit'
  const active=item=>material()?attachments.has(item.id):styles()?current().style?.id===item.id:current().selected?.templateId===item.templateId
  const endpoint=item=>pages[page]+'/'+key(item)
  const filters=()=>material()?['全部','Word','PDF','表格','文本','已选']:['全部','内置','我的']
  const setFilter=(next='全部')=>{
    filter=next
    for(const button of $('filters').children)button.setAttribute('aria-pressed',button.textContent===filter)
    render()
  }
  const reset=()=>{search.value='';setFilter()}
  $('contentTab').onclick=()=>show('templates/content')
  $('stylesTab').onclick=()=>show('templates/styles')
  $('composeWith').onclick=()=>show('')
  $('dropFiles').onclick=()=>$('reference').click()
  $('sortMaterials').onchange=render
  search.oninput=render
  for(const type of ['grid','list']) $(type+'View').onclick=()=>{layout=type;render()}

  async function open(path) {
    ++epoch
    page=path.split('/').pop()
    if(!page)return
    entries=[]
    filter='全部'
    search.value=''
    const title=material()?'参考资料':'模板库'
    $('managerTitle').textContent=title
    setFocus($('managerTitle'))
    $('managerIntro').textContent=material()?'管理报告所需的文件，选取资料作为写作依据。':
      '用内容模板确定章节和表格，用样式模板统一排版。'
    $('materialTitle').hidden=$('dropFiles').hidden=$('sortMaterials').hidden=!material()
    $('libraryTabs').hidden=$('viewTools').hidden=material()
    $('contentTab').setAttribute('aria-pressed',page==='content')
    $('stylesTab').setAttribute('aria-pressed',styles())
    $('managerActions').replaceChildren()
    if(styles())$('managerActions').append(btn('新建样式',()=>openVisual({id:'SRS',name:'新建样式模板',builtin:true},'new'),'secondary','plus'))
    const upload=material()?'上传资料':styles()?'导入样式':'上传模板'
    $('managerActions').append(btn(upload,()=>$(material()?'reference':styles()?'importStyle':'file').click(),'primary','upload'))
    search.placeholder='搜索'+labels[page]
    search.setAttribute('aria-label',search.placeholder)
    $('filters').replaceChildren(...filters().map(name=>{
      const button=btn(name,()=>setFilter(name))
      button.setAttribute('aria-pressed',filter===name)
      return button
    }))
    results.className='loadingCollection'
    results.replaceChildren(spinner())
    summary()
    await reload()
  }
  async function reload() {
    const stamp=++epoch
    if(!page)return
    results.setAttribute('aria-busy','true')
    try {
      if(material()){
        const data=await request(MATERIALS)
        if(stamp!==epoch)return
        entries=data.materials
        $('materialCount').textContent=entries.length+' 份'
        for(const id of attachments.keys()){
          const item=entries.find(it=>it.id===id)
          if(item)attachments.set(id,item)
          else attachments.delete(id)
        }
        await update({})
      }else{
        const [info,format]=await Promise.all([request('/v1/studio'),request(STYLES)])
        if(stamp!==epoch)return
        $('contentCount').textContent=info.templates.length
        $('styleCount').textContent=format.templates.length
        entries=styles()?format.templates:info.templates
        sizes=format.namedSizes
        await update({templates:info.templates,styles:format.templates})
      }
      if(stamp===epoch)render()
    }catch(error){
      if(stamp!==epoch)return
      results.className=''
      results.replaceChildren(empty('加载失败',error.message,btn('重新加载',reload,'secondary')))
    }finally{if(stamp===epoch)results.removeAttribute('aria-busy')}
  }
  function summary() {
    const bar=$('selection')
    bar.replaceChildren()
    if(material()){
      const status=el('div',null,'selectedCount')
      status.append(icon('clip'),el('strong','已选 '+attachments.size+' / 6 份'),el('small','每份最多引用前 6,000 字'))
      bar.append(status)
      if(attachments.size)bar.append(btn('清空选择',async()=>{attachments.clear();await update({});render()},'link'))
      $('composeWith').querySelector('span').textContent=attachments.size?'带入创作':'返回创作'
    }else{
      const {selected,style}=current()
      const chip=(label,value,type,glyph)=>{
        const b=btn('',()=>show('templates/'+type),'selectionChip',glyph)
        b.append(el('span',value))
        return setLabel(b,label+' · '+value)
      }
      bar.append(chip('内容模板',selected?.name || '选择内容模板','content','doc'))
      if(isEditing())bar.append(el('small','修改章节沿用原稿样式'))
      else{
        bar.append(chip('样式模板',style?.name || '原生样式','styles','type'))
        if(style)bar.append(symbol('恢复原生样式',async()=>{await update({style:null});render()},'close'))
      }
      $('composeWith').querySelector('span').textContent='返回创作'
    }
  }
  async function select(item){
    if(material()){
      if(active(item)) attachments.delete(item.id)
      else{
        if(attachments.size>=6)throw new Error('每份报告最多添加 6 份资料。')
        attachments.set(item.id,item)
      }
      await update({})
    }else if(styles()){
      if(isEditing())throw new Error('修改章节时保留原稿样式。切换到「生成报告」后可选用。')
      await update({style:active(item)?null:item})
    }else if(!active(item)){
      await update({content:item})
    }
    closeDialog()
    render()
    setFocus([...results.querySelectorAll('[data-select]')].find(n=>n.dataset.select===key(item)))
  }
  function use(item,detail=false) {
    const chosen=active(item)
    const label=material()?(chosen?'移除选择':'选为资料'):chosen?(styles()?'取消选用':'已选用'):'选用'
    const b=btn(label,()=>select(item),detail?'primary':'useItem',chosen?'check':'')
    b.setAttribute('aria-pressed',chosen)
    b.dataset.select=key(item)
    if(styles() && isEditing()){
      b.disabled=true
      b.title='修改章节模式保留原稿样式'
    }
    return b
  }
  function matches(item) {
    const q=search.value.trim().toLowerCase()
    if(![item.name,item.id,item.summary].filter(Boolean).some(s=>s.toLowerCase().includes(q)))return false
    if(filter==='全部')return true
    if(material())return filter==='已选'?active(item):typeGroup(item)===filter
    return builtin(item)===(filter==='内置')
  }
  function render() {
    if(!page)return
    summary()
    $('gridView').setAttribute('aria-pressed',layout==='grid')
    $('listView').setAttribute('aria-pressed',layout==='list')
    const items=entries.filter(matches)
    results.className=''
    results.replaceChildren()
    if(!items.length){
      if(!entries.length && material())results.append(empty('还没有参考资料','上传后可以预览模型将读取的内容。'))
      else results.append(empty('没有匹配的'+labels[page],'换个关键词或筛选条件试试。',btn('清除筛选',reset,'secondary')))
      return
    }
    if(material()){
      const sort=$('sortMaterials').value
      items.sort((a,b)=>sort==='name'?a.name.localeCompare(b.name,'zh-CN'):a.createdAt.localeCompare(b.createdAt)*(sort==='oldest'?1:-1))
      results.className='materialTable'
      const head=el('div',null,'materialRow columnLabels')
      for(const value of ['文件名称','内容概览','上传时间','操作'])head.append(el('span',value))
      results.append(head,...items.map(materialRow))
    }else{
      results.className=layout==='grid'?'tileGrid':'tileList'
      results.append(...items.map(tile))
    }
  }
  function visualAction(item,detail=false) {
    const control=btn('可视化编辑',()=>openVisual(item),detail?'secondary':'openEditor','edit')
    control.title='可视化编辑 · '+item.name
    control.dataset.editor=key(item)
    return control
  }
  async function openVisual(item,action='edit') {
    closeDialog()
    if(!styles() && builtin(item)){
      const box=dialog('创建可编辑副本')
      const form=el('form')
      const input=el('input',null,'search')
      input.setAttribute('aria-label','副本名称')
      input.value=item.name+'（副本）'
      input.required=true
      input.maxLength=180
      const buttons=el('div',null,'resourceFooter')
      const save=el('button','创建并编辑','primary')
      save.type='submit'
      buttons.append(btn('取消',closeDialog,'secondary'),save)
      form.append(el('p','内置内容模板会保留原件。修改将保存到「我的」中的副本。'),input,buttons)
      box.append(form)
      input.select()
      const target=endpoint(item)+'/copy'
      form.onsubmit=guard(async event=>{
        event.preventDefault()
        if(!input.value.trim())throw new Error('请输入副本名称。')
        save.disabled=true
        save.textContent='正在创建…'
        try{
          const copy=await request(target,{name:input.value.trim()})
          if(!form.isConnected || !$('modal').open)return
          reset()
          await reload()
          openVisual(copy)
        }finally{save.disabled=false;save.textContent='创建并编辑'}
      })
      return
    }

    const kind=page
    await openTemplateEditor({kind,item,action,canApply:!styles() || !isEditing(),finish:async(id,apply,changed)=>{
      if(page!==kind)return
      if(id!==key(item))reset()
      if(changed)await reload()
      const saved=entries.find(entry=>key(entry)===id)
      if(apply && !saved)throw new Error('模板不存在，请刷新后重试。')
      if(apply){
        await update(styles()?{style:saved}:{content:saved})
        show('')
      }else{
        if(changed && saved && !styles() && active(saved) && isEditing())await update({content:saved})
        setFocus([...results.querySelectorAll('[data-editor]')].find(n=>n.dataset.editor===id))
      }
    }})
  }
  function actions(item) {
    const wrap=el('div',null,'resourceActions')
    if(!material())wrap.append(symbol('预览 '+item.name,()=>preview(item),'eye'))
    if(styles()){
      wrap.append(symbol('另存为新样式 '+item.name,()=>openVisual(item,'copy'),'copy'))
    }else{
      wrap.append(source(item,pages[page]))
      if(!builtin(item))wrap.append(symbol('重命名 '+item.name,()=>rename(item),'edit'))
    }
    if(!builtin(item))wrap.append(symbol('删除 '+item.name,()=>remove(item),'trash','destructive'))
    return wrap
  }
  function tile(item) {
    const tile=el('article',null,'libraryTile '+(item.kind || 'typography'))
    tile.classList.toggle('picked',active(item))
    const cover=btn('',()=>preview(item),'tileCover')
    setLabel(cover,'查看 '+item.name)
    const art=el('div',null,'art')
    if(styles()){
      art.dataset.tone=({SRS:'iris',SDD:'sky',STD:'mint',STR:'rose',SUM:'apricot',SDSR:'slate'})[item.id] || 'iris'
      art.append(samplePage(item.sample,sizes,true))
    }else if(item.kind==='custom')art.append(fileIcon({name:'Word.docx'}))
    else{
      const image=el('img')
      image.src='/'+item.kind+'.svg'
      image.alt=''
      art.append(image)
    }
    const badge=el('span',builtin(item)?'内置':item.imported?'导入':'我的','originLabel')
    art.append(badge)
    if(active(item)){
      const check=el('i',null,'selected')
      check.append(icon('check'))
      art.append(check)
    }
    const details=el('div',null,'tileInfo')
    const body=item.sample?.body
    const bodySize=typeof body?.size==='number'?body.size+' 磅':body?.size
    const meta=styles()?[builtin(item)?item.id:'自定义',body?.eastAsia || '沿用正文字体',bodySize].filter(Boolean).join(' · '):
      'DOCX · '+item.sectionCount+' 个章节'
    details.append(el('strong',item.name),el('small',meta))
    cover.append(art,details)
    const foot=el('footer')
    foot.append(actions(item),visualAction(item),use(item))
    tile.append(cover,foot)
    return tile
  }
  function materialRow(item) {
    const row=el('div',null,'materialRow')
    const check=symbol('选择 '+item.name,()=>select(item),'check','fileCheck')
    check.setAttribute('role','checkbox')
    check.setAttribute('aria-checked',active(item))
    check.dataset.select=item.id
    row.classList.toggle('picked',active(item))
    const info=el('div',null,'fileName')
    const name=btn('',()=>preview(item),'fileLink')
    name.append(fileIcon(item),el('strong',item.name))
    setLabel(name,'预览 '+item.name)
    info.append(check,name)
    const date=new Date(item.createdAt)
    const timestamp=el('time',date.toLocaleString('zh-CN',{year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'}))
    timestamp.dateTime=item.createdAt
    row.append(info,el('span',item.summary,'fileSummary'),timestamp,actions(item))
    return row
  }
  async function preview(item) {
    const type=page
    const box=dialog(item.name)
    const waiting=el('div')
    waiting.append(spinner())
    box.append(waiting)
    const detail=await request(type==='content'?API+'/templates/'+key(item)+'/outline':endpoint(item))
      .catch(error=>{if(box.contains(waiting))waiting.replaceChildren(el('p',error.message,'muted'));throw error})
    if(!box.contains(waiting) || page!==type)return
    box.replaceChildren()
    if(material()){
      box.append(el('p',detail.truncated?'模型将读取以下摘录，已截取前 6,000 字。':'模型将读取以下文字和表格。','muted'),
        el('pre',detail.excerpt || '没有可读取的文字。','excerpt'),el('small','SHA-256 · '+detail.sha256,'checksum'))
    }else if(styles()){
      box.append(samplePage(enabled(detail.rules),sizes),el('p','示例展示标题、正文、表头和表内文字。页眉、页脚及页面布局沿用内容模板。','muted'))
      const values=enabled(detail.rules)
      const labels={body:'正文',tableHeader:'表头',tableBody:'表内文字'}
      for(const role of Object.keys(values).filter(k=>labels[k] || /^heading\d+$/.test(k))){
        const r=values[role]
        const fields=[r.eastAsia,r.latin,typeof r.size==='number'?r.size+' 磅':r.size,r.bold?'加粗':'',r.alignment,r.color].filter(Boolean)
        if(!fields.length)continue
        const row=el('div',null,'ruleSummary')
        row.append(el('b',labels[role] || role.slice(7)+' 级标题'),el('span',fields.join(' · ')))
        box.append(row)
      }
    }else{
      box.append(el('p','Word 章节目录 · '+detail.sections.length+' 个章节','muted'))
      for(const s of detail.sections){
        const line=el('div',[(s.number || '').trim(),s.title].filter(Boolean).join(' '),'outlineItem')
        line.style.paddingLeft=Math.min(s.level-1,6)*16+'px'
        if(s.level===1)line.classList.add('levelOne')
        box.append(line)
      }
    }
    const buttons=el('div',null,'resourceFooter')
    if(!styles())buttons.append(source(item,pages[page],true))
    buttons.append(visualAction(item,true))
    buttons.append(use(item,true))
    box.append(buttons)
  }
  function rename(item) {
    const resource=endpoint(item)
    const suffix=material()?item.name.slice(item.name.lastIndexOf('.')):''
    const box=dialog('重命名'+labels[page])
    const form=el('form')
    const input=el('input',null,'search')
    input.setAttribute('aria-label','新名称')
    input.required=true
    input.maxLength=180-suffix.length
    input.value=item.name.slice(0,item.name.length-suffix.length)
    const buttons=el('div',null,'resourceFooter')
    const save=el('button','保存','primary')
    save.type='submit'
    buttons.append(btn('取消',closeDialog,'secondary'),save)
    form.append(input)
    if(suffix)form.append(el('small','文件类型保持为 '+suffix))
    form.append(buttons)
    box.append(form)
    input.select()
    form.onsubmit=guard(async e=>{
      e.preventDefault()
      const value=input.value.trim()
      if(!value)throw new Error('请输入名称。')
      save.disabled=true
      try{
        await request(resource,{name:value+suffix},'PUT')
        closeDialog()
        await reload()
        note('名称已更新')
      }finally{save.disabled=false}
    })
  }
  function remove(item) {
    const resource=endpoint(item)+(styles() && item.revision!=null?'?revision='+item.revision:'')
    const box=dialog('删除'+labels[page]+'？')
    const buttons=el('div',null,'resourceFooter')
    const remove=btn('确认删除',async()=>{
      remove.disabled=true
      try{
        await request(resource,undefined,'DELETE')
        closeDialog()
        await reload()
        note('已删除 '+item.name)
      }finally{remove.disabled=false}
    },'primary erase')
    buttons.append(btn('取消',closeDialog,'secondary'),remove)
    box.append(el('p','将从库中删除「'+item.name+'」。已生成的报告会保留，此操作无法撤销。'),buttons)
  }
  async function upload(type,files) {
    if(!files.length)return
    const isFile=type==='materials'
    if(!isFile && files.length>1)throw new Error('每次请选择一份 DOCX 模板。')
    const progress=dialog('正在导入'+labels[type])
    const info=el('p')
    progress.append(spinner(),info)
    const success=[], failures=[]
    try{
      for(const file of files) {
        try{
          validate(file,!isFile)
          info.textContent=file.name
          const url=pages[type]+(isFile?'?filename=':'/import?fileName=')+encodeURIComponent(file.name)
          success.push(await request(url,file))
        }catch(error){failures.push(file.name+' · '+error.message)}
      }
      if(progress.contains(info))closeDialog()
      if(success.length){
        if(!page && type==='content'){
          const {templates}=await request('/v1/studio')
          await update({templates,content:templates.find(t=>t.templateId===success[0].templateId)})
        }else{
          await reload()
          if(page===type){
            reset()
            if(type==='content')await update({content:entries.find(t=>key(t)===key(success[0]))})
            if(isFile && success.length+attachments.size<=6){
              for(const item of success)attachments.set(item.id,item)
              await update({})
            }
            render()
          }
        }
      }
      if(failures.length){
        const box=dialog('已导入 '+success.length+' 份，'+failures.length+' 份未完成')
        for(const reason of failures)box.append(el('p',reason,'muted'))
      }else if(isFile){
        note('已导入 '+success.length+' 份资料'+(attachments.has(success[0].id)?'并选中':'，请勾选需要的资料'))
      }else note(type==='content'?'已读取 '+success[0].sectionCount+' 个章节':'已导入样式「'+success[0].name+'」')
    }finally{if(progress.contains(info))closeDialog()}
  }
  for(const [control,type] of Object.entries({file:'content',reference:'materials',importStyle:'styles'})){
    $(control).onchange=guard(async event=>{
      const files=Array.from(event.target.files)
      event.target.value=''
      await upload(type,files)
    })
  }
  manager.ondragover=event=>{
    if(!event.dataTransfer.types.includes('Files'))return
    event.preventDefault()
    $('dropMask').hidden=false
  }
  manager.ondragleave=event=>{if(!manager.contains(event.relatedTarget))$('dropMask').hidden=true}
  manager.ondrop=guard(async event=>{
    event.preventDefault()
    $('dropMask').hidden=true
    await upload(page,Array.from(event.dataTransfer.files))
  })
  return {open,uploadContent:file=>upload('content',[file])}
}
