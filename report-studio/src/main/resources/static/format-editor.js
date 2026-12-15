import {el,btn,request,note,STYLES} from './ui.js'
import {binary,downloadWord,choice,input,field,colorControl,validFields} from './template-tools.js'
import {pageViewer} from './template-viewer.js'
import {applyTypography,enabled} from './style-editor.js'

const names={tocTitle:'目录标题',toc:'目录设置',tocEntry:'目录条目',headings:'标题层级',body:'正文',
  tableHeader:'表头文字',tableBody:'表格内文字',figure:'图片',tableCaption:'表注',figureCaption:'图注'}
const labels={eastAsia:'中文字体',latin:'西文字体',size:'字号',sizePt:'字号（磅）',color:'文字颜色',bold:'加粗',
  italic:'斜体',alignment:'对齐方式',indent:'缩进',lineSpacing:'行距',spaceBeforePt:'段前（磅）',spaceAfterPt:'段后（磅）',
  depth:'层级',pageNumberFormat:'页码格式',pageNumberAlignment:'页码对齐',indentChars:'缩进（字符）'}
const roleName=role=>names[role] || role.replace(/^heading(\d+)$/,'$1 级标题')
const title=group=>({'图':'图片','补充区域配置':'补充区域'})[group] || group

export async function editFormat({board,item,action,catalog,sync,copy}){
  const template=await request(STYLES+'/'+item.id+'/editor')
  const {options,groups,supplementalRegions:regions}=catalog
  const draft={rules:template.rules,regions:template.regions || []}
  let group='标题',role='heading1',dirty=false,create=template.builtin || action!=='edit',originalName=template.name
  let timer,controller,generation=0,disposed=false
  const side=el('aside',null,'teNav')
  const name=input('样式名称',action==='new'?'新建样式模板':template.name+(action==='copy'?'（副本）':''),()=>changed(false))
  name.required=true
  name.maxLength=180
  const nav=el('nav',null,'teGroups')
  side.append(field('样式名称',name),nav)
  const copyButton=btn('另存为副本',copy,'secondary','copy')
  const info=el('p',null,'teFootnote')
  function updateInfo(){
    copyButton.hidden=create
    info.textContent=create?'将保存到「我的」，原模板保留。':'编辑后保存到当前样式，也可另存为副本。'
  }
  updateInfo()
  side.append(copyButton,info)
  const panel=el('section',null,'teRulePanel')
  const viewer=pageViewer()
  const preview=el('aside',null,'teExample')
  const toolbar=el('div',null,'teRow')
  toolbar.append(el('h2','示例预览'),btn('更新预览',()=>schedule(0),'link'))
  const specimen=el('div',null,'teSpecimen')
  const noteText=el('p','示例使用完整样式。生成报告时，标题、正文和表格按已启用的文字与段落规则排版，页眉、页脚和页面布局沿用内容模板。','teFootnote')
  preview.append(toolbar,specimen,viewer.root,noteText)
  board.append(side,panel,preview)
  if(template.wordImport){
    const {layout,reviewIssues=[],templateStyles={}}=template.wordImport
    const details=el('details',null,'teSource')
    details.append(el('summary','查看原件样式'),el('p',layout.paperSize+' · '+(layout.orientation==='LANDSCAPE'?'横向':'纵向')))
    for(const [id,v] of Object.entries(templateStyles)){
      if(v.sourceStyleName || v.sampleCount)details.append(el('p',roleName(id)+' · '+(v.sourceStyleName || v.styleName || '直接格式')+' · '+(v.sampleCount || 0)+' 处'))
    }
    const issues={MULTIPLE_FORMATS:'多种格式，已选代表样式',INFERRED_ROLE:'按文字推断，建议核对',
      MIXED_SECTION_LAYOUTS:'各节页面设置不同',UNSUPPORTED_PAPER_SIZE:'已采用 A4 纸张',UNSUPPORTED_MARGIN:'已采用默认边距'}
    for(const issue of reviewIssues)details.append(el('p',roleName(issue.role)+' · '+(issues[issue.code] || issue.code)))
    side.append(details)
  }
  function renderSample(){
    const styles=enabled(draft.rules)
    const key=role==='headings'?'heading1':role
    const v=styles[key] || {}
    const text=el('p',({body:'正文示例  Report Studio',tableHeader:'项目名称',tableBody:'单元格文字',tocEntry:'1.1  适用范围',tocTitle:'目  录',
      figureCaption:'图 1  系统架构',tableCaption:'表 1  接口说明',figure:'图片位置',toc:'目录页码示例',regions:'区域样式请查看下方示例'})[key] || '1  项目概述')
    applyTypography(text,{...v,sizePt:options.namedSizesPt[v.size] || Number(v.size)})
    specimen.replaceChildren(text)
  }
  function schedule(delay=650){
    renderSample()
    const token=++generation
    clearTimeout(timer)
    controller?.abort()
    viewer.notify('正在更新示例…')
    timer=setTimeout(async()=>{
      if(disposed)return
      if(panel.querySelector(':invalid')){viewer.notify('请完善当前配置');return}
      controller=new AbortController()
      try{
        const file=await binary(STYLES+'/'+template.id+'/preview.pdf',draft,controller.signal)
        if(token===generation)await viewer.load(file,count=>Math.min(count,group==='目录'?1:2))
      }catch(error){if(token===generation)viewer.notify(error.message)}
    },delay)
  }
  function changed(repaint=true){
    dirty=true
    sync()
    if(repaint)schedule()
  }
  const defaults={eastAsia:'宋体',latin:'Times New Roman',size:'小四',sizePt:12,color:'#000000',bold:false,italic:false,
    alignment:'左对齐',indent:{mode:'无'},lineSpacing:{mode:'单倍行距'},depth:3,pageNumberFormat:'阿拉伯数字',pageNumberAlignment:'右对齐'}
  function property(key,value,set,regional){
    const label=labels[key]
    const select=(values,v=value,fn=set)=>choice(label,values,v,fn)
    if(key==='eastAsia' || key==='latin')return select(options[key])
    if(key==='size'){
      const pts=options.namedSizesPt
      return select([...Object.entries(pts).map(([n,p])=>[n,n+' · '+p+' 磅']),...options.numericSizesPt.map(v=>[v,v+' 磅'])])
    }
    if(key==='depth')return select(role==='toc'?options.tocDepth:options.headingDepth)
    if(key==='color')return colorControl(label,value,set)
    if(key==='bold' || key==='italic')return select([[true,'是'],[false,'否']])
    if(key==='alignment' || key==='pageNumberAlignment')return select(options.alignment)
    if(key==='pageNumberFormat')return select(options.tocPageNumberFormat)
    if(key==='indent' || key==='lineSpacing'){
      const box=el('div',null,'tePair')
      const indent=key==='indent'
      const modes=indent?options.indentMode:regional?regions.lineSpacingModes:[...new Set([...options.lineSpacingMode,'最小值'])]
      const mode=value.mode || '多倍行距'
      const amount=m=>indent?(m==='无'?null:'chars'):m==='多倍行距'?'multiple':['固定值','最小值'].includes(m)?'valuePt':null
      const keyOf=amount(mode)
      box.append(select(modes,mode,m=>{
        const k=amount(m), next={mode:m}
        if(k)next[k]=k==='chars'?2:k==='multiple'?1.5:20
        set(next)
        render()
      }))
      if(keyOf){
        const n=input(label+'数值',value[keyOf],v=>set({...value,[keyOf]:v}),'number',.01)
        n.required=true
        n.title=({chars:'字符',multiple:'倍',valuePt:'磅'})[keyOf]
        box.append(n)
      }
      return box
    }
    const n=input(label,value,set,'number',key==='sizePt'?.5:0)
    n.required=true
    return n
  }
  function ruleRows(parent,fields,keys,regional=false){
    const wrapper=el('div',null,'teRules')
    const header=el('div',null,'teRule teRuleHead')
    for(const text of ['启用','属性','设置值','错误级别'])header.append(el('span',text))
    wrapper.append(header)
    for(const key of keys){
      const row=el('div',null,'teRule')
      const existing=fields[key]
      const initial=regional && key==='lineSpacing'?{mode:'多倍行距',multiple:1.5}:defaults[key]??0
      const rule=existing || {enabled:false,value:structuredClone(initial),severity:'提示'}
      const toggle=el('input')
      toggle.type='checkbox'
      toggle.setAttribute('aria-label','启用'+labels[key])
      toggle.checked=rule.enabled
      const commit=()=>{fields[key]=rule;changed()}
      const control=property(key,rule.value,value=>{
        rule.value=value
        if(!toggle.checked){toggle.checked=rule.enabled=true;row.classList.remove('teOff')}
        commit()
      },regional)
      row.classList.toggle('teOff',!rule.enabled)
      toggle.onchange=()=>{
        rule.enabled=toggle.checked
        row.classList.toggle('teOff',!rule.enabled)
        commit()
      }
      const severity=choice(labels[key]+'错误级别',options.severity,rule.severity,value=>{rule.severity=value;commit()})
      row.append(toggle,el('span',labels[key]),control,severity)
      wrapper.append(row)
    }
    parent.append(wrapper)
  }
  function regionPanel(){
    const cfg=draft.regions
    panel.append(btn('添加区域规则',()=>{
      cfg.push({area:regions.areas.find(a=>!cfg.some(x=>x.area===a)) || regions.areas[0],scope:regions.scope[0],fields:{}})
      changed();render();panel.lastElementChild.scrollIntoView({block:'nearest'})
    },'secondary','plus'))
    if(!cfg.length)panel.append(el('p','可为页眉、页脚、封面等区域单独设置格式。','teFootnote'))
    cfg.forEach((region,i)=>{
      const group=el('section',null,'teRegion')
      const top=el('div',null,'teRow')
      top.append(choice('文档区域',regions.areas,region.area,v=>{region.area=v;changed()}),
        choice('作用范围',regions.scope,region.scope,v=>{region.scope=v;delete region.name;changed();render()}),
        btn('移除',()=>{cfg.splice(i,1);changed();render()},'link','trash'))
      group.append(top)
      if(region.scope==='具名局部规则'){
        const n=input('局部名称',region.name,v=>{region.name=v;changed()})
        n.required=true
        group.append(field('局部名称',n))
      }
      ruleRows(group,region.fields,Object.values(regions.fields),true)
      panel.append(group)
    })
  }
  function render(){
    const top=el('div',null,'teRow')
    top.append(el('h2',title(group)))
    const roles=groups[group]
    if(roles.length>1){
      const selector=choice('设置对象',roles.map(r=>[r,roleName(r)]),role,v=>{
        if(!validFields(panel)){selector.value=role;return}
        role=v
        render()
      })
      top.append(selector)
    }
    panel.replaceChildren(top)
    for(const n of nav.children)n.setAttribute('aria-pressed',n.dataset.group===group)
    if(role==='regions')regionPanel()
    else{
      const keys=Object.keys(catalog.fields[role] || catalog.fields.heading1)
      const groupRules=draft.rules[role] ||= {}
      const imported=template.wordImport?.templateStyles?.[role]
      if(imported?.sourceStyleName)panel.append(el('p','原件采用「'+imported.sourceStyleName+'」','teFootnote'))
      ruleRows(panel,groupRules,keys)
      panel.append(el('p','修改设置值会自动启用该项。取消勾选可沿用原稿格式。','teFootnote'))
    }
    renderSample()
  }
  for(const [i,g] of Object.keys(groups).entries()){
    const b=btn(title(g),()=>{
      if(!validFields(panel))return
      group=g
      role=g==='标题'?'heading1':groups[g][0]
      render()
      panel.scrollTop=0
      viewer.draw(g==='目录'?1:2)
    })
    b.prepend(el('small',String(i+1).padStart(2,'0')))
    b.dataset.group=g
    nav.append(b)
  }
  render()
  schedule(0)
  function valid(){
    if(!name.value.trim()){name.focus();note('请输入样式名称。',true);return false}
    return validFields(panel)
  }
  return {
    get id(){return template.id},get name(){return name.value},get dirty(){return dirty},get create(){return create},
    valid,async save(copy){
      const insert=create || copy
      let title=name.value.trim()
      if(insert && title===originalName)title+='（副本）'
      const payload={name:title,...draft}
      if(insert && template.imported)payload.sourceTemplateId=template.id
      if(!insert)payload.expectedRevision=template.revision
      let saved
      try{
        saved=await request(insert?STYLES:STYLES+'/'+template.id,payload,insert?'POST':'PUT')
      }catch(error){
        if(!insert && error.status===409)throw new Error('该样式已在其他窗口更新。当前修改已保留，可点「另存为副本」避免覆盖。')
        throw error
      }
      template.id=saved.id
      template.revision=saved.revision
      template.builtin=false
      template.imported=saved.imported
      name.value=originalName=saved.name
      dirty=create=false
      updateInfo()
      schedule(0)
    },
    async download(){await downloadWord(STYLES+'/'+template.id+'/export',draft,name.value+'-样式示例')},
    destroy(){disposed=true;++generation;clearTimeout(timer);controller?.abort();viewer.destroy()}
  }
}
