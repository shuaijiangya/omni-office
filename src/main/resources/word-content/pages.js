'use strict';
const pageWorkspace = (() => {
  const $ = id => document.getElementById(id);
  const sheet = $('page-sheet'), target = $('style-target'), panel = $('style-panel');
  const switches=['bold','italic','widowControl','keepLines','keepNext','pageBreakBefore'];
  const fields = ['eastAsia','latin','sizePt','color','alignment','spaceBeforePt','spaceAfterPt','leftIndentChars','rightIndentChars',...switches];
  const controls = [...fields.map(key=>'style-'+key),'special-indent','indent-chars','line-rule','line-value'].map($);
  const drafts = new Map();
  window.addEventListener('beforeunload', event => {
    if (drafts.size) { event.preventDefault(); event.returnValue = ''; }
  });
  function canSwitch() {
    return !drafts.size || confirm('切换文档会放弃尚未保存的段落或单元格样式。继续吗？');
  }
  const smallPanel = window.matchMedia('(max-width: 980px)');
  let savedInputs=[];
  let styleRequest, loadedKey='', loadedRevision, queryPending=false;
  let pendingReset=new Set(), styleData=null;
  const unknown='__unknown', mixed='__mixed';
  const labels={eastAsia:'东亚字体',latin:'西文字体',sizePt:'字号',color:'文字颜色',alignment:'对齐方式',bold:'加粗',italic:'斜体',
    spaceBeforePt:'段前间距',spaceAfterPt:'段后间距',leftIndentChars:'左侧缩进',rightIndentChars:'右侧缩进',
    specialIndent:'特殊缩进',lineSpacing:'行距',widowControl:'孤行控制',keepLines:'段中不分页',keepNext:'与下段同页',pageBreakBefore:'段前分页'};
  let record, manifest, pdf, loading, controller, lib, chapterKey='', anchor='', page=1;
  let sequence=0, paint=0, pendingPage=0, syncingOutline=false, pageMode=true, saving=false;
  let candidates=[], retry=false;

  const clean = text => (text || '').replace(/\s+/gu,'');
  const url = () => '/v1/word-content-templates/'+record.templateId;
  function options(key,entries) {
    const select=$('style-'+key);
    select.replaceChildren(new Option('恢复原文设置',''));
    for(const [value,label] of entries) select.add(new Option(label,value));
  }
  function configure(spec) {
    for(const [key,name] of Object.entries(labels)) $('style-clear-field').add(new Option(name,key));
    for(const key of ['eastAsia','latin']) options(key,spec[key].map(name=>[name,name]));
    options('sizePt',Object.entries(spec.namedSizesPt).map(([name,n])=>[n,name+'（'+n+' 磅）']));
    for(const key of switches) options(key,[['true','开启'],['false','关闭']]);
    options('alignment',Object.entries({left:'左对齐',center:'居中',right:'右对齐',both:'两端对齐',distribute:'分散对齐'}));
    for(const [id,items] of [['special-indent',{'':'沿用原文',none:'无',firstLine:'首行缩进',hanging:'悬挂缩进'}],
          ['line-rule',{'':'沿用原文',single:'单倍行距',oneAndHalf:'1.5 倍行距',double:'双倍行距',auto:'多倍行距',exact:'固定值',atLeast:'最小值'}]])
      for(const [value,name] of Object.entries(items)) $(id).add(new Option(name,value));
  }
  function tab(font) {
    $('paragraph-settings').hidden=font;$('font-settings').hidden=!font;
    $('tab-paragraph').setAttribute('aria-pressed',String(!font));$('tab-font').setAttribute('aria-pressed',String(font));
  }
  $('tab-paragraph').onclick=()=>tab(false);$('tab-font').onclick=()=>tab(true);
  function indentAmount(fill) {
    const indent=$('indent-chars'), mode=$('special-indent').value;
    $('indent-unit').textContent='缩进量（字符）';
    indent.disabled=!['firstLine','hanging'].includes(mode);indent.required=!indent.disabled;
    if(indent.disabled)indent.value='';else if(fill && !indent.value)indent.value=2;
  }
  function lineAmount(fill) {
    const line=$('line-value'), rule=$('line-rule').value;
    const preset={single:1,oneAndHalf:1.5,double:2}[rule];
    line.disabled=!['auto','exact','atLeast'].includes(rule);line.required=!line.disabled;
    $('line-unit').textContent=rule==='exact' || rule==='atLeast'?'设置值（磅）':'设置值（倍）';
    line.placeholder='';
    line.max=rule==='auto'?132:1584;
    if(!rule || preset)line.value=preset || '';
    else if(fill)line.value=rule==='auto'?1.25:18;
  }
  $('special-indent').onchange=()=>indentAmount(true);
  $('line-rule').onchange=()=>lineAmount(true);
  function styleActions() {
    const dirty=drafts.has(anchor), blocked=!loadedKey || loadedKey!==anchor || queryPending || saving;
    $('style-fields').disabled=blocked;
    $('style-save').disabled=blocked || !dirty;
    $('style-reset').disabled=blocked;
    $('style-reset').textContent=dirty?'撤销修改':'恢复原样式';
    $('style-status').textContent=dirty?'当前选择有未保存的修改':'';
  }
  function groupOf(input) {
    return ['special-indent','indent-chars'].includes(input.id)?'specialIndent':
      ['line-rule','line-value'].includes(input.id)?'lineSpacing':input.id.replace('style-','');
  }
  function rememberInputs(event) {
    if(!anchor || !loadedKey || saving || !controls.includes(event.target)) return;
    pendingReset.delete(groupOf(event.target));
    keepDraft();
  }
  function keepDraft() {
    const values=controls.map(input=>input.value);
    if(!pendingReset.size && values.every((value,i)=>value===savedInputs[i])) drafts.delete(anchor);
    else drafts.set(anchor,{values,reset:[...pendingReset],revision:loadedRevision});
    styleActions();
  }
  $('style-clear').onclick=()=>{
    const key=$('style-clear-field').value;
    pendingReset.add(key);
    for(const input of controls.filter(c=>groupOf(c)===key)) input.value='';
    indentAmount(false);lineAmount(false);keepDraft();
    $('style-status').textContent='保存后恢复'+labels[key]+'的原文设置';
  };
  $('style-form').addEventListener('input',rememberInputs);
  $('style-form').addEventListener('change',rememberInputs);
  function setMode(pages) {
    pageMode=pages;
    $('mode-pages').setAttribute('aria-pressed',String(pages));
    $('mode-content').setAttribute('aria-pressed',String(!pages));
    $('content-view').hidden=pages;
    $('page-view').hidden=!pages;
    $('pagination-note').hidden=pages || !$('pagination-note').textContent;
    if(record) choices();
  }
  $('mode-content').onclick=()=>setMode(false);
  $('mode-pages').onclick=()=>{setMode(true);if(retry)load();};
  function panelLayout() {
    const overlay=smallPanel.matches && !panel.hidden;
    $('style-backdrop').hidden=!overlay;
    document.body.classList.toggle('style-overlay-open',overlay);
    for(const node of [document.querySelector('.appbar'),document.querySelector('.sidebar'),$('reader')]) node.inert=overlay;
    if(overlay) {
      panel.setAttribute('role','dialog');
      panel.setAttribute('aria-modal','true');
      if(!panel.contains(document.activeElement)) $('close-style').focus({preventScroll:true});
    } else {
      panel.removeAttribute('role');panel.removeAttribute('aria-modal');
    }
  }
  function openPanel(open) {
    panel.hidden=!open;
    $('open-style').setAttribute('aria-expanded',String(open));
    panelLayout();
    if(!open) {
      const loc=new URL(location.href);
      if(loc.hash==='#paragraph-style') loc.hash='';
      history.replaceState(null,'',loc);
      styleRequest?.abort();queryPending=false;loadedKey='';
      $('open-style').focus({preventScroll:true});
    }
  }
  smallPanel.addEventListener('change',panelLayout);
  $('open-style').onclick=()=>{
    if(!panel.hidden) {openPanel(false);return;}
    openPanel(true);choices();if(anchor) writeSelection();
  };
  $('close-style').onclick=()=>openPanel(false);
  $('style-backdrop').onclick=()=>openPanel(false);
  document.addEventListener('keydown',event=>{
    if(event.key==='Escape' && !event.defaultPrevented && !panel.hidden && !document.querySelector('dialog[open]')) {
      event.preventDefault();openPanel(false);
    }
  });
  function range(key) {
    const ranges=manifest?.byAnchor || record?.source?.pagination?.byAnchor || {};
    const members=styleTargets.get(key)?.paragraphKeys?.map(k=>ranges[k]).filter(r=>r?.startPage && r?.endPage);
    if(members?.length) return {startPage:Math.min(...members.map(r=>r.startPage)),endPage:Math.max(...members.map(r=>r.endPage))};
    let at=key;
    while(at) {
      if(ranges[at]) return ranges[at];
      const parent=at.replace(/-(?:r[0-9]+c[0-9]+|b[0-9]+)$/,'');
      if(parent===at) break;
      at=parent;
    }
  }
  function onPage(key,n) {
    const pos=range(key);
    return pos && pos.startPage<=n && pos.endPage>=n;
  }
  function choices() {
    if(!record)return;
    const prior=anchor, items=[];
    for(const [id,p] of styleTargets) {
      const visible=pageMode && manifest ? onPage(id,page) || (!range(id) && p.section===chapterKey) : p.section===chapterKey;
      if((visible && !p.cellParent) || id===anchor) items.push({id,text:clean(p.text),lines:p.text.split('\n').map(clean)});
    }
    candidates=items;
    target.replaceChildren(...items.map(c=>{
      const p=styleTargets.get(c.id), unlocated=pageMode && manifest && !range(c.id);
      return new Option(p.label+' · '+(p.text.trim().slice(0,44) || '空白')+(unlocated?' · 页码未定位':''),c.id);
    }));
    anchor=items.some(c=>c.id===prior)?prior:(items[0]?.id || '');
    target.value=anchor;
    if(!anchor) target.add(new Option('此处没有可编辑的段落或单元格',''));
    if(!panel.hidden) readStyle();
  }
  function selectValue(input, raw, label) {
    if(input.tagName!=='SELECT') {
      input.value=raw===unknown || raw===mixed ? '' : raw;
      input.placeholder=raw===mixed?'混合':raw===unknown?'未记录':'清空可恢复原文';
      return;
    }
    const value=String(raw);
    if(![...input.options].some(o=>o.value===value)) {
      const opt=new Option(label || value,value);
      opt.disabled=raw===unknown || raw===mixed;
      input.add(opt);
    }
    input.value=value;
  }
  function common(rows,property) {
    const values=rows.map(row=>row[property] ?? unknown);
    return values.some(v=>v!==values[0])?mixed:(values[0] ?? unknown);
  }
  function readable(value) {return value===mixed?'混合':value===unknown?'未记录':String(value);}
  function cellScopes(rows) {
    const choice=styleTargets.get(anchor);
    const parentKey=choice.cellParent || (choice.query.table?anchor:null);
    const cell=styleTargets.get(parentKey), box=$('cell-scope'), list=$('scope-target');
    box.hidden=!cell;
    if(!cell)return;
    // Empty Word paragraphs may have no text runs. The SQL view retains their anchors.
    if(choice.query.table) for(const row of rows) {
      const key=row.paragraph_anchor;
      if(!key)continue;
      if(!cell.paragraphKeys.includes(key))cell.paragraphKeys.push(key);
      if(!styleTargets.has(key)) styleTargets.set(key,{section:cell.section,cellParent:parentKey,
        label:'格内段落',text:row.plain_text || '',query:{anchor:key}});
    }
    const opts=[new Option('整个单元格',parentKey)];
    for(const [i,key] of cell.paragraphKeys.entries()) {
      const text=styleTargets.get(key)?.text?.trim() || '空段落';
      opts.push(new Option('只编辑第 '+(i+1)+' 段 · '+text.slice(0,32),key));
    }
    list.replaceChildren(...opts);list.value=anchor;
  }
  $('scope-target').onchange=()=>selectAnchor($('scope-target').value);
  function paragraphProperties(row) {
    // The service stores the winning properties after applying inheritance and local overrides.
    const extra=typeof row.extra_properties==='string'?JSON.parse(row.extra_properties):row.extra_properties;
    const props=extra?.pPr || {}, indent=props.ind?.attributes || {};
    const value={...row};
    for(const [key,col] of [['keepNext','keep_next'],['keepLines','keep_lines'],['widowControl','widow_control'],['pageBreakBefore','page_break_before']]) {
      if(props[key]) value[col]=!['0','off','false'].includes(props[key].attributes?.['w:val']);
    }
    for(const [key,physical,logical] of [['left_indent_chars','left','start'],['right_indent_chars','right','end']]) {
      const chars=indent['w:'+logical+'Chars'] ?? indent['w:'+physical+'Chars'];
      if(chars!=null)value[key]=Number(chars)/100;
    }
    for(const mode of ['firstLine','hanging']) {
      if(indent['w:'+mode+'Chars']!=null) {
        value.indent_chars=Number(indent['w:'+mode+'Chars'])/100;
        value.indent_mode=value.indent_chars===0?'none':mode;
      }
    }
    if(value.indent_first_pt===0 && value.indent_mode==null)value.indent_mode='none';
    if(value.indent_left_pt===0 && value.left_indent_chars==null)value.left_indent_chars=0;
    return value;
  }
  function displayStyle(result) {
    const cell=!!styleTargets.get(anchor)?.query.table;
    const ps=(cell?result.cellText:result.paragraphs).map(paragraphProperties);
    const rs=cell?result.cellText:result.runs || [];
    const runRows=rs.length?rs:ps;
    cellScopes(ps);
    const columns={eastAsia:'font_east_asia',latin:'font_latin',sizePt:'size_pt',color:'color',bold:'bold',italic:'italic',
      alignment:'alignment',spaceBeforePt:'before_pt',spaceAfterPt:'after_pt',leftIndentChars:'left_indent_chars',
      rightIndentChars:'right_indent_chars',pageBreakBefore:'page_break_before',keepNext:'keep_next',keepLines:'keep_lines',widowControl:'widow_control'};
    const textFields=['eastAsia','latin','sizePt','color','bold','italic'];
    const anchors=cell?[...new Set(ps.map(r=>r.paragraph_anchor).filter(Boolean))]:[anchor];
    const overrides=record.paragraphStyles?.revision===loadedRevision?anchors.map(k=>record.paragraphStyles.byAnchor?.[k] || {}):[];
    for(const key of fields) {
      let raw=common(textFields.includes(key)?runRows:ps,columns[key]);
      if(raw===unknown && !textFields.includes(key)) raw=common(overrides,key);
      if(switches.includes(key) && raw!==unknown && raw!==mixed) raw=!!raw;
      const label=key==='sizePt' && typeof raw==='number'?fontSizeLabel(raw):readable(raw);
      selectValue($('style-'+key),raw,label);
    }
    const storedIndents=overrides.map(s=>({mode:s.specialIndent?.mode,chars:s.specialIndent?.chars}));
    const actualIndent=common(ps,'indent_mode'), actualChars=common(ps,'indent_chars');
    const indent=actualIndent===unknown?common(storedIndents,'mode'):actualIndent;
    const chars=actualChars===unknown?common(storedIndents,'chars'):actualChars;
    selectValue($('special-indent'),indent,readable(indent));
    selectValue($('indent-chars'),chars);
    const rule=common(ps,'line_rule'), amount=common(ps,'line_value');
    let mode=rule==='multiple'?({1:'single',1.5:'oneAndHalf',2:'double'}[amount] || 'auto'):rule==='at_least'?'atLeast':rule;
    if(amount===mixed || amount===unknown) mode=amount;
    selectValue($('line-rule'),mode,readable(mode));selectValue($('line-value'),amount);
    indentAmount(false);lineAmount(false);
    const view=$('style-evidence-body'); view.replaceChildren();
    const styleNames=[...new Set(ps.map(p=>cell?p.paragraph_style_id:p.named_style_id).filter(Boolean))];
    if(styleNames.length) view.append(element('p','段落样式 · '+styleNames.join('、')));
    if(cell && ps[0]?.table_style_id) view.append(element('p','表格样式 · '+ps[0].table_style_id));
    for(const [col,name] of [['indent_left_pt','左侧缩进'],['indent_first_pt','首行缩进']]) {
      const pt=common(ps,col);
      if(typeof pt==='number') view.append(element('p',(col==='indent_first_pt' && pt<0?'悬挂缩进':name)+' · '+Math.abs(pt)+' 磅'));
    }
    for(const row of runRows) {
      const group=element('div');
      group.append(element('strong',row.text_value || row.plain_text || '（空段落）'));
      const details=[row.font_east_asia,row.font_latin,fontSizeLabel(row.size_pt),
        row.bold==null?null:row.bold?'粗体':'常规',row.color==='auto'?'自动颜色':row.color].filter(Boolean);
      group.append(element('p',details.join(' · ')));view.append(group);
    }
    $('style-evidence').hidden=false;
    pendingReset=new Set();savedInputs=controls.map(input=>input.value);
    const draft=drafts.get(anchor);
    if(draft && draft.revision===loadedRevision) {
      controls.forEach((input,i)=>{input.value=draft.values[i];}); pendingReset=new Set(draft.reset);
      indentAmount(false);lineAmount(false);
    } else if(draft) {
      drafts.delete(anchor);$('style-query-status').textContent='样式版本已更新，请核对后重新修改。';
    }
    styleActions();
  }
  function highlight() {
    for(const node of document.querySelectorAll('#preview [data-style-target],#preview [data-child-anchor],#page-sheet [data-anchor]'))
      node.toggleAttribute('data-selected',(node.dataset.styleTarget || node.dataset.childAnchor || node.dataset.anchor)===anchor);
  }
  async function readStyle(force=false) {
    const pos=styleTargets.get(anchor);
    if(!force && ((loadedKey && loadedKey===anchor) || (queryPending && styleRequest?.key===anchor))) return;
    styleRequest?.abort();styleRequest=new AbortController();
    const req=styleRequest, doc=record, key=anchor;
    req.key=key;queryPending=!!pos;loadedKey='';styleData=null;
    $('style-evidence').hidden=true;$('cell-scope').hidden=true;
    $('selected-excerpt').textContent=pos?.text || (pos?'（空白）':'');
    $('style-heading').textContent=pos?.query.table?'单元格样式':pos?.cellParent?'格内段落样式':'段落样式';
    $('style-query-status').textContent=pos?'正在读取当前生效样式…':'请选择编辑位置。';
    $('style-fields').hidden=true;styleActions();highlight();
    if(!pos)return;
    const endpoint=url()+'/recognized-styles?'+new URLSearchParams(pos.query);
    $('style-json').href=endpoint;
    try {
      const result=await json(endpoint,{signal:req.signal});
      if(req!==styleRequest || req.signal.aborted || record!==doc || key!==anchor) return;
      const rows=pos.query.table?result.cellText:result.paragraphs;
      if(!rows?.length)throw new Error('这个位置没有可编辑的识别记录。');
      if(!Number.isInteger(result.styleRevision))throw new Error('缺少样式版本，请刷新文档后重试。');
      loadedKey=key;loadedRevision=result.styleRevision;queryPending=false;styleData=result;
      $('style-query-status').textContent='';
      displayStyle(result);$('style-fields').hidden=false;
    } catch(e) {
      if(req!==styleRequest || req.signal.aborted || key!==anchor || record!==doc)return;
      queryPending=false;loadedKey='';styleActions();$('style-query-status').textContent=e.message;
    }
  }
  function writeSelection() {
    const pos=styleTargets.get(anchor);
    if(!pos)return;
    const loc=new URL(location.href);
    for(const k of ['anchor','table','row','column']) loc.searchParams.delete(k);
    for(const [k,v] of Object.entries(pos.query)) loc.searchParams.set(k,v);
    if(pos.section) loc.searchParams.set('section',pos.section);else loc.searchParams.delete('section');
    loc.hash='paragraph-style';history.replaceState(null,'',loc);
  }
  target.onchange=()=>selectAnchor(target.value);
  function selectAnchor(key) {
    const pos=styleTargets.get(key);
    if(!pos)return;
    const reader=$('reader'),top=reader.scrollTop;
    syncChapter(pos.section);
    reader.scrollTop=top;anchor=key;
    openPanel(true);choices();writeSelection();highlight();
  }
  function restore(address) {
    const q=address.searchParams;
    const key=q.has('table')?q.get('table')+'-r'+q.get('row')+'c'+q.get('column'):q.get('anchor') || q.get('section');
    if(styleTargets.has(key)){
      setMode(false);selectAnchor(key);
      const pos=styleTargets.get(key), nodes=[...$('preview').querySelectorAll('[data-style-target],[data-child-anchor]')];
      const hit=nodes.find(n=>(n.dataset.childAnchor || n.dataset.styleTarget)===key) || nodes.find(n=>n.dataset.styleTarget===pos.cellParent);
      hit?.scrollIntoView({block:'nearest'});return;
    }
    openPanel(true);choices();
    if(key) $('style-query-status').textContent='未找到链接指定的位置，请重新选择。';
  }
  function syncChapter(owner) {
    if(owner===chapterKey) return;
    const button=[...$('outline').children].find(item=>item.dataset.chapter===owner);
    if(!button)return;
    syncingOutline=true;
    try {button.click();} finally {syncingOutline=false;}
    const loc=new URL(location.href);
    if(owner)loc.searchParams.set('section',owner);else loc.searchParams.delete('section');
    history.replaceState(null,'',loc);
  }
  function nav() {
    const total=manifest?.pageCount || 0;
    $('page-total').textContent=total?' / 共 '+total+' 页':'';
    $('page-number').value=page;
    $('page-number').max=total;
    $('page-number').disabled=!total;
    $('page-prev').disabled=!total || page<=1;
    $('page-next').disabled=!total || page>=total;
  }
  function remember() {
    const loc=new URL(location.href);
    loc.searchParams.set('page',page);
    history.replaceState(null,'',loc);
  }
  function goto(n,follow=true) {
    if(!manifest)return;
    page=Math.max(1,Math.min(manifest.pageCount,Math.trunc(n)||1));
    if(follow) {
      const here=candidates.find(c=>c.id===anchor);
      const inChapter=here && onPage(here.id,page);
      if(!inChapter) {
        anchor='';
        const first=[...styleTargets].find(([key,p])=>p.text.trim() && onPage(key,page));
        syncChapter(first?.[1].section || '');
      }
    }
    remember();nav();choices();if(follow && !panel.hidden && anchor)writeSelection();draw();
  }
  $('page-prev').onclick=()=>goto(page-1);
  $('page-next').onclick=()=>goto(page+1);
  $('page-number').onchange=e=>goto(Number(e.target.value));
  $('page-number').onkeydown=e=>{if(e.key==='Enter'){e.preventDefault();e.target.blur();}};
  function chapter(key,trusted) {
    chapterKey=key;
    if(syncingOutline)return;
    if(trusted) pendingPage=0;
    anchor=key;
    if(trusted && !panel.hidden && anchor)writeSelection();
    if(manifest) goto(range(key)?.startPage || 1,false);
    else choices();
  }
  function notice(message) { $('page-status').textContent=message; }
  async function draw() {
    if(!pdf)return;
    const token=++paint, n=page;
    sheet.hidden=true;
    notice('正在显示第 '+n+' 页…');
    try {
      const physical=await pdf.getPage(n);
      if(token!==paint)return;
      const viewport=physical.getViewport({scale:1});
      const pixels=Math.min(2.5,Math.max(1.7,window.devicePixelRatio));
      const canvas=document.createElement('canvas'), ctx=canvas.getContext('2d');
      canvas.width=Math.ceil(viewport.width*pixels);canvas.height=Math.ceil(viewport.height*pixels);
      canvas.setAttribute('aria-label','第 '+n+' 页的完整 Word 版面');
      await physical.render({canvasContext:ctx,viewport,transform:[pixels,0,0,pixels,0,0]}).promise;
      if(token!==paint)return;
      const layer=document.createElement('div');
      layer.className='page-lines';
      sheet.replaceChildren(canvas,layer);sheet.hidden=false;sheet.dataset.page=String(n);
      notice('');
      const {items}=await physical.getTextContent();
      if(token!==paint)return;
      for(const item of items) {
        const text=clean(item.str);
        if(!text || !item.width)continue;
        const m=lib.Util.transform(viewport.transform,item.transform);
        const h=Math.hypot(m[2],m[3]) || item.height;
        const line=document.createElement('span');
        line.textContent=item.str;
        line.style.left=100*m[4]/viewport.width+'%';
        line.style.top=100*(m[5]-h*.87)/viewport.height+'%';
        line.style.width=100*item.width/viewport.width+'%';
        line.style.height=100*h/viewport.height+'%';
        const pageItems=candidates.filter(c=>!styleTargets.get(c.id)?.cellParent && onPage(c.id,n));
        const exact=pageItems.filter(c=>c.text===text || c.lines.includes(text));
        const matches=exact.length || text.length<3 ? exact : pageItems.filter(c=>c.text.includes(text));
        if(matches.length===1) {
          line.dataset.anchor=matches[0].id;
          if(line.dataset.anchor===anchor)line.dataset.selected='';
          line.title=styleTargets.get(matches[0].id).label+' · 编辑样式';
          line.onclick=()=>selectAnchor(line.dataset.anchor);
        } else if(matches.length>1) {
          line.title='按位置选择同文段落或单元格';line.dataset.ambiguous='';
          line.onclick=()=>{
            styleRequest?.abort();queryPending=false;loadedKey='';anchor='';openPanel(true);
            target.replaceChildren(new Option('请选择编辑位置',''),...matches.map(m=>
              new Option(styleTargets.get(m.id).label+' · '+m.id,m.id)));
            readStyle(true);$('style-query-status').textContent='本页多处出现相同文字，请按位置选择。';
          };
        }
        layer.append(line);
      }
    } catch(e) { if(token===paint){retry=true;notice('此页未能显示，可点击「逐页预览」重试或切换到章节内容。');} }
  }
  async function load() {
    const seq=++sequence;
    ++paint;
    controller?.abort();
    controller=new AbortController();
    const signal=controller.signal;
    const prior=loading;loading=null;pdf=null;manifest=null;retry=false;
    prior?.destroy().catch(()=>{});
    nav();sheet.hidden=true;sheet.replaceChildren();delete sheet.dataset.page;
    $('layout-source').textContent='';notice('正在载入 Word 版面…');
    const endpoint=url();
    try {
      const [meta,module]=await Promise.all([json(endpoint+'/preview',{signal}),import('/word-content-templates/pdf/pdf.min.mjs')]);
      if(seq!==sequence)return;
      lib=module;lib.GlobalWorkerOptions.workerSrc='/word-content-templates/pdf/pdf.worker.min.mjs';
      loading=lib.getDocument({url:endpoint+'/preview.pdf?revision='+meta.revision,isEvalSupported:false});
      const loaded=await loading.promise;
      if(seq!==sequence)return;
      if(loaded.numPages!==meta.pageCount)throw new Error('页数与预览文件不一致');
      pdf=loaded;manifest=meta;
      const verified=meta.method==='VERIFIED_ORIGINAL_LAYOUT', original=record.source.pagination?.savedPageCount;
      $('layout-source').textContent=verified?'已核对的原件版面':
        '本机排版'+(original && original!==meta.pageCount?' · 原文件记录 '+original+' 页':'');
      if(record.paragraphStyles?.revision!==meta.revision) {
        const fresh=await json(endpoint,{signal});
        if(seq!==sequence)return;
        record.paragraphStyles=fresh.paragraphStyles;
        if(fresh.paragraphStyles.revision!==meta.revision){load();return;}
      }
      goto(pendingPage || range(anchor)?.startPage || range(chapterKey)?.startPage || 1,false);
      pendingPage=0;
    } catch(e) {
      if(seq!==sequence)return;
      retry=true;notice(e.message+'。可点击「逐页预览」重试，或切换到章节内容。');
    }
  }
  function open(data) {
    record=data;anchor='';chapterKey='';page=1;
    drafts.clear();
    styleRequest?.abort();loadedKey='';queryPending=false;styleData=null;saving=false;
    panel.hidden=true;$('open-style').setAttribute('aria-expanded','false');panelLayout();
    pendingPage=Number(new URL(location.href).searchParams.get('page'));
    $('open-style').disabled=false;
    setMode(true);load();
  }
  function patch() {
    const result={};
    for(const key of Object.keys(labels)) {
      if(pendingReset.has(key)){result[key]=null;continue;}
      if(!controls.some((input,i)=>groupOf(input)===key && input.value!==savedInputs[i])) continue;
      if(key==='lineSpacing'){
        const rule=$('line-rule').value;
        result[key]=rule ? {rule:['single','oneAndHalf','double'].includes(rule)?'auto':rule,value:Number($('line-value').value)}:null;
      } else if(key==='specialIndent') {
        const mode=$('special-indent').value;
        result[key]=!mode?null:mode==='none'?{mode}:{mode,chars:Number($('indent-chars').value)};
      } else {
        const value=$('style-'+key).value;
        result[key]=!value?null:switches.includes(key)?value==='true':
          key.endsWith('Pt') || key.endsWith('Chars')?Number(value):value;
      }
    }
    return result;
  }
  async function save(reset=false) {
    const pos=styleTargets.get(anchor);
    if(!pos || loadedKey!==anchor || saving || !styleData)return;
    const doc=record,key=anchor;
    const body={...pos.query,revision:loadedRevision,...(reset?{reset:true}:{patch:patch()})};
    if(!reset && !Object.keys(body.patch).length)return;
    saving=true;styleActions();$('style-status').textContent='正在保存…';
    try {
      const state=await json(url()+'/paragraph-style',{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
      if(doc!==record)return;
      doc.paragraphStyles=state;drafts.delete(key);loadedKey='';
      if(!panel.hidden)await readStyle(true);
      if(doc!==record)return;
      if(key===anchor && loadedKey===key)$('style-query-status').textContent=reset?'已恢复原文样式':'已保存当前样式';
      pendingPage=page;load();
    } catch(e) {
      if(doc!==record || key!==anchor)return;
      if(e.status===409) {
        await readStyle(true);
        if(doc!==record || key!==anchor)return;
      }
      $('style-query-status').textContent=e.message;
    } finally {if(doc===record){saving=false;styleActions();}}
  }
  $('style-form').onsubmit=e=>{e.preventDefault();save();};
  $('style-reset').onclick=()=>{
    if(drafts.delete(anchor) && styleData) displayStyle(styleData);
    else save(true);
  };
  return {configure,open,chapter,restore,canSwitch,content:()=>setMode(false),edit:selectAnchor};
})();
