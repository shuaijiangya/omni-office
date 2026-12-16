'use strict';
const base = '/v1/word-content-templates';
const byId = id => document.getElementById(id);
const library = byId('library'), file = byId('file');
const deleteRecord = byId('delete-record');
let requestNumber = 0;
let reportRecord;
let paragraphs = new Map();
let styleTargets = new Map();
let slotLabels = new Map();
let inspectedStory = 'word/document.xml';
let fontSizeNames = new Map();
const narrowScreen = window.matchMedia('(max-width: 740px)');
const chapterList = byId('chapter-list');
function sizeChapterList() { chapterList.open = !narrowScreen.matches; }
sizeChapterList();
narrowScreen.addEventListener('change', sizeChapterList);

function filterChapters() {
  const query = byId('chapter-search').value.trim().toLocaleLowerCase();
  const outline = byId('outline');
  let matches = 0;
  for (const button of outline.children) {
    button.hidden = !button.textContent.toLocaleLowerCase().includes(query);
    if (!button.hidden) matches++;
  }
  byId('no-matches').hidden = !query || matches > 0;
  outline.scrollTop = 0;
}
byId('chapter-search').addEventListener('input', filterChapters);

byId('open-report').onclick = () => reportWorkspace.open(reportRecord, true);
byId('open-word-agent').onclick = () => reportWorkspace.open(reportRecord, true, 'agent');
byId('report-list-open').onclick = () => reportWorkspace.open(reportRecord);
byId('open-format').onclick = () => {
  byId('recognized-format').hidden = false;
  byId('tool-title').textContent = '原文样式';
  byId('tool-dialog').showModal();
};

function fontSizeLabel(points) {
  if (points == null) return '—';
  const name = fontSizeNames.get(Number(points));
  return name ? name + '（' + points + ' 磅）' : points + ' 磅';
}

function element(tag, text) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  return node;
}
function status(text, error = false) {
  byId('status').textContent = text;
  byId('status').dataset.error = String(error);
}
async function json(url, options) {
  const response = await fetch(url, options);
  if (!response.ok) {
    const type = response.headers.get('content-type') || '';
    const problem = type.includes('json') ? await response.json() : {};
    const error = new Error(problem.detail || '请求失败（' + response.status + '）');
    error.status = response.status;
    throw error;
  }
  return response.status === 204 ? null : response.json();
}

function pageLabel(pagination, anchor, table = false) {
  const range = pagination?.byAnchor?.[anchor];
  let text = '原文页码未定位';
  if (range?.startPage && pagination.pageCount > 0) {
    const pages = range.startPage === range.endPage ? range.startPage : range.startPage + '–' + range.endPage;
    text = '第 ' + pages + ' 页 / 共 ' + pagination.pageCount + ' 页';
  } else if (range?.earliestStartPage && pagination.pageCount > 0) {
    const start = range.earliestStartPage + '–' + range.latestStartPage;
    const end = range.earliestEndPage + '–' + range.latestEndPage;
    text = (start === end && !table ? '位置待核对，可能在第 ' + start + ' 页' :
      '起页待核对（' + start + '），止页待核对（' + end + '）') + ' / 共 ' + pagination.pageCount + ' 页';
  }
  const label = element('small', text);
  label.className = 'source-page';
  label.title = ['TOC_COMPATIBLE_LAYOUT','DOCUMENT_LAYOUT'].includes(pagination?.method) ? '本机排版位置' : text;
  return label;
}
function activateStyle(node, key) {
  node.dataset.styleTarget = key;
  node.tabIndex = 0;
}
function openContentStyle(event) {
  if (event.type === 'keydown' && !['Enter',' '].includes(event.key)) return;
  if (event.target.closest('button,a,select,input,summary,caption')) return;
  const node = event.target.closest('[data-style-target]');
  if (!node) return;
  event.preventDefault();
  pageWorkspace.edit(node.dataset.styleTarget);
}
function editParagraphButton(key) {
  const edit=element('button','只编辑本段');
  edit.type='button';edit.className='format-button';
  edit.onclick=()=>pageWorkspace.edit(key);
  return edit;
}
byId('preview').addEventListener('click', openContentStyle);
byId('preview').addEventListener('keydown', openContentStyle);

