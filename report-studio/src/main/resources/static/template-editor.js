import {$,el,btn,request,note,guard,spinner} from './ui.js'
import {editContent} from './content-editor.js'
import {editFormat} from './format-editor.js'
import {unsavedChanges} from './template-tools.js'

export async function openTemplateEditor({kind,item,action,canApply,finish}){
  if($('templateEditor'))return
  const styles=kind==='styles'
  const title=styles?'样式模板':'内容模板'
  const root=el('section',null,'templateStudio '+(styles?'formatStudio':'contentStudio'))
  root.id='templateEditor'
  root.setAttribute('aria-label',title+'可视化编辑')
  const header=el('header',null,'teBar')
  const back=btn('模板库',()=>leave(false),'teBack','left')
  back.setAttribute('aria-label','返回模板库')
  const heading=el('h1',title+'可视化编辑')
  const caption=el('span',item.name,'teCaption')
  const tools=el('div',null,'teActions')
  const state=el('span',null,'teStatus')
  state.setAttribute('role','status')
  const apply=btn('用于报告',()=>leave(true),'secondary','check')
  const save=btn('保存修改',()=>commit(),'primary')
  const exportButton=btn(styles?'导出示例':'导出 Word',()=>editor?.valid() && perform(()=>editor.download()),'secondary','download')
  apply.hidden=!canApply
  tools.append(state,exportButton,apply,save)
  tools.hidden=true
  header.append(back,heading,caption,tools)
  const board=el('div',null,'teBoard')
  board.append(spinner())
  root.append(header,board)
  document.body.append(root)
  $('app').inert=true
  back.focus()
  const previous=document.title
  document.title=title+'可视化编辑 · Omni Office'
  let editor,changed=false,busy=false,closed=false
  const actionText=()=>editor?.create?'另存为我的样式':'保存修改'
  function sync(){
    if(!editor)return
    save.textContent=busy?'处理中…':actionText()
    save.disabled=busy || (!editor.dirty && !editor.create)
    back.disabled=exportButton.disabled=apply.disabled=busy
    board.inert=busy
    state.textContent=editor.dirty?'尚未保存':changed?'已保存':''
    state.classList.toggle('pending',!!editor.dirty)
    caption.textContent=editor.name
  }
  async function perform(fn){
    if(!editor || busy)return
    busy=true
    sync()
    try{return await fn()}finally{busy=false;sync()}
  }
  async function commit({copy=false,reset=false}={}){
    if(!editor || busy || (!reset && !editor.valid()))return
    return perform(async()=>{
      await editor.save(styles?copy:reset)
      changed=true
      note(reset?'已恢复原文样式':'已保存「'+editor.name+'」')
      return true
    })
  }
  function unloading(e){
    if(editor?.dirty || busy){e.preventDefault();e.returnValue=''}
  }
  async function leave(use){
    if(busy || closed)return
    if(!use && editor?.dirty)return unsavedChanges('保存并返回',commit,()=>close(false))
    if(use && (editor?.dirty || (editor?.create && action!=='edit')) && !await commit())return
    await close(use)
  }
  async function close(use){
    if(closed)return
    closed=true
    window.removeEventListener('beforeunload',unloading)
    editor?.destroy()
    root.remove()
    $('app').inert=false
    document.title=previous
    await finish(editor?.id || item.templateId || item.id,use,changed)
  }
  window.addEventListener('beforeunload',unloading)
  root.onkeydown=guard(async e=>{
    if(e.key==='Escape'){e.preventDefault();await leave(false)}
    else if((e.metaKey || e.ctrlKey) && e.key.toLowerCase()==='s'){
      e.preventDefault()
      if(!save.disabled)await commit()
    }
  })
  try{
    const {formFormat}=await request('/v1/document-specs/word-styles')
    if(closed)return
    board.replaceChildren()
    const options={board,item,action,catalog:formFormat,sync,saveCurrent:commit,
      copy:()=>commit({copy:true}),reset:()=>commit({reset:true})}
    editor=await (styles?editFormat:editContent)(options)
    if(closed){editor.destroy();return}
    tools.hidden=false
    sync()
  }catch(error){
    if(closed)return
    const message=el('div',null,'teError')
    message.append(el('h2','模板加载失败'),el('p',error.message),btn('返回模板库',()=>leave(false),'secondary'))
    board.replaceChildren(message)
  }
}
