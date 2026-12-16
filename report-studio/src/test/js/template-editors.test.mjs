import test from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'

// Minimal control doubles for unit tests. No browser, server, model account or network is used.
class Control {
  constructor(tag){this.tag=tag}
  children=[]
  dataset={}
  style={}
  classList={toggle(){},remove(){},add(){}}
  get firstElementChild(){return this.children[0]}
  get lastElementChild(){return this.children.at(-1)}
  setAttribute(k,v){this[k]=String(v)}
  removeAttribute(k){delete this[k]}
  append(...children){this.children.push(...children)}
  prepend(...children){this.children.unshift(...children)}
  add(option){this.append(option)}
  replaceChildren(...children){this.children=children}
  focus(){this.onfocus?.()}
  setSelectionRange(start,end){this.selectionStart=start;this.selectionEnd=end}
  showModal(){this.open=true}
  close(){this.open=false}
  remove(){document.body.children=document.body.children.filter(node=>node!==this)}
  scrollIntoView(){}
  get options(){return this.children}
  contains(node){return [...this.nodes()].includes(node)}
  querySelectorAll(selector){return [...this.nodes()].filter(c=>c!==this && (selector===':invalid'?c.invalid:c.tag===selector))}
  reportValidity(){this.reported=true;return !this.invalid}
  querySelector(selector){return this.querySelectorAll(selector)[0] || null}
  *nodes(){yield this;for(const child of this.children)if(child instanceof Control)yield* child.nodes()}
  find(key){const all=[...this.nodes()]
    const node=all.find(c=>c['aria-label']===key) || all.find(c=>c.tag==='button' && c.textContent===key)
    assert.ok(node,'Missing '+key);return node}
  async pick(value){
    this.selectedIndex=this.children.findIndex(o=>o.value===String(value))
    assert.notEqual(this.selectedIndex,-1)
    this.value=String(value)
    await this.onchange()
  }
}
const modal=new Control('dialog'),dialogBody=new Control('section')
globalThis.document={querySelectorAll:()=>[],createElement:tag=>new Control(tag),createElementNS:(_,tag)=>new Control(tag),
  createTextNode:text=>text,
  body:new Control('body'),getElementById:id=>id==='spinner'?{content:{cloneNode:()=>new Control('spinner')}}:
    id==='modal'?modal:id==='dialogBody'?dialogBody:
    id==='templateEditor'?document.body.children.find(n=>n.id===id):new Control(id)}
