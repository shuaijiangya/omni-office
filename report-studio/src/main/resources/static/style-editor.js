import { el } from './ui.js'

const alignments={'左对齐':'left','右对齐':'right','居中':'center','居中对齐':'center','两端对齐':'justify'}
export function enabled(rules) {
  const active={}
  for(const [role,fields] of Object.entries(rules)){
    const group={}
    for(const [key,field] of Object.entries(fields))if(field.enabled)group[key]=field.value
    active[role]=group
  }
  return active
}

export function applyTypography(node,style,mini=false) {
  if(!style)return
  if(style.bold!==undefined)node.style.fontWeight=style.bold?'700':'400'
  if(style.color)node.style.color=style.color
  if(style.alignment)node.style.textAlign=alignments[style.alignment] || (style.alignment==='both'?'justify':style.alignment)
  if(style.sizePt)node.style.fontSize=Math.max(9,Math.min(mini?14:48,style.sizePt*(mini?0.79:4/3)))+'px'
  if(!mini){
    if(style.italic!==undefined)node.style.fontStyle=style.italic?'italic':'normal'
    if(style.spaceBeforePt!==undefined)node.style.marginTop=style.spaceBeforePt+'pt'
    if(style.spaceAfterPt!==undefined)node.style.marginBottom=style.spaceAfterPt+'pt'
    if(style.lineSpacing?.rule){
      const {rule,value}=style.lineSpacing
      node.style.lineHeight=rule==='auto'?String(value):value+'pt'
    }
    if(style.leftIndentChars!==undefined)node.style.paddingLeft=style.leftIndentChars+'em'
    if(style.specialIndent){
      const {mode,chars=0}=style.specialIndent
      node.style.textIndent=(mode==='hanging'?-chars:chars)+'em'
    }
  }
  const fonts=[style.latin,style.eastAsia].filter(Boolean)
  if(fonts.length)node.style.fontFamily=fonts.map(font=>JSON.stringify(font)).join(',')+', serif'
}

export function samplePage(values,sizes,mini=false,role='heading1') {
  const sample=el('div',null,'samplePage'+(mini?' mini':''))
  const text=(tag,value,key)=>{
    const node=el(tag,value)
    const style=values?.[key] || {}
    applyTypography(node,{...style,sizePt:sizes[style.size] || Number(style.size)},mini)
    return node
  }
  const heading=role.startsWith('heading')?role:'heading1'
  sample.append(text('b',mini?'1  项目概述':heading.slice(7)+' 级标题'+' · 项目概述',heading))
  if(mini){
    sample.append(text('p','目标与范围','body'),el('i'),el('i'),el('i'))
  }else{
    sample.append(text('p','本系统支持会议室预约和取消。提交预约时，系统会检查所选时段是否可用。','body'))
    const table=el('table')
    for(const [key,values] of [['tableHeader',['操作','输入','输出']],['tableBody',['提交预约','时段、会议室','预约编号']]]){
      const row=el('tr')
      for(const value of values)row.append(text('td',value,key))
      table.append(row)
    }
    sample.append(table)
  }
  return sample
}
