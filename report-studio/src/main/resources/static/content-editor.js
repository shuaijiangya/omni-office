import {el,btn,link,request,spinner,TEMPLATES} from './ui.js'
import {input,field,choice,buttonGroup,downloadWord,unsavedChanges,validFields} from './template-tools.js'
import {pageViewer} from './template-viewer.js'
import {paragraphEditor} from './paragraph-editor.js'
import {applyTypography} from './style-editor.js'

const flatten=text=>text.replace(/\s+/g,'').normalize('NFKC')
const desc=item=>item.label+' · '+(item.text.trim().slice(0,42) || '空段落')

// Record the addresses provided by the Word importer, including direct cell paragraphs and nested tables.
function indexDocument(doc){
  const targets=new Map(),text=new Map()
  for(const binding of Object.values(doc.format.bindings)){
    text.set(binding.anchor,(text.get(binding.anchor)||'')+binding.text)
  }
  const chapters=[{sourceAnchor:'',title:'首章前内容',blocks:doc.frontMatter || [],level:1},...doc.sections]
  function walk(chapter,blocks,parent){
    for(const block of blocks || []){
      const key=block.sourceAnchor
      if(block.rows){
        block.rows.forEach((r,i)=>{
          for(const cell of r.cells){
            const id=key+'-r'+i+'c'+cell.columnIndex
            const row={key:id,chapter,parent:null,query:{table:key,row:i,column:cell.columnIndex},keys:[],
              label:'表格第 '+(i+1)+' 行第 '+(cell.columnIndex+1)+' 列',text:cell.text || ''}
            targets.set(id,row)
            walk(chapter,cell.blocks,row)
          }
        })
      }else if(key){
        const row={key,chapter,parent,query:{anchor:key},keys:[key],label:'段落',text:text.get(key)??block.text??''}
        targets.set(key,row)
        if(parent)parent.keys.push(key)
      }
    }
  }
  for(const chapter of chapters){
    const key=chapter.sourceAnchor
    if(key)targets.set(key,{key,chapter,keys:[key],label:'章节标题',text:text.get(key)??chapter.title,query:{anchor:key}})
    walk(chapter,chapter.blocks)
  }
  for(const [key,content] of text){
    if(targets.has(key))continue
    const parent=targets.get(key.replace(/-b\d+$/,''))
    const chapter=parent?.chapter || chapters.find(s=>s.blocks?.some(b=>key===b.sourceAnchor)) || chapters[0]
    targets.set(key,{key,chapter,parent,query:{anchor:key},keys:[key],text:content,label:'段落'})
    if(parent && !parent.keys.includes(key))parent.keys.push(key)
  }
  if(![...targets.values()].some(row=>row.chapter===chapters[0]) && chapters.length>1)chapters.shift()
  return {targets,text,chapters}
}
function bounds(item,manifest){
  const map=manifest.byAnchor || {}
  const ranges=item.keys.map(k=>map[k]).filter(r=>r?.startPage)
  if(ranges.length)return {startPage:Math.min(...ranges.map(r=>r.startPage)),endPage:Math.max(...ranges.map(r=>r.endPage))}
  return map[item.key] || map[item.query.table] || map[item.parent?.query.table]
}