function renderBlock(block, pagination, anchor = block.sourceAnchor, cellKey = null) {
  if (block.type === 'paragraph') {
    const p = element('p', (block.numberLabel ? block.numberLabel + ' ' : '') + (block.text || '（空段落）'));
    if (!cellKey && styleTargets.has(anchor)) activateStyle(p, anchor);
    if (cellKey) p.dataset.childAnchor=anchor;
    p.append(blockTools(pagination, anchor, block.styleRef, false, cellKey));
    return p;
  }
  const frame = element('div'), table = element('table');
  frame.className = 'table-scroll';
  table.createCaption().append(blockTools(pagination, anchor, block.styleRef, true));
  let occupied = new Map();
  block.rows.forEach((row, rowIndex) => {
    const tr = table.insertRow();
    let column = 0;
    const next = new Map();
    for (const [start, range] of occupied) if (range.endRow > rowIndex) next.set(start, range);
    for (const cell of row.cells) {
      // Missing grid positions (gridBefore) need a spacer, but row-spanned cells already occupy theirs.
      while (column < cell.columnIndex) {
        const prior = occupied.get(column);
        if (prior) { column = prior.endColumn; continue; }
        const nextStart = Math.min(cell.columnIndex, ...Array.from(occupied.keys()).filter(start => start > column));
        const spacer = tr.insertCell();
        spacer.colSpan = nextStart - column;
        spacer.setAttribute('aria-hidden','true');
        column = nextStart;
      }
      const td = element(row.role === 'header' ? 'th' : 'td');
      const key = anchor + '-r' + rowIndex + 'c' + cell.columnIndex;
      activateStyle(td,key);
      td.setAttribute('aria-label','第 '+(rowIndex+1)+' 行，第 '+(cell.columnIndex+1)+' 列，编辑单元格样式');
      td.rowSpan = cell.rowSpan;
      td.colSpan = cell.colSpan;
      if (cell.blocks) {
        cell.blocks.forEach((child, i) => td.append(renderBlock(child, pagination,
          child.sourceAnchor || key + '-b' + i, key)));
      } else if (styleTargets.get(key)?.paragraphKeys?.length>1) {
        for (const childKey of styleTargets.get(key).paragraphKeys) {
          const child=element('div');child.className='cell-paragraph';child.dataset.childAnchor=childKey;
          child.append(element('span',styleTargets.get(childKey).text || '（空段落）'),editParagraphButton(childKey));
          td.append(child);
        }
      } else {
        td.textContent = cell.text || '（空单元格）';
      }
      tr.append(td);
      column = cell.columnIndex + cell.colSpan;
      if (cell.rowSpan > 1) next.set(cell.columnIndex, {endRow: rowIndex + cell.rowSpan - 1, endColumn: column});
    }
    occupied = next;
  });
  frame.append(table);
  return frame;
}
function display(data) {
  const address = new URL(location.href);
  if (reportRecord && reportRecord.templateId !== data.templateId) {
    address.searchParams.delete('section');
    for (const key of ['page','anchor','table','row','column']) address.searchParams.delete(key);
    address.hash = '';
  }
  address.searchParams.set('id', data.templateId);
  history.replaceState(null, '', address);
  templateNavigation.select('applyContent', data.templateId);
  byId('title').textContent = data.name;
  byId('reader-canvas').hidden = false;
  showReport(data);
  pageWorkspace.open(data);
  const pagination = data.source.pagination;
  byId('chapter-search').value = '';
  byId('no-matches').hidden = true;
  byId('chapter-count').textContent = data.sections.length;
  byId('doc-meta').hidden = false;
  byId('doc-meta').textContent = [data.sections.length + ' 个章节',
    pagination?.pageCount ? pagination.pageCount + ' 页' : '页数未定位'].join('　·　');
  const note = byId('pagination-note');
  const savedCount = pagination?.savedPageCount ? '文件属性记录 ' + pagination.savedPageCount + ' 页。' : '';
  let pageNote = '';
  if (pagination?.method === 'VERIFIED_ORIGINAL_LAYOUT') {
    pageNote = '已按同一份原件的固定版面核对，共 ' + pagination.pageCount + ' 页（含封面和目录）。';
  } else if (pagination?.method === 'SAVED_WORD_BREAKS') {
    pageNote = '原 Word 共 ' + pagination.pageCount + ' 页（含封面和目录）。章节和表格按文件保存的换页位置定位。';
    if (pagination.unlocatedBreakCount) pageNote += '分页信息不完整的位置显示待核对范围。';
  } else if (pagination?.method === 'UNAVAILABLE') {
    pageNote = savedCount + '本机未能完成分页，章节与表格仍可预览。';
  } else if (pagination?.method === 'TOC_COMPATIBLE_LAYOUT') {
    pageNote = savedCount + '本机按兼容方式排版目录后共 ' + pagination.pageCount + ' 页。下方位置按本机排版标注。';
  } else if (pagination?.savedPageCount && pagination.savedPageCount !== pagination.pageCount) {
    pageNote = savedCount + '本机按原件排版得到 ' + pagination.pageCount + ' 页。下方位置按本机排版标注。';
  }
  note.textContent = pageNote;
  note.hidden = !pageNote || byId('mode-pages').getAttribute('aria-pressed')==='true';
  const downloads = byId('downloads'), outline = byId('outline'), preview = byId('preview');
  downloads.replaceChildren(); outline.replaceChildren(); preview.replaceChildren();
  const link = base + '/' + encodeURIComponent(data.templateId);
  for (const [label, href, name] of [['原始 Word',link+'/source',data.source.fileName],['查看 JSON',link,null]]) {
    const a = element('a',label);
    a.href = href;
    if (name) a.download = name;
    else { a.target = '_blank'; a.rel = 'noopener'; }
    downloads.append(a);
  }
  const exportButton = element('button','导出当前文档');
  exportButton.type='button'; exportButton.className='format-button';
  exportButton.onclick=async () => {
    exportButton.disabled=true;
    try {
      const response=await fetch(link+'/export',{method:'POST',headers:{'Content-Type':'application/json'},
        body:JSON.stringify({sourceSha256:data.source.sha256,edits:{}})});
      if(!response.ok) throw new Error('导出失败（HTTP '+response.status+'）');
      const href=URL.createObjectURL(await response.blob()), download=element('a');
      download.href=href;download.download=data.name+'-已排版.docx';
      document.body.append(download);download.click();download.remove();setTimeout(()=>URL.revokeObjectURL(href),30000);
    } catch(error) {if(reportRecord===data)status(error.message,true);}
    finally {exportButton.disabled=false;}
  };
  downloads.append(exportButton);
  const sections = [...data.sections];
  if (data.frontMatter.length || [...styleTargets.values()].some(p=>!p.section))
    sections.unshift({title: sections.length ? '首章前内容' : '全文', level:1, blocks:data.frontMatter});
  for (const section of sections) {
    const title = (section.numberLabel ? section.numberLabel + ' ' : '') + section.title;
    const button = element('button',title);
    button.style.setProperty('--level', Math.max(0, section.level - 1));
    button.title = title;
    button.dataset.chapter = section.sourceAnchor || '';
    button.onclick = event => {
      outline.querySelector('[aria-current]')?.removeAttribute('aria-current');
      button.setAttribute('aria-current','true');
      if (event.isTrusted && narrowScreen.matches) {
        chapterList.open = false;
        chapterList.querySelector('summary').focus({preventScroll:true});
      }
      if (event.isTrusted) {
        const next = new URL(location.href);
        if (section.sourceAnchor) next.searchParams.set('section', section.sourceAnchor);
        else next.searchParams.delete('section');
        history.replaceState(null,'',next);
      }
      pageWorkspace.chapter(section.sourceAnchor || '', event.isTrusted);
      const heading = element('h3', title);
      if (section.sourceAnchor) {
        activateStyle(heading,section.sourceAnchor);
        heading.append(blockTools(pagination, section.sourceAnchor, section.styleRef));
      }
      preview.replaceChildren(heading);
      const blocks=[...section.blocks];
      const included=new Set(blocks.map(b=>b.sourceAnchor));
      for(const [key,item] of styleTargets) {
        if(item.query.anchor && !item.cellParent && !item.text.trim() && !included.has(key) && item.section===(section.sourceAnchor || '') && key!==section.sourceAnchor)
          blocks.push({type:'paragraph',text:'',sourceAnchor:key});
      }
      if(blocks.length!==section.blocks.length)
        blocks.sort((a,b)=>a.sourceAnchor.localeCompare(b.sourceAnchor,'en',{numeric:true}));
      for (const block of blocks) preview.append(renderBlock(block, pagination));
      if (!blocks.length) preview.append(element('p', '本节没有直属正文或表格。'));
      byId('reader').scrollTop = 0;
    };
    outline.append(button);
  }
  if (sections.length) {
    const chapter=new URL(location.href).searchParams.get('section');
    const selected = [...outline.children].find(b=>b.dataset.chapter===chapter) || outline.firstElementChild;
    selected.click();
    if (chapterList.open) outline.scrollTop = Math.max(0,selected.offsetTop - outline.clientHeight / 2);
  }
  else preview.append(element('p','原件中没有可预览的正文或表格。'));
  if (address.searchParams.has('report') || ['#report', '#manual-edit'].includes(location.hash)) reportWorkspace.open(data, !address.searchParams.has('report'));
  if (address.hash === '#paragraph-style') pageWorkspace.restore(address);
}
function blockTools(pagination, anchor, ref, table = false, cellKey = null) {
  const container = element('span');
  container.className = 'block-tools';
  container.append(pageLabel(pagination, anchor, table));
  if(cellKey && styleTargets.has(anchor)) container.append(editParagraphButton(anchor));
  if (!ref || !reportRecord?.format?.native) return container;
  const button = element('button','查看格式');
  button.type = 'button';
  button.className = 'format-button';
  button.onclick = () => openFormat('word/document.xml',ref);
  container.append(button);
  if(!table && !cellKey && styleTargets.has(anchor)) {
    const edit=element('button','修改样式');
    edit.type='button';edit.className='format-button';
    edit.onclick=()=>pageWorkspace.edit(anchor);
    container.append(edit);
  }
  return container;
}
function openFormat(part,ref) {
    inspectedStory=part;
    const select = byId('native-node');
    select.replaceChildren();
    const story = reportRecord.format.native.stories[part], nodes = story.nodes;
    const labels = {p:'段落',r:'文字',tbl:'表格',tr:'行',tc:'单元格'};
    for (const [key,node] of Object.entries(nodes)) {
      if (ref && key !== ref && !key.startsWith(ref+'/')) continue;
      const sample=story.text?.[key] || (part==='word/document.xml' && slotLabels.get(key));
      select.add(new Option(labels[node.type] + ' · ' + (sample ? sample.slice(0,50) : key),key));
    }
    showNativeStyle();
    byId('format-dialog').showModal();
}
byId('inspect-story').onclick = () => openFormat(byId('native-story').value,null);
function showNativeStyle() {
  const key = byId('native-node').value, native = reportRecord.format.native;
  const nodes = native.stories[inspectedStory].nodes;
  const detail = {};
  const names = {pPr:'段落属性',rPr:'字符属性',tblPr:'表格属性',tblGrid:'表格列宽',
    trPr:'行属性',tcPr:'单元格属性',tblPrEx:'表格属性例外'};
  const chain = [];
  for (let parts=key.split('/');parts.length;parts.pop()) {
    const part=nodes[parts.join('/')];
    if (part) chain.unshift(part);
  }
  const styleIds = [];
  for (const node of chain) {
    for (const [attr,label] of Object.entries(names))
      if (node[attr]) detail[label] = native.definitions[node[attr]];
    const defaultKind = {p:'paragraph',tbl:'table'}[node.type];
    const style = node.styleId || (defaultKind && native.defaultStyles?.[defaultKind]);
    if (style) styleIds.push(style);
  }
  byId('native-style').textContent = styleIds.length ? '应用的样式：'+styleIds.join(' / ') : '使用文档默认格式';
  const applied = {};
  for (let id of styleIds) {
    while (id && !applied[id] && native.namedStyles?.[id]) {
      const definition = native.definitions[native.namedStyles[id]];
      applied[id] = definition;
      id = definition.children?.find(c=>c.tag==='w:basedOn')?.attributes?.['w:val'];
    }
  }
  if (Object.keys(applied).length) detail['命名样式及其继承定义'] = applied;
  if (native.docDefaults) detail['文档默认值'] = native.definitions[native.docDefaults];
  const values = element('table');
  const head = values.insertRow();
  head.append(element('th','格式来源'),element('th','原文设置'));
  function describe(source, prop) {
    const a=prop.attributes || {}, val=a['w:val'];
    if (prop.tag==='w:rFonts') {
      const fontLabels = {ascii:'西文',eastAsia:'东亚文字',hAnsi:'高 ANSI',cs:'复杂文字',
        asciiTheme:'西文主题',eastAsiaTheme:'东亚主题',hAnsiTheme:'高 ANSI 主题',cstheme:'复杂文字主题'};
      const fonts=Object.entries(a).map(([k,v])=>(fontLabels[k.replace('w:','')] || k)+' '+v);
      return fonts.join('，');
    }
    if ((prop.tag==='w:sz' || prop.tag==='w:szCs') && val!==undefined)
      return (prop.tag==='w:sz'?'字号 ':'复杂文字字号 ')+fontSizeLabel(Number(val)/2);
    if (prop.tag==='w:color') return '颜色 '+(a['w:themeColor'] || val || '');
    if (prop.tag==='w:b' || prop.tag==='w:i') return (prop.tag==='w:b'?'加粗':'斜体')+
        (['0','off','false'].includes(val)?'关闭':'开启');
    if (prop.tag==='w:jc') return '对齐 '+({left:'左对齐',center:'居中',right:'右对齐',both:'两端对齐',distribute:'分散对齐'}[val] || val);
    if (prop.tag==='w:shd' && a['w:fill']) return '底纹 '+a['w:fill'];
    if (prop.tag==='w:spacing' && source!=='字符属性') return Object.entries(a)
        .map(([k,v])=>({'w:before':'段前 '+(Number(v)/20)+' 磅','w:after':'段后 '+(Number(v)/20)+' 磅'}[k] || k+'='+v)).join('，');
    return '';
  }
  function addValues(source, group) {
    const items=(group?.children || []).map(prop=>describe(source,prop)).filter(Boolean);
    if (!items.length) return;
    const row=values.insertRow();row.insertCell().textContent=source;row.insertCell().textContent=items.join('，');
  }
  for (const label of Object.values(names)) addValues(label,detail[label]);
  for (const [id,style] of Object.entries(applied))
    for (const prop of style.children || []) addValues(id,prop);
  byId('native-values').replaceChildren(...(values.rows.length>1?[values]:[]));
  byId('native-details').textContent = JSON.stringify(detail,null,2);
}
byId('native-node').onchange = showNativeStyle;
function showReport(data) {
  reportRecord = data;
  paragraphs = indexWordParagraphs(data);
  styleTargets = indexStyleTargets(data);
  slotLabels = new Map();
  for (const slot of Object.values(data.format?.bindings || {}))
    slotLabels.set(slot.styleRef,(slotLabels.get(slot.styleRef) || '')+slot.text);
  byId('open-report').disabled = !data.format?.bindings;
  byId('open-word-agent').disabled = !data.format?.bindings;
  const styles = Object.values(data.format?.wordImport?.templateStyles || {})
      .filter(style => style.totalSamples > 0);
  byId('open-format').disabled = !data.format?.native;
  const storySelect=byId('native-story');
  storySelect.replaceChildren();
  for (const key of Object.keys(data.format?.native?.stories || {})) {
    const area = key.includes('/header')?'页眉':key.includes('/footer')?'页脚':
        key.includes('/footnotes')?'脚注':key.includes('/endnotes')?'尾注':
        key.includes('/comments')?'批注':key==='word/document.xml'?'正文':'其他区域';
    storySelect.add(new Option(area+' · '+key,key));
  }
  const summary = element('table'), head = summary.insertRow();
  for (const title of ['原文样式','中文字体','西文字体','字号','样本数']) head.append(element('th',title));
  for (const style of styles) {
    const row = summary.insertRow();
    for (const value of [style.sourceStyleName || style.styleName, style.font?.eastAsia, style.font?.latin,
                         fontSizeLabel(style.font?.sizePt),style.totalSamples]) row.insertCell().textContent = value ?? '—';
  }
  byId('format-summary').replaceChildren(summary);
}

