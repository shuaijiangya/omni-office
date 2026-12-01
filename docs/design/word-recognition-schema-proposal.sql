-- Word 识别结果分表方案（评审稿）。保留已确认的设计。实际建表脚本在 src/main/resources/db/word-recognition.sql。
-- wc_revision 标识一次识别。报告快照可固定引用它；编辑后仍需保留已被引用的版本。
-- 原件和生成文件继续使用现有的附件目录。页码从 1 起算，坐标和同级顺序从 0 起算。
PRAGMA foreign_keys = ON;

CREATE TABLE wc_document (
    tenant           TEXT NOT NULL,
    document_id      TEXT NOT NULL,
    name             TEXT NOT NULL,
    PRIMARY KEY (tenant, document_id)
);

CREATE TABLE wc_revision (
    revision_id      INTEGER PRIMARY KEY,
    tenant           TEXT NOT NULL,
    document_id      TEXT NOT NULL,
    recognition_no   INTEGER NOT NULL CHECK (recognition_no >= 1),
    source_sha256    TEXT NOT NULL,
    source_file_ref  TEXT NOT NULL,
    UNIQUE (tenant, document_id, recognition_no),
    FOREIGN KEY (tenant, document_id) REFERENCES wc_document(tenant, document_id)
);

-- 同一识别版本内复用格式记录。direct 保存局部覆盖；effective 保存解析后的值。
-- line_value 的单位由 line_rule 决定：multiple 为倍数，exact/at_least 为磅。
-- 段落级字体为段落的默认文字格式，混排时以各个 run 的有效格式为准。
CREATE TABLE wc_format (
    revision_id      INTEGER NOT NULL REFERENCES wc_revision,
    format_id        INTEGER NOT NULL,
    format_kind      TEXT NOT NULL CHECK (format_kind IN ('direct','effective')),
    font_east_asia   TEXT,
    font_latin       TEXT,
    size_pt          REAL,
    bold             INTEGER CHECK (bold IN (0,1)),
    italic           INTEGER CHECK (italic IN (0,1)),
    color            TEXT,
    alignment        TEXT,
    before_pt        REAL,
    after_pt         REAL,
    indent_left_pt   REAL,
    indent_first_pt  REAL,
    line_rule        TEXT CHECK (line_rule IN ('multiple','exact','at_least')),
    line_value       REAL,
    fill_color       TEXT,
    vertical_align   TEXT,
    width_value      REAL,
    width_unit       TEXT CHECK (width_unit IN ('pt','pct','auto')),
    extra_properties TEXT, -- 复杂边框、条件表格格式及其他扩展属性
    raw_ooxml        TEXT, -- 识别到的原生格式片段，用于直接格式和保真核对
    PRIMARY KEY (revision_id, format_id),
    UNIQUE (revision_id, format_id, format_kind)
);

-- style_id 使用本版 Word 内的原生标识，例如 Heading1、TableGrid。
CREATE TABLE wc_style (
    revision_id      INTEGER NOT NULL REFERENCES wc_revision,
    style_id         TEXT NOT NULL,
    style_type       TEXT NOT NULL CHECK (style_type IN ('paragraph','character','table','numbering')),
    display_name     TEXT,
    based_on_id      TEXT,
    is_default       INTEGER NOT NULL DEFAULT 0 CHECK (is_default IN (0,1)),
    raw_ooxml        TEXT NOT NULL,
    PRIMARY KEY (revision_id, style_id),
    FOREIGN KEY (revision_id, based_on_id) REFERENCES wc_style(revision_id, style_id)
        DEFERRABLE INITIALLY DEFERRED
);

