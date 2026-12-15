package cn.bugstack.application.template;

import static org.junit.jupiter.api.Assertions.*;

import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

class WordEditDocumentTest {
    @TempDir Path dir;
    static final JsonNodeFactory J = JsonNodeFactory.instance;

    @Test
    void selectedTableAndInsertedParagraphUseNativeStylesAndPreserveHandEdits() throws Exception {
        Document doc = new Document();
        DocumentBuilder b = new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);
        b.writeln("模块设计");
        b.getParagraphFormat().clearFormatting();
        b.writeln("保留正文");
        b.writeln("原尾段");
        for (String name : new String[] {"方法明细", "其他信息"}) {
            b.writeln("表 1 " + name);
            b.startTable();
            for (String[] row : new String[][] {{"名称", "功能"}, {"读取", "读取配置"}, {"保存", "保存配置"}}) {
                for (String value : row) {
                    b.insertCell();
                    b.getFont().setNameFarEast("黑体");
                    b.getFont().setSize(value.startsWith("读取") ? 14 : 10);
                    b.write(value);
                }
                b.endRow();
            }
            b.endTable();
            b.writeln();
        }
        Path file = dir.resolve("input.docx");
        doc.save(file.toString());
        var library = new FileWordContentTemplates(dir.resolve("records"));
        var source = library.importWord("设计.docx", ".docx", Files.readAllBytes(file));
        var id = source.required("templateId").asText();
        var draft = (ObjectNode) library.reports().create(id, "测试").required("draft");
        JsonNode blocks = WordEditDocument.view(source, draft).at("/sections/0/blocks");
        String before = blocks.get(0).required("anchor").asText();
        String tail = blocks.get(1).required("anchor").asText();
        JsonNode sample = null;
        for (JsonNode block : blocks)
            if (block.path("type").asText().equals("table")) {
                sample = block;
                break;
            }
        assertNotNull(sample);
        assertEquals("黑体", sample.at("/rowStyles/1/0/eastAsia").asText());
        assertEquals(14, sample.at("/rowStyles/1/0/sizePt").asDouble());
        String table = sample.required("anchor").asText();
        draft.with("paragraphEdits").put(before, "人工保留正文").put(table + "-r1c1-b0", "人工单元格");
        var ops = J.arrayNode();
        ops.addObject()
                .put("id", "i")
                .put("type", "insertParagraphAfter")
                .put("anchor", tail)
                .put("expectedText", "原尾段")
                .put("text", "补充的段落")
                .putObject("style")
                .put("eastAsiaFont", "宋体")
                .put("namedSize", "小四");
        ops.addObject()
                .put("id", "r")
                .put("type", "appendRow")
                .put("anchor", table)
                .put("prototypeRow", 1)
                .put("expectedRowCount", 3)
                .putArray("values")
                .add("查询")
                .add("按编号查询");
        ops.addObject()
                .put("id", "c")
                .put("type", "setCell")
                .put("anchor", table)
                .put("row", 2)
                .put("column", 1)
                .put("expectedText", "保存配置")
                .put("text", "按版本保存");
        var after = WordEditDocument.apply(source, draft, ops);
        assertTrue(draft.path("tablePlans").isEmpty());
        var view = WordEditDocument.view(source, after);
        assertTrue(view.toString().contains("人工保留正文"));
        assertTrue(view.toString().contains("人工单元格"));
        assertTrue(view.toString().contains("补充的段落"));
        assertTrue(view.toString().contains("按编号查询"));
        byte[] edited =
                library.export(
                        id, after.deepCopy().set("sourceSha256", source.at("/source/sha256")));
        assertTrue(
                tableXml(Files.readAllBytes(file), 1).isEqualNode(tableXml(edited, 1)),
                "未选表的内容、样式、行列和其他 XML 属性必须保持相同");
        Document exported = new Document(new ByteArrayInputStream(edited));
        var tables = exported.getChildNodes(NodeType.TABLE, true);
        Table first = (Table) tables.get(0), second = (Table) tables.get(1);
        assertEquals(4, first.getRows().getCount());
        assertEquals(3, second.getRows().getCount());
        assertTrue(first.getRows().get(1).getCells().get(1).getText().contains("人工单元格"));
        assertTrue(first.getRows().get(2).getCells().get(1).getText().contains("按版本保存"));
        assertTrue(second.getRows().get(2).getCells().get(1).getText().contains("保存配置"));
        Run run = first.getLastRow().getFirstCell().getFirstParagraph().getRuns().get(0);
        assertEquals("查询", run.getText());
        assertEquals(14, run.getFont().getSize());
        assertEquals("黑体", run.getFont().getNameFarEast());
        boolean inserted = false;
        for (Paragraph p : (Iterable<Paragraph>) exported.getChildNodes(NodeType.PARAGRAPH, true)) {
            if (!p.getText().contains("补充的段落")) continue;
            inserted = true;
            assertEquals("宋体", p.getRuns().get(0).getFont().getNameFarEast());
            assertEquals(12, p.getRuns().get(0).getFont().getSize());
        }
        assertTrue(inserted);
        var stale = ops.deepCopy();
        ((ObjectNode) stale.get(2)).put("expectedText", "过期");
        var original = draft.deepCopy();
        assertThrows(
                IllegalArgumentException.class, () -> WordEditDocument.apply(source, draft, stale));
        assertEquals(original, draft);

