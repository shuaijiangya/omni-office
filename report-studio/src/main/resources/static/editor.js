import { $, el, btn, link, icon, request, note, guard, spinner, dialog, closeDialog, time,
  API, turnSender, shortcut, scopes, scopeValues } from './ui.js'

import { applyTypography } from './style-editor.js'
import { appendRevision, evidenceList, reviewItems } from './review.js'
import { regenerateDialog, sourcesDialog, qualityDialog } from './delivery.js'

let state, viewed, path, timer, busy = false, refresh, page = 'talk'
const running=()=>state.status==='running'
const writable=()=>!viewed && !running() && !state.pending
const version=v=>path+'/versions/'+v
const documentPath=doc=>doc.version?version(doc.version):doc.dirty?path+'/working/'+doc.revision:version(doc.currentVersion)
const sendTurn=turnSender()

function reviewExport(doc){
  const prefix=documentPath(doc)
  const options={review:()=>select('check'),pending:!viewed && !!state.pending}
  if(doc.sources?.length)options.sources=()=>sourcesDialog(prefix,doc.blocks,jump,{back:()=>reviewExport(doc)})
  return qualityDialog(prefix,options)
}
function regenerate(){
  if(!writable() || busy)return
  const current=state
  const original=$('instruction').value
  regenerateDialog(state.blocks,scopeValues($('editScope')),original,async values=>{
    if(state!==current || !writable() || busy)throw new Error('工作稿已更新，请重新选择章节。')
    await send('regenerate',values)
    scopes($('editScope'),state.blocks.filter(b=>b.level),values)
    if($('instruction').value===original && original.trim()===values.prompt)$('instruction').value=''
  })
}