-- 内容节点统一记录归属、定位和样式。段落与表格共享同级排序，单元格也可容纳嵌套表。
-- 命名样式可缺省。有效格式由导入器结合 Word 默认值、样式继承、表格条件格式和局部覆盖计算。
-- 章节是逻辑分组，标题本身保存在其下 role='heading' 的段落中。
CREATE TABLE wc_node (
    revision_id      INTEGER NOT NULL REFERENCES wc_revision,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL CHECK (node_kind IN ('section','paragraph','table','row','cell','run')),
    parent_id        INTEGER,
    parent_kind      TEXT,
    story            TEXT NOT NULL DEFAULT 'word/document.xml',
    position         INTEGER NOT NULL CHECK (position >= 0),
    source_anchor    TEXT,
    native_ref       TEXT,
    start_page       INTEGER CHECK (start_page >= 1),
    end_page         INTEGER CHECK (end_page >= start_page),
    named_style_id   TEXT,
    style_origin     TEXT CHECK (style_origin IN ('explicit','default','inherited')),
    direct_format_id INTEGER,
    effective_format_id INTEGER,
    direct_kind      TEXT NOT NULL DEFAULT 'direct' CHECK (direct_kind='direct'),
    effective_kind   TEXT NOT NULL DEFAULT 'effective' CHECK (effective_kind='effective'),
    PRIMARY KEY (revision_id, node_id),
    UNIQUE (revision_id, node_id, node_kind),
    UNIQUE (revision_id, story, node_id, node_kind),
    UNIQUE (revision_id, story, native_ref),
    CHECK ((start_page IS NULL) = (end_page IS NULL)),
    CHECK ((named_style_id IS NULL) = (style_origin IS NULL)),
    CHECK (node_kind='section' OR effective_format_id IS NOT NULL),
    CHECK ((parent_id IS NULL AND parent_kind IS NULL AND node_kind='section')
        OR (parent_id IS NOT NULL AND parent_kind IS NOT NULL AND (
            (node_kind='section' AND parent_kind='section') OR
            (node_kind IN ('paragraph','table') AND parent_kind IN ('section','cell')) OR
            (node_kind='row' AND parent_kind='table') OR
            (node_kind='cell' AND parent_kind='row') OR
            (node_kind='run' AND parent_kind='paragraph')))),
    CHECK (parent_id IS NULL OR parent_id <> node_id),
    FOREIGN KEY (revision_id, story, parent_id, parent_kind)
        REFERENCES wc_node(revision_id, story, node_id, node_kind),
    FOREIGN KEY (revision_id, named_style_id) REFERENCES wc_style(revision_id, style_id),
    FOREIGN KEY (revision_id, direct_format_id, direct_kind)
        REFERENCES wc_format(revision_id, format_id, format_kind),
    FOREIGN KEY (revision_id, effective_format_id, effective_kind)
        REFERENCES wc_format(revision_id, format_id, format_kind)
);
CREATE UNIQUE INDEX wc_child_order ON wc_node(revision_id, parent_id, position)
    WHERE parent_id IS NOT NULL;
CREATE UNIQUE INDEX wc_root_order ON wc_node(revision_id, story, position)
    WHERE parent_id IS NULL;
CREATE INDEX wc_find_anchor ON wc_node(revision_id, story, source_anchor);