globalThis.window={addEventListener(){},removeEventListener(){}}
globalThis.Option=class {constructor(text,value){this.text=text;this.value=value}}
const catalog=JSON.parse(readFileSync(new URL('../../../../src/main/resources/word-styles/1.0/form-format.json',import.meta.url)))
const {editContent}=await import('../../main/resources/static/content-editor.js')
const {editFormat}=await import('../../main/resources/static/format-editor.js')
const {openTemplateEditor}=await import('../../main/resources/static/template-editor.js')
const {scopes,scopeValues,turnSender}=await import('../../main/resources/static/ui.js')
const {samplePage}=await import('../../main/resources/static/style-editor.js')
const {colorControl}=await import('../../main/resources/static/template-tools.js')
await import('../../main/resources/static/library.js')
const response=body=>({ok:true,json:async()=>structuredClone(body)})
test('Model settings test a draft without applying it and clear prior credentials on address changes',async t=>{
  const {openModelSettings}=await import('../../main/resources/static/model-settings.js')
  const {note}=await import('../../main/resources/static/ui.js')
  t.after(()=>clearTimeout(note.timer))
  const data={model:'model-a',baseUrl:'https://api.openai.com/v1',temperature:.1,timeoutSeconds:90,topP:null,maxTokens:null,
    keySource:'startup',revision:'one',custom:false}
  let submitted,applied
  globalThis.fetch=async(url,opts)=>{
    if(opts.method==='GET')return response({...data,defaults:data})
    submitted=JSON.parse(opts.body)
    if(opts.method==='POST'){
      assert.equal(url,'/v1/studio/model/test')
      return response({ok:true,latencyMs:32})
    }
    assert.equal(opts.method,'PUT')
    return response({...submitted,keySource:'none',revision:'two',custom:true,defaults:data})
  }
  await openModelSettings(value=>applied=value)
  const field=name=>dialogBody.find(name)
  const key=field('API Key'),addr=field('模型地址'),model=field('模型名称')
  assert.equal(key.type,'password')
  assert.equal(key.value,'')
  await field('测试连接').onclick()
  assert.equal(applied,undefined)
  assert.equal(submitted.keyMode,'keep')
  assert.equal(submitted.apiKey,undefined)
  assert.equal(modal.open,true)
  key.value='do-not-forward'
  key.oninput()
  addr.value='http://127.0.0.1:11434/v1'
  addr.oninput()
  assert.equal(key.value,'')
  model.value='model-b'
  model.oninput()
  field('温度').value='0'
  field('Top P').value=''
  field('输出上限').value='4000'
  await field('保存并启用').onclick()
  assert.equal(submitted.keyMode,'none')
  assert.equal(submitted.apiKey,undefined)
  assert.equal(submitted.temperature,0)
  assert.equal(submitted.maxTokens,4000)
  assert.equal(submitted.topP,null)
  assert.equal(applied.model,'model-b')
  assert.equal(applied.revision,'two')
  assert.equal(modal.open,false)
})
test('Failed model tests keep the configuration draft and resetting first shows the startup values',async()=>{
  const {openModelSettings}=await import('../../main/resources/static/model-settings.js')
  let changed=false
  const defaults={model:'original',baseUrl:'https://api.openai.com/v1',keySource:'startup',temperature:0.1,timeoutSeconds:90}
  globalThis.fetch=async(url,opts)=>{
    if(opts.method==='GET')return response({...defaults,model:'custom',custom:true,defaults,revision:'r'})
    if(opts.method==='POST')return {ok:false,status:422,json:async()=>({detail:'检查密钥'})}
    changed=true
    return response(defaults)
  }
  await openModelSettings(()=>{})
  await dialogBody.find('测试连接').onclick()
  assert.equal(dialogBody.find('模型名称').value,'custom')
  assert.ok([...dialogBody.nodes()].some(x=>x.textContent==='检查密钥'))
  await dialogBody.find('恢复默认').onclick()
  assert.equal(changed,false)
  assert.equal(dialogBody.find('模型名称').value,'original')
  assert.equal(modal.open,true)
  modal.close()
})
test('Chapter selections survive redraws and cannot use an ancestor or descendant as a reference',()=>{
  const parent=new Control()
  const headings=[['a',1],['a1',2],['a11',3],['a2',2],['b',1]].map(([id,level])=>({id,level,text:id}))
  scopes(parent,headings,{targetId:'a1',referenceId:'a2'})
  let [target,ref]=parent.querySelectorAll('select')
  assert.deepEqual(scopeValues(parent),{targetId:'a1',referenceId:'a2'})
  assert.deepEqual(ref.options.filter(o=>o.disabled).map(o=>o.value),['a','a1','a11'])
  scopes(parent,headings,scopeValues(parent))
  ;[target,ref]=parent.querySelectorAll('select')
  assert.equal(ref.value,'a2')
  target.value='a'
  target.onchange()
  assert.equal(ref.value,'')
  assert.equal(ref.options.at(-1).disabled,false)
  target.value=''
  target.onchange()
  assert.equal(ref.disabled,true)
})
test('A lost response reuses the request id only for a retry of the same report operation',async()=>{
  const send=turnSender(),calls=[]
  globalThis.fetch=async (path,opts)=>{
    calls.push(JSON.parse(opts.body))
    if([1,3].includes(calls.length))throw new Error('lost response')
    return response({id:'report'})
  }
  await assert.rejects(send('/create',{prompt:'报告'}))
  await send('/create',{prompt:'报告'})
  assert.equal(calls[0].clientTurnId,calls[1].clientTurnId)
  await assert.rejects(send('/create',{prompt:'报告'}))
  assert.notEqual(calls[1].clientTurnId,calls[2].clientTurnId)
  await send('/create',{prompt:'修改要求'})
  assert.notEqual(calls[2].clientTurnId,calls[3].clientTurnId)
})