export async function openDocument(id, onChange) {
  refresh=onChange
  path=API+'/'+encodeURIComponent(id)
  $('back').onclick=()=>location.assign('/')
  $('instruction').onkeydown=shortcut
  $('regenerate').onclick=guard(regenerate)
  $('revise').onsubmit=guard(async e=>{
    e.preventDefault()
    const original=$('instruction').value
    const prompt=original.trim()
    if (!prompt || busy || !writable()) return
    await send('chat',{prompt,agentMode:true,...scopeValues($('editScope'))})
    if($('instruction').value===original)$('instruction').value=''
  })
  for (const tab of document.querySelectorAll('[data-page]')) tab.onclick=()=>select(tab.dataset.page)
  $('paper').append(spinner())
  try {
    state=await request(path)
    render()
  } catch (error) {
    $('paper').replaceChildren(el('h2','无法打开报告'),el('p',error.message),link('返回工作台','/','secondary'))
    $('revise').hidden=true
    throw error
  }
}
function schedule() {
  clearTimeout(timer)
  if (!running()) return
  timer=setTimeout(async()=>{
    if (busy) return schedule()
    const current=state
    try {
      const data=await request(path)
      if (current!==state || busy) return
      state=data
      if (running()) {
        if (!state.blocks.length) progress()
        if (page==='talk') talk()
      } else {
        viewed=null
        page='talk'
        render()
        await refresh()
      }
    } catch(e) { note(e.message,true) }
    finally { schedule() }
  },document.hidden ? 4000 : 1200)
}
async function send(action, values={}) {
  if (busy) return
  busy=true
  const payload={expectedRevision:state.revision,...values}
  if (action!=='chat') payload.action=action
  if (action==='cancel') payload.jobId=state.jobId
  $('editor').setAttribute('aria-busy','true')
  try {
    state=await sendTurn(path+(action==='chat'?'/turns':'/actions'),payload)
    viewed=null
    page='talk'
    closeDialog()
    render()
    guard(refresh)()
  } finally { busy=false; $('editor').removeAttribute('aria-busy') }
}
function render() {
  const doc=viewed||state
  const label=viewed?doc.version:state.dirty?'工作稿':state.currentVersion
  document.title=doc.title+' · Omni Office'
  $('docName').textContent=doc.title
  $('version').textContent=[label,viewed?'历史版本 · 只读':running()?'处理中':state.pending?'修改待确认':doc.contentTemplate?.profile].filter(Boolean).join(' · ')
  const count=reviewItems(doc.review).length+(doc.dirty?0:doc.verification?.coverage?.filter(item=>item.gap).length||0)
  const reviewTab=document.querySelector('[data-page="check"]')
  reviewTab.classList.toggle('needsReview',count>0)
  reviewTab.title=count ? count+' 项需复核' : '核对'
  const actions=$('downloads')
  actions.replaceChildren()
  if (viewed) actions.append(btn('返回最新',()=>{viewed=null;render()},'link'))
  if (state.dirty && writable()) actions.append(btn('保存版本',()=>send('save'),'secondary'))
  if (doc.blocks.length) {
    const prefix=documentPath(doc)
    const preview=link('分页预览',prefix+'/preview.pdf','preview','eye')
    preview.target='_blank'
    preview.rel='noopener'
    actions.append(preview,btn('导出 Word',()=>reviewExport(doc),'primary','download'))
  }
  if (!doc.blocks.length) progress()
  else draw(doc)
  const scope=$('editScope')
  const previous=scope.querySelector('select')?scopeValues(scope):{targetId:state.lastTargetId}
  scopes(scope,state.blocks.filter(b=>b.level),previous)
  $('regenerate').hidden=!writable() || !state.contentTemplate || !state.blocks.length
  select(page)
  schedule()
}
function progress() {
  const box=el('div',null,'waiting')
  const img=el('img')
  img.src='/quill.svg'
  img.alt=''
  const title=el('h2',running()?'正在编写'+state.title:state.status==='failed'?'初稿未完成':'已停止生成')
  box.append(img,title)
  if (running()) {
    const line=el('div','离开此页后仍会继续，可在最近报告中查看。','muted')
    box.append(line)
    for (const [i,section] of (state.outline?.sections||[]).entries()) {
      const done=i<state.completedChapters
      const item=el('div',section.title,done?'chapter complete':'chapter')
      item.prepend(done?icon('check'):i===state.completedChapters?spinner():el('i','○'))
      box.append(item)
    }
    if (state.outline && state.completedChapters===state.outline.sections.length)
      box.append(el('small','正在核对正文并生成 Word…'))
  } else box.append(el('p',state.error || '没有写入未完成的内容。'),btn('重试本轮',()=>send('retry'),'primary'))
  $('paper').replaceChildren(box)
}
function manual(node,b,row,column) {
  if (!writable() || b.locked || b.level) return
  node.tabIndex=0
  node.title='点击修改'
  node.onclick=()=>{
    const cell=row!==undefined
    const body=dialog(cell?'修改单元格 · 第 '+(row+1)+' 行第 '+(column+1)+' 列':'修改段落')
    const area=el('textarea')
    area.rows=6
    area.value=node.textContent
    area.maxLength=cell?1500:4000
    const confirm=btn('保存到工作稿',()=>send('manual',{id:b.id,row,column,text:area.value}),'primary done')
    body.append(area)
    if(state.sources?.length){
      const trace=btn('查看资料依据',()=>sourcesDialog(documentPath(state),state.blocks,jump,{item:{id:b.id,row,column}}),'link','search')
      area.oninput=()=>{trace.disabled=area.value!==node.textContent}
      body.append(trace)
    }
    body.append(confirm)
    area.focus()
  }
  node.onkeydown=e=>{if(e.key==='Enter')node.click()}
}
function draw(doc) {
  const paper=$('paper')
  paper.replaceChildren(el('div','OMNI OFFICE     /     '+(doc.version||doc.currentVersion||'工作稿'),'folio'),el('h1',doc.title))
  for (const block of doc.blocks) {
    const type=block.locked?null:doc.contentTemplate?.typography
    let node
    if (block.rows) {
      node=el('div',null,'tableWrap')
      const table=el('table')
      node.append(table)
      for (const [r,row] of block.rows.entries()) {
        const tr=table.insertRow()
        for (const [c,value] of row.entries()) {
          const cell=el(r?'td':'th',value)
          applyTypography(cell,r?type?.tableBody:type?.tableHeader)
          manual(cell,block,r,c)
          tr.append(cell)
        }
      }
    } else {
      const prefix=block.number ? block.number+' ' : ''
      node=el(block.level?'h'+Math.min(6,block.level+1):'p',prefix+block.text)
      applyTypography(node,block.level?type?.['heading'+block.level]:type?.body)
      manual(node,block)
    }
    node.id='block-'+block.id
    paper.append(node)
  }
  if (writable()) paper.append(el('div','点击段落或单元格可修改内容。请用分页预览检查最终版式。','footnote'))
}
function jump(item) {
  const block=$('block-'+item.id)
  const target=block?.querySelector('table')?.rows[item.row]?.cells[item.column]||block
  if (!target) return
  target.scrollIntoView({block:'center',behavior:'smooth'})
  target.classList.add('flash')
  setTimeout(()=>target.classList.remove('flash'),2400)
}
function select(key) {
  if (!state) return
  page=key
  for(const tab of document.querySelectorAll('[data-page]')) tab.setAttribute('aria-pressed',tab.dataset.page===key)
  $('revise').hidden=page!=='talk'||!writable()
  $('panel').scrollTop=0
  if(page==='talk') talk()
  if(page==='versions') versions()
  if(page==='check') checks(viewed||state)
}
const capabilityNames={
  inspect_template:'读取双模板',read_section:'读取章节',read_table:'读取样表',search_material:'检索参考资料',
  write_section:'撰写章节',fill_table:'填充表格',edit_section:'修改章节',delete_content:'删除内容',
  apply_style_template:'应用样式模板',compare_versions:'比较版本',validate_document:'校验文档',render_preview:'渲染预览',
  export_docx:'导出并回读候选稿',submit_review:'独立审查',review_scope:'核对增删范围',repair_text:'自动修复'
}
function stepLabel(step) {
  const role={author:'主编',reviewer:'审查',repair:'修复'}[step.agent]
  return [role,capabilityNames[step.tool]||step.tool,step.section?'第 '+step.section+' 节':''].filter(Boolean).join(' · ')
}
function reviewDetails(turn){
  const review=turn.independentReview
  const box=el('details',null,'steps')
  const rounds=review.rounds||[]
  box.append(el('summary',(review.approved?'独立审查通过':'需复核')+' · '+rounds.length+' 轮 · 修复 '+review.repairs+' 处'))
  for(const check of review.scopeReviews||[])box.append(el("p","范围审查　"+check.note))
  for(const round of rounds){
    box.append(el('p','第 '+round.round+' 轮核对 '+round.checkedFields+' 处内容，发现 '+round.issues+' 项问题。'))
    for(const issue of round.findings||[]){
      box.append(el('p',issue.problem+'　'+issue.fix))
      if(issue.basis)box.append(el('small','原文依据　'+issue.basis))
      const patch=review.corrections?.find(c=>c.round===round.round && c.ref===issue.ref)
      if(patch)box.append(el('small',patch.section+'　'+patch.before+' → '+patch.after))
    }
  }
  return box
}
function steps(list,active=false) {
  const wrap=el(active?'div':'details',null,'steps')
  if (!active) wrap.append(el('summary','执行记录 · '+list.length+' 步'))
  for (const step of list) {
    const row=el('div',null,'step')
    const text=el('div')
    text.append(el('strong',stepLabel(step)))
    if (step.summary) text.append(el('small',step.summary))
    row.append(step.phase==='STARTED'?spinner():icon(step.phase==='SUCCEEDED'?'check':'alert'),text)
    wrap.append(row)
  }
  return wrap
}
function changes(items,open=false) {
  const detail=el('details',null,'changes')
  detail.open=open
  detail.append(el('summary',items.length+' 处改动'))
  for (const change of items) {
    const part=el('div',null,'diff')
    part.append(el('strong',change.kind))
    if (change.before) part.append(el('del',change.before))
    if (change.after) part.append(el('ins',change.after))
    detail.append(part)
  }
  return detail
}
function talk() {
  const panel=$('panel')
  panel.replaceChildren()
  if (viewed) {
    panel.append(el('h3',viewed.version+' · 历史版本'),el('p',viewed.summary),btn('返回最新',()=>{viewed=null;render()},'link'))
    return
  }
  for (const turn of state.turns) {
    const item=el('section',null,'turn')
    item.append(el('p',turn.prompt,'question'))
    if (turn.answer) {
      const label=el('div',turn.runtime||'Omni Office','agentName')
      label.prepend(icon('spark'))
      if(turn.version) label.append(el('small',turn.version))
      item.append(label,el('p',turn.answer))
      if(turn.model)item.append(el('small',turn.model,'turnModel'))
      const plan=turn.agents?.find(a=>a.role==='author')?.plan
      if(plan?.length){
        const tasks=el('details',null,'steps')
        tasks.append(el('summary','本轮计划 · '+plan.length+' 项'))
        plan.forEach((task,i)=>tasks.append(el('p',(i+1)+'. '+task)))
        item.append(tasks)
      }
      if(turn.independentReview)item.append(reviewDetails(turn))
      if(turn.steps?.length) item.append(steps(turn.steps))
      if(turn.changes?.length) item.append(changes(turn.changes))
      if(turn.version && turn.version===state.verification?.version && !state.dirty)
        item.append(btn('查看导出核对',()=>select('check'),'link','verify'))
    }
    panel.append(item)
  }
  if (running()) {
    const label=el('h3',state.activeSteps?.length?stepLabel(state.activeSteps.at(-1)):'正在处理','agentName')
    label.prepend(spinner())
    panel.append(label,steps(state.activeSteps||[],true),btn('停止本轮',()=>send('cancel'),'link'))
  }
  if (['failed','cancelled'].includes(state.status)) panel.append(btn('重试本轮',()=>send('retry'),'secondary'))
  if (state.pending) {
    const p=state.pending
    const box=el('section',null,'proposal')
    const tools=el('div',null,'actions')
    tools.append(btn('放弃',()=>send('discard',{proposalId:p.id}),'secondary'),
      btn('确认并生成版本',()=>send('apply',{proposalId:p.id}),'primary','check'))
    box.append(el('strong',p.risks.join(' · ')),changes(p.changes,true),tools)
    panel.append(box)
    panel.scrollTop=box.offsetTop-panel.offsetTop-10
  } else panel.scrollTop=panel.scrollHeight
}
function versions() {
  const panel=$('panel')
  panel.replaceChildren(el('h3','版本记录 · '+state.versions.length))
  for (const v of [...state.versions].reverse()) {
    const card=el('div',null,'record')
    const header=el('div',null,'panelHead')
    header.append(el('strong',v.version+(state.currentVersion===v.version?' · 当前版本':'')),el('small',time(v.at)))
    const row=el('div',null,'actions')
    row.append(btn('查看',async()=>{
      viewed=await request(version(v.version))
      render()
      $('canvas').scrollTop=0
    },'link'),btn('导出 Word',()=>qualityDialog(version(v.version)),'link'))
    if(!running() && !state.pending && (state.dirty || v.version!==state.currentVersion))
      row.append(btn('恢复此版',()=>send('restore',{version:v.version}),'link'))
    card.append(header,el('p',v.summary),row)
    panel.append(card)
  }
}
function prepareRevision(suggestion,item){
  if(!writable() || busy)return
  const input=$('instruction')
  const next=appendRevision(input.value,suggestion,input.maxLength)
  let differentScope=false
  if(item?.id){
    const path=[]
    for(const block of state.blocks){
      if(block.level){
        while(path.length && path.at(-1).level>=block.level)path.pop()
        path.push(block)
      }
      if(block.id===item.id)break
    }
    const scope=$('editScope').querySelector('select')
    if(scope && path.length && !input.value.trim() && !scope.value){
      scope.value=path.at(-1).id
      scope.onchange()
    }
    differentScope=scope?.value && !path.some(h=>h.id===scope.value)
  }
  input.value=next
  select('talk')
  input.focus()
  input.setSelectionRange(next.length,next.length)
  if(differentScope)note('已保留原选择。问题所在章节不在修改范围内，请调整范围后发送。',true)
  else note('已带入修改要求，请核对范围和内容后发送。')
}
function checks(doc) {
  const panel=$('panel')
  panel.replaceChildren()
  const check=doc.verification
  if(doc.blocks.length){
    const actions=el('div',null,'reviewActions')
    actions.append(btn('导出前检查',()=>reviewExport(doc),'secondary','verify'))
    if(doc.sources?.length)actions.append(btn('资料溯源',()=>sourcesDialog(documentPath(doc),doc.blocks,jump),'secondary','search'))
    panel.append(actions)
  }
  if(!check || doc.dirty) panel.append(el('p',doc.dirty?'保存工作稿后会重新检查排版。':'当前是原稿或尚未完成导出。','muted'))
  else {
    const result=el('section',null,'record validation')
    const title=el('h3',check.version+' · Word 回读完成')
    title.prepend(icon('verify'))
    result.append(title,el('p',check.pages+' 页  ·  '+check.chapters+' 章  ·  '+check.tables+' 张表  ·  '+check.splitTables+' 张跨页表'),
      el('small','已核对原生样式、正文和表格。不同阅读器的分页可能有差异。'))
    for (const msg of check.warnings||[]) result.append(el('p',msg,'warning'))
    panel.append(result)
    const revise=writable()?prepareRevision:null
    if (check.coverage?.length) {
      panel.append(evidenceList(check.coverage,doc.blocks,{jump,revise}))
    } else if (doc.contentTemplate?.mode==='generate' && state.versions.length>1) {
      const baseline=state.versions[0].version
      const slot=el('div')
      const compare=btn('对照初稿引文',async()=>{
        compare.disabled=true
        try{
          const original=await request(version(baseline))
          if(!panel.contains(slot))return
          const items=original.verification?.coverage
          slot.replaceChildren(items?.length?evidenceList(items,doc.blocks,{jump,revise,baseline,originalBlocks:original.blocks}):el('p','初稿未保存逐项引文。','muted'))
        }finally{compare.disabled=false}
      },'secondary','verify')
      slot.append(compare)
      panel.append(slot)
    }
  }
  if(doc.sources?.length) {
    panel.append(el('h3','参考资料'))
    for (const src of doc.sources) panel.append(el('p',src.name+(src.truncated?'（节选）':''),'muted'))
  }
  const concerns=reviewItems(doc.review)
  if (concerns.length) panel.append(el('h3','需要复核 · '+concerns.length,'warning'))
  const positions=new Map()
  let paragraph=0,table=0
  for(const block of doc.blocks){
    if(block.level)paragraph=table=0
    const label=block.level?'':block.rows?'第 '+(++table)+' 张表':'第 '+(++paragraph)+' 段'
    positions.set(block.id,{block,label})
  }
  for(const item of concerns){
    const card=el('section',null,'record')
    const text=item.text||item.message||'请复核此处'
    const cell=item.row!=null?'第 '+(item.row+1)+' 行第 '+(item.column+1)+' 列':''
    const {block,label}=positions.get(item.id)||{}
    const location=[item.section,label,cell].filter(Boolean).join(' · ')
    card.append(el('small',[item.category,location].filter(Boolean).join(' · ')),
      block?btn(text,()=>jump(item),'evidence'):el('p',text))
    if(writable() && block && !block.locked && !block.level){
      // Avoid supplying an unverified source name as a fact in the next user turn.
      const problem=item.kind==='claims'?'数据来源与结论依据':item.kind==='pending'?'待确认内容':'问题「'+text+'」'
      const suggestion='请核对并修订'+(location?'「'+location+'」中的':'')+problem+'。依据原始资料修订，证据不足时保留待确认标记。'
      card.append(btn('带入修订',()=>prepareRevision(suggestion,item),'link toRevision','edit'))
    }
    panel.append(card)
  }
}