/**
 * 将同一原文段落的绑定片段按文档顺序合并，供逐页预览和报告实例按章选取。
 * @param {object} data 已读取的完整原件记录，包含章节和 Word 绑定。
 * @returns {Map<string,object>} 按锚点索引的章节、位置标签及原文。
 */
function indexWordParagraphs(data) {
  const result = new Map(), owners = new Map();
  for (const section of [{title:'首章前内容',blocks:data.frontMatter}, ...data.sections]) {
    const key = section.sourceAnchor || '';
    if (key) owners.set(key,key);
    for (const block of section.blocks) owners.set(block.sourceAnchor,key);
  }
  const counts = new Map();
  for (const slot of Object.values(data.format?.bindings || {})) {
    const anchor = slot.anchor;
    if (!result.has(anchor)) {
      const section = owners.get(anchor.split('-r')[0]) || '';
      const cell = [...anchor.matchAll(/-r(\d+)c(\d+)/g)].pop();
      let label = '章节标题';
      if (cell) label = '表格第 '+(Number(cell[1])+1)+' 行第 '+(Number(cell[2])+1)+' 列';
      else if (anchor !== section) {
        const n = (counts.get(section) || 0)+1;
        counts.set(section,n); label = '段落 '+n;
      }
      result.set(anchor,{section,label,text:''});
    }
    result.get(anchor).text += slot.text;
  }
  return result;
}
// A click inside a cell edits its own direct paragraphs. Nested tables have independent cells.
function indexStyleTargets(data) {
  const result = new Map();
  function walk(blocks,section,cellParent) {
    for (const block of blocks || []) {
      const key = block.sourceAnchor;
      if (block.type !== 'table') {
        if(key) {
          result.set(key,{section,label:'段落',text:block.text || '',query:{anchor:key},cellParent});
          if(cellParent)result.get(cellParent).paragraphKeys.push(key);
        }
        continue;
      }
      block.rows.forEach((row,i)=>row.cells.forEach(cell=>{
        const id=key+'-r'+i+'c'+cell.columnIndex;
        result.set(id,{section,label:'表格第 '+(i+1)+' 行第 '+(cell.columnIndex+1)+' 列',
          text:cell.text || '', paragraphKeys:[], query:{table:key,row:i,column:cell.columnIndex}});
        walk(cell.blocks,section,id);
      }));
    }
  }
  walk(data.frontMatter,'');
  for(const section of data.sections) {
    const key=section.sourceAnchor;
    if(key) result.set(key,{section:key,label:'章节标题',text:section.title,query:{anchor:key}});
    walk(section.blocks,key || '');
  }
  // Bindings also include editable blank paragraphs omitted from the content outline.
  let section='';
  for(const [key,p] of paragraphs) {
    if(result.has(key)) section=result.get(key).section;
    if(!key.includes('-r') && !result.has(key)) result.set(key,{...p,section,query:{anchor:key}});
    const cellParent=key.replace(/-b[0-9]+$/,''), owner=result.get(cellParent);
    if(owner?.query.table) {
      if(!owner.paragraphKeys.includes(key))owner.paragraphKeys.push(key);
      if(!result.has(key)) result.set(key,{...p,section:owner.section,cellParent,query:{anchor:key}});
      section=owner.section;
    }
  }
  return result;
}
/**
 * 在插入、删除、粘贴多段文字后保留仍对应原段的锚点和顺序。
 * @param {Array<{anchor?:string,text:string}>} old 上一次编辑的行。
 * @param {string[]} texts 按换行划分的新段落。
 * @returns {Array<{anchor?:string,text:string}>} 按最终顺序提交给 Word 的行。
 */
