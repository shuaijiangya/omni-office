package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import java.util.*;

/** Translates visible instance/row/cell addresses into the existing draft table plan. */
final class WordEditTable {
    private final JsonNode source, bindings;
    private final JsonNode sourceStyles;
    private final WordEditStyles styles;
    private final ObjectNode draft, block;
    private ObjectNode instance, plan;
    private final String base;
    private final List<Row> rows = new ArrayList<>();
    private final java.util.BitSet verticalMergeRows = new java.util.BitSet();

    static void collect(
            JsonNode source,
            String caption,
            ObjectNode draft,
            JsonNode bindings,
            JsonNode sourceStyles,
            WordEditStyles styles,
            ArrayNode output,
            Map<String, WordEditTable> index) {
        String base = source.path("sourceAnchor").asText();
        ObjectNode plan = null;
        for (JsonNode p : draft.path("tablePlans"))
            if (base.equals(p.path("tableAnchor").asText())) {
                plan = (ObjectNode) p;
                break;
            }
        if (plan == null) {
            new WordEditTable(
                    source,
                    caption,
                    draft,
                    bindings,
                    sourceStyles,
                    styles,
                    output,
                    index,
                    null,
                    null,
                    base);
        } else
            for (int i = 0; i < plan.path("tables").size(); i++) {
                ObjectNode instance = (ObjectNode) plan.path("tables").get(i);
                String key =
                        "tables".equals(plan.path("mode").asText()) ? base + "@" + (i + 1) : base;
                new WordEditTable(
                        source,
                        instance.path("title").asText(caption),
                        draft,
                        bindings,
                        sourceStyles,
                        styles,
                        output,
                        index,
                        plan,
                        instance,
                        key);
            }
    }

    private WordEditTable(
            JsonNode source,
            String title,
            ObjectNode draft,
            JsonNode bindings,
            JsonNode sourceStyles,
            WordEditStyles styles,
            ArrayNode output,
            Map<String, WordEditTable> index,
            ObjectNode plan,
            ObjectNode instance,
            String key) {
        this.base = source.path("sourceAnchor").asText();
        this.source = source;
        this.draft = draft;
        this.bindings = bindings;
        this.sourceStyles = sourceStyles;
        this.styles = styles;
        this.plan = plan;
        this.instance = instance;
        block =
                output.addObject()
                        .put("anchor", key)
                        .put("sourceAnchor", base)
                        .put("type", "table")
                        .put("title", title);
        if (source.has("styleRef")) block.set("styleRef", source.get("styleRef"));
        block.putArray("rows");
        block.putArray("prototypeRows");
        index.put(key, this);
        int total = source.path("rows").size();
        for (int r = 0; r < total; r++)
            for (JsonNode cell : source.path("rows").get(r).path("cells")) {
                int span = cell.path("rowSpan").asInt(1);
                if (span > 1) verticalMergeRows.set(r, Math.min(total, r + span));
            }
        int begin = plan == null ? total : plan.path("templateRow").asInt(),
                end = plan == null ? total - 1 : plan.path("endRow").asInt(total - 1);
        if (begin > total || begin < 0 || end >= total || end < begin - 1)
            throw new IllegalArgumentException("重复行范围与原件不符");
        for (int r = 0; r < begin; r++) add(r, -1);
        if (instance != null)
            for (int i = 0; i < instance.path("rows").size(); i++) {
                int donor =
                        instance.path("rowOrigins")
                                .path(Integer.toString(i))
                                .path("row")
                                .asInt(begin);
                if (donor < 0 || donor >= total) throw new IllegalArgumentException("行样式来源不存在");
                add(donor, i);
            }
        for (int r = end + 1; r < total; r++) add(r, -1);
    }

