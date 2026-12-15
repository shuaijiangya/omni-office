import {$,el,btn,icon,spinner,request,dialog,closeDialog,API} from './ui.js'

const roles={write:'撰写正文',heading:'保留标题',target:'可修改',reference:'只读参考',keep:'保持原文',locate:'按提示定位'}

function sectionPlan(result){
  const list=el('div',null,'planList')
  for(const section of result.sections){
    const line=el('div',null,'planLine')
    line.style.paddingLeft=Math.min(section.level-1,5)*13+'px'
    const name=el('div')
    name.append(el('span',[section.number,section.title].filter(Boolean).join(' ')))
    const counts=[]
    if(section.paragraphs)counts.push(section.paragraphs+' 段正文')
    if(section.tables)counts.push(section.tables+(['keep','reference'].includes(section.role)?' 张表格':' 张可填表格'))
    if(section.protected)counts.push(section.protected+' 处受保护')
    if(counts.length)name.append(el('small',counts.join(' · ')))
    if(section.tablePlans?.length){
      const detail=el('details',null,'planTables')
      detail.append(el('summary','查看表格结构'))
      for(const [index,table] of section.tablePlans.entries()){
        const label=table.grouped?'分组样表':(table.headers.map((title,i)=>title.trim() || '第 '+(i+1)+' 列').join(' · '))
        detail.append(el('small','表 '+(index+1)+'（原有 '+table.rows+' 行） '+label))
      }
      name.append(detail)
    }
    const role=el('small',roles[section.role],'planRole')
    role.dataset.role=section.role
    line.append(name,role)
    list.append(line)
  }
  return list
}

function excerpt(source){
  const item=el('details',null,'planExcerpt')
  const summary=el('summary',source.ref+' · '+source.name)
  const tags=[source.excerpt.length+' 字']
  if(source.truncated)tags.push('仅节选')
  if(source.duplicateOf)tags.push('与 '+source.duplicateOf+' 重复')
  if(source.simulated)tags.push('模拟资料')
  summary.append(el('small',tags.join(' · ')))
  item.append(summary,el('pre',source.excerpt))
  return item
}

export async function openPreflight(input,{show,model,submit,reload}){
  const editing=input.templateMode==='edit'
  const body=dialog(editing?'修改前检查':'生成前检查')
  const sheet=el('section',null,'inputCheck')
  const loading=el('div','正在核对模板和资料…','planWaiting')
  loading.prepend(spinner())
  sheet.append(loading)
  body.append(sheet)
  const go=(title,fn,cls='link')=>btn(title,()=>{closeDialog();return fn()},cls)
  const editPrompt=()=>go('返回补充',()=>$('prompt').focus(),'secondary')
  const templates=()=>go('选择模板',()=>show('templates/content'))
  const materials=()=>go('选择资料',()=>show('materials'))
  const stillOpen=()=>body.contains(sheet) && $('modal').open
  let result
  try{
    result=await request(API+'/preflight',input)
  }catch(error){
    if(!stillOpen())return
    const actions=el('div',null,'planTools')
    if(editing && error.status===409)actions.append(go('重新读取目录',reload))
    actions.append(templates())
    if(!editing && input.styleTemplateId)actions.append(go('调整样式',()=>show('templates/styles')))
    actions.append(materials(),editPrompt())
    sheet.replaceChildren(el('p',error.message,'planNotice'),actions)
    return
  }
  if(!stillOpen())return
  const top=el('div',null,'planTop')
  const title=el('h3',result.name)
  title.prepend(icon('doc'))
  top.append(title,el('small',result.profile+' · 本地检查，未调用模型'))
  const totals=el('div',null,'planTotals')
  const chapters=editing?(result.targetCount?[result.targetCount,'修改范围内章节']:[result.sections.length,'原稿章节']):[result.writeCount,'计划撰写章节']
  const tables=editing && result.targetCount?[result.targetTables,'范围内可填表格']:[result.tableCount,'全稿可填表格']
  for(const [n,label] of [chapters,tables,[result.requirements.length,'要求原句'],[result.sources.length,'资料']]){
    const item=el('div')
    item.append(el('strong',n),el('small',label))
    totals.append(item)
  }
  sheet.replaceChildren(top,totals)
  const messages=[...result.issues]
  if(!model)messages.push('尚未配置生成模型，当前可核对输入。')
  if(messages.length){
    const warnings=el('ul',null,'planNotice')
    for(const message of messages)warnings.append(el('li',message))
    sheet.append(warnings)
  }
  function heading(text,button){
    const line=el('div',null,'planTools')
    line.append(el('h3',text),button)
    sheet.append(line)
  }
  heading(editing?'修改范围与参考章':'章节安排',editing?go('调整范围',()=>$('scope').querySelector('select')?.focus()):templates())
  sheet.append(sectionPlan(result))
  if(result.frontMatter || result.protectedCount)sheet.append(el('p','首章前内容及受保护的段落和表格将保留原文。','muted'))
  if(result.requirements.length){
    const list=el('details',null,'planRequirements')
    list.open=result.requirements.length<=6
    list.append(el('summary','核对输入的要求 · '+result.requirements.length+' 项'))
    const entries=el('ol')
    for(const text of result.requirements)entries.append(el('li',text))
    list.append(entries)
    if(!editing)list.append(el('small','按原句拆分，正文生成后可在「核对」页查看引文和缺项。'))
    sheet.append(list)
  }
  heading('参考资料',materials())
  if(result.sources.length){
    sheet.append(el('p','展开文件可查看本次使用的摘录。','muted'),...result.sources.map(excerpt))
  }else sheet.append(el('p',editing?'未选择资料，可依据原稿和修改要求继续。':'未选择资料，可直接提供事实和数据。模板样例仅用于参考结构。','muted'))
  const footer=el('div',null,'resourceFooter planFooter')
  footer.append(editPrompt())
  if(result.ready && model)footer.append(go(editing?'生成修改建议':'开始生成',()=>submit(result),'primary'))
  sheet.append(footer)
}
