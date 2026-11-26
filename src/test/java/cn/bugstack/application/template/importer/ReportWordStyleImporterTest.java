package cn.bugstack.application.template.importer;

import cn.bugstack.application.external.ExternalDocumentToolApplication;
import cn.bugstack.application.external.ExternalToolResult;
import cn.bugstack.office.docx.render.AsposeWordsLicenseLoader;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ReportWordStyleImporterTest {
    @TempDir Path root;
    final ObjectMapper mapper = new ObjectMapper();

    @Test void distinguishesUsedDefinedAndAbsentHeadings() throws Exception {
        AsposeWordsLicenseLoader.applyConfiguredLicense();
        Document source = new Document();
        source.getStyles().get("Heading 3").getFont().setSize(19);
        DocumentBuilder builder = new DocumentBuilder(source);
        builder.getParagraphFormat().setStyleName("Heading 2");
        builder.getFont().setSize(16);
        builder.writeln("项目范围");
        builder.writeln("材料清单");
        builder.getParagraphFormat().setSpaceAfter(24);
        builder.writeln("附录说明");
        builder.getParagraphFormat().setStyle(source.getStyles().add(StyleType.PARAGRAPH, "Heading 10"));
        builder.getFont().setSize(14);
        builder.write("细目");
        Path path = root.resolve("headings.docx");
        source.save(path.toString());
        JsonNode description = new ReportWordStyleImporter().parse(path).description;
        JsonNode styles = description.required("templateStyles");
        JsonNode rules = ImportedFormatRules.from(styles);
        assertEquals("assessmentDefault", styles.at("/heading1/origin").asText());
        assertFalse(rules.has("heading1"));
        assertEquals("content", styles.at("/heading2/origin").asText());
        assertEquals(3, styles.at("/heading2/totalSamples").asInt());
        assertEquals(2, styles.at("/heading2/sampleCount").asInt());
        assertEquals("三号", rules.at("/heading2/size/value").asText());
        assertEquals("namedStyle", styles.at("/heading3/origin").asText());
        assertEquals(0, styles.at("/heading3/totalSamples").intValue());
        assertEquals(19, rules.at("/heading3/size/value").asDouble());
        assertEquals(1, description.at("/formStyles/heading10/totalSamples").asInt());
        assertEquals(14, description.at("/formStyles/heading10/font/sizePt").asDouble());
    }

    @Test void resolvesMixedSectionsAndMarksInferredHeadings() throws Exception {
        AsposeWordsLicenseLoader.applyConfiguredLicense();
        Document source = new Document();
        DocumentBuilder builder = new DocumentBuilder(source);
        builder.getPageSetup().setTopMargin(60);
        builder.getParagraphFormat().setStyleName("Title");
        builder.writeln("封面");
        builder.insertBreak(BreakType.SECTION_BREAK_NEW_PAGE);
        builder.getPageSetup().setTopMargin(83);
        builder.getParagraphFormat().setStyleName("Normal");
        builder.writeln("第一章 项目范围");
        builder.writeln("项目的普通正文");
        Path path = root.resolve("mixed.docx");
        source.save(path.toString());
        JsonNode template = new ReportWordStyleImporter().parse(path).description;
        assertEquals("SRS", template.path("comparisonCategory").asText());
        assertFalse(template.path("standardDifferences").findValuesAsText("role").contains("layout"));
        var alternate = new ReportWordStyleImporter().parse(path, "STR").description;
        assertEquals("STR", alternate.path("comparisonCategory").asText());
        assertTrue(alternate.path("standardDifferences").findValuesAsText("severity").stream().allMatch("提示"::equals));
        assertEquals(2, template.path("sectionLayouts").size());
        assertTrue(template.at("/sectionLayouts/1/selected").asBoolean());
        assertEquals(83, template.at("/layout/topMarginPoints").asDouble());
        assertEquals("inferred", template.at("/templateStyles/heading1/origin").asText());
        assertTrue(template.path("reviewIssues").findValuesAsText("code").contains("MIXED_SECTION_LAYOUTS"));
    }

    @Test void uploadImportThenRenderAnotherReportWithNoAi() throws Exception {
        AsposeWordsLicenseLoader.applyConfiguredLicense();
        Document src = new Document();
        src.getTheme().getColors().setAccent1(java.awt.Color.MAGENTA);
        src.getFirstSection().getPageSetup().setTopMargin(90);
        Style heading = src.getStyles().add(StyleType.PARAGRAPH, "项目章标题");
        heading.setBaseStyleName("Heading 1");
        heading.getFont().setNameFarEast("黑体");
        heading.getFont().setSize(18);
        heading.getParagraphFormat().setSpaceBefore(14);
        Style tab = src.getStyles().add(StyleType.TABLE, "项目表格");
        ((TableStyle) tab).setLeftPadding(11);
        DocumentBuilder b = new DocumentBuilder(src);
        b.getParagraphFormat().setStyle(heading);
        b.getFont().setSize(22);
        b.getParagraphFormat().setAlignment(ParagraphAlignment.CENTER);
        b.writeln("原件的私有标题");
        b.getParagraphFormat().clearFormatting();
        b.getFont().clearFormatting();
        b.getParagraphFormat().setStyleName("Normal");
        b.getParagraphFormat().setLineSpacingRule(LineSpacingRule.EXACTLY);
        b.getParagraphFormat().setLineSpacing(27);
        b.getParagraphFormat().setCharacterUnitFirstLineIndent(2);
        b.getFont().setNameFarEast("楷体");
        b.writeln("原件的私有正文。");
        Table table = b.startTable();
        b.insertCell();
        b.write("原件表格");
        b.endRow();
        b.endTable();
        table.setStyle(tab);
        Path source = root.resolve("sample.docx");
        src.save(source.toString());
        ExternalDocumentToolApplication app = new ExternalDocumentToolApplication(root.resolve("artifacts"));
        String id = app.uploadSourceDocx(Files.readAllBytes(source), "alice").getArtifactId();
        assertThrows(IllegalArgumentException.class, () -> app.importReportStyles(id, "bob"));
        ObjectNode parsed = app.importReportStyles(id, "alice");
        assertEquals(21, parsed.path("templateStyles").size());
        JsonNode h = parsed.at("/templateStyles/heading1");
        assertEquals("项目章标题", h.path("sourceStyleName").asText());
        assertEquals("黑体", h.at("/font/eastAsia").asText());
        assertEquals(22, h.at("/font/sizePt").asDouble());
        assertEquals("center", h.at("/paragraph/alignment").asText());
        assertEquals(14, h.at("/paragraph/spaceBeforePt").asDouble());
        assertEquals(27, parsed.at("/templateStyles/body/paragraph/lineSpacing/valuePt").asDouble());
        assertEquals(2, parsed.at("/templateStyles/body/paragraph/firstLineIndentChars").asDouble());
        assertEquals(90, parsed.at("/layout/topMarginPoints").asDouble());
        assertEquals(0, parsed.at("/sectionLayouts/0/sectionIndex").asInt(-1));
        assertFalse(parsed.toString().contains("原件的私有"));
        Document blank = new Document(app.readResource(parsed.at("/artifact/resourceUri").asText(),"alice",false).getContentPath().toString());
        assertTrue(blank.getText().trim().isEmpty());
        assertEquals(java.awt.Color.MAGENTA, blank.getTheme().getColors().getAccent1());
        assertTrue(parsed.path("standardDifferences").findValuesAsText("property").contains("/font/sizePt"));
        assertTrue(parsed.at("/availableStyles/tableStyles").toString().contains("项目表格"));
        ObjectNode next = mapper.createObjectNode().put("schemaVersion", "1.0");
        next.putObject("metadata").put("title", "新报告");
        next.set("layout", parsed.path("layout"));
        var blocks = next.putArray("sections").addObject().put("title", "生成的新章节").putArray("blocks");
        blocks.addObject().put("type", "paragraph").put("text", "新报告的内容。");
        var grid = blocks.addObject().put("type", "table");
        grid.putArray("headers").add("新表头"); grid.putArray("rows").addArray().add("新数据");
        app.validateDocument(next, "alice");
        assertThrows(IllegalArgumentException.class, () -> app.validateDocument(next, "bob"));
        ExternalToolResult exported = app.call(ExternalDocumentToolApplication.EXPORT_DOCUMENT, next.deepCopy().put("outputFormat", "DOCX"), "alice");
        Document doc = new Document(app.readResource(exported.getArtifacts().get(0).getResourceUri(), "alice", false)
                .getContentPath().toString());
        assertFalse(doc.getText().contains("原件"));
        assertTrue(doc.getText().contains("新报告的内容"));
        assertEquals(90, doc.getLastSection().getPageSetup().getTopMargin());
        boolean checkedHeading = false, checkedBody = false;
        for (Object node : doc.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) node;
            if (p.getText().contains("生成的新章节") && p.getParagraphFormat().getOutlineLevel() == OutlineLevel.LEVEL_1) {
                checkedHeading = true;
                assertEquals(22, p.getRuns().get(0).getFont().getSize());
                assertEquals(ParagraphAlignment.CENTER, p.getParagraphFormat().getAlignment());
            }
            if (p.getText().contains("新报告的内容")) {
                checkedBody = true;
                assertEquals(27, p.getParagraphFormat().getLineSpacing());
                assertEquals("楷体", p.getRuns().get(0).getFont().getNameFarEast());
            }
        }
        assertTrue(checkedHeading && checkedBody);
        Table rendered = (Table) doc.getChild(NodeType.TABLE, 0, true);
        assertEquals("项目表格", rendered.getStyleName());
        assertEquals(11, ((TableStyle)rendered.getStyle()).getLeftPadding());
    }
}