    private void add(int original, int data) {
        JsonNode model = source.path("rows").get(original), cells = model.path("cells");
        int n = rows.size();
        var values = block.withArray("rows").addArray();
        var rowStyles = styles == null ? null : block.withArray("rowStyles").addArray();
        Row row = new Row(original, data, cells, values);
        rows.add(row);
        boolean eligible =
                original > 0
                        && !verticalMergeRows.get(original)
                        && !"header".equals(model.path("role").asText())
                        && !cells.isEmpty();
        for (int c = 0; c < cells.size(); c++) {
            JsonNode cell = cells.get(c);
            int logical = cell.path("columnIndex").asInt(c);
            String key = "r" + original + "c" + logical;
            String text;
            if (data >= 0) text = instance.path("rows").get(data).path(c).asText("");
            else if (instance != null && instance.path("values").has(key))
                text = instance.path("values").get(key).asText();
            else text = effectiveCell(original, logical, cell);
            values.add(text);
            if (rowStyles != null) {
                ObjectNode result = styles.paragraph(paragraph(original, logical, 0));
                for (int i = 1; bindings.has(paragraph(original, logical, i)); i++)
                    WordEditStyles.intersect(
                            result, styles.paragraph(paragraph(original, logical, i)));
                if (instance != null) {
                    JsonNode override =
                            instance.path(data < 0 ? "fixedCellStyles" : "cellStyles")
                                    .path("r" + (data < 0 ? original : n) + "c" + logical);
                    if (override.isObject()) result.setAll((ObjectNode) override);
                }
                rowStyles.add(WordEditDocument.namedSize(result));
            }
            if (cell.has("blocks")
                    || cell.path("complexContent").asBoolean()
                    || cell.path("rowSpan").asInt(1) > 1) eligible = false;
        }
        if (eligible) block.withArray("prototypeRows").add(n);
    }

