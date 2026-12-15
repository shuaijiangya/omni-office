import {$,el,btn,link,icon,dialog,closeDialog,request,spinner,scopes,scopeValues} from './ui.js'

function footer(...buttons){
  const row=el('div',null,'resourceFooter deliveryFooter')
  row.append(...buttons)
  return row
}

export function regenerateDialog(blocks,selection,instruction,submit){
  const body=dialog('重新生成章节')
  const box=el('section',null,'delivery regeneration')
  body.append(box)
  const picker=el('div',null,'scope')
  scopes(picker,blocks.filter(b=>b.level),selection)
  const status=el('p',null,'regenerateSummary')
  const option=el('label',null,'onlyTables')
  const tableOnly=el('input')
  tableOnly.type='checkbox'
  tableOnly.setAttribute('aria-label','只生成表格')
  option.append(tableOnly,el('span','只生成表格，移除本章可编辑的说明段落'))
  const area=el('textarea')
  area.setAttribute('aria-label','重新生成要求')
  area.value=instruction
  area.rows=4
  area.maxLength=6000
  area.placeholder='可选。例如，重新组织本章，按原表头列出成功和失败时的返回值。'
  const button=btn('生成章节提案',async()=>{
    const selected=scopeValues(picker)
    if(!selected.targetId || button.disabled)return
    button.disabled=true
    try{await submit({...selected,prompt:area.value.trim(),...(tableOnly.checked?{tableOnly:true}:{})})}
    finally{button.disabled=false}
  },'primary','spark')
  const target=picker.querySelector('select')
  target.options[0].text='请选择一个章节'
  const change=target.onchange
  const sync=()=>{
    change()
    const index=blocks.findIndex(b=>b.level && b.id===target.value)
    tableOnly.checked=false
    option.hidden=true
    button.disabled=index<0
    if(index<0){status.textContent='先选择章节。只读参考章不会被改写。';return}
    const group=[]
    for(let i=index+1;i<blocks.length;i++){
      if(blocks[i].level<=blocks[index].level)break
      group.push(blocks[i])
    }
    const children=group.filter(b=>b.level).length
    const manual=group.some(b=>b.manual)
    const tables=group.filter(b=>b.rows && !b.locked).length
    option.hidden=children>0 || tables===0
    status.textContent='所选章节'+(children?'及 '+children+' 个子章节':'')+'，当前含 '+tables+' 张可编辑表格。'+
      (manual?'包含手工修改，请在确认前核对差异。':'')+'其他章节、标题及受保护内容将保留。'
  }
  target.onchange=sync
  sync()
  box.append(el('p','按创建报告时的模板和资料重新撰写，确认差异后才保存新版本。','muted'),
    picker,status,option,el('h3','重新生成要求'),area,footer(btn('取消',closeDialog,'secondary'),button))
  if(button.disabled)target.focus()
  else area.focus()
}

async function loadPanel(title,endpoint,message,retry){
  const body=dialog(title)
  const box=el('section',null,'delivery')
  const waiting=el('div',message,'planWaiting')
  waiting.prepend(spinner())
  box.append(waiting)
  body.append(box)
  const active=()=>body.contains(box) && $('modal').open
  try{
    const data=await request(endpoint)
    if(!active())return
    box.replaceChildren()
    return {box,data}
  }catch(e){
    if(!active())return
    const detail=e.status===409?'工作稿已更新，请关闭窗口并刷新报告后重试。':e.message
    box.replaceChildren(el('p',detail,'planNotice'),btn('关闭',closeDialog,'secondary'))
    if(e.status!==409)box.append(btn('重新检查',retry,'link'))
  }
}

const statusText={pass:'通过',info:'提示',review:'需复核',blocked:'未通过'}
export async function qualityDialog(prefix,actions={}){
  const loaded=await loadPanel('导出前质量检查',prefix+'/quality','正在回读 Word 并检查分页…',()=>qualityDialog(prefix,actions))
  if(!loaded)return
  const {box,data}=loaded
  const blocked=data.status==='blocked' || !['review','ready'].includes(data.status)
  const count=data.checks.filter(c=>c.status==='review').length
  const title=el('div',null,'qualityTitle')
  title.dataset.status=data.status
  title.append(icon(blocked?'alert':'verify'),el('strong',blocked?'暂时无法导出':count?count+' 项需复核':'文件可导出'),
    el('small',data.version))
  box.append(title)
  if(actions.pending)box.append(el('p','本次下载包含已保存的内容，待确认的提案尚未写入。','planNotice'))
  for(const check of data.checks){
    const item=el('section',null,'qualityItem')
    const details=el('div')
    details.append(el('strong',check.name),el('p',check.detail))
    const badge=el('span',statusText[check.status],'qualityStatus')
    badge.dataset.status=check.status
    if(check.key==='layout' && data.warnings?.length>1){
      const list=el('details')
      list.append(el('summary','其余排版提示'))
      for(const warning of data.warnings.slice(1))list.append(el('p',warning))
      details.append(list)
    }
    if(check.key==='sources' && actions.sources)details.append(btn('查看资料溯源',actions.sources,'link'))
    item.append(details,badge)
    box.append(item)
  }
  if(!blocked)box.append(el('p','清单核对文件和文字位置，数据、结论及引文含义仍需人工确认。','muted'))
  const tools=footer(btn(actions.review?'返回核对':'关闭',()=>{closeDialog();actions.review?.()},'secondary'))
  if(!blocked){
    const preview=link('分页预览',prefix+'/preview.pdf','link','eye')
    preview.target='_blank'
    preview.rel='noopener'
    const download=link(count?'下载审阅稿':'下载 Word',prefix+'/document.docx','primary','download')
    tools.append(preview,download)
  }
  box.append(tools)
}

