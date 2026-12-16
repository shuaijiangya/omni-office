package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.template.FileWordFormatTemplates;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;

import static org.junit.jupiter.api.Assertions.*;

class AgentWordTest {
    @TempDir Path temp;

    private static byte[] fixture() throws Exception {
        var doc=new Document();var b=new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.TITLE);b.writeln("材料样例");
        b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.NORMAL);b.writeln("目录");
        b.startTable();
        for(String[] row:new String[][]{{"章节","主要内容","页码"},{"检查","状态说明","1-2"}}) {
            for(String cell:row) {b.insertCell();b.write(cell);} b.endRow();
        }
        b.endTable();b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);b.writeln("检查");
        b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.NORMAL);b.writeln("已确认正文。");
        var image=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(30,20,BufferedImage.TYPE_INT_RGB),"png",image);
        b.insertImage(image.toByteArray());b.writeln();
        b.startTable();b.insertCell();b.write("原生表格");b.endRow();b.endTable();
        var out=new ByteArrayOutputStream();doc.save(out,SaveFormat.DOCX);return out.toByteArray();
    }

    @Test void preservesTablesImagesHeadingsAndReplacesOriginalContentsWithLinkedFields() throws Exception {
        ObjectNode draft=WordDocuments.parse(fixture(),"材料.docx");assertEquals("材料样例",draft.path("title").asText());
        assertEquals(2,draft.path("blocks").findValuesAsText("type").stream().filter("table"::equals).count());
        assertEquals(1,draft.path("blocks").findValuesAsText("type").stream().filter("image"::equals).count());
        var styles=new FileWordFormatTemplates(temp.resolve("styles"));
        var result=new Document(new ByteArrayInputStream(WordDocuments.export(draft,styles,"SRS")));
        assertEquals(2,result.getChildNodes(NodeType.TABLE,true).getCount());
        var fields=result.getRange().getFields();FieldToc toc=null;
        for(Field f:fields) if(f instanceof FieldToc){assertNull(toc);toc=(FieldToc)f;}
        assertNotNull(toc);assertTrue(toc.getFieldCode().contains("\\h"));assertTrue(toc.getResult().contains("检查"));
        assertTrue(toc.getResult().contains("状态说明"));assertTrue(toc.getResult().matches("(?s).*\\d+.*"));
        assertTrue(result.getRange().getBookmarks().getCount()>0);
        assertEquals(1,result.getChildNodes(NodeType.SHAPE,true).getCount());
        assertFalse(toc.getResult().contains("材料样例"));
        assertEquals(1,result.getFirstSection().getBody().getText().split("材料样例",-1).length-1);
    }

    @Test void appliesImportedBodyStyleAndBuiltinPresetToTheSameContent() throws Exception {
        var draft=WordDocuments.parse(fixture(),"材料.docx");
        var base=new Document();var b=new DocumentBuilder(base);b.getParagraphFormat().setStyleName("Body Text");
        b.getFont().setNameFarEast("仿宋");b.getFont().setNameAscii("Georgia");b.getFont().setSize(17);b.writeln("样式证据");
        var path=temp.resolve("模板.docx"); base.save(path.toString());
        var styles=new FileWordFormatTemplates(temp.resolve("styles"));var imported=styles.importWord("自选",path);
        var custom=body(WordDocuments.export(draft,styles,imported.path("id").asText()));
        var standard=body(WordDocuments.export(draft,styles,"SRS"));
        assertEquals(17,custom.getParagraphFormat().getStyle().getFont().getSize());
        assertEquals("仿宋",custom.getParagraphFormat().getStyle().getFont().getNameFarEast());
        assertNotEquals(custom.getParagraphFormat().getStyle().getFont().getSize(),standard.getParagraphFormat().getStyle().getFont().getSize());
    }

    @Test void textOnlyDraftHasANavigableContentsEntryAndKeepsMultipleSourceTitles() throws Exception {
        var draft=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("title","汇编");
        var blocks=draft.putArray("blocks");
        for(String name:new String[]{"材料一","材料二"}) {
            blocks.addObject().put("type","paragraph").put("role","title").put("text",name);
            blocks.addObject().put("type","paragraph").put("text","保留正文");
        }
        var styles=new FileWordFormatTemplates(temp.resolve("styles"));
        var doc=new Document(new ByteArrayInputStream(WordDocuments.export(draft,styles,"SRS")));
        String text=bodyText(doc);
        assertTrue(text.contains("材料一"));assertTrue(text.contains("材料二"));
        Field toc=null;
        for(Field f:doc.getRange().getFields())if(f instanceof FieldToc)toc=f;
        assertNotNull(toc);assertTrue(toc.getResult().contains("汇编"));assertTrue(toc.getResult().matches("(?s).*\\d+.*"));
    }

    @Test void editedImageCaptionAppearsInWordAndKeepsAlternativeTextOnRoundTrip() throws Exception {
        var draft = WordDocuments.parse(fixture(), "材料.docx");
        ObjectNode image = null;
        for (var block : draft.path("blocks")) {
            if ("image".equals(block.path("type").asText())) image = (ObjectNode) block;
        }
        assertNotNull(image);
        image.put("alt", "三组蓝色柱形").put("caption", "各月样本数量");
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        byte[] bytes = WordDocuments.export(draft, styles, "SRS");
        for (int pass = 0; pass < 2; pass++) {
            var word = new Document(new ByteArrayInputStream(bytes));
            Shape shape = (Shape) word.getChild(NodeType.SHAPE, 0, true);
            assertEquals("三组蓝色柱形", shape.getAlternativeText());
            Node next = shape.getParentParagraph().getNextSibling();
            assertTrue(next instanceof Paragraph, "图下应有可见的题注段落");
            Paragraph caption = (Paragraph) next;
            assertEquals("各月样本数量", caption.toString(SaveFormat.TEXT).strip());
            assertEquals(StyleIdentifier.CAPTION, caption.getParagraphFormat().getStyleIdentifier());
            String body = bodyText(word);
            assertEquals(1, body.split("各月样本数量", -1).length - 1);
            assertFalse(body.contains("三组蓝色柱形"));
            if (pass == 0) bytes = WordDocuments.export(WordDocuments.parse(bytes, "报告.docx"), styles, "SRS");
        }
    }

    @Test void editedCellTextIsExportedAlongsideItsOriginalPictureAndNestedTable() throws Exception {
        var source = new Document();
        var b = new DocumentBuilder(source);
        b.startTable(); b.insertCell();
        b.writeln("原单元格文字");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        b.insertImage(png.toByteArray()); b.writeln();
        b.startTable(); b.insertCell(); b.write("内表原文"); b.endRow(); b.endTable();
        b.endRow(); b.endTable();
        var buf = new ByteArrayOutputStream(); source.save(buf, SaveFormat.DOCX);
        var draft = WordDocuments.parse(buf.toByteArray(), "图文表格.docx");
        var table = draft.path("blocks").get(0);
        assertTrue(table.path("cellBlocks").path("0,0").isArray());
        var firstRow = (com.fasterxml.jackson.databind.node.ArrayNode) table.path("rows").get(0);
        firstRow.set(0, firstRow.textNode("已核对的文字\n第二段"));
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        var doc = new Document(new ByteArrayInputStream(WordDocuments.export(draft, styles, "SRS")));
        var cell = ((Table) doc.getChild(NodeType.TABLE, 0, true)).getFirstRow().getFirstCell();
        String text = cell.toString(SaveFormat.TEXT);
        assertTrue(text.contains("已核对的文字"), text);
        assertTrue(text.contains("第二段")); assertFalse(text.contains("原单元格文字"));
        assertTrue(text.contains("内表原文"));
        assertEquals(1, cell.getChildNodes(NodeType.SHAPE, true).getCount());
        assertEquals(1, cell.getChildNodes(NodeType.TABLE, true).getCount());
    }

    @Test void paragraphsInUneditedMixedCellsKeepTheirTableRoles() throws Exception {
        var source = new Document();
        var builder = new DocumentBuilder(source);
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        builder.startTable();
        for (String text : new String[]{"字段", "复核记录"}) {
            builder.insertCell();
            builder.writeln(text);
            builder.insertImage(png.toByteArray());
            builder.endRow();
        }
        builder.endTable();
        var buffer = new ByteArrayOutputStream();
        source.save(buffer, SaveFormat.DOCX);
        var draft = WordDocuments.parse(buffer.toByteArray(), "抽查表.docx");
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        var result = new Document(new ByteArrayInputStream(WordDocuments.export(draft, styles, "SRS")));
        var table = (Table) result.getChild(NodeType.TABLE, 0, true);
        assertEquals("Report Table Header", table.getFirstRow().getFirstCell().getFirstParagraph().getParagraphFormat().getStyleName());
        assertEquals("Report Table Body", table.getLastRow().getFirstCell().getFirstParagraph().getParagraphFormat().getStyleName());
    }

    @Test void importedHeadingNumbersAppearOnceInBodyAndContents() throws Exception {
        var source = new Document();
        Style heading = source.getStyles().getByStyleIdentifier(StyleIdentifier.HEADING_1);
        var list = source.getLists().add(ListTemplate.NUMBER_DEFAULT);
        list.getListLevels().get(0).setNumberFormat(String.valueOf((char) 0));
        list.getListLevels().get(0).setLinkedStyle(heading);
        heading.getListFormat().setList(list);
        heading.getListFormat().setListLevelNumber(0);
        var builder = new DocumentBuilder(source);
        builder.getParagraphFormat().setStyle(heading);
        builder.writeln("样板章节");
        var sample = temp.resolve("带编号的样式.docx");
        source.save(sample.toString());
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        String id = styles.importWord("分级编号", sample).required("id").asText();
        var draft = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("title", "归档检查");
        var blocks = draft.putArray("blocks");
        var sections = draft.putArray("sections");
        String[] headings = {"1 抽查", "人工改名", "30 份归档记录"};
        for (int i = 0; i < headings.length; i++) {
            String key = "s" + i;
            sections.addObject().put("id", key).put("numberLabel", String.valueOf(i + 1));
            blocks.addObject().put("type", "heading").put("sectionId", key).put("level", 1).put("text", headings[i]);
        }
        var result = new Document(new ByteArrayInputStream(WordDocuments.export(draft, styles, id)));
        result.updateListLabels();
        var actual = new java.util.ArrayList<String>();
        for (Object n : result.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) n;
            if (p.getParagraphFormat().getOutlineLevel() != OutlineLevel.LEVEL_1 || p.getRuns().getCount() == 0) continue;
            actual.add(p.getListLabel().getLabelString() + " " + p.getText().strip());
        }
        assertEquals(java.util.List.of("1 抽查", "2 人工改名", "3 30 份归档记录"), actual);
        FieldToc toc = null;
        for (Field f : result.getRange().getFields()) if (f instanceof FieldToc) toc = (FieldToc) f;
        assertNotNull(toc);
        String entries = toc.getResult().replaceAll("\\s+", " ");
        assertTrue(entries.contains("1 抽查"), entries);
        assertFalse(entries.contains("1 1 抽查"), entries);
        assertEquals("1 抽查", blocks.get(0).required("text").asText());
    }

    @Test void selectedStylePositionsAdjacentTableCaptionsWithoutCrossingOtherParagraphs() throws Exception {
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        for (boolean above : new boolean[]{true, false}) {
            var source = new Document();
            var builder = new DocumentBuilder(source);
            if (above) {
                builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.CAPTION);
                builder.writeln("表 1 模板");
            }
            builder.startTable();
            builder.insertCell();
            builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.NORMAL);
            builder.write("编号");
            builder.endRow();
            builder.endTable();
            if (!above) {
                builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.CAPTION);
                builder.writeln("表 1 模板");
            }
            var path = temp.resolve("表注" + above + ".docx");
            source.save(path.toString());
            var imported = styles.importWord("表注", path);
            assertEquals(above ? "ABOVE" : "BELOW", imported.at("/wordImport/layout/tableCaptionPosition").asText());
            var json = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
            var draft = json.objectNode().put("title", "归档记录抽查");
            var blocks = draft.putArray("blocks");
            var table = json.objectNode().put("type", "table");
            table.putArray("rows").addArray().add("字段编号");
            var caption = json.objectNode().put("type", "paragraph").put("role", "tableCaption").put("text", "表 1 字段信息");
            blocks.add(above ? table : caption);
            blocks.add(above ? caption : table);
            blocks.addObject().put("type", "paragraph").put("text", "此处为间隔说明");
            blocks.addObject().put("type", "paragraph").put("role", "tableCaption").put("text", "独立的表注");
            var doc = new Document(new ByteArrayInputStream(WordDocuments.export(draft, styles, imported.get("id").asText())));
            String text = bodyText(doc);
            assertTrue(text.contains("表 1 字段信息") && text.contains("字段编号"));
            assertEquals(above, text.indexOf("表 1 字段信息") < text.indexOf("字段编号"));
            assertTrue(text.indexOf("此处为间隔说明") < text.indexOf("独立的表注"));
        }
    }

    @Test void selectedTemplateControlsTheDirectoryFooterAndDepth() throws Exception {
        var styles = new FileWordFormatTemplates(temp.resolve("styles"));
        var definition = styles.read("SRS");
        definition.put("name", "罗马页码样式");
        ObjectNode rules = (ObjectNode) definition.at("/rules/toc");
        for (String field : new String[]{"depth", "pageNumberFormat", "pageNumberAlignment"})
            ((ObjectNode) rules.get(field)).put("enabled", true);
        ((ObjectNode) rules.get("depth")).put("value", 1);
        ((ObjectNode) rules.get("pageNumberFormat")).put("value", "大写罗马数字");
        ((ObjectNode) rules.get("pageNumberAlignment")).put("value", "右对齐");
        ((ObjectNode) definition.at("/rules/tocEntry")).putObject("color")
                .put("enabled", true).put("severity", "提示").put("value", "#492412");
        var template = styles.save(null, definition);
        var draft = WordDocuments.parse(fixture(), "材料.docx");
        draft.withArray("blocks").addObject().put("type","heading").put("level",2).put("text","二级小节");
        var doc = new Document(new ByteArrayInputStream(WordDocuments.export(draft, styles, template.path("id").asText())));
        FieldToc toc = null;
        for (Field f : doc.getRange().getFields()) if (f instanceof FieldToc) toc = (FieldToc) f;
        assertNotNull(toc);
        var section = (Section) toc.getStart().getAncestor(NodeType.SECTION);
        assertEquals(NumberStyle.UPPERCASE_ROMAN, section.getPageSetup().getPageNumberStyle());
        assertTrue(section.getPageSetup().getRestartPageNumbering());
        var footer = section.getHeadersFooters().getByHeaderFooterType(HeaderFooterType.FOOTER_PRIMARY);
        assertNotNull(footer);
        assertEquals(ParagraphAlignment.RIGHT, footer.getFirstParagraph().getParagraphFormat().getAlignment());
        assertEquals(FieldType.FIELD_PAGE, footer.getRange().getFields().get(0).getType());
        assertEquals(NumberStyle.ARABIC, doc.getLastSection().getPageSetup().getPageNumberStyle());
        assertNotSame(section, doc.getLastSection());
        assertTrue(toc.getResult().contains("检查"));
        assertFalse(toc.getResult().contains("二级小节"));
        boolean checkedEntry = false;
        for (Object node : section.getBody().getChildNodes(NodeType.RUN, true)) {
            Run run = (Run) node;
            if (run.getText().contains("检查") && run.getText().contains("状态说明")) {
                assertEquals(java.awt.Color.decode("#492412"), run.getFont().getColor());
                checkedEntry = true;
            }
        }
        assertTrue(checkedEntry);
    }

    private static String bodyText(Document document) throws Exception {
        StringBuilder text = new StringBuilder();
        for (Section section : document.getSections()) text.append(section.getBody().toString(SaveFormat.TEXT));
        return text.toString();
    }

    private static Paragraph body(byte[] bytes) throws Exception {
        var doc=new Document(new ByteArrayInputStream(bytes));
        for(Object p:doc.getChildNodes(NodeType.PARAGRAPH,true)) if(((Paragraph)p).getText().contains("已确认正文。"))return (Paragraph)p;
        throw new AssertionError("正文缺失");
    }
}
