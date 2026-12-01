package cn.bugstack.application.document;

import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.protocol.document.DocumentSpec;
import cn.bugstack.protocol.document.DocumentSpecJsonCodec;
import cn.bugstack.protocol.document.DocumentStyleProfile;
import cn.bugstack.protocol.document.block.ParagraphBlockSpec;
import cn.bugstack.protocol.document.block.TableBlockSpec;
import cn.bugstack.protocol.document.block.TextRangeStyleSpec;
import com.aspose.words.Document;
import com.aspose.words.Footnote;
import com.aspose.words.NodeType;
import com.aspose.words.Paragraph;
import com.aspose.words.StyleIdentifier;
import com.aspose.words.FieldType;
import com.aspose.words.Field;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import java.util.zip.ZipFile;
import com.aspose.words.Table;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WordReportStyleTest {
    private final DocumentSpecJsonCodec codec = new DocumentSpecJsonCodec();

    private DocumentSpec sample() {
        return codec.read(getClass().getResourceAsStream("/document-spec/1.0/example-word-styles.json"));
    }

    private Document export(DocumentSpec spec, String file) throws Exception {
        Path path = Path.of("target", file);
        new DefaultDynamicDocumentExporter().export(codec.read(codec.write(spec)), ReportOutputFormat.DOCX, path);
        return new Document(path.toString());
    }

    @Test
    void formalDocumentUsesNamedWordStylesAndNativeFields() throws Exception {
        Document document = export(sample(), "assessment-word-report.docx");
        var heading = document.getStyles().get("Heading 1");
        assertEquals("黑体", heading.getFont().getNameFarEast());
        assertEquals("Times New Roman", heading.getFont().getNameAscii());
        assertEquals(12, heading.getFont().getSize());
        assertEquals(com.aspose.words.ParagraphAlignment.LEFT, heading.getParagraphFormat().getAlignment());
        var body = paragraph(document, "复核人员逐份");
        assertEquals("宋体", body.getRuns().get(0).getFont().getNameFarEast());
        assertEquals("Algerian", body.getRuns().get(0).getFont().getNameAscii());
        assertEquals(java.awt.Color.BLACK, body.getRuns().get(0).getFont().getColor());
        assertEquals(18D, body.getParagraphFormat().getLineSpacing());
        assertEquals(2D, body.getParagraphFormat().getCharacterUnitFirstLineIndent());
        assertEquals(0D, body.getParagraphFormat().getCharacterUnitLeftIndent());
        assertFalse(heading.getFont().getBold());
        var fourth = document.getStyles().get("Heading 4");
        assertEquals(java.awt.Color.BLACK, fourth.getFont().getColor());
        assertEquals(12, fourth.getFont().getSize());
        assertEquals(18, fourth.getParagraphFormat().getLineSpacing());
        assertEquals(16D, document.getStyles().get("TOC Heading").getFont().getSize());
        assertEquals(12D, document.getStyles().get("TOC 1").getFont().getSize());
        for (com.aspose.words.Section section : document.getSections()) {
            assertEquals(72, section.getPageSetup().getTopMargin(), 0.06);
        }
        assertEquals("Title", paragraph(document, "数据质量复核报告").getParagraphFormat().getStyleName());
        assertEquals("Body Text", paragraph(document, "复核人员逐份").getParagraphFormat().getStyleName());
        assertEquals("Heading 3", paragraph(document, "统计口径").getParagraphFormat().getStyleName());
        assertTrue(document.toString(com.aspose.words.SaveFormat.TEXT).contains("表 2-1 "));
        assertTrue(document.getText().contains("图 2-1 "));
        Table table = (Table) document.getChild(NodeType.TABLE, 0, true);
        assertTrue(table.getPreviousSibling().toString(com.aspose.words.SaveFormat.TEXT).contains("表 1-1 "));
        assertEquals("Table Grid", table.getStyleName());
        Paragraph header = table.getFirstRow().getFirstCell().getFirstParagraph();
        Paragraph cell = table.getRows().get(1).getFirstCell().getFirstParagraph();
        assertEquals("黑体", header.getRuns().get(0).getFont().getNameFarEast());
        assertEquals(10.5, header.getRuns().get(0).getFont().getSize());
        assertEquals("宋体", cell.getRuns().get(0).getFont().getNameFarEast());
        assertEquals(10.5, cell.getRuns().get(0).getFont().getSize());
        assertFalse(cell.getRuns().get(0).getFont().getBold());
        assertTrue(table.getFirstRow().getRowFormat().getHeadingFormat());
        Footnote note = (Footnote) document.getChild(NodeType.FOOTNOTE, 0, true);
        assertTrue(note.getText().contains("抽查登记表"));
        assertEquals(StyleIdentifier.FOOTNOTE_TEXT, note.getFirstParagraph().getParagraphFormat().getStyleIdentifier());
        boolean toc = false;
        boolean page = false;
        for (Field field : document.getRange().getFields()) {
            if (field.getType() == FieldType.FIELD_TOC) toc = field.getFieldCode().contains("1-3");
            if (field.getType() == FieldType.FIELD_PAGE) page = true;
        }
        assertTrue(toc && page);
        try (ZipFile file = new ZipFile("target/assessment-word-report.docx")) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            org.w3c.dom.Document xml = factory.newDocumentBuilder()
                    .parse(file.getInputStream(file.getEntry("word/document.xml")));
            String bodyRuns = "//*[local-name()='p'][*[local-name()='pPr']/*[local-name()='pStyle']"
                    + "[@*[local-name()='val']='BodyText']]/*[local-name()='r']";
            javax.xml.xpath.XPath xpath = XPathFactory.newInstance().newXPath();
            assertTrue(Double.parseDouble(xpath.evaluate("count(" + bodyRuns + ")", xml)) > 0);
            assertEquals("0", xpath.evaluate("count(" + bodyRuns + "/*[local-name()='rPr']"
                    + "/*[local-name()='rFonts' or local-name()='sz'])", xml));
            org.w3c.dom.Document numbering = factory.newDocumentBuilder()
                    .parse(file.getInputStream(file.getEntry("word/numbering.xml")));
            String headingLevel = "//*[local-name()='lvl'][*[local-name()='pStyle'][@*[local-name()='val']='Heading1']]";
            assertEquals("24", xpath.evaluate(headingLevel + "/*[local-name()='rPr']/*[local-name()='sz']/@*[local-name()='val']", numbering));
        }
    }

    @Test
    void persistedUserSelectionChangesNativeStylesAndPreservesExplicitOverrides() throws Exception {
        DocumentSpec spec = sample();
        spec.getLayout().setStyleProfile(DocumentStyleProfile.WORD_NATIVE);
        spec.getLayout().setWordStyles(Map.of("body", "Quote", "heading3", "Subtitle",
                "table", "Light Shading Accent 1", "tableCaption", "Intense Quote"));
        TableBlockSpec tableSpec = (TableBlockSpec) spec.getSections().get(0).getBlocks().get(2);
        tableSpec.setCaptionPosition("ABOVE");
        TextRangeStyleSpec strong = new TextRangeStyleSpec();
        strong.setStyleName("Strong");
        ((ParagraphBlockSpec) spec.getSections().get(0).getBlocks().get(0)).getTextRanges().get(0).setStyle(strong);
        TableBlockSpec secondTable = (TableBlockSpec) spec.getSections().get(1).getBlocks().get(1);
        secondTable.setStyleName("TableNormal");
        secondTable.setCaptionAutoNumbered(false);
        ((ParagraphBlockSpec) spec.getSections().get(1).getBlocks().get(0)).setStyleName("No Spacing");
        Document document = export(spec, "selected-word-report.docx");
        Paragraph evidence = paragraph(document, "首轮抽查的");
        assertEquals("Strong", evidence.getRuns().get(0).getFont().getStyleName());
        assertNotEquals("Strong", evidence.getRuns().get(evidence.getRuns().getCount() - 1).getFont().getStyleName());
        assertEquals("Quote", paragraph(document, "记录同时包含").getParagraphFormat().getStyleName());
        assertEquals("Subtitle", paragraph(document, "统计口径").getParagraphFormat().getStyleName());
        assertEquals("No Spacing", paragraph(document, "复核人员逐份").getParagraphFormat().getStyleName());
        assertEquals("Intense Quote", paragraph(document, "补录记录复核明细").getParagraphFormat().getStyleName());
        Table first = (Table) document.getChild(NodeType.TABLE, 0, true);
        assertEquals("Light Shading Accent 1", first.getStyleName());
        assertTrue(first.getPreviousSibling().toString(com.aspose.words.SaveFormat.TEXT).contains("表 1 "));
        assertEquals("Table Grid", ((Table) document.getChild(NodeType.TABLE, 1, true)).getStyleName());
    }

    @Test
    void categorySelectionUsesOnlyTheRulesPublishedForThatCategory() throws Exception {
        for (DocumentStyleProfile profile : List.of(DocumentStyleProfile.SRS, DocumentStyleProfile.SDD,
                DocumentStyleProfile.STD, DocumentStyleProfile.STR, DocumentStyleProfile.SUM, DocumentStyleProfile.SDSR)) {
            DocumentSpec spec = sample();
            spec.getLayout().setStyleProfile(profile);
            Document doc = export(spec, "form-" + profile + ".docx");
            Paragraph body = paragraph(doc, "复核人员逐份");
            double lines = profile == DocumentStyleProfile.SRS || profile == DocumentStyleProfile.SDD ? 1.5
                    : profile == DocumentStyleProfile.SUM ? 10 : 20;
            assertEquals(lines * 12, body.getParagraphFormat().getLineSpacing(), profile.name());
            assertEquals(profile == DocumentStyleProfile.SRS ? 2 : -5, body.getParagraphFormat().getCharacterUnitFirstLineIndent());
            assertEquals(3, spec.getLayout().getTableOfContentsDepth());
        }
    }

    @Test
    void switchingSavedProfileRecomputesOnlyImplicitLayoutDefaults() {
        DocumentSpec spec = sample();
        spec.getLayout().setLeftMarginPoints(42D);
        DocumentSpec persisted = codec.read(codec.write(spec));
        assertEquals(3, persisted.getLayout().getTableOfContentsDepth());
        persisted.getLayout().setStyleProfile(DocumentStyleProfile.WORD_NATIVE);
        assertNull(persisted.getLayout().getTableOfContentsDepth());
        assertEquals(72D, persisted.getLayout().getTopMarginPoints());
        assertEquals(42D, persisted.getLayout().getLeftMarginPoints());
    }

    @Test
    void longTableKeepsItsHeaderAndAllRows() throws Exception {
        DocumentSpec spec = sample();
        TableBlockSpec table = (TableBlockSpec) spec.getSections().get(1).getBlocks().get(1);
        for (int i = 1; i <= 32; i++) table.getRows().add(List.of("复核 " + i, "已登记"));
        Document document = export(spec, "assessment-word-long-table.docx");
        Table result = (Table) document.getChild(NodeType.TABLE, 1, true);
        assertEquals(35, result.getRows().getCount());
        assertTrue(result.getFirstRow().getRowFormat().getHeadingFormat());
        assertTrue(result.getLastRow().getText().contains("复核 32"));
    }

    @Test
    void rejectsUnknownNamesIncompatibleStyleTypesAndLegacyProfilesWithWordSelections() {
        DocumentSpec spec = sample();
        DocumentSpecValidator validator = new DocumentSpecValidator();
        for (Map<String, String> invalid : List.of(Map.of("body", "Table Grid"),
                Map.of("table", "Body Text"), Map.of("body", "Unknown style"), Map.of("unknown-role", "Normal"))) {
            spec.getLayout().setWordStyles(invalid);
            assertFalse(validator.validate(spec).isValid());
        }
        spec.getLayout().setStyleProfile(DocumentStyleProfile.DEFAULT);
        spec.getLayout().setWordStyles(Map.of("body", "Quote"));
        assertFalse(validator.validate(spec).isValid());
    }

    private Paragraph paragraph(Document document, String text) {
        for (Object node : document.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph paragraph = (Paragraph) node;
            if (paragraph.getText().startsWith(text)) return paragraph;
        }
        throw new AssertionError("missing paragraph: " + text);
    }
}