    private String effectiveCell(int r, int logical, JsonNode cell) {
        String[] lines = cell.path("text").asText().split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String a = paragraph(r, logical, i);
            lines[i] = draft.path("paragraphEdits").path(a).asText(lines[i]);
        }
        return String.join("\n", lines);
    }

    private String paragraph(int row, int column, int i) {
        return base + "-r" + row + "c" + column + "-b" + i;
    }

    private static int number(JsonNode op, String key, int limit) {
        JsonNode n = op.path(key);
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < 0 || n.asInt() >= limit)
            throw new IllegalArgumentException("表格位置无效：" + key);
        return n.asInt();
    }

    void check(JsonNode op) {
        String type = op.path("type").asText();
        if ("appendRow".equals(type)) {
            if (op.has("expectedRowCount")
                    && (!op.get("expectedRowCount").isIntegralNumber()
                            || op.get("expectedRowCount").asInt() != rows.size()))
                throw new IllegalArgumentException("表格行数已变化，请重新核对");
            int sample = number(op, "prototypeRow", rows.size());
            boolean allowed = false;
            for (JsonNode r : block.path("prototypeRows")) if (r.asInt() == sample) allowed = true;
            if (!allowed) throw new IllegalArgumentException("请选择无嵌套表、域或跨行合并的数据样行");
            JsonNode values = op.path("values");
            if (!values.isArray() || values.size() != rows.get(sample).cells.size())
                throw new IllegalArgumentException("新增行的可见列数与指定样行不一致");
            for (JsonNode v : values)
                if (!v.isTextual()) throw new IllegalArgumentException("单元格值须为文字");
            return;
        }
        if (!"setCell".equals(type) && !"setStyle".equals(type))
            throw new IllegalArgumentException("请选择可用于表格的操作");
        Row row = rows.get(number(op, "row", rows.size()));
        int c = number(op, "column", row.cells.size());
        if (op.has("expectedText") && !row.values.get(c).equals(op.get("expectedText")))
            throw new IllegalArgumentException("单元格内容已变化，请重新核对");
        if ("setCell".equals(type) && !op.path("text").isTextual())
            throw new IllegalArgumentException("单元格内容须为文字");
        if ("setStyle".equals(type)) WordEditDocument.style(op);
        JsonNode cell = row.cells.get(c);
        if (cell.has("blocks") || cell.path("complexContent").asBoolean())
            throw new IllegalArgumentException("目标单元格含域、嵌套表或其他复杂对象");
    }

    void edit(JsonNode op) {
        if ("appendRow".equals(op.path("type").asText())) {
            append(op);
            return;
        }
        int r = number(op, "row", rows.size());
        Row row = rows.get(r);
        int c = number(op, "column", row.cells.size()),
                logical = row.cells.get(c).path("columnIndex").asInt(c);
        String text = op.has("text") ? op.path("text").asText() : null;
        if (instance == null) {
            String[] old = row.cells.get(c).path("text").asText().split("\n", -1);
            String[] replacement = text == null ? null : text.split("\n", -1);
            if (replacement != null && old.length != replacement.length)
                throw new IllegalArgumentException("原单元格有多个段落，请保持段落结构");
            for (int i = 0; i < old.length; i++) {
                String anchor = paragraph(row.original, logical, i);
                if (!bindings.has(anchor)
                        || !old[i].equals(bindings.path(anchor).path("text").asText()))
                    throw new IllegalArgumentException("目标单元格含无法安全修改的 Word 对象");
                draft.with("wordEditProseGuards").put(anchor, true);
                if (replacement != null) draft.with("paragraphEdits").put(anchor, replacement[i]);
                if (op.has("style")) {
                    var merged = WordEditDocument.JSON.objectNode();
                    if (sourceStyles.path(anchor).isObject())
                        merged.setAll((ObjectNode) sourceStyles.get(anchor));
                    var prior = draft.with("paragraphStyles").with("byAnchor").with(anchor);
                    merged.setAll(prior);
                    merged.setAll(WordEditDocument.style(op));
                    prior.setAll(merged);
                }
            }
        } else {
            String address = "r" + (row.data < 0 ? row.original : r) + "c" + logical;
            if (text != null) {
                if (row.data < 0) instance.with("values").put(address, text);
                else {
                    var data = (ArrayNode) instance.path("rows").get(row.data);
                    while (data.size() <= c) data.add("");
                    data.set(c, text);
                }
            }
            if (op.has("style"))
                instance.with(row.data < 0 ? "fixedCellStyles" : "cellStyles")
                        .with(address)
                        .setAll(WordEditDocument.style(op));
        }
    }

    private void append(JsonNode op) {
        Row sample = rows.get(number(op, "prototypeRow", rows.size()));
        if (plan == null) {
            int last = rows.size() - 1;
            plan =
                    draft.withArray("tablePlans")
                            .addObject()
                            .put("tableAnchor", base)
                            .put("mode", "rows")
                            .put("templateRow", last)
                            .put("endRow", last)
                            .put("preserveOriginalCaption", true);
            instance = plan.putArray("tables").addObject();
            instance.putArray("rows").add(rows.get(last).values.deepCopy());
            instance.with("rowOrigins").putObject("0").put("row", last).put("retainOriginal", true);
        }
        int idx = instance.withArray("rows").size();
        instance.withArray("rows").add(op.get("values").deepCopy());
        instance.with("rowOrigins").putObject(Integer.toString(idx)).put("row", sample.original);
        int displayed = plan.path("templateRow").asInt() + idx;
        for (int i = 0; i < sample.cells.size(); i++) {
            int logical = sample.cells.get(i).path("columnIndex").asInt(i);
            var style = WordEditDocument.JSON.objectNode();
            String inherited =
                    "r"
                            + (sample.data < 0
                                    ? sample.original
                                    : plan.path("templateRow").asInt() + sample.data)
                            + "c"
                            + logical;
            JsonNode prior =
                    instance.path(sample.data < 0 ? "fixedCellStyles" : "cellStyles")
                            .path(inherited);
            if (prior.isObject()) style.setAll((ObjectNode) prior);
            if (op.has("style")) style.setAll(WordEditDocument.style(op));
            if (!style.isEmpty())
                instance.with("cellStyles").set("r" + displayed + "c" + logical, style);
        }
    }

    private static final class Row {
        final int original, data;
        final JsonNode cells;
        final ArrayNode values;

        Row(int original, int data, JsonNode cells, ArrayNode values) {
            this.original = original;
            this.data = data;
            this.cells = cells;
            this.values = values;
        }
    }
}
