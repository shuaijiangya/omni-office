import {$, el, btn, icon, dialog, closeDialog, request, spinner, note} from './ui.js'

const endpoint='/v1/studio/model'
export async function openModelSettings(onSaved,onRead){
  const body=dialog('模型设置')
  const box=el('form',null,'modelForm')
  box.autocomplete='off'
  box.onsubmit=e=>e.preventDefault()
  const active=()=>body.contains(box) && $('modal').open
  body.append(box)
  box.append(spinner())
  let current
  try{current=await request(endpoint)}
  catch(error){
    if(active())box.replaceChildren(el('p',error.message,'muted'),btn('重新加载',()=>openModelSettings(onSaved,onRead),'secondary'))
    return
  }
  if(!active())return
  onRead?.(current)
  box.replaceChildren()

  const summary=el('div',null,'modelSummary')
  const intro=el('div')
  intro.append(el('strong','OpenAI 兼容接口'),el('small','Chat Completions · 保存后从下一轮生效'))
  summary.append(icon('nodes'),intro)
  const fields=el('div',null,'modelFields')
  const params=el('div',null,'modelParams')
  const message=el('p',null,'modelMessage')
  message.setAttribute('role','status')
  function status(text='',kind='info'){
    message.dataset.kind=kind
    message.textContent=text
    message.hidden=!text
  }
  const controls=[]
  function field(container,label,type,placeholder,attributes={}){
    const wrapper=el('label')
    const control=el('input')
    control.setAttribute('aria-label',label)
    Object.assign(control,{type,placeholder,spellcheck:false,autocomplete:'off',...attributes})
    wrapper.append(el('span',label),control)
    container.append(wrapper)
    controls.push(control)
    return control
  }
  const url=field(fields,'模型地址','url','https://api.openai.com/v1',{required:true,maxLength:2048})
  const hint=el('small')
  fields.append(hint)
  const name=field(fields,'模型名称','text','填写服务商提供的模型 ID',{required:true,maxLength:200})
  const key=field(fields,'API Key','password','可选，本地服务可留空',{autocomplete:'new-password',maxLength:4096})
  const keyNote=el('div',null,'modelKeyNote')
  const keyHint=el('small')
  let base=current,ignoreKey=false,reset=false,busy=false
  const forget=btn('不使用密钥',()=>{
    ignoreKey=!ignoreKey
    key.value=''
    changed()
  },'link')
  keyNote.append(keyHint,forget)
  fields.append(keyNote)
  const temp=field(params,'温度','number','默认',{min:0,max:2,step:'any'})
  const topP=field(params,'Top P','number','默认',{min:0,max:1,step:'any'})
  const tokens=field(params,'输出上限','number','默认 Token 数',{min:1,max:1000000,step:1})
  const timeout=field(params,'单次超时（秒）','number','90',{min:1,max:90,step:1,required:true})
  const description=el('small','温度 0–2，Top P 0–1，通常只调整一项。留空沿用模型默认值。每次调用最多等待 90 秒。')
  const help=el('small','测试仅发送固定短消息，可能产生费用。报告生成时会将相关内容发至所选地址。','modelUsage')
  const actions=el('footer')
  const restore=btn('恢复默认',()=>fill(current.defaults,true),'link')
  const test=btn('测试连接',()=>run(true),'secondary')
  const save=btn('保存并启用',()=>run(false),'primary')
  actions.append(restore,test,save)
  box.append(summary,fields,el('h3','生成参数'),params,description,help,message,actions)
  $('modal').addEventListener?.('close',()=>{key.value=''},{once:true})

  const same=()=>url.value.trim()===base.baseUrl
  function updateHint(){
    const address=url.value.trim()
    const insecure=/^http:\/\//i.test(address) && !/^http:\/\/(127\.0\.0\.1|localhost|\[::1\])([:/]|$)/i.test(address)
    hint.textContent=insecure?'此地址使用明文 HTTP，请确认网络可信。':'支持基础地址或完整的 /chat/completions 地址。'
    hint.className=insecure?'insecure':''
    const previous=same() && base.keySource!=='none' && !base.needsKey
    forget.hidden=!same() || base.keySource==='none' || !!key.value
    forget.textContent=ignoreKey?(base.needsKey?'重新填写密钥':'保留原密钥'):'不使用密钥'
    key.placeholder=previous && !ignoreKey?'已配置，留空保留原密钥':'无需密钥的服务可留空'
    keyHint.textContent=key.value?'手填密钥只在本次服务运行期间保留。':
      !same()?'地址已变化，原密钥不会发送到新地址。':
      base.needsKey && !ignoreKey?'服务已重启或默认密钥已变化，请重新填写。':
      previous && !ignoreKey?(base.keySource==='startup'?'正在使用启动配置中的密钥。':'当前密钥在服务重启后失效。'):
      '手填密钥仅在服务端内存中保留。'
  }
  function changed(){
    reset=false
    status()
    updateHint()
  }
  function fill(data,restoring=false){
    base=data
    ignoreKey=false
    reset=restoring
    url.value=data.baseUrl
    name.value=data.model
    key.value=''
    temp.value=data.temperature??''
    topP.value=data.topP??''
    tokens.value=data.maxTokens??''
    timeout.value=data.timeoutSeconds
    updateHint()
    if(restoring)status(data.model?'已填入启动配置，保存后恢复默认。':'启动时没有配置模型，保存后将停用当前模型。')
    else if(data.needsKey)status('手填密钥已失效，请重新填写并保存。','error')
    else status()
  }
  for(const control of controls)control.oninput=changed
  url.oninput=()=>{
    key.value=''
    ignoreKey=false
    changed()
  }
  function payload(){
    if(reset)return {revision:current.revision,reset:true}
    const optional=input=>input.value===''?null:Number(input.value)
    const apiKey=key.value.trim()
    const keep=same() && !ignoreKey && base.keySource!=='none'
    const keyMode=apiKey?'replace':keep?(base===current?'keep':'startup'):'none'
    return {revision:current.revision,baseUrl:url.value.trim(),model:name.value.trim(),keyMode,
      ...(apiKey?{apiKey}:{}),temperature:optional(temp),topP:optional(topP),
      maxTokens:optional(tokens),timeoutSeconds:Number(timeout.value)}
  }
  async function run(testing){
    if(busy || !active() || (!reset && !box.reportValidity()))return
    const data=payload()
    busy=true
    const buttons=[test,save,restore,forget,...controls]
    for(const item of buttons)item.disabled=true
    status(testing?'正在验证连接与 JSON 输出…':'正在保存…')
    try{
      const result=await request(endpoint+(testing?'/test':''),data,testing?'POST':'PUT')
      if(testing){
        if(active())status('连接成功 · JSON 输出正常 · '+result.latencyMs+' 毫秒','ok')
        return
      }
      key.value=''
      onSaved(result)
      if(active()){
        closeDialog()
        note(result.model?'已启用 '+result.model:'已恢复启动配置')
      }
    }catch(error){
      if(active())status(error.status===409?'设置已在其他页面更新，请关闭后重新打开。':error.message,'error')
    }finally{
      busy=false
      for(const item of buttons)item.disabled=false
    }
  }
  fill(current)
  if(current.needsKey)key.focus()
  else url.focus()
}
