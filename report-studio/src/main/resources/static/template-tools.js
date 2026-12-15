import {el,btn,guard,icon,dialog,closeDialog} from './ui.js'

export function field(title,input,wide=false){
  const box=el('label',null,'teField'+(wide?' wide':''))
  box.append(el('span',title),input)
  return box
}

export function validFields(container){
  const invalid=container.querySelector(':invalid')
  return !invalid || invalid.reportValidity()
}

export function unsavedChanges(saveLabel,save,proceed){
  const box=dialog('有尚未保存的修改')
  const actions=el('div',null,'resourceFooter teUnsaved')
  const discard=btn('放弃修改',()=>{closeDialog();return proceed()},'link')
  const submit=btn(saveLabel,async()=>{
    closeDialog()
    if(await save())await proceed()
  },'primary')
  actions.append(discard,btn('取消',closeDialog,'secondary'),submit)
  box.append(el('p','保存后可继续操作。取消会保留当前编辑内容。'),actions)
  submit.focus()
}

export function choice(label,options,value,set){
  const node=el('select')
  node.setAttribute('aria-label',label)
  const items=options.map(o=>Array.isArray(o)?o:[o,o])
  if(value!==undefined && value!==null && !items.some(([v])=>String(v)===String(value)))items.unshift([value,value])
  for(const [v,text] of items)node.add(new Option(text,String(v)))
  if(value!=null)node.value=String(value)
  node.onchange=guard(()=>set(items[node.selectedIndex][0]))
  return node
}

export function input(label,value,set,type='text',min,max){
  const node=el('input')
  node.type=type
  node.setAttribute('aria-label',label)
  if(type==='number')node.step='any'
  if(min!=null)node.min=min
  if(max!=null)node.max=max
  node.value=value??''
  node.oninput=()=>set(type==='number'?(node.value===''?null:node.valueAsNumber):node.value)
  return node
}

export function buttonGroup(items,value,set){
  const box=el('div',null,'teSegment')
  for(const [id,label] of items){
    const button=btn(label,async()=>{
      if(await set(id)===false)return
      for(const child of box.children)child.setAttribute('aria-pressed',child===button)
    })
    button.setAttribute('aria-pressed',id===value)
    box.append(button)
  }
  return box
}

const palette={
  '#000000':'黑色','#333333':'深灰色','#595959':'炭灰色','#808080':'灰色',
  '#A6A6A6':'银灰色','#D9D9D9':'浅灰色','#F2F2F2':'雾灰色','#FFFFFF':'白色',
  '#C00000':'深红色','#C65911':'赭橙色','#806000':'深金色','#006100':'深绿色',
  '#006666':'墨青色','#1F4E79':'深蓝色','#002060':'藏蓝色','#7030A0':'紫色',
  '#FF0000':'红色','#ED7D31':'橙色','#FFC000':'金色','#00B050':'绿色',
  '#00B0F0':'天蓝色','#4472C4':'靛蓝色','#0000FF':'蓝色','#C04088':'玫红色',
  '#FF9999':'珊瑚粉','#FFCC99':'浅橙色','#FFFF00':'黄色','#A9D18E':'浅绿色',
  '#80DCD5':'浅青色','#9DC3E6':'浅蓝色','#BCB9E8':'浅紫色','#F6BEDA':'粉色'
}
const rgb=color=>/^#[0-9a-f]{6}$/i.test(color)
export function colorName(color){
  if(!color)return '沿用原文'
  if(color==='auto')return '自动颜色'
  return palette[color.toUpperCase()] || '自定义色'
}

export function colorControl(title,value,change,auto=false){
  const trigger=btn('',open,'teColor')
  trigger.setAttribute('aria-label',title)
  trigger.setAttribute('aria-haspopup','dialog')
  const chip=el('i'),caption=el('span')
  trigger.append(chip,caption,icon('down'))
  function update(){
    chip.style.backgroundColor=rgb(value)?value:value==='auto'?'#000000':''
    chip.classList.toggle('teInherit',!value)
    caption.textContent=colorName(value)
    trigger.setAttribute('aria-description',caption.textContent)
    trigger.title='选择'+title+' · '+caption.textContent
  }
  function choose(color){
    value=color
    update()
    closeDialog()
    change(color)
  }
  function open(){
    const body=dialog('选择'+title)
    const sample=el('div',null,'teColorSample')
    const text=el('strong','示例文字 Aa'),name=el('span')
    sample.append(text,name)
    function preview(color){
      const ink=rgb(color)?color:'#000000'
      const [r,g,b]=ink.slice(1).match(/../g).map(v=>parseInt(v,16))
      text.style.color=ink
      text.style.backgroundColor=(299*r+587*g+114*b)>155000?'#202738':'#fff'
      name.textContent=colorName(color)
    }
    preview(value)
    const grid=el('div',null,'tePalette')
    grid.setAttribute('role','group')
    grid.setAttribute('aria-label','常用颜色')
    let current
    const swatches=Object.entries(palette).map(([color,label],i)=>{
      const selected=value?.toUpperCase()===color
      const swatch=btn('',()=>choose(color),'teSwatch')
      swatch.style.backgroundColor=color
      swatch.title=label
      swatch.setAttribute('aria-label',label)
      swatch.setAttribute('aria-pressed',selected)
      swatch.tabIndex=-1
      if(selected){swatch.append(icon('check'));current=swatch}
      swatch.onmouseenter=swatch.onfocus=()=>preview(color)
      swatch.onkeydown=e=>{
        const offset={ArrowRight:1,ArrowLeft:-1,ArrowUp:-8,ArrowDown:8}[e.key]
        const next=swatches[i+offset]
        if(!next)return
        e.preventDefault()
        swatch.tabIndex=-1
        next.tabIndex=0
        next.focus()
      }
      return swatch
    })
    const entry=current || swatches[0]
    entry.tabIndex=0
    grid.append(...swatches)
    grid.onmouseleave=()=>preview(value)
    grid.onfocusout=()=>preview(value)
    const actions=el('div',null,'teColorActions')
    if(auto){
      for(const option of [null,'auto']){
        const button=btn(colorName(option),()=>choose(option),'link')
        button.setAttribute('aria-pressed',(value??null)===option)
        button.onfocus=()=>preview(option)
        actions.append(button)
      }
    }
    const custom=el('label','更多颜色','teCustomColor')
    const picker=input('更多颜色',rgb(value)?value:'#000000',preview,'color')
    picker.onchange=guard(()=>choose(picker.value.toUpperCase()))
    custom.append(picker)
    actions.append(custom)
    body.append(sample,grid,actions)
    if(current)current.focus()
  }
  update()
  return trigger
}

export async function binary(url,data,signal){
  const response=await fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(data),signal})
  if(!response.ok)throw new Error((await response.json().catch(()=>null))?.detail || '生成文件失败，请检查模板配置。')
  return response.blob()
}
export async function downloadWord(url,data,name){
  const file=await binary(url,data)
  const link=el('a')
  link.href=URL.createObjectURL(file)
  link.download=name.replace(/[\\/:*?"<>|]/g,'_')+'.docx'
  document.body.append(link)
  link.click()
  link.remove()
  setTimeout(()=>URL.revokeObjectURL(link.href),30000)
}
