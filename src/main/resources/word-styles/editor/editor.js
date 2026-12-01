'use strict';
const byId = id => document.getElementById(id);
const api = '/v1/word-style-templates';
const docxType = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
const cnLevels = ['一','二','三','四','五','六','七','八','九','十'];
const roleNames = {tocTitle:'目录标题', toc:'目录设置', tocEntry:'目录条目', headings:'标题层级',
  body:'正文', tableHeader:'表头文字', tableBody:'表格内文字', figure:'图片', tableCaption:'表注', figureCaption:'图注'};
let catalog, template, library = [], activeGroup = '标题', level = 1, dirty = false, busy = false;
let reportDownloadUrl;

function el(tag, text) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  return node;
}
function status(message, error = false) {
  byId('status').textContent = message;
  byId('status').dataset.error = String(error);
}
function button(label, action) {
  const control = el('button', label);
  control.type = 'button';
  control.onclick = () => run(action);
  return control;
}
async function run(action) {
  if (busy) return;
  busy = true;
  try { await action(); } catch (e) { status(e.message, true); } finally { busy = false; }
}
async function request(url, method = 'GET', body, mediaType) {
  const headers = {};
  if (body) headers['Content-Type'] = mediaType || 'application/json';
  const response = await fetch(url, {method, headers, body:mediaType ? body : body && JSON.stringify(body)});
  if (!response.ok) {
    const message = await response.text();
    let detail = message;
    try { detail = JSON.parse(message).detail; } catch { /* plain text response */ }
    const error = new Error('请求失败（' + response.status + '）' + detail);
    error.status = response.status;
    throw error;
  }
  if (response.status === 204) return;
  if (response.headers.get('Content-Type')?.split(';')[0] === docxType) return response.blob();
  return response.json();
}
function select(values, current, change, label, optionLabel = String) {
  const node = el('select');
  node.setAttribute('aria-label', label);
  const options = [...values];
  if (current !== undefined && !options.some(v => String(v) === String(current))) options.unshift(current);
  for (const v of options) node.add(new Option(optionLabel(v),String(v)));
  node.value = String(current);
  node.onchange = () => change(options.find(v => String(v) === node.value));
  return node;
}
function numberInput(value, change, unit, label, min = 0) {
  const box = el('span');
  const field = el('input');
  field.type = 'number'; field.min = min; field.step = 'any'; field.value = value;
  field.setAttribute('aria-label',label);
  field.onchange = () => { if (field.reportValidity() && field.value !== '') change(field.valueAsNumber); };
  field.required = true;
  box.append(field, ' ' + unit);
  return box;
}
function observedHeadingLevels() {
  const styles = template.wordImport?.templateStyles || {};
  return cnLevels.map((_, i) => i + 1).filter(n => styles['heading'+n]?.sampleCount > 0);
}
function inheritedSpacing(role, key) {
  if (!template.wordImport && role === 'tableCaption' && ['spaceBeforePt','spaceAfterPt','lineSpacing'].includes(key)) {
    const parentRule = template.rules.figureCaption?.[key];
    if (parentRule?.enabled) return parentRule.value;
  }
  const source = template.wordImport?.templateStyles[role]?.paragraph ?? catalog.inheritedSpacing?.[role];
  if (!source || !['spaceBeforePt','spaceAfterPt','lineSpacing'].includes(key)) return;
  if (key !== 'lineSpacing') return source[key];
  const line = source.lineSpacing;
  if (!line) return;
  if (line.rule !== 'multiple') return {mode:line.rule === 'exact' ? '固定值' : '最小值',valuePt:line.valuePt};
  const multiple = Math.round(line.valueLines * 240) / 240;
  if (multiple === 1 || multiple === 1.5) return {mode:multiple === 1 ? '单倍行距' : '1.5倍行距'};
  return {mode:'多倍行距',multiple};
}
function importEvidence(role, style) {
  if (!style || style.origin === 'assessmentDefault') return '原件中未识别到此项，可手动设置。';
  if (style.origin === 'namedStyle') {
    if (style.totalSamples === undefined && !style.sourceStyleName) return '旧版导入记录，样式来源待核实。';
    return '来自原件样式表「'+style.styleName+'」'+(style.totalSamples === 0 ? '，无匹配段落。' : '。');
  }
  const unit = role === 'table' ? '张表格' : '段';
  const origin = style.origin === 'inferred' ? '按文字推断' : '从 Word 结构识别';
  const count = style.totalSamples === undefined ? '所选格式出现 '+style.sampleCount+' '+unit
    : '共 '+style.totalSamples+' '+unit+'，其中 '+style.sampleCount+' '+unit+' 使用所选格式';
  return origin+'，样式「'+style.sourceStyleName+'」，'+count+'。';
}
function initialValue(k, role, regional) {
  const o = catalog.options;
  switch (k) {
    case 'eastAsia': case 'latin': return o[k][0];
    case 'size': return '小四';
    case 'sizePt': return 12;
    case 'bold': case 'italic': return false;
    case 'color': return '#000000';
    case 'alignment': case 'pageNumberAlignment': return '左对齐';
    case 'indent': return {mode:'无'};
    case 'lineSpacing': return regional ? {mode:'多倍行距',multiple:1} : {mode:'单倍行距'};
    case 'pageNumberFormat': return o.tocPageNumberFormat[0];
    case 'depth':
      if (role === 'toc') return 3;
      return template.imported ? Math.max(1, ...observedHeadingLevels()) : 4;
    default: return 0;
  }
}
function valueEditor(key, value, set, label, role, regional) {
  const o = catalog.options;
  if (key === 'eastAsia' || key === 'latin') return select(o[key], value, set, label);
  if (key === 'size' || key === 'sizePt') {
    const sizes = o.namedSizesPt;
    const names = Object.keys(sizes);
    const current = names.find(name => sizes[name] === value) ?? value;
    const customSizes = o.numericSizesPt.filter(points => !Object.values(sizes).includes(points));
    return select([...names, ...customSizes], current,
        choice => set(key === 'sizePt' ? sizes[choice] ?? choice : choice), label,
        choice => sizes[choice] === undefined ? '自定义（'+choice+' pt）' : choice);
  }
  if (key === 'alignment' || key === 'pageNumberAlignment') return select(o.alignment,value,set,label);
  if (key === 'pageNumberFormat') return select(o.tocPageNumberFormat,value,set,label);
  if (key === 'depth') return select(role === 'toc' ? o.tocDepth : o.headingDepth,value,v=>{
    set(v);
    if(role==='headings'){level=Math.min(level,Number(v));renderForm();}
  },label);
  if (key === 'bold' || key === 'italic') return select(['是','否'],value ? '是' : '否',v=>set(v==='是'),label);
  if (key === 'color') {
    const input = el('input'); input.type='color'; input.value=value; input.setAttribute('aria-label',label);
    input.oninput=()=>set(input.value); return input;
  }
  if (key === 'indent' || key === 'lineSpacing') {
    const box=el('div'); box.className='value';
    const indent=key==='indent';
    const modes=indent ? o.indentMode : regional ? catalog.supplementalRegions.lineSpacingModes : o.lineSpacingMode;
    const mode=value.mode || '多倍行距';
    const choices = !indent && !regional && template.imported ? [...modes, '最小值'] : modes;
    box.append(select(choices,mode,next=>{
      const v={mode:next};
      if(indent && next!=='无') v.chars=2;
      if(next==='多倍行距') v.multiple=1.5;
      if(next==='固定值' || next==='最小值') v.valuePt=20;
      set(v); renderForm();
    },label));
    if(indent && mode!=='无') box.append(numberInput(value.chars, n=>set({mode,chars:n}),'字符',label+'字符数'));
    if(mode==='多倍行距') box.append(numberInput(value.multiple,n=>set({mode,multiple:n}),'倍',label+'倍数',0.01));
    if(mode==='固定值'||mode==='最小值') box.append(numberInput(value.valuePt,n=>set({mode,valuePt:n}),'磅',label+'磅值',0.01));
    return box;
  }
  return numberInput(value,set,key==='indentChars'?'字符':'磅',label);
}
function ruleTable(fields, labels, role, regional=false, onChange=()=>{}) {
  const container=el('div'); container.className='section';
  const table=el('table'), head=table.createTHead().insertRow();
  for(const label of ['属性','设置值','启用','错误级别']) head.append(el('th',label));
  const body=table.createTBody();
  for(const [key,label] of Object.entries(labels)) {
    const row=body.insertRow();
    const rule=fields[key] || {enabled:false,severity:'提示',value:initialValue(key,role,regional)};
    const inherited = !rule.enabled && !regional ? inheritedSpacing(role,key) : undefined;
    const unset = template.imported && !regional && !fields[key];
    const commit=()=>{fields[key]=rule; onChange(); dirty=true;};
    row.insertCell().textContent=label;
    const valueCell = row.insertCell();
    const paragraph = template.wordImport?.templateStyles[role]?.paragraph;
    if (unset && key === 'indent' && paragraph && (paragraph.leftIndentPt || paragraph.firstLineIndentPt)
        && template.wordImport.templateStyles[role].origin !== 'assessmentDefault') {
      const first = paragraph.firstLineIndentPt;
      valueCell.textContent = 'Word 原值：左缩进 '+paragraph.leftIndentPt+' 磅，'
        +(first < 0 ? '悬挂缩进 ' : '首行缩进 ')+Math.abs(first)+' 磅';
    } else if (unset && inherited === undefined) valueCell.textContent = '未设置';
    else valueCell.append(valueEditor(key,inherited ?? rule.value,v=>{
      rule.value=v;
      if (inherited !== undefined || regional || ['toc','tocTitle','tocEntry'].includes(role)) {
        rule.enabled=true;
        check.checked=true;
        inheritedLabel?.remove();
      }
      commit();
    },label,role,regional));
    const inheritedLabel = inherited === undefined ? null : el('small','继承 Word 样式');
    if (inheritedLabel) valueCell.append(' ',inheritedLabel);
    const check=el('input');check.type='checkbox';check.checked=rule.enabled;check.setAttribute('aria-label','启用'+label);
    check.onchange=()=>{
      if (check.checked && inherited !== undefined) rule.value=inherited;
      rule.enabled=check.checked;commit();
      if (unset || role === 'headings' || inheritedSpacing(role,key) !== undefined) renderForm();
    };
    row.insertCell().append(check);
    const severity=select(catalog.options.severity,rule.severity,v=>{rule.severity=v;commit();},label+'错误级别');
    severity.disabled=unset;row.insertCell().append(severity);
  }
  container.append(table);return container;
}
function renderRegions(parent) {
  const cfg=catalog.supplementalRegions;
  parent.append(button('添加区域规则',()=>{template.regions.push({area:cfg.areas[0],scope:cfg.scope[0],fields:{}});dirty=true;renderForm();}));
  const labels=Object.fromEntries(Object.entries(cfg.fields).map(([label,key])=>[key,label]));
  template.regions.forEach((r,index)=>{
    const tools=el('div');tools.className='region-tools';
    tools.append(select(cfg.areas,r.area,v=>{r.area=v;dirty=true;},'文档区域'),
      select(cfg.scope,r.scope,v=>{r.scope=v;delete r.name;dirty=true;renderForm();},'作用范围'));
    if(r.scope===cfg.scope[1]) {
      const input=el('input');input.placeholder='匹配段落全文';input.setAttribute('aria-label','局部规则名称（匹配段落全文）');
      input.value=r.name || ''; input.oninput=()=>{r.name=input.value;dirty=true;};tools.append(input);
    }
    tools.append(button('移除规则',()=>{template.regions.splice(index,1);dirty=true;renderForm();}));
    parent.append(tools,ruleTable(r.fields,labels,'regions',true));
  });
}
function renderForm() {
  const parent=byId('config');parent.replaceChildren();
  if(activeGroup==='补充区域配置'){renderRegions(parent);return;}
  const depthRule=template.rules.headings?.depth;
  const depth=depthRule?.enabled ? Number.parseInt(String(depthRule.value).replace(/^1-/,''),10) : cnLevels.length;
  const observed = observedHeadingLevels();
  const levels = cnLevels.map((_,i)=>i+1).filter(n=>n<=depth &&
    (!template.imported || depthRule?.enabled || observed.includes(n) || template.rules['heading'+n]));
  if (!levels.includes(level)) level=levels[0];
  const roles=activeGroup==='标题' ? (level ? ['headings','heading'+level] : ['headings']) : catalog.groups[activeGroup];
  for(const role of roles) {
    let labels=catalog.fields[role];
    if(role.startsWith('heading') && role!=='headings'){
      parent.append(el('h3','逐级标题格式'),select(levels.map(n=>cnLevels[n-1]+'级标题'),cnLevels[level-1]+'级标题',v=>{
        level=cnLevels.findIndex(n=>n+'级标题'===v)+1;renderForm();
      },'编辑标题级别'));
      labels=Object.fromEntries(Object.entries(catalog.fields.heading1).map(([k,v])=>[k,v.replace('一级标题',cnLevels[level-1]+'级标题')]));
    }else parent.append(el('h3',roleNames[role]));
    if (template.wordImport && role === 'headings') {
      const levels=observedHeadingLevels().map(n=>cnLevels[n-1]+'级');
      parent.append(el('p',levels.length ? '原件段落中识别到的标题级别：'+levels.join('、') : '原件段落中未识别到标题。'));
      labels={depth:'手动设置标题层级上限'};
    } else if (template.wordImport && role !== 'toc') {
      parent.append(el('p',importEvidence(role,template.wordImport.templateStyles[role])));
    }
    // An untouched manual heading stays absent when the template is saved.
    const fields=template.rules[role] || {};
    parent.append(ruleTable(fields,labels,role,false,()=>{template.rules[role]=fields;}));
  }
}
function renderImportDetails() {
  byId('importInfo').hidden = !template.wordImport;
  const details = byId('importDetails');
  details.replaceChildren();
  if (!template.wordImport) return;
  const {layout, templateStyles, reviewIssues} = template.wordImport;
  const labels = {...roleNames, title:'封面标题',subtitle:'副标题',table:'表格',header:'页眉',footer:'页脚',layout:'页面'};
  cnLevels.forEach((n, i) => { labels['heading' + (i+1)] = n+'级标题'; });
  const issues = {MULTIPLE_FORMATS:'有多种格式，已选代表样式',INFERRED_ROLE:'按文字推断，请核对',
    MIXED_SECTION_LAYOUTS:'各节设置不同，已选用正文章节的页面设置',UNSUPPORTED_PAPER_SIZE:'已采用 A4 纸张',
    UNSUPPORTED_MARGIN:'该页边距已采用默认值',UNSUPPORTED_PAGE_NUMBER_FORMAT:'目录页码格式超出可选范围，请手动选择'};
  details.append(el('p',layout.paperSize+' · '+(layout.orientation === 'LANDSCAPE'?'横向':'纵向')+
    '。未启用的属性沿用 Word 样板。'));
  for (const issue of reviewIssues) details.append(el('div',(labels[issue.role] || issue.role)+' · '+(issues[issue.code] || issue.code)));
  const rows = el('ul');
  for (const [role, style] of Object.entries(templateStyles)) {
    if (/^heading\d+$/.test(role) && !style.sampleCount && !template.rules[role]) continue;
    rows.append(el('li',(labels[role] || role)+' · '+importEvidence(role,style)));
  }
  details.append(rows);
}
function render() {
  byId('name').value=template.name;
  byId('identifier').textContent=(template.builtin?'内置模板 · ':'模板 ID · ')+template.id;
  byId('save').disabled=template.builtin;
  byId('exportReport').disabled=false;
  byId('deleteTemplate').disabled=template.builtin;
  byId('deleteTemplate').title=template.builtin ? '内置模板无法删除' : '从模板库删除';
  const list=byId('library');list.replaceChildren();
  for(const item of library) {
    const entry=button(item.name,async()=>{
      if(dirty && !confirm('放弃尚未保存的修改？'))return;
      await openLibraryItem(item);
    });
    entry.setAttribute('aria-current',String(item.id===template.id));list.append(entry);
  }
  const nav=byId('tabs');nav.replaceChildren();
  for(const group of Object.keys(catalog.groups)){
    const item=button(group,()=>{activeGroup=group;render();});
    item.setAttribute('aria-pressed',String(group===activeGroup));nav.append(item);
  }
  renderImportDetails();
  renderForm();
}
async function openLibraryItem(item) {
  const value = item.builtin
    ? {...catalog.categories[item.id], id:item.id, builtin:true}
    : await request(api+'/'+encodeURIComponent(item.id));
  loadTemplate(value);
}
function loadTemplate(value) {
  if (reportDownloadUrl) {
    URL.revokeObjectURL(reportDownloadUrl);
    reportDownloadUrl=undefined;
    status('');
  }
  template=JSON.parse(JSON.stringify(value));level=observedHeadingLevels()[0] || 1;dirty=false;render();
  const address = new URL(location.href);
  address.searchParams.set('id', template.id);
  history.replaceState(null, '', address);
  templateNavigation.select('applyStyle', template.id);
}
async function save(copy) {
  if(!template || !byId('name').value.trim())throw new Error('请输入模板名称');
  const invalid = byId('config').querySelector(':invalid');
  if (invalid) { invalid.reportValidity(); return; }
  const body = {name:byId('name').value.trim(), rules:template.rules, regions:template.regions};
  if (copy && template.imported) body.sourceTemplateId = template.id;
  const saved = await request(copy ? api : api+'/'+template.id, copy ? 'POST' : 'PUT', body);
  library = [...library.filter(t=>t.id!==saved.id), saved];
  loadTemplate(saved);
  status('已保存模板文件。');
}
async function loadLibrary() {
  const result = await request(api);
  library = result.templates;
  if (template && (dirty || library.some(item=>item.id===template.id))) render();
  else {
    const requested = new URLSearchParams(location.search).get('id');
    const item = library.find(item=>item.id === requested);
    if (item) await openLibraryItem(item);
    else {
      loadTemplate({...catalog.categories.SRS,id:'SRS',builtin:true});
      if (requested) { status('指定的样式模板已不存在，现已打开内置模板。', true); return; }
    }
  }
  status('已加载 '+library.length+' 个模板。');
}
async function deleteTemplate() {
  if (!template || template.builtin) return;
  const {id, name} = library.find(item=>item.id===template.id) || template;
  if (!confirm('确定从共享模板库删除「'+name+'」吗？')) return;
  try {
    await request(api+'/'+id,'DELETE');
  } catch (error) {
    if (error.status !== 404) throw error;
  }
  library=library.filter(item=>item.id!==id);
  loadTemplate({...catalog.categories.SRS,id:'SRS',builtin:true});
  status('已从模板库删除「'+name+'」。');
}
async function exportReport() {
  const invalid=byId('config').querySelector(':invalid');
  if (invalid) { invalid.reportValidity();return; }
  const control=byId('exportReport');
  const name=template.name.trim() || '当前模板';
  control.disabled=true;
  status('正在按「'+name+'」生成示例报告…');
  try {
    const draft=dirty ? {rules:template.rules,regions:template.regions} : {};
    const blob=await request(api+'/'+encodeURIComponent(template.id)+'/export','POST',draft);
    if (reportDownloadUrl) URL.revokeObjectURL(reportDownloadUrl);
    reportDownloadUrl=URL.createObjectURL(blob);
    const link=el('a','下载 Word 文件');
    link.href=reportDownloadUrl;
    link.download=name.replace(/[\\/:*?"<>|]/g,'_')+'-示例报告.docx';
    status('已按「'+name+'」生成示例报告。');
    byId('status').append(' ',link);
    link.click();
  } finally {
    control.disabled=false;
  }
}
byId('importWord').onclick = () => { if (!busy && template) byId('wordFile').click(); };
byId('wordFile').onchange = () => run(async () => {
  const file = byId('wordFile').files[0];
  byId('wordFile').value = '';
  if (!file) return;
  if (!/\.docx?$/i.test(file.name)) throw new Error('请选择 .doc 或 .docx 文件。');
  if (!file.size || file.size > 25 * 1024 * 1024) throw new Error('文件不能为空，且不能超过 25 MiB。');
  if (dirty && !confirm('导入后会打开新模板，放弃尚未保存的修改？')) return;
  const name = file.name.replace(/\.docx?$/i,'').trim() || 'Word 模板';
  const mediaType = /\.docx$/i.test(file.name)
    ? docxType : 'application/msword';
  status('正在解析「'+file.name+'」的 Word 样式…');
  const saved = await request(api+'/import?'+new URLSearchParams({name}), 'POST', file, mediaType);
  library = [...library, saved];
  loadTemplate(saved);
  status('已导入「'+saved.name+'」，可编辑样式或修改模板名称。');
});
byId('name').oninput=()=>{if(template){template.name=byId('name').value;dirty=true;}};
byId('copy').onclick=()=>run(()=>save(true));byId('save').onclick=()=>run(()=>save(false));
byId('deleteTemplate').onclick=()=>run(deleteTemplate);
byId('exportReport').onclick=()=>run(exportReport);
window.addEventListener('beforeunload', event => {
  if (dirty) { event.preventDefault(); event.returnValue = ''; }
});
byId('apply-template').addEventListener('click', event => {
  if (!dirty) return;
  event.preventDefault();
  status(template.builtin ? '请先将修改另存为新模板，再用于报告方案。' : '请先保存修改，再将模板用于报告方案。');
});
async function init(){
  if (!catalog) catalog=(await request('/v1/document-specs/word-styles')).formFormat;
  await loadLibrary();
}
byId('refresh').onclick=()=>run(init);
// Clear credentials left by earlier versions of this page in the current tab.
try { sessionStorage.removeItem('word-style-templates.credential'); } catch { /* storage is optional */ }
run(init);
