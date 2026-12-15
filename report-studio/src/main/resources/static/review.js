import {el,btn} from './ui.js'

export function reviewItems(review={}){
  const labels={issues:'编号与追踪',business:'业务核对',claims:'来源与依据',pending:'待确认'}
  return Object.entries(labels).flatMap(([key,category])=>
    (review[key]||[]).map(item=>({...item,category,kind:key})))
}

function at(positions,ref){
  const block=positions.get(ref.id)
  return ref.row==null?block?.text:block?.rows?.[ref.row]?.[ref.column]
}

// Earlier adapters stored only an excerpt. Compare the full original cell or paragraph across versions.
export function compareEvidence(coverage,blocks,originalBlocks){
  const positions=new Map(blocks.map(b=>[b.id,b]))
  const original=originalBlocks && new Map(originalBlocks.map(b=>[b.id,b]))
  return coverage.map(item=>{
    const matches=[],missing=[]
    for(const ref of item.gap?[]:item.evidence||[item]){
      const text=at(positions,ref)
      const found=ref.quote && (!original || at(original,ref)===text) &&
        (text===ref.quote || (!item.evidence && text?.includes(ref.quote)))
      if(found)matches.push(ref)
      else missing.push(ref)
    }
    return {...item,matches,missing,status:item.gap?'gap':missing.length?'changed':'found'}
  })
}

export function appendRevision(current,suggestion,limit=6000){
  if(current.includes(suggestion))return current
  const text=current+(current && !current.endsWith('\n')?'\n':'')+suggestion
  if(text.length>limit)throw new Error('合并后超出修改要求的长度限制，请先精简输入。')
  return text
}

export function evidenceList(items,blocks,{jump,revise,baseline,originalBlocks}){
  const list=el('section',null,'evidenceList')
  const results=compareEvidence(items,blocks,originalBlocks)
  const found=results.filter(r=>r.status==='found').length
  list.append(el('h3',baseline?'对照初稿 '+baseline:'逐项对照需求'),
    el('p',found+' 项可定位全部引文，'+(results.length-found)+' 项需核对。','muted'),
    el('small',baseline?'仅比对原位置的文字。初稿缺项是否已经解决，仍需核实。':'点击引文可定位到原段落或单元格，请核实它能否支持对应要求。'))
  for(const result of results){
    const card=el('details',null,'record')
    const header=el('summary',result.requirement)
    card.append(header)
    card.open=result.status!=='found'
    if(result.gap)card.append(el('p',(baseline?'初稿缺项 · ':'')+result.gap,'warning'))
    for(const ref of result.matches)card.append(btn(ref.quote,()=>jump(ref),'evidence'))
    if(result.missing.length){
      card.append(el('p','以下引文的文字或位置已变化，请重新核对。','warning'))
      for(const ref of result.missing)card.append(el('p',ref.quote,'priorQuote'))
    }
    if(revise && card.open){
      const why=result.gap?'核对记录为「'+result.gap+'」。':'原引文已变化。'
      const text='请核对并修订与原要求「'+result.requirement+'」相关的内容。'+why+'请以当前稿件和已有资料为准，已满足要求的部分保持原文，缺少依据的内容标为待确认。'
      card.append(btn('带入修订',()=>revise(text),'link toRevision','edit'))
    }
    list.append(card)
  }
  return list
}
