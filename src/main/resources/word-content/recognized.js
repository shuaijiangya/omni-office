'use strict';

const byId = id => document.getElementById(id);
const missing = '未记录';
const points = value => value == null ? missing : value + ' 磅';

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

async function getJson(url) {
  const response = await fetch(url, {headers: {Accept: 'application/json'}});
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    throw new Error(problem.detail || '无法读取核对资料（HTTP ' + response.status + '）');
  }
  return response.json();
}

function queryFromLocation() {
  const params = new URLSearchParams(location.search);
  const id = params.get('id');
  if (!/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(id || '')) {
    throw new Error('核对链接缺少有效的文档 ID。');
  }
  const query = new URLSearchParams();
  for (const name of ['anchor', 'table', 'row', 'column']) {
    const value = params.get(name);
    if (!value || !value.trim()) throw new Error('核对链接缺少参数 ' + name + '。');
    if ((name === 'row' || name === 'column') && (!/^\d+$/.test(value) || Number(value) > 2147483647)) {
      throw new Error('行号和逻辑列号须为从 0 开始的整数。');
    }
    query.set(name, value);
  }
  return {id, query};
}

function fontSize(value, sizes) {
  if (value == null) return missing;
  const name = sizes.get(value);
  return name ? name + '（' + points(value) + '）' : points(value);
}

function lineSpacing(row) {
  const value = row.line_value;
  if (value == null || !row.line_rule) return missing;
  switch (row.line_rule) {
    case 'multiple': return value === 1 ? '单倍行距' : value + ' 倍行距';
    case 'exact': return '固定值 ' + points(value);
    case 'at_least': return '最小值 ' + points(value);
    default: return row.line_rule + ' ' + value;
  }
}

function entry(row, cell, sizes) {
  const article = element('article', null, 'entry');
  let text = row.plain_text;
  const fields = [];
  if (cell) {
    if (row.run_id != null) {
      article.append(element('h4', '第 ' + (row.paragraph_position + 1) + ' 段 · 第 ' + (row.run_position + 1) + ' 个文字片段'));
      text = row.text_value || '（空文字片段）';
    } else {
      text = row.paragraph_id == null ? '（空单元格）' : '（空段落）';
    }
    fields.push(['表格样式', row.table_style_id], ['段落样式', row.paragraph_style_id]);
  } else {
    fields.push(['段落样式', row.named_style_id]);
    const origins = {explicit: '显式指定', inherited: '继承', default: '文档默认'};
    fields.push(['样式来源', origins[row.style_origin] || row.style_origin]);
  }
  fields.push(['东亚字体', row.font_east_asia], ['西文字体', row.font_latin], ['字号', fontSize(row.size_pt, sizes)],
    ['粗体', row.bold == null ? missing : row.bold ? '是' : '否'], ['文字颜色', row.color === 'auto' ? '自动' : row.color],
    ['段前间距', points(row.before_pt)], ['段后间距', points(row.after_pt)], ['行距', lineSpacing(row)]);

  article.append(element('p', text || '（空段落）', 'excerpt'));
  const facts = element('dl', null, 'facts');
  for (const [label, value] of fields) {
    const group = element('div');
    group.append(element('dt', label), element('dd', value ?? missing));
    facts.append(group);
  }
  article.append(facts);
  return article;
}

function renderRows(id, rows, cell, sizes) {
  const contents = document.createDocumentFragment();
  for (const row of rows) contents.append(entry(row, cell, sizes));
  if (!rows.length) {
    contents.append(element('p', cell ? '未查到这个位置的单元格。' : '未查到这个锚点的段落。', 'no-match'));
  }
  byId(id).replaceChildren(contents);
}

async function load() {
  const {id, query} = queryFromLocation();
  const base = '/v1/word-content-templates/' + id;
  const api = base + '/recognized-styles?' + query.toString();
  const workspace = new URLSearchParams({id, section: query.get('anchor')});
  byId('document-link').href = '/word-content-templates?' + workspace.toString();
  byId('source-link').href = base + '/source';
  byId('query-link').href = api;
  byId('review-links').hidden = false;
  const [result, spec] = await Promise.all([getJson(api), getJson('/v1/document-specs/word-styles').catch(() => null)]);
  const sizes = new Map(Object.entries(spec?.formFormat?.options?.namedSizesPt || {}).map(([name, size]) => [size, name]));
  byId('doc-meta').textContent = '识别版本 ' + result.recognitionNo + ' · 文档 ' + result.documentId;
  byId('doc-meta').hidden = false;
  byId('paragraph-location').textContent = '段落锚点 ' + query.get('anchor');
  byId('cell-location').textContent = '表格锚点 ' + query.get('table') + ' · 第 ' + (Number(query.get('row')) + 1)
    + ' 行，第 ' + (Number(query.get('column')) + 1) + ' 个逻辑列';
  renderRows('paragraphs', result.paragraphs, false, sizes);
  renderRows('cell-text', result.cellText, true, sizes);
  byId('results').hidden = false;
  byId('status').textContent = '';
}

load().catch(error => {
  byId('status').dataset.error = 'true';
  byId('status').textContent = error.message;
});