test('Only authoring turns that can call a model carry the model revision seen in this tab',async t=>{
  const {setModelRevision,API}=await import('../../main/resources/static/ui.js')
  const versions=[]
  globalThis.fetch=async(path,options)=>{
    versions.push(options.headers['X-Studio-Model-Revision'])
    return response({ok:true})
  }
  const send=turnSender()
  t.after(()=>setModelRevision(''))
  setModelRevision('previous')
  await send(API,{prompt:'创建报告'})
  setModelRevision('new')
  await send(API+'/id/turns',{prompt:'修改'})
  await send(API+'/id/actions',{action:'regenerate'})
  await send(API+'/id/actions',{action:'discard'})
  assert.deepEqual(versions,['previous','new','new',undefined])
})
test('Style edits send the version that was loaded, keep unsaved work on conflicts and allow saving a separate copy',async()=>{
  const board=new Control(),writes=[]
  globalThis.fetch=async (path,opts)=>{
    if(opts.method==='GET')return response({...catalog.categories.SRS,id:'mine',revision:5})
    writes.push(JSON.parse(opts.body))
    if(writes.length===2)return {ok:false,status:409,json:async()=>({detail:'版本冲突'})}
    return response({id:opts.method==='PUT'?'mine':'copy',name:'示例',revision:6})
  }
  const ui=await editFormat({board,catalog,item:{id:'mine'},action:'edit',sync(){}})
  try{
    await board.find('字号').pick('小四')
    await ui.save()
    assert.equal(writes[0].expectedRevision,5)
    await board.find('字号').pick('小三')
    await assert.rejects(ui.save(),/另存为副本/)
    assert.equal(writes[1].expectedRevision,6)
    assert.equal(ui.dirty,true)
    await ui.save(true)
    assert.equal(writes[2].rules.heading1.size.value,'小三')
    assert.equal('expectedRevision' in writes[2],false)
    assert.equal(ui.id,'copy')
  }finally{ui.destroy()}
})
test('Color picker shows named swatches and keeps custom, automatic and inherited colors distinct',async()=>{
  const changes=[]
  const picker=colorControl('文字颜色','#123abc',v=>changes.push(v),true)
  assert.equal(picker.tag,'button')
  assert.equal(picker['aria-haspopup'],'dialog')
  await picker.onclick()
  assert.equal(modal.open,true)
  const inputs=[...dialogBody.nodes()].filter(n=>n.tag==='input')
  assert.deepEqual(inputs.map(n=>n.type),['color'])
  assert.equal([...dialogBody.nodes()].filter(n=>n.className==='teSwatch').length,32)
  const black=dialogBody.find('黑色')
  black.onkeydown({key:'ArrowDown',preventDefault(){}})
  assert.equal(black.tabIndex,-1)
  assert.equal(dialogBody.find('深红色').tabIndex,0)
  const custom=dialogBody.find('更多颜色')
  assert.equal(custom.value.toLowerCase(),'#123abc')
  custom.value='#123456'
  custom.oninput()
  assert.deepEqual(changes,[])
  await custom.onchange()
  assert.equal(modal.open,false)
  await picker.onclick()
  await dialogBody.find('深蓝色').onclick()
  await picker.onclick()
  assert.equal(dialogBody.find('深蓝色')['aria-pressed'],'true')
  assert.equal(dialogBody.find('深蓝色').tabIndex,0)
  await dialogBody.find('自动颜色').onclick()
  await picker.onclick()
  await dialogBody.find('沿用原文').onclick()
  assert.deepEqual(changes,['#123456','#1F4E79','auto',null])
})
test('Using an unchanged built-in style in a report keeps its id and creates no copy',async()=>{
  const requests=[]
  globalThis.fetch=async(path,opts)=>{
    requests.push(opts.method)
    if(path.endsWith('/word-styles'))return response({formFormat:catalog})
    if(path.endsWith('/SRS/editor'))return response({...catalog.categories.SRS,id:'SRS',builtin:true})
    return response({id:'duplicate',name:'副本'})
  }
  let result
  await openTemplateEditor({kind:'styles',item:{id:'SRS'},action:'edit',canApply:true,finish(...args){result=args}})
  try{
    await document.body.find('用于报告').onclick()
    assert.deepEqual(requests,['GET','GET'])
    assert.deepEqual(result,['SRS',true,false])
  }finally{
    if(document.getElementById('templateEditor'))await document.body.find('返回模板库').onclick()
  }
})
test('Seven style groups and heading levels preserve rules on copy',async()=>{
  const board=new Control()
  let body
  globalThis.fetch=async (path,opts)=>{
    if(path.endsWith('/SRS/editor'))return response({...catalog.categories.SRS,id:'SRS',builtin:true})
    assert.equal(path,'/v1/word-style-templates')
    body=JSON.parse(opts.body)
    return response({...body,id:'personal'})
  }
  const ui=await editFormat({board,catalog,item:{id:'SRS'},action:'edit',sync(){}})
  try{
    assert.equal(ui.create,true)
    for(const key of ['目录','正文','表格','图片','题注','补充区域','标题'])await board.find(key).onclick()
    await board.find('设置对象').pick('heading5')
    await board.find('字号').pick('小四')
    const spacing=board.find('段前（磅）')
    spacing.invalid=true
    await board.find('正文').onclick()
    assert.equal(spacing.reported,true)
    assert.equal(board.find('设置对象').value,'heading5')
    spacing.invalid=false
    await board.find('正文').onclick()
    await board.find('行距').pick('固定值')
    const toggle=board.find('启用文字颜色')
    toggle.checked=false
    toggle.onchange()
    await board.find('文字颜色').onclick()
    await dialogBody.find('深蓝色').onclick()
    assert.equal(toggle.checked,true)
    assert.equal(board.find('行距数值').step,'any')
    assert.equal(ui.dirty,true)
    await ui.save()
    assert.equal(body.rules.heading5.size.value,'小四')
    assert.equal(body.rules.body.lineSpacing.value.valuePt,20)
    assert.equal(body.rules.body.color.value,'#1F4E79')
    assert.equal(body.rules.body.color.enabled,true)
    assert.deepEqual(body.rules.tableHeader,catalog.categories.SRS.rules.tableHeader)
    assert.equal(ui.id,'personal')
    assert.equal(ui.dirty,false)
    assert.ok(samplePage({},catalog.options.namedSizesPt))
  }finally{ui.destroy()}
})
test('Cell content and changed properties are submitted together without rounding inherited line spacing',async()=>{
  const board=new Control(),anchor='s0-b2-r0c0-b0'
  const doc={name:'示例',source:{pagination:{pageCount:1},sha256:'doc'},paragraphStyles:{revision:0,byAnchor:{}},
    format:{bindings:{a:{anchor,text:'方法'}}},frontMatter:[],sections:[{title:'类设计',level:1,sourceAnchor:'s0-b1',
      blocks:[{sourceAnchor:'s0-b2',rows:[{cells:[{text:'方法',columnIndex:0,blocks:[{sourceAnchor:anchor,text:'方法'}]}]}]}]}]}
  let body
  globalThis.fetch=async(path,opts)=>{
    if(path.endsWith('/preview'))return response({revision:-1})
    if(path.includes('recognized-styles'))return response({styleRevision:doc.paragraphStyles.revision,runs:[],paragraphs:[{}],
      cellText:[{paragraph_anchor:anchor,size_pt:10.5,line_rule:'multiple',line_value:307/240}]})
    if(path.endsWith('/paragraph-text')){
      body=JSON.parse(opts.body)
      doc.paragraphStyles.revision++
      doc.format.bindings.a.text=body.paragraphEdits[anchor]
    }
    return response(doc)
  }
  const ui=await editContent({board,item:{templateId:'demo'},catalog,sync(){},saveCurrent:async()=>{await ui.save();return true}})
  try{
    await board.find('章节内容').onclick()
    await board.find('方法').onclick()
    const area=board.find('模板文字')
    area.value='createBooking'
    area.oninput()
    const scope=board.find('编辑范围')
    await scope.pick(anchor)
    assert.equal(modal.open,true)
    await dialogBody.find('取消').onclick()
    assert.equal(scope.value,'s0-b2-r0c0')
    assert.equal(board.find('模板文字').value,'createBooking')
    await board.find('段落').onclick()
    assert.equal(board.find('行距数值（倍）').step,'any')
    await board.find('字体').onclick()
    await board.find('字号').pick(12)
    await board.find('文字颜色').onclick()
    await dialogBody.find('红色').onclick()
    assert.equal(ui.dirty,true)
    await scope.pick(anchor)
    await dialogBody.find('保存并切换').onclick()
    assert.equal(board.find('编辑范围').value,anchor)
    assert.equal(body.table,'s0-b2')
    assert.equal(body.row,0)
    assert.deepEqual(body.paragraphEdits,{[anchor]:'createBooking'})
    assert.deepEqual(body.patch,{sizePt:12,color:'#FF0000'})
    assert.equal(board.find('模板文字').value,'createBooking')
    assert.equal(ui.dirty,false)
  }finally{ui.destroy()}
})
test('Carry an issue into revision without losing prior instructions or treating stale quotes as evidence',async()=>{
  const {compareEvidence,appendRevision,reviewItems,evidenceList}=await import('../../main/resources/static/review.js')
  const coverage=[{requirement:'接口',evidence:[{id:'t',row:1,column:0,quote:'接口 A'},{id:'p',quote:'返回状态与编号'}]},
    {requirement:'版本',id:'p',quote:'返回状态'},{requirement:'异常',gap:'未说明超时'}]
  const current=[{id:'t',rows:[['方法'],['接口 B']]},{id:'p',text:'返回状态与编号'}]
  const compared=compareEvidence(coverage,current)
  assert.deepEqual(compared.map(i=>i.status),['changed','found','gap'])
  assert.equal(compared[0].matches.length,1)
  assert.equal(compared[0].matches[0].id,'p')
  assert.equal(compared[0].missing[0].quote,'接口 A')
  const oldQuote=[{requirement:'数量',id:'t',row:1,column:0,quote:'2'}]
  const previous=[{id:'t',rows:[['数量'],['2 台']]}]
  const changed=[{id:'t',rows:[['数量'],['20 台']]}]
  assert.equal(compareEvidence(oldQuote,previous,previous)[0].status,'found')
  assert.equal(compareEvidence(oldQuote,changed,previous)[0].status,'changed')
  assert.equal(compareEvidence(oldQuote,previous,[])[0].status,'changed')
  let draft='',jumped
  const list=evidenceList(coverage,current,{revise:value=>{draft=value},jump:ref=>{jumped=ref.id}})
  assert.equal(draft,'')
  assert.ok(!list.querySelectorAll('button').some(node=>node.textContent==='接口 A'))
  await list.find('返回状态与编号').onclick()
  assert.equal(jumped,'p')
  await list.find('带入修订').onclick()
  assert.match(draft,/^请核对并修订/)
  assert.match(draft,/接口.*引文已变化/)
  assert.equal(appendRevision('已有要求','补充处理方式'),'已有要求\n补充处理方式')
  assert.equal(appendRevision('已有要求','已有要求'),'已有要求')
  assert.throws(()=>appendRevision('已有要求','补充处理方式',5),/长度/)
  assert.equal(reviewItems({issues:[{message:'编号重复'}],business:[{message:'缺少预期结果'}]}).length,2)
})
test('Preflight does not offer an invalid submission or replace a newer dialog',async()=>{
  const {openPreflight}=await import('../../main/resources/static/preflight.js')
  const {dialog,closeDialog}=await import('../../main/resources/static/ui.js')
  const result={name:'样例',profile:'样式',sections:[],requirements:[],issues:['请填写要求'],sources:[],ready:false}
  let submitted=0,resolve,reloaded=0
  const options={model:'test',submit:()=>submitted++,reload:()=>reloaded++}
  const payload={templateMode:'generate',prompt:''}
  globalThis.fetch=async()=>response(result)
  await openPreflight(payload,options)
  assert.ok([...dialogBody.nodes()].some(n=>n.textContent==='请填写要求'))
  assert.ok(!dialogBody.querySelectorAll('button').some(n=>n.textContent==='开始生成'))
  globalThis.fetch=async()=>response({...result,ready:true,issues:[]})
  await openPreflight(payload,{...options,model:''})
  assert.ok(!dialogBody.querySelectorAll('button').some(n=>n.textContent==='开始生成'))
  globalThis.fetch=async()=>({ok:false,status:409,json:async()=>({detail:'模板已更新'})})
  await openPreflight({templateMode:'edit'},options)
  await dialogBody.find('重新读取目录').onclick()
  assert.equal(reloaded,1)
  globalThis.fetch=()=>new Promise(done=>{resolve=done})
  const pending=openPreflight(payload,options)
  closeDialog()
  dialog('使用指南').append(new Control('guide'))
  resolve(response(result))
  await pending
  assert.equal(dialogBody.firstElementChild.tag,'guide')
  assert.equal(submitted,0)
  closeDialog()
})
test('Report checks carry a source concern to its chapter without confirming a fact or submitting it',async t=>{
  const {openDocument}=await import('../../main/resources/static/editor.js')
  const {note}=await import('../../main/resources/static/ui.js')
  const controls=new Map(),tab=new Control('button')
  tab.dataset.page='check'
  const get=id=>{
    if(!controls.has(id))controls.set(id,new Control(id))
    return controls.get(id)
  }
  const original={getElementById:document.getElementById,querySelectorAll:document.querySelectorAll,querySelector:document.querySelector}
  t.after(()=>{Object.assign(document,original);clearTimeout(note.timer)})
  document.getElementById=id=>['spinner','modal','dialogBody'].includes(id)?original.getElementById(id):get(id)
  document.querySelectorAll=selector=>selector==='[data-page]'?[tab]:[]
  document.querySelector=()=>tab
  const calls=[]
  globalThis.fetch=async(path,opts)=>{
    calls.push([path,opts.method])
    return response({title:'验收说明',status:'ready',currentVersion:'V0.1',turns:[],versions:[{version:'V0.0'},{version:'V0.1'}],
      contentTemplate:{mode:'generate'},verification:{version:'V0.1',pages:1,chapters:2,tables:0,splitTables:0},
      blocks:[{id:'first',text:'概述',level:1},{id:'second',text:'结果',level:1},{id:'p',text:'数据来源于未知系统。'}],
      review:{claims:[{id:'p',section:'结果',message:'请核实数据来源“未知系统”。'}]}})
  }
  const draft=get('instruction')
  draft.value=''
  draft.maxLength=6000
  await openDocument('sample',()=>{})
  tab.onclick()
  await get('panel').find('带入修订').onclick()
  assert.equal(get('revise').hidden,false)
  assert.equal(scopeValues(get('editScope')).targetId,'second')
  assert.match(draft.value,/^请核对并修订/)
  assert.match(draft.value,/结果.*来源/)
  assert.doesNotMatch(draft.value,/未知系统/)
  assert.equal(draft.selectionStart,draft.value.length)
  draft.value='手写修改要求'
  const scope=get('editScope').querySelector('select')
  scope.value='first'
  scope.onchange()
  tab.onclick()
  await get('panel').find('带入修订').onclick()
  assert.equal(scope.value,'first')
  assert.match(draft.value,/^手写修改要求\n/)
  assert.deepEqual(calls,[['/v1/report-agent/authoring/sample','GET']])
})
test('Regeneration names the exact subtree, preserves a reference and never submits just by opening',async()=>{
  const {regenerateDialog}=await import('../../main/resources/static/delivery.js')
  const blocks=[{id:'a',text:'设计',level:1},{id:'b',text:'接口',level:2},{id:'t',rows:[['方法'],['预约']],manual:{k:true}},
    {id:'c',text:'业务说明',level:1}]
  let sent
  regenerateDialog(blocks,{targetId:'a',referenceId:'c'},'补充异常处理',options=>{sent=options})
  assert.equal(sent,undefined)
  const button=dialogBody.find('生成章节提案')
  assert.equal(button.disabled,false)
  assert.ok([...dialogBody.nodes()].some(n=>String(n.textContent).includes('手工修改')))
  const target=dialogBody.find('修改范围')
  target.value=''
  target.onchange()
  assert.equal(button.disabled,true)
  target.value='b'
  target.onchange()
  const ref=dialogBody.find('参考章节')
  ref.value='c'
  dialogBody.find('只生成表格').checked=true
  await button.onclick()
  assert.deepEqual(sent,{targetId:'b',referenceId:'c',prompt:'补充异常处理',tableOnly:true})
  modal.close()
})
test('Word download is offered only for the reviewed revision and never on a blocked response',async()=>{
  const {qualityDialog}=await import('../../main/resources/static/delivery.js')
  const prefix='/sample/working/9'
  const paths=[]
  let status='blocked'
  globalThis.fetch=async url=>{
    paths.push(url)
    return response({version:'工作稿',status,checks:[{status,key:'document',name:'文件与模板',detail:'回读结果'}]})
  }
  await qualityDialog(prefix,{})
  assert.equal(dialogBody.querySelectorAll('a').filter(a=>a.href.endsWith('.docx')).length,0)
  status='review'
  await qualityDialog(prefix,{})
  assert.deepEqual(paths,[prefix+'/quality',prefix+'/quality'])
  const downloads=dialogBody.querySelectorAll('a').filter(a=>a.href.endsWith('.docx'))
  assert.equal(downloads.length,1)
  assert.equal(downloads[0].href,prefix+'/document.docx')
  assert.match(downloads[0].textContent,/审阅/)
  modal.close()
})
test('Source dialog highlights frozen text, filters attachments, and jumps back to the cited cell',async()=>{
  const {sourcesDialog}=await import('../../main/resources/static/delivery.js')
  let hit
  const link={source:'M1',id:'table',row:1,column:2,quote:'发起人',start:2,end:5,text:'仅限预约人',kind:'citation',location:{block:1,page:5}}
  globalThis.fetch=async path=>{
    assert.equal(path,'/v/sources')
    return response({sources:[{ref:'M1',name:'原件.pdf',excerpt:'预约发起人可取消。',sha256:'hash'}],links:[link]})
  }
  await sourcesDialog('/v',[{id:'h',level:1,text:'接口'},{id:'table',rows:[]}],item=>{hit=item})
  assert.ok([...dialogBody.nodes()].some(n=>String(n.textContent).includes('第 5 页')))
  await dialogBody.find('查看上下文').onclick()
  assert.equal(dialogBody.querySelector('mark').textContent,'发起人')
  const search=dialogBody.find('搜索资料原文')
  search.value='未选择的材料'
  search.oninput()
  assert.equal(dialogBody.querySelector('mark'),null)
  search.value='发起人'
  search.oninput()
  await dialogBody.find('定位单元格').onclick()
  assert.deepEqual(hit,link)
  assert.equal(modal.open,false)
})
test('Studio reconnects in place and preserves user input and edit scope through mode changes',async t=>{
  const controls=new Map(),listeners={}
  const get=id=>{
    if(!controls.has(id))controls.set(id,new Control(id))
    return controls.get(id)
  }
  get('prompt').value='请在所选章节补充我手写的内容'
  get('start').append(new Control('span'))
  get('preflight').append(new Control('span'))
  get('home').append(new Control('h1'))
  const original=document.getElementById
  t.after(()=>{document.getElementById=original})
  document.getElementById=id=>['spinner','modal','dialogBody','templateEditor'].includes(id)?original(id):get(id)
  document.querySelector=get
  document.addEventListener=()=>{}
  window.addEventListener=(type,handler)=>{listeners[type]=handler}
  globalThis.location={search:'?style=blue',hash:'',assign(path){this.destination=path}}
  globalThis.matchMedia=()=>({matches:false})
  globalThis.requestAnimationFrame=fn=>fn()
  let offline=true,payload,checked
  const {note}=await import('../../main/resources/static/ui.js')
  t.after(()=>clearTimeout(note.timer))
  globalThis.fetch=async(path,options)=>{
    if(offline)throw new Error('offline')
    if(path==='/v1/studio')return response({model:'test',runtime:'AgentScope',
      templates:[{templateId:'example',kind:'design',name:'测试模板'}]})
    if(path==='/v1/word-style-templates')return response({templates:[{id:'blue',name:'蓝色标题'}]})
    if(path.endsWith('/outline'))return response({revision:3,sections:[{level:1,id:'a',title:'第一章'},{level:1,id:'b',title:'第二章'}]})
    if(path.endsWith('/preflight')){
      checked=JSON.parse(options.body)
      return response({ready:true,name:'测试模板',profile:checked.styleTemplateId?'蓝色标题':'原生 Word 样式',
        mode:checked.templateMode,templateRevision:3,styleTemplateRevision:checked.styleTemplateId?0:undefined,
        tableCount:3,writeCount:1,targetCount:1,targetTables:1,protectedCount:0,requirements:[checked.prompt],issues:[],
        sections:[{level:1,title:'第一章',role:'target',tables:1,paragraphs:1,protected:0,
          tablePlans:[{rows:2,headers:['接口名称','输入','输出']}]}],
        sources:[{ref:'M1',name:'资料.txt',excerpt:'实际资料摘录',truncated:true}]})
    }
    if(options.method==='POST'){
      payload=JSON.parse(options.body)
      if(payload.templateMode==='generate')return {ok:false,status:409,json:async()=>({detail:'模板已更新'})}
      return response({id:'report'})
    }
    return response({documents:[]})
  }
  await import('../../main/resources/static/studio.js')
  await new Promise(done=>setImmediate(done))
  assert.equal(get('model').textContent,'连接失败')
  offline=false
  await get('connection').find('重新连接').onclick()
  assert.equal(get('connection').hidden,true)
  assert.equal(get('model').textContent,'test')
  let warnings=0
  const navigation={preventDefault(){warnings++}}
  listeners.beforeunload(navigation)
  assert.equal(warnings,1)
  await get('example').onclick()
  assert.equal(modal.open,true)
  modal.close()
  await get('preflight').onclick()
  assert.equal(checked.styleTemplateId,'blue')
  assert.equal(payload,undefined)
  await dialogBody.find('开始生成').onclick()
  assert.equal(payload.templateRevision,3)
  assert.equal(payload.styleTemplateRevision,0)
  assert.equal(location.destination,undefined)
  assert.equal(get('prompt').value,'请在所选章节补充我手写的内容')
  payload=undefined
  await get('edit').onclick()
  const [target,reference]=get('scope').querySelectorAll('select')
  listeners.beforeunload(navigation)
  assert.equal(warnings,2)
  target.value='a'
  target.onchange()
  reference.value='b'
  get('prompt').value='参照第二章补充第一章'
  await get('generate').onclick()
  assert.equal(get('prompt').value,'请在所选章节补充我手写的内容')
  await get('edit').onclick()
  assert.deepEqual(scopeValues(get('scope')),{targetId:'a',referenceId:'b'})
  await get('preflight').onclick()
  assert.equal(modal.open,true)
  assert.equal(checked.referenceId,'b')
  assert.equal(payload,undefined)
  assert.equal(checked.clientTurnId,undefined)
  assert.ok([...dialogBody.nodes()].some(n=>n.textContent==='实际资料摘录'))
  assert.ok([...dialogBody.nodes()].some(n=>String(n.textContent).includes('接口名称 · 输入 · 输出')))
  assert.ok([...dialogBody.nodes()].some(n=>n.textContent==='范围内可填表格'))
  await dialogBody.find('生成修改建议').onclick()
  assert.equal(modal.open,false)
  assert.equal(payload.templateRevision,3)
  assert.equal(payload.styleTemplateId,'blue')
  assert.equal(payload.styleTemplateRevision,0)
  assert.equal(payload.referenceId,'b')
  assert.equal(payload.prompt,'参照第二章补充第一章')
  assert.equal(location.destination,'/?id=report')
  listeners.beforeunload(navigation)
  assert.equal(warnings,2)
})