        var repeated = draft.deepCopy();
        var instances =
                repeated.withArray("tablePlans")
                        .addObject()
                        .put("mode", "tables")
                        .put("templateRow", 1)
                        .put("tableAnchor", table)
                        .putArray("tables");
        for (String label : new String[] {"甲类", "乙类", "丙类"}) {
            var rows = instances.addObject().put("title", label).putArray("rows");
            rows.addArray().add("方法一").add("手改" + label);
        }
        var subset = J.arrayNode();
        subset.addObject()
                .put("type", "setStyle")
                .put("anchor", table + "@2")
                .put("row", 1)
                .put("column", 0)
                .put("expectedText", "方法一")
                .putObject("style")
                .put("namedSize", "小四");
        subset.addObject()
                .put("type", "setCell")
                .put("anchor", table + "@2")
                .put("row", 1)
                .put("column", 0)
                .put("expectedText", "方法一")
                .put("text", "校对后");
        for (String method : new String[] {"查询", "删除"})
            subset.addObject()
                    .put("type", "appendRow")
                    .put("anchor", table + "@2")
                    .put("expectedRowCount", 2)
                    .put("prototypeRow", 1)
                    .putArray("values")
                    .add(method)
                    .add("按编号" + method);
        var changed = WordEditDocument.apply(source, repeated, subset);
        var fileCopy =
                library.export(
                        id, changed.deepCopy().set("sourceSha256", source.at("/source/sha256")));
        var copy =
                new Document(new ByteArrayInputStream(fileCopy))
                        .getChildNodes(NodeType.TABLE, true);
        assertEquals(4, copy.getCount());
        assertEquals(2, ((Table) copy.get(0)).getRows().getCount());
        assertEquals(2, ((Table) copy.get(2)).getRows().getCount());
        var selected = (Table) copy.get(1);
        assertEquals(4, selected.getRows().getCount());
        assertTrue(selected.getText().contains("手改乙类"));
        assertEquals(
                12,
                selected.getRows()
                        .get(1)
                        .getFirstCell()
                        .getFirstParagraph()
                        .getRuns()
                        .get(0)
                        .getFont()
                        .getSize());
        assertEquals(
                14,
                ((Table) copy.get(0))
                        .getRows()
                        .get(1)
                        .getFirstCell()
                        .getFirstParagraph()
                        .getRuns()
                        .get(0)
                        .getFont()
                        .getSize());
        var afterBlocks = WordEditDocument.view(source, changed).at("/sections/0/blocks");
        for (var block : afterBlocks)
            if ((table + "@2").equals(block.path("anchor").asText()))
                assertEquals("小四", block.at("/rowStyles/1/0/namedSize").asText());
        assertTrue(selected.getText().contains("校对后"));
        assertTrue(selected.getText().contains("按编号删除"));
        assertTrue(((Table) copy.get(0)).getText().contains("手改甲类"));
    }

    private static org.w3c.dom.Node tableXml(byte[] word, int n) throws Exception {
        var parser = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        parser.setNamespaceAware(true);
        try (var zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(word))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
                if (entry.getName().equals("word/document.xml"))
                    return parser.newDocumentBuilder()
                            .parse(zip)
                            .getElementsByTagNameNS(
                                    "http://schemas.openxmlformats.org/wordprocessingml/2006/main",
                                    "tbl")
                            .item(n);
        }
        throw new AssertionError("DOCX 里找不到 word/document.xml");
    }
}
