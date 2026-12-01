-- 可在 SQLite 与 PostgreSQL 执行。只查询当前样表的识别版本。
SELECT p.plain_text, p.named_style_id, p.style_origin, p.font_east_asia, p.font_latin,
       p.size_pt, p.bold, p.color, p.before_pt, p.after_pt, p.line_rule, p.line_value
FROM wc_revision v JOIN wc_v_paragraph_style p ON p.revision_id = v.revision_id
WHERE v.tenant = 'public' AND v.document_id = '15aa861d-b035-4915-b5d9-48d6e1f75612'
  AND v.is_current = 1 AND p.story = 'word/document.xml' AND p.source_anchor = 's0-b2';

SELECT c.text_value, c.table_style_id, c.paragraph_style_id,
       c.font_east_asia, c.font_latin, c.size_pt, c.bold, c.color,
       c.before_pt, c.after_pt, c.line_rule, c.line_value
FROM wc_revision v JOIN wc_v_cell_text_style c ON c.revision_id = v.revision_id
WHERE v.tenant = 'public' AND v.document_id = '15aa861d-b035-4915-b5d9-48d6e1f75612'
  AND v.is_current = 1 AND c.table_anchor = 's0-b4' AND c.row_index = 0 AND c.logical_column = 1
ORDER BY c.paragraph_position, c.run_position;
