import {el,btn} from './ui.js'
import {buttonGroup,input,choice,field,colorControl,colorName,validFields} from './template-tools.js'

const props={eastAsia:'中文字体',latin:'西文字体',sizePt:'字号',color:'文字颜色',bold:'加粗',italic:'斜体',
  alignment:'对齐方式',leftIndentChars:'左侧（字符）',rightIndentChars:'右侧（字符）',specialIndent:'特殊缩进',
  spaceBeforePt:'段前（磅）',spaceAfterPt:'段后（磅）',lineSpacing:'行距',keepNext:'与下段同页',keepLines:'段中不分页',
  widowControl:'孤行控制',pageBreakBefore:'段前分页'}
const columns={eastAsia:'font_east_asia',latin:'font_latin',sizePt:'size_pt',color:'color',bold:'bold',italic:'italic',
  alignment:'alignment',spaceBeforePt:'before_pt',spaceAfterPt:'after_pt',leftIndentChars:'left_indent_chars',
  rightIndentChars:'right_indent_chars',pageBreakBefore:'page_break_before',keepNext:'keep_next',keepLines:'keep_lines',widowControl:'widow_control'}
const binaryKeys=['bold','italic','keepNext','keepLines','widowControl','pageBreakBefore']
const alignments=[['left','左对齐'],['center','居中'],['right','右对齐'],['both','两端对齐'],['distribute','分散对齐']]
const spacingTypes=[['auto','多倍行距'],['single','单倍行距'],['oneHalf','1.5 倍'],['double','双倍行距'],['exact','固定值'],['atLeast','最小值']]
const fixed={single:1,oneHalf:1.5,double:2}
const common=(rows,key)=>rows.every(r=>r?.[key]===rows[0]?.[key])?rows[0]?.[key]:undefined

function paragraph(row){
  const extra=typeof row.extra_properties==='string'?JSON.parse(row.extra_properties):row.extra_properties
  const p=extra?.pPr || {}
  const indent=p.ind?.attributes || {}
  const result={...row}
  for(const key of binaryKeys.slice(2)){
    if(p[key])result[columns[key]]=!['0','off','false'].includes(p[key].attributes?.['w:val'])
  }
  for(const [key,phys,logic] of [['left_indent_chars','left','start'],['right_indent_chars','right','end']]){
    const chars=indent['w:'+logic+'Chars']??indent['w:'+phys+'Chars']
    if(chars!=null)result[key]=Number(chars)/100
  }
  for(const mode of ['firstLine','hanging']){
    if(indent['w:'+mode+'Chars']!=null){
      result.indent_chars=Number(indent['w:'+mode+'Chars'])/100
      result.indent_mode=result.indent_chars?mode:'none'
    }
  }
  return result
}