function alignParagraphs(old, texts) {
  const result=[];
  let left=0, right=0;
  function append(index,text) {
    result.push({...old[index],text});
  }
  while (left<Math.min(old.length,texts.length) && old[left].text===texts[left]) {
    append(left,texts[left]); left++;
  }
  while (right<Math.min(old.length,texts.length)-left &&
      old[old.length-1-right].text===texts[texts.length-1-right]) right++;
  const oldLimit=old.length-right, newLimit=texts.length-right, unique=new Map();
  for (let i=left;i<oldLimit;i++) unique.set(old[i].text,unique.has(old[i].text) ? -1 : i);
  let src=left, dest=left;
  function gap(oldEnd,newEnd) {
    while (dest<newEnd) append(src<oldEnd ? src++ : -1,texts[dest++]);
    src=oldEnd;
  }
  for (let i=left;i<newLimit;i++) {
    const index=unique.get(texts[i]);
    if (index===undefined || index<src) continue;
    gap(index,i);
    append(src++,texts[dest++]);
  }
  gap(oldLimit,newLimit);
  while (dest<texts.length) append(src++,texts[dest++]);
  return result;
}
async function selectTemplate() {
  const sequence = ++requestNumber;
  if (!library.value) return;
  if (reportRecord && !pageWorkspace.canSwitch()) { library.value = reportRecord.templateId; return; }
  templateNavigation.select('applyContent', null);
  try {
    const data = await json(base+'/'+encodeURIComponent(library.value));
    if (sequence === requestNumber) { display(data); status(''); }
  } catch (e) {
    if (sequence === requestNumber) {
      if (reportRecord) {
        library.value = reportRecord.templateId;
        templateNavigation.select('applyContent', reportRecord.templateId);
      }
      status(e.message,true);
    }
  }
}
function setLibrary(items, selected) {
  library.replaceChildren();
  for (const item of items) library.add(new Option(item.name,item.templateId));
  if (selected) library.value = selected;
  deleteRecord.disabled = !library.value;
}
deleteRecord.onclick = async () => {
  const option = library.selectedOptions[0];
  if (!option || library.disabled) return;
  if (!confirm('确定删除文档记录「'+option.text+'」吗？\n将一并删除系统中保存的 Word 副本、样式修改和预览。')) return;

  const next = option.nextElementSibling || option.previousElementSibling;
  const upload = byId('upload');
  deleteRecord.disabled = true; library.disabled = true; upload.disabled = true;
  status('正在删除文档记录…');
  try {
    await json(base+'/'+encodeURIComponent(option.value), {method:'DELETE'});
  } catch (error) {
    if (error.status !== 404) {
      status(error.message,true);
      deleteRecord.disabled = false; library.disabled = false; upload.disabled = false;
      return;
    }
  }
  const address = new URL(location.href);
  for (const key of ['id','page','section','anchor','table','row','column']) address.searchParams.delete(key);
  address.hash = '';
  if (next) address.searchParams.set('id',next.value);
  location.replace(address.href);
};
byId('upload').onclick = () => file.click();
library.onchange = selectTemplate;
file.onchange = async () => {
  const source = file.files[0];
  if (!source) return;
  if (!pageWorkspace.canSwitch()) { file.value = ''; return; }
  const upload = byId('upload');
  ++requestNumber;
  upload.disabled = true; library.disabled = true; deleteRecord.disabled = true; status('正在识别并保存文档…');
  try {
    if (!/\.docx?$/i.test(source.name) || source.size > 25 * 1024 * 1024) throw new Error('请选择不超过 25 MiB 的 .doc 或 .docx 文件。');
    const media = /\.doc$/i.test(source.name) ? 'application/msword' : 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
    const data = await json(base+'/import?fileName='+encodeURIComponent(source.name), {
      method:'POST',headers:{'Content-Type':media},body:source
    });
    library.add(new Option(data.name, data.templateId)); library.value = data.templateId;
    display(data); status('已保存，共识别 '+data.sections.length+' 个章节。');
  } catch(e) { status(e.message,true); }
  finally { file.value=''; upload.disabled=false; library.disabled=!library.value; deleteRecord.disabled=!library.value; }
};
(async () => {
  byId('upload').disabled = true;
  try {
    const [data, spec] = await Promise.all([json(base), json('/v1/document-specs/word-styles')]);
    fontSizeNames = new Map(Object.entries(spec.formFormat.options.namedSizesPt)
        .map(([name, points]) => [points, name]));
    pageWorkspace.configure(spec.formFormat.options);
    const selected = new URLSearchParams(location.search).get('id');
    setLibrary(data.templates, data.templates.some(t=>t.templateId===selected) ? selected : null);
    if (library.value) await selectTemplate();
    else {
      library.disabled = true;
      byId('title').textContent = '暂无文档记录';
      byId('reader-canvas').hidden = true;
      status('点击「上传 Word」添加第一份文档。');
      if (new URL(location.href).searchParams.has('report')) reportWorkspace.open();
    }
  } catch(e) { status(e.message,true); }
  finally { byId('upload').disabled=false; }
})();