CREATE TABLE wc_section (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'section' CHECK (node_kind='section'),
    level            INTEGER NOT NULL CHECK (level >= 0),
    role             TEXT NOT NULL CHECK (role IN ('chapter','front_matter','story_root')),
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

CREATE TABLE wc_paragraph (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'paragraph' CHECK (node_kind='paragraph'),
    role             TEXT NOT NULL CHECK (role IN ('heading','body','caption','other')),
    plain_text       TEXT NOT NULL,
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

CREATE TABLE wc_table (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'table' CHECK (node_kind='table'),
    grid_columns     INTEGER NOT NULL CHECK (grid_columns > 0),
    grid_definition  TEXT,
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

CREATE TABLE wc_table_row (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'row' CHECK (node_kind='row'),
    repeat_header    INTEGER NOT NULL DEFAULT 0 CHECK (repeat_header IN (0,1)),
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

CREATE TABLE wc_cell (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'cell' CHECK (node_kind='cell'),
    logical_column   INTEGER NOT NULL CHECK (logical_column >= 0),
    row_span         INTEGER NOT NULL DEFAULT 1 CHECK (row_span >= 1),
    col_span         INTEGER NOT NULL DEFAULT 1 CHECK (col_span >= 1),
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

CREATE TABLE wc_run (
    revision_id      INTEGER NOT NULL,
    node_id          INTEGER NOT NULL,
    node_kind        TEXT NOT NULL DEFAULT 'run' CHECK (node_kind='run'),
    text_value       TEXT NOT NULL,
    PRIMARY KEY (revision_id, node_id),
    FOREIGN KEY (revision_id, node_id, node_kind) REFERENCES wc_node(revision_id, node_id, node_kind)
);

-- 标题、正文和单元格内段落均进入此视图；role 和 parent_kind 可用于筛选。
CREATE VIEW wc_v_paragraph_style AS
SELECT n.revision_id, n.node_id, n.parent_id, n.parent_kind, n.position, n.story,
       n.source_anchor, n.native_ref, n.start_page, n.end_page, p.role, p.plain_text,
       n.named_style_id, n.style_origin, n.direct_format_id, f.format_id AS effective_format_id,
       f.font_east_asia, f.font_latin, f.size_pt, f.bold, f.alignment,
       f.before_pt, f.after_pt, f.line_rule, f.line_value
FROM wc_paragraph p JOIN wc_node n USING (revision_id,node_id)
JOIN wc_format f ON f.revision_id=n.revision_id AND f.format_id=n.effective_format_id;

-- 每个逻辑单元格一行，空格也保留。表格样式和单元格的局部/有效格式可分别查询。
CREATE VIEW wc_v_cell_style AS
SELECT n.revision_id, n.node_id AS cell_id, t.node_id AS table_id,
       t.source_anchor AS table_anchor, t.named_style_id AS table_style_id,
       r.position AS row_index, c.logical_column, c.row_span, c.col_span,
       n.native_ref, n.direct_format_id, n.effective_format_id,
       f.fill_color, f.vertical_align, f.width_value, f.width_unit
FROM wc_cell c JOIN wc_node n USING (revision_id,node_id)
JOIN wc_node r ON r.revision_id=n.revision_id AND r.node_id=n.parent_id
JOIN wc_node t ON t.revision_id=r.revision_id AND t.node_id=r.parent_id
JOIN wc_format f ON f.revision_id=n.revision_id AND f.format_id=n.effective_format_id;

-- 每个文字片段一行，保留同一段落内混排。存在空段或空单元格时，可从段落/单元格视图 LEFT JOIN。
CREATE VIEW wc_v_run_style AS
SELECT n.revision_id, n.node_id, n.parent_id AS paragraph_id, n.position,
       n.native_ref, u.text_value, n.named_style_id, n.style_origin, n.effective_format_id,
       f.font_east_asia, f.font_latin, f.size_pt, f.bold, f.italic, f.color
FROM wc_run u JOIN wc_node n USING (revision_id,node_id)
JOIN wc_format f ON f.revision_id=n.revision_id AND f.format_id=n.effective_format_id;

-- 同看单元格、段落和字形；空格仍返回位置。嵌套表按自己的 table_id / cell_id 定位。
CREATE VIEW wc_v_cell_text_style AS
SELECT c.revision_id, c.table_id, c.table_anchor, c.row_index, c.logical_column,
       c.row_span, c.col_span, c.cell_id, c.table_style_id,
       c.effective_format_id AS cell_format_id, c.fill_color, c.vertical_align,
       p.node_id AS paragraph_id, p.position AS paragraph_position, p.plain_text,
       p.named_style_id AS paragraph_style_id, p.effective_format_id AS paragraph_format_id,
       u.node_id AS run_id, u.position AS run_position, u.text_value,
       u.effective_format_id AS run_format_id, u.font_east_asia, u.font_latin, u.size_pt, u.bold
FROM wc_v_cell_style c
LEFT JOIN wc_v_paragraph_style p ON p.revision_id=c.revision_id AND p.parent_id=c.cell_id AND p.parent_kind='cell'
LEFT JOIN wc_v_run_style u ON u.revision_id=p.revision_id AND u.paragraph_id=p.node_id;