export function paragraphEditor({row,recognition,options,doc,patch,changed,reset}){
  const box=el('div',null,'teProperties')
  const rows=(row.query.table?recognition.cellText:recognition.paragraphs).map(paragraph)
  const runs=recognition.runs?.length?recognition.runs:rows
  const overrides=rows.map(r=>doc.paragraphStyles.byAnchor[r.paragraph_anchor || row.key] || {})
  const initial={}
  for(const [key,column] of Object.entries(columns)){
    const font=['eastAsia','latin','sizePt','color','bold','italic'].includes(key)
    const value=common(overrides,key)??common(font?runs:rows,column)
    if(value!=null)initial[key]=binaryKeys.includes(key)?!!value:value
  }
  const lineRule=common(rows,'line_rule')
  const mode=common(rows,'indent_mode')
  const first=overrides[0] || {}
  const consistent=k=>overrides.every(v=>JSON.stringify(v[k])===JSON.stringify(first[k]))
  initial.lineSpacing=consistent('lineSpacing') && first.lineSpacing || {
    rule:({multiple:'auto',at_least:'atLeast'})[lineRule] || lineRule,value:common(rows,'line_value')}
  initial.specialIndent=consistent('specialIndent') && first.specialIndent || {mode,chars:common(rows,'indent_chars')}
  const value=k=>Object.hasOwn(patch,k)?patch[k]:initial[k]
  function set(k,v){
    if(JSON.stringify(initial[k])===JSON.stringify(v))delete patch[k]
    else patch[k]=v
    changed()
  }
  const form=el('div',null,'teFields')
  let tab='font'
  const tabs=buttonGroup([['font','字体'],['layout','段落'],['pages','分页']],tab,id=>{
    if(!validFields(form))return false
    tab=id
    paint()
  })
  function add(k,widget,wide=false){
    const item=field(props[k],widget,wide)
    if(overrides.some(o=>Object.hasOwn(o,k))){
      const restore=btn('恢复',e=>{e.preventDefault();set(k,null);paint()},'teRestore')
      restore.title='恢复原文的'+props[k]
      item.firstElementChild.append(restore)
    }
    form.append(item)
  }
  function pick(k,values){
    return choice(props[k],[['','沿用原文'],...values],value(k)??'',v=>set(k,v===''?null:v))
  }
  function number(k,min=0,max=1584){
    const n=input(props[k],value(k),v=>set(k,v),'number',min,max)
    n.placeholder='沿用原文'
    add(k,n)
  }
  function composite(k){
    const isLine=k==='lineSpacing'
    const current=value(k) || {}
    let selected=isLine?current.rule:current.mode
    if(selected==='auto')selected=Object.keys(fixed).find(key=>fixed[key]===current.value) || 'auto'
    const values=isLine?spacingTypes:[['none','无'],['firstLine','首行缩进'],['hanging','悬挂缩进']]
    const wrap=el('div',null,'tePair')
    wrap.append(choice(props[k],[['','沿用原文'],...values],selected??'',v=>{
      if(!v)set(k,null)
      else if(isLine)set(k,{rule:fixed[v]?'auto':v,value:fixed[v] || (v==='auto'?1.25:20)})
      else set(k,v==='none'?{mode:v}:{mode:v,chars:2})
      paint()
    }))
    if(selected && selected!=='none' && !fixed[selected]){
      const prop=isLine?'value':'chars'
      const unit=isLine?(selected==='auto'?'倍':'磅'):'字符'
      const n=input(props[k]+'数值（'+unit+'）',current[prop],v=>set(k,{...current,[prop]:v}),
        'number',isLine?.05:.01,isLine?(selected==='auto'?132:1584):100)
      n.required=true
      wrap.append(n,el('small',unit))
    }
    add(k,wrap,true)
  }
  function paint(){
    form.replaceChildren()
    if(tab==='font'){
      for(const k of ['eastAsia','latin'])add(k,pick(k,options[k]))
      const sizes=Object.entries(options.namedSizesPt).map(([key,pt])=>[pt,key+' · '+pt+' 磅'])
      const custom=options.numericSizesPt.filter(v=>!Object.values(options.namedSizesPt).includes(v)).map(v=>[v,v+' 磅'])
      add('sizePt',pick('sizePt',[...sizes,...custom]))
      add('color',colorControl('文字颜色',value('color'),v=>set('color',v),true))
      for(const k of binaryKeys.slice(0,2))add(k,pick(k,[[true,'开启'],[false,'关闭']]))
    }else if(tab==='layout'){
      add('alignment',pick('alignment',alignments),true)
      number('leftIndentChars',-100,100)
      number('rightIndentChars',-100,100)
      composite('specialIndent')
      number('spaceBeforePt')
      number('spaceAfterPt')
      composite('lineSpacing')
    }else{
      for(const k of binaryKeys.slice(2))add(k,pick(k,[[true,'开启'],[false,'关闭']]))
    }
  }
  paint()
  const evidence=el('details',null,'teSource')
  evidence.append(el('summary','查看识别样式与文字片段'))
  for(const r of runs){
    const format=el('small',[r.named_style_id || r.paragraph_style_id,r.font_east_asia,r.font_latin,r.size_pt && r.size_pt+' 磅'].filter(Boolean).join(' · '))
    if(r.color){
      const chip=el('i',null,'teInk')
      chip.style.backgroundColor=r.color==='auto'?'#000000':r.color
      format.append(chip,colorName(r.color))
    }
    evidence.append(el('p',r.text_value || r.plain_text || '空段落'),format)
  }
  box.append(tabs,form,evidence)
  if(overrides.some(o=>Object.keys(o).length))box.append(btn('恢复原文样式',reset,'link'))
  return box
}