export async function editContent({board,item,catalog,sync,reset,saveCurrent}){
  const path=TEMPLATES+'/'+item.templateId
  let doc=await request(path)
  let model=indexDocument(doc),manifest=doc.source.pagination,mode='page',active,chapter
  let patch={},edits={},seq=0,disposed=false,version=0
  const dirty=()=>!!(Object.keys(patch).length || Object.keys(edits).length)
  const side=el('aside',null,'teNav'), outline=el('nav',null,'teOutline')
  const filter=input('搜索章节','',()=>renderOutline(),'search')
  filter.placeholder='搜索章节'
  const original=link('下载上传原件',path+'/source','link','download')
  side.append(el('h2','章节目录'),filter,outline,original)
  const center=el('section',null,'teCenter')
  const body=el('div',null,'teStructure')
  const right=el('aside',null,'teInspector')
  const controls=el('div',null,'teInspectBody')
  const revert=btn('撤销未保存的修改',()=>select(active,true),'link')
  right.append(controls,revert)
  const viewer=pageViewer({overlay,onPage:(n,previous)=>{
    if(n!==previous && active && !inPage(active,n) && !dirty()){
      const item=primary().find(r=>inPage(r,n))
      if(item)select(item)
    }
  }})
  const switcher=buttonGroup([['page','逐页预览'],['chapter','章节内容']],mode,id=>{
    mode=id
    viewer.root.hidden=mode!=='page'
    body.hidden=mode==='page'
    if(!body.hidden)renderChapter()
    else if(active)viewer.draw(bounds(active,manifest)?.startPage || viewer.page)
  })
  const toolbar=el('div',null,'teRow teContentBar')
  toolbar.append(switcher,btn('重新加载预览',()=>refresh(),'link'))
  center.append(toolbar,viewer.root,body)
  body.hidden=true
  board.append(side,center,right)
  const primary=()=>[...model.targets.values()].filter(r=>!r.parent)
  function inPage(item,n){
    const range=bounds(item,manifest)
    return range?n>=range.startPage && n<=(range.endPage || range.startPage):manifest.pageCount===1
  }
  function changed(){
    sync()
    revert.hidden=!dirty()
    if(!body.hidden)renderChapter()
  }
  function renderOutline(){
    outline.replaceChildren()
    const query=filter.value.toLowerCase().trim()
    for(const s of model.chapters){
      const title=[s.numberLabel,s.title].filter(Boolean).join(' ')
      if(!title.toLowerCase().includes(query))continue
      const b=btn(title,async()=>{
        const target=model.targets.get(s.sourceAnchor) || primary().find(x=>x.chapter===s)
        if(target)await select(target,false,true)
      })
      b.style.paddingLeft=12+Math.min(5,Math.max(0,s.level-1))*12+'px'
      b.setAttribute('aria-current',s===chapter)
      outline.append(b)
    }
    if(!outline.children.length)outline.append(el('small','没有匹配的章节'))
  }
  function mark(){
    const key=active?.parent?.key || active?.key
    for(const b of viewer.paper.querySelectorAll('[data-target]'))b.classList.toggle('current',b.dataset.target===key)
  }
  function overlay(layer,lines,n){
    const all=primary().filter(r=>inPage(r,n)).map(r=>({r,text:flatten(r.text)}))
    const exact=new Map()
    for(const item of all){
      for(const key of new Set([item.text,...item.r.text.split('\n').map(flatten)])){
        if(!key)continue
        if(!exact.has(key))exact.set(key,[])
        exact.get(key).push(item.r)
      }
    }
    for(const line of lines){
      const key=flatten(line.text)
      if(!key)continue
      const matches=exact.get(key) || (key.length>1?all.filter(x=>x.text.includes(key)).map(x=>x.r):[])
      if(!matches.length)continue
      const hit=btn(line.text,()=>matches.length===1?select(matches[0]):resolveMatch(matches),'teHit')
      hit.title=matches.length>1?'选择相同文字的位置':matches[0].label+' · 点击编辑'
      hit.setAttribute('aria-label',hit.title+' '+line.text)
      if(matches.length===1)hit.dataset.target=matches[0].key
      hit.classList.toggle('current',hit.dataset.target===(active?.parent?.key || active?.key))
      for(const [name,value] of Object.entries({left:line.x,top:line.y,width:line.w,height:line.h}))hit.style[name]=value*100+'%'
      layer.append(hit)
    }
  }
  function resolveMatch(rows){
    const matches=el('div',null,'teMatch')
    matches.append(el('h3','选择对应位置'))
    for(const r of rows)matches.append(btn(r.chapter.title+' · '+r.label+' · '+r.key,()=>select(r),'link'))
    controls.querySelector('.teMatch')?.remove()
    controls.prepend(matches)
    controls.scrollTop=0
  }
  function renderChapter(){
    const y=body.scrollTop
    body.replaceChildren()
    if(!chapter)return
    function hit(parent,item,cls){
      if(!item)return
      const parts=item.keys.map(k=>edits[k]??model.text.get(k)).filter(t=>t!=null)
      const label=parts.length?parts.join('\n'):item.text
      const node=btn(label || '空白段落',()=>select(item),'teBlock '+cls)
      const selected=active===item || item===active?.parent
      node.setAttribute('aria-pressed',selected)
      applyTypography(node,{...doc.paragraphStyles.byAnchor[item.keys[0]],...(selected?patch:{})})
      parent.append(node)
    }
    function blocks(parent,nodes){
      for(const block of nodes || []){
        if(!block.rows){
          hit(parent,model.targets.get(block.sourceAnchor),'teParagraph')
          continue
        }
        const table=el('table')
        block.rows.forEach((row,i)=>{
          const tr=el('tr')
          for(const cell of row.cells){
            const td=el('td')
            td.rowSpan=cell.rowSpan || 1
            td.colSpan=cell.colSpan || 1
            hit(td,model.targets.get(block.sourceAnchor+'-r'+i+'c'+cell.columnIndex),'teCell')
            blocks(td,cell.blocks?.filter(b=>b.rows))
            tr.append(td)
          }
          table.append(tr)
        })
        parent.append(table)
      }
    }
    hit(body,model.targets.get(chapter.sourceAnchor),'teHeading')
    blocks(body,chapter.blocks)
    body.scrollTop=y
  }
  async function select(row,force=false,jump=false){
    if(!row || disposed)return
    if(!force && active===row){
      if(jump)await viewer.draw(bounds(row,manifest)?.startPage || 1)
      return
    }
    if(!force && dirty()){
      // Saving text rebuilds the Word index. Resolve the new target again by its stable key.
      return unsavedChanges('保存并切换',saveCurrent,()=>{
        const target=model.targets.get(row.key)
        if(!target)throw new Error('文档结构已变化，请重新选择编辑位置。')
        return select(target,true,jump)
      })
    }
    const prev=chapter
    active=row
    chapter=row.chapter
    patch={}
    edits={}
    const token=++seq
    renderOutline()
    changed()
    mark()
    if(prev!==chapter)body.scrollTop=0
    if(jump && mode==='page'){
      controls.replaceChildren(spinner())
      const page=bounds(row,manifest)?.startPage
      if(page)await viewer.draw(page)
      if(token!==seq)return
      const line=viewer.paper.querySelector('.current')
      if(line)line.scrollIntoView({block:'center'})
    }
    const heading=el('div',null,'teRow')
    heading.append(el('h2',row.query.table?'单元格编辑':row.parent?'格内段落':row.label+'编辑'))
    const choices=primary().filter(t=>t.chapter===chapter || (mode==='page' && inPage(t,viewer.page)))
    const top=row.parent || row
    controls.replaceChildren(heading,field('当前编辑位置',choice('当前编辑位置',
      choices.map(t=>[t.key,desc(t)]),top.key,async k=>{
        await select(model.targets.get(k),false,true)
        const current=controls.querySelector('select')
        if(current)current.value=active.parent?.key || active.key
      })))
    if(top.query.table && top.keys.length){
      const options=[[top.key,'整个单元格'],...top.keys.map((k,i)=>[k,'第 '+(i+1)+' 段'])]
      const scope=choice('编辑范围',options,row.key,async k=>{
        await select(model.targets.get(k))
        if(active===row)scope.value=row.key
      })
      controls.append(field('编辑范围',scope))
    }
    const editable=row.keys.filter(k=>model.text.has(k))
    if(!editable.length)controls.append(el('p','当前位置没有可替换的文字，可调整样式。','teFootnote'))
    editable.forEach((key,i)=>{
      const area=el('textarea')
      area.value=model.text.get(key)
      const title=editable.length===1?'模板文字':'段落 '+(i+1)
      area.setAttribute('aria-label',title)
      area.rows=editable.length>1?2:3
      area.oninput=()=>{
        if(area.value===model.text.get(key))delete edits[key]
        else edits[key]=area.value
        changed()
      }
      controls.append(field(title,area))
    })
    const content=el('div')
    content.append(spinner())
    controls.append(content)
    controls.scrollTop=0
    try{
      const recognition=await request(path+'/recognized-styles?'+new URLSearchParams(row.query))
      if(token!==seq || disposed)return
      if(recognition.styleRevision!==doc.paragraphStyles.revision)throw new Error('模板已更新，请返回模板库重新打开。')
      content.replaceChildren(paragraphEditor({row,recognition,options:catalog.options,doc,patch,changed,
        reset:()=>{if(!dirty() || confirm('撤销当前修改并恢复该位置的原文样式？'))return reset()}}))
    }catch(error){content.replaceChildren(el('p',error.message,'teFootnote'))}
  }
  async function refresh(){
    const stamp=++version
    try{
      const meta=await request(path+'/preview')
      if(stamp!==version || disposed)return
      if(meta.revision!==doc.paragraphStyles.revision)throw new Error('模板有新版，请重新打开。')
      manifest=meta
      const target=bounds(active || {keys:[],query:{}},manifest)?.startPage || viewer.page
      await viewer.load(path+'/preview.pdf?revision='+meta.revision,target)
    }catch(error){if(stamp===version)viewer.notify(error.message+' 可切到章节内容。')}
  }
  function valid(){
    return validFields(controls)
  }
  async function save(reset=false){
    if(!active)return
    const previous=active
    const requestBody={...active.query,revision:doc.paragraphStyles.revision}
    if(reset)requestBody.reset=true
    else if(Object.keys(patch).length)requestBody.patch=patch
    if(!reset && Object.keys(edits).length){
      doc=await request(path+'/paragraph-text',{...requestBody,sourceSha256:doc.source.sha256,paragraphEdits:edits},'PUT')
      model=indexDocument(doc)
    }else{
      doc.paragraphStyles=await request(path+'/paragraph-style',requestBody,'PUT')
    }
    active=undefined
    await select(model.targets.get(previous.key) || primary()[0],true)
    await refresh()
  }
  const first=primary()[0]
  if(first)await select(first,true)
  else controls.append(el('p','当前文档没有可编辑的段落。','teFootnote'))
  refresh()
  return {id:item.templateId,name:doc.name,get dirty(){return dirty()},valid,save,
    async download(){
      if(dirty())throw new Error('请先保存当前选区的修改。')
      await downloadWord(path+'/export',{sourceSha256:doc.source.sha256,expectedRevision:doc.paragraphStyles.revision,edits:{}},doc.name)
    },
    destroy(){disposed=true;++seq;++version;viewer.destroy()}}
}
