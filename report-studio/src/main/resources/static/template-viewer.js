import {el,btn,guard} from './ui.js'
import {input} from './template-tools.js'

// PDF.js and the Word renderer share page coordinates. Place only real, identified text runs on the canvas.
export function pageViewer({overlay,onPage}={}){
  const root=el('div',null,'teViewer')
  const tools=el('div',null,'tePageBar')
  const paper=el('div',null,'tePaper')
  const area=el('div',null,'tePages')
  const message=el('p',null,'tePageMessage')
  message.setAttribute('role','status')
  const current=input('跳转页码',1,()=>{},'number',1)
  const total=el('span')
  const prev=btn('',()=>draw(page-1),'icon','left')
  const next=btn('',()=>draw(page+1),'icon','right')
  prev.setAttribute('aria-label','上一页')
  next.setAttribute('aria-label','下一页')
  current.onchange=guard(()=>draw(Number(current.value)))
  current.onkeydown=e=>{if(e.key==='Enter')current.blur()}
  tools.append(prev,current,total,next)
  area.append(paper)
  root.append(tools,message,area)
  let pdf,lib,loading,version=0,paint=0,page=1,disposed=false,task
  const notify=text=>{message.textContent=text;message.hidden=!text}
  const controls=()=>{
    current.value=page
    current.disabled=!pdf
    current.max=pdf?.numPages || 1
    total.textContent='/ '+(pdf?.numPages || '－')
    prev.disabled=!pdf || page<=1
    next.disabled=!pdf || page>=pdf.numPages
  }
  controls()
  async function draw(n){
    if(!pdf || disposed)return
    const index=Math.max(1,Math.min(pdf.numPages,Math.round(n)||1))
    if(onPage?.(index,page)===false){controls();return}
    const stamp=++paint
    const same=index===page
    page=index
    controls()
    task?.cancel()
    try{
      const source=await pdf.getPage(index)
      if(stamp!==paint)return
      const initial=source.getViewport({scale:1})
      const scale=Math.min(2.5,1700/Math.max(initial.width,initial.height))
      const viewport=source.getViewport({scale})
      const canvas=el('canvas')
      canvas.width=Math.ceil(viewport.width)
      canvas.height=Math.ceil(viewport.height)
      canvas.setAttribute('aria-label','Word 排版第 '+page+' 页')
      task=source.render({viewport,canvasContext:canvas.getContext('2d')})
      const [,text]=await Promise.all([task.promise,overlay?source.getTextContent():null])
      if(stamp!==paint)return
      const layer=el('div',null,'teOverlay')
      if(overlay){
        const lines=[]
        for(const item of text.items){
          if(!item.str?.trim() || !item.width)continue
          const matrix=lib.Util.transform(initial.transform,item.transform)
          const height=Math.hypot(matrix[2],matrix[3]) || item.height
          lines.push({text:item.str,x:matrix[4]/initial.width,y:(matrix[5]-.86*height)/initial.height,
            w:item.width/initial.width,h:height/initial.height})
        }
        overlay(layer,lines,index)
      }
      paper.replaceChildren(canvas,layer)
      paper.hidden=false
      if(!same)area.scrollTop=0
      notify('')
    }catch(e){
      if(stamp===paint)notify('当前页渲染失败，请重新加载预览。')
    }
  }
  async function load(source,start){
    if(disposed)return
    const token=++version
    ++paint
    notify('正在排版…')
    try{
      lib=await import('/pdfjs/pdf.min.mjs')
      if(token!==version)return
      lib.GlobalWorkerOptions.workerSrc='/pdfjs/pdf.worker.min.mjs'
      const data=typeof source==='string'?{url:source}:{data:await source.arrayBuffer()}
      if(token!==version)return
      const previous=loading
      loading=lib.getDocument({...data,isEvalSupported:false})
      pdf=null
      previous?.destroy().catch(()=>{})
      const doc=await loading.promise
      if(token!==version)return
      pdf=doc
      await draw(typeof start==='function'?start(doc.numPages):start || page)
    }catch(e){
      if(token===version){controls();paper.hidden=true;notify('预览加载失败，请重新加载。')}
    }
  }
  function destroy(){
    disposed=true
    ++version
    ++paint
    task?.cancel()
    loading?.destroy().catch(()=>{})
  }
  return {root,area,paper,tools,load,draw,notify,destroy,get page(){return page}}
}