function locate(info={}){
  const labels=[]
  if(info.page)labels.push('第 '+info.page+' 页')
  if(info.sheet)labels.push('工作表 '+info.sheet)
  if(info.row)labels.push('第 '+info.row+' 行')
  if(!labels.length && info.block)labels.push('第 '+info.block+' 个内容块')
  return labels.join(' · ')
}

function highlighted(source,start,end){
  const text=el('pre',null,'sourceExcerpt')
  if(start>=0){
    const mark=el('mark',source.slice(start,end))
    text.append(document.createTextNode(source.slice(0,start)),mark,document.createTextNode(source.slice(end)))
  }else text.textContent=source
  return text
}

export async function sourcesDialog(prefix,blocks,jump,options={}){
  const loaded=await loadPanel('资料原文溯源',prefix+'/sources','正在读取报告创建时的摘录…',()=>sourcesDialog(prefix,blocks,jump,options))
  if(!loaded)return
  const {box,data}=loaded
  const names=new Map()
  let section=''
  for(const b of blocks){
    if(b.level)section=[b.number,b.text].filter(Boolean).join(' ')
    names.set(b.id,section)
  }
  const matches=options.item?data.links.filter(l=>l.id===options.item.id && l.row===options.item.row && l.column===options.item.column):data.links
  box.append(el('p',data.sources.length+' 份资料 · '+matches.length+' 处关联。模型建议的关联仅供核对，点击上下文可查看生成时的摘录。','muted'))
  if(options.item && !matches.length)box.append(el('p','该位置没有已定位的引文，可在下方检索原文。','planNotice'))
  const search=el('input',null,'search')
  search.type='search'
  search.placeholder='搜索文件名、原文或报告片段'
  search.setAttribute('aria-label','搜索资料原文')
  const list=el('div')
  const render=()=>{
    const query=(search.value||'').trim()
    list.replaceChildren()
    for(const source of data.sources){
      const links=matches.filter(l=>l.source===source.ref)
      const whole=source.name.includes(query)
      const visible=links.filter(l=>whole || l.quote.includes(query) || l.text.includes(query))
      const index=query?source.excerpt.indexOf(query):-1
      if(query && !whole && !visible.length && index<0)continue
      const group=el('section',null,'sourceGroup')
      group.append(el('h3',source.ref+' · '+source.name))
      const tags=[source.truncated?'仅节选':'已读取',source.simulated?'模拟资料':'',source.excerpt.length+' 字',visible.length+' 处关联']
      group.append(el('small',tags.filter(Boolean).join(' · ')))
      const snapshot=el('details',null,'sourceSnapshot')
      const label=el('summary','查看冻结摘录与文件摘要')
      const content=highlighted(source.excerpt,index,index+query.length)
      const pos=source.locations?.find(loc=>loc.start<=index && index<loc.end)
      snapshot.append(label,el('small','原件 SHA-256 · '+source.sha256),el('small',locate(pos)),content)
      snapshot.open=index>=0 || !visible.length
      group.append(snapshot)
      for(const hit of visible){
        const card=el('article',null,'sourceMatch')
        const cell=hit.row!=null
        const where=[names.get(hit.id),cell?'第 '+(hit.row+1)+' 行第 '+(hit.column+1)+' 列':''].filter(Boolean)
        card.append(el('small',where.join(' · ')),el('p',hit.fragment||hit.text,'sourceTarget'))
        const title=[hit.kind==='literal'?'相同文字':'关联原文',locate(hit.location)].filter(Boolean)
        card.append(el('small',title.join(' · ')),el('blockquote',hit.quote))
        const tools=el('div',null,'sourceActions')
        const context=el('div')
        const toggle=btn('查看上下文',()=>{
          if(context.firstElementChild){context.replaceChildren();toggle.textContent='查看上下文';return}
          const excerpt=highlighted(source.excerpt,hit.start,hit.end)
          context.append(excerpt)
          toggle.textContent='收起上下文'
          excerpt.querySelector('mark')?.scrollIntoView({block:'nearest'})
        },'link')
        tools.append(toggle,btn(cell?'定位单元格':'定位段落',()=>{closeDialog();jump(hit)},'link','right'))
        card.append(tools,context)
        group.append(card)
      }
      list.append(group)
      if(index>=0)content.scrollTop=Math.max(0,(content.querySelector('mark')?.offsetTop||0)-content.offsetTop-36)
    }
    if(!list.firstElementChild)list.append(el('p',query?'没有匹配的原文或报告片段。':'本报告没有附加参考资料。','muted'))
  }
  search.oninput=render
  box.append(search,list,footer(btn(options.back?'返回质量检查':'关闭',options.back||closeDialog,'secondary')))
  render()
}
