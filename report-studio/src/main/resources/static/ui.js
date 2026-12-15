const shapes = {
  settings:'M3 6h3m4 0h11M3 12h11m4 0h3M3 18h5m4 0h9M6 6a2 2 0 1 0 4 0 2 2 0 1 0-4 0M14 12a2 2 0 1 0 4 0 2 2 0 1 0-4 0M8 18a2 2 0 1 0 4 0 2 2 0 1 0-4 0',
  type:'M3 18 9 4l6 14M5.1 13h7.8M16 11c1-1.5 6-2 6 1v6m0-5c-8-1-8 7-2 5l2-1',
  trash:'M3 6h18M9 6V3h6v3M5 6l1 14q0 1 2 1h8q2 0 2-1l1-14M10 10v7m4-7v7',
  list:'M8 5h13M8 12h13M8 19h13M3 5h.3M3 12h.3M3 19h.3',
  copy:'M9 10q0-2 2-2h8q2 0 2 2v10q0 2-2 2h-8q-2 0-2-2ZM5 16q-2 0-2-2V4q0-2 2-2h8q2 0 2 2',
  arrow:'M4 12h16m-7-7 7 7-7 7',
  sidebar:'M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2ZM9 4v16',
  new:'M19 13v5a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3V8a3 3 0 0 1 3-3h6m-3 10 1-4 8.5-8.5a2.12 2.12 0 0 1 3 3L13 14Z',
  edit:'M15 5l4 4M4 20l1-5L17 3a2 2 0 0 1 3 0l1 1a2 2 0 0 1 0 3L9 19Z',
  search:'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0Zm-2 5.5 5 5',
  grid:'M4 3h5q1 0 1 1v5q0 1-1 1H4q-1 0-1-1V4q0-1 1-1Zm10 0h6q1 0 1 1v5q0 1-1 1h-5q-1 0-1-1V3ZM4 14h5q1 0 1 1v5q0 1-1 1H4q-1 0-1-1v-5q0-1 1-1Zm11 0h5q1 0 1 1v5q0 1-1 1h-5q-1 0-1-1v-5q0-1 1-1Z',
  folder:'M2 7a2 2 0 0 1 2-2h5l2 2h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2ZM2 10h20',
  nodes:'M19 12c0 5 2 9-2 10S6 17 4 12 1 4 6 3s12 6 13 9Zm-14 0c-2 5-2 9 2 10s11-5 13-10 3-8-2-9S6 9 5 12ZM12 11v2',
  help:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0ZM9 9a3 3 0 0 1 6 0c0 2.8-3 2.2-3 5m0 3v.2',
  spark:'M10 4c1.4 7.1 2.6 8.4 9 10-6.4 1.4-7.6 2.4-9 9-1.4-6.6-2.6-7.6-9-9 6.4-1.6 7.6-2.9 9-10ZM19 1v7m-3.5-3.5h7',
  wand:'m3 18 12-12 3 3L6 21Zm9-9 3 3M6 2v6M3 5h6m9 10v5m-2.5-2.5h5M19 1v3m-1.5-1.5h3',
  doc:'M6 2.5h8l5.5 5.4V20a1.5 1.5 0 0 1-1.5 1.5H6A1.5 1.5 0 0 1 4.5 20V4A1.5 1.5 0 0 1 6 2.5ZM14 3v5h5M8.5 12.5h7m-7 4h5',
  clip:'m20 11-8.4 8.3a5.6 5.6 0 0 1-8-8L13 2a4.1 4.1 0 0 1 5.8 5.8L9.6 17A2.12 2.12 0 0 1 6.5 14l8-8',
  down:'m6 9 6 6 6-6',right:'m9 5 7 7-7 7',left:'m15 5-7 7 7 7',up:'M12 20V4M5 11l7-7 7 7',
  close:'M6 6l12 12M6 18 18 6',check:'m4 12 5 5L20 6',plus:'M5 12h14M12 5v14',
  upload:'M12 16V3M6.5 8.5 12 3l5.5 5.5M4 14v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4',
  download:'M12 3v13m-6-6 6 6 6-6M4 16v3q0 2 2 2h12q2 0 2-2v-3',
  clock:'M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l3 2',
  verify:'m12 2 8.5 3.5V11q0 6-8.5 11Q3.5 17 3.5 11V5.5ZM8.5 12l2.5 2.5 5-5',
  eye:'M2 12q4-7 10-7t10 7q-4 7-10 7T2 12Zm13 0a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  alert:'M12 8v5m0 3v.1M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0Z',
}
export const $ = id => document.getElementById(id)
export const API = '/v1/report-agent/authoring'
export const STYLES = '/v1/word-style-templates'
export const TEMPLATES = '/v1/word-content-templates'
export const MATERIALS = '/v1/report-agent/materials'
export function icon(name) {
  const ns = 'http://www.w3.org/2000/svg'
  const svg = document.createElementNS(ns, 'svg')
  svg.setAttribute('viewBox','0 0 24 24')
  svg.setAttribute('aria-hidden','true')
  const path = document.createElementNS(ns,'path')
  path.setAttribute('d',shapes[name])
  svg.append(path)
  return svg
}
export function el(tag, text, cls) {
  const item = document.createElement(tag)
  if (text != null) item.textContent = text
  if (cls) item.className = cls
  return item
}
export function btn(label, action, cls, symbol) {
  const item = el('button',label,cls)
  item.type = 'button'
  if (symbol) item.prepend(icon(symbol))
  item.onclick = guard(action)
  return item
}
export function link(label, path, cls, symbol) {
  const a = el('a',label,cls)
  if (symbol) a.prepend(icon(symbol))
  a.href = path
  return a
}
export const spinner = () => $('spinner').content.cloneNode(true)
document.querySelectorAll('[data-icon]').forEach(n => n.prepend(icon(n.dataset.icon)))
document.querySelectorAll('.glass').forEach(n => n.prepend($('glass').content.cloneNode(true)))
export const turnId = () => crypto.randomUUID()
export const time = at => new Date(at).toLocaleString('zh-CN',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'})
export function note(message, error=false) {
  clearTimeout(note.timer)
  const box = $('toast')
  box.hidden = false
  box.classList.toggle('error',error)
  box.replaceChildren(icon(error ? 'alert' : 'check'),document.createTextNode(message))
  if ($('modal').open) $('modal').append(box)
  else document.body.append(box)
  note.timer = setTimeout(()=>box.hidden=true,error ? 6500 : 2800)
}
export function guard(fn) {
  return async (...args) => {
    try { await fn(...args) } catch (e) { note(e.message,true) }
  }
}
let modelRevision=''
export function setModelRevision(revision){modelRevision=revision || ''}
export async function request(url, payload, method = payload === undefined ? 'GET' : 'POST') {
  const options = {cache:'no-store',method}
  if (payload !== undefined) {
    const file = payload instanceof File
    options.headers = {'Content-Type':file ? 'application/octet-stream' : 'application/json'}
    if(modelRevision && method==='POST' && (url===API || url.startsWith(API+'/') &&
        (url.endsWith('/turns') || url.endsWith('/actions') && ['regenerate','retry','audit'].includes(payload.action))))
      options.headers['X-Studio-Model-Revision']=modelRevision
    options.body = file ? payload : JSON.stringify(payload)
  }
  let response
  try { response = await fetch(url, options) }
  catch { throw new Error('工作台连接中断，请检查服务并重试。') }
  const value = await response.json().catch(()=>null)
  if (!response.ok || !value) {
    const error=new Error(value?.detail || '请求未完成（' + response.status + '），请重试。')
    error.status=response.status
    throw error
  }
  return value
}
// The server recognises a replay by clientTurnId and the exact operation payload.
export function turnSender(){
  let pending
  return async (url,body)=>{
    const key=JSON.stringify([url,body])
    if(pending?.key!==key)pending={key,id:turnId()}
    const attempt=pending
    try{
      const result=await request(url,{clientTurnId:attempt.id,...body})
      if(pending===attempt)pending=null
      return result
    }catch(error){
      if(pending===attempt && error.status>=400 && error.status<500)pending=null
      throw error
    }
  }
}
export const closeDialog = () => $('modal').close()
export function dialog(title) {
  $('dialogTitle').textContent = title
  const body = $('dialogBody')
  body.replaceChildren()
  body.scrollTop=0
  if (!$('modal').open) $('modal').showModal()
  return body
}
$('close').onclick = closeDialog
$('modal').onclick = e => { if (e.target === $('modal') && !e.target.matches(':hover')) closeDialog() }
$('modal').onclose = () => { document.body.append($('toast')) }
export function scopes(parent, headings, selected={}) {
  const pick = (label, initial) => {
    const select = el('select')
    select.setAttribute('aria-label',label)
    select.add(new Option(initial,''))
    for (const h of headings) {
      const text = h.text || h.title
      select.add(new Option(((h.number || '')+' '+text).trim(),h.id))
    }
    const wrapper = el('label')
    wrapper.append(el('span',label),select,icon('down'))
    return wrapper
  }
  const edit = pick('修改范围','按提示词定位'), ref = pick('参考章节','无')
  parent.replaceChildren(edit,ref)
  const target = edit.querySelector('select'), reference = ref.querySelector('select')
  // A chapter contains all following headings down to the next peer or ancestor.
  const ends=headings.map(()=>headings.length), stack=[]
  headings.forEach((h,i)=>{
    while(stack.length && (headings[stack.at(-1)].level||1)>=(h.level||1))ends[stack.pop()]=i
    stack.push(i)
  })
  if (headings.some(h=>h.id===selected.targetId)) target.value = selected.targetId
  if (headings.some(h=>h.id===selected.referenceId)) reference.value = selected.referenceId
  target.onchange = () => {
    const i=headings.findIndex(h=>h.id===target.value)
    reference.disabled = i<0
    if(i<0)reference.value=''
    headings.forEach((h,j)=>{
      const overlaps=i>=0 && j<ends[i] && i<ends[j]
      const option=reference.options[j+1]
      option.disabled=overlaps
      option.title=overlaps?'与修改范围重叠，不能作为只读参考':''
      if(overlaps && reference.value===h.id)reference.value=''
    })
  }
  target.onchange()
}
export function scopeValues(parent) {
  const [target,ref] = parent.querySelectorAll('select')
  return {targetId:target?.value || '',referenceId:target?.value && !ref?.disabled ? ref?.value || '' : ''}
}
export function shortcut(e) {
  if ((e.metaKey || e.ctrlKey) && e.key==='Enter' && !e.isComposing) {
    e.preventDefault()
    e.target.form.requestSubmit()
  }
}
