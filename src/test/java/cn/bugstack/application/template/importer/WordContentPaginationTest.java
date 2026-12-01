package cn.bugstack.application.template.importer;

import com.aspose.words.*;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WordContentPaginationTest {
    @TempDir Path dir;

    @Test void stylingOneParagraphKeepsCachedResultsOfAlreadyBrokenSourcePageReferences() throws Exception {
        Document doc=new Document(); DocumentBuilder b=new DocumentBuilder(doc);
        b.writeln("Change this paragraph");
        b.insertField("PAGEREF MissingOriginalBookmark","23");
        var path=dir.resolve("missing-target.docx");
        doc.save(path.toString());
        var library=new cn.bugstack.application.template.FileWordContentTemplates(dir.resolve("library"));
        var record=library.importWord("missing-target.docx",".docx",Files.readAllBytes(path));
        String id=record.required("templateId").asText();
        var edit=JsonNodeFactory.instance.objectNode().put("revision",0).put("anchor","s0-b0");
        edit.putObject("style").put("sizePt",12);
        library.saveParagraphStyle(id,edit);
        var draft=JsonNodeFactory.instance.objectNode().put("sourceSha256",record.at("/source/sha256").asText());
        draft.putObject("edits");
        Document result=new Document(new java.io.ByteArrayInputStream(library.export(id,draft)));
        assertEquals("23",result.getRange().getFields().get(0).getResult());
    }

    @Test void countsParallelCellBreaksOnceAndKeepsTheNestedTableRange() throws Exception {
        String p = "<w:p><w:r><w:t>A</w:t></w:r></w:p>";
        String split = "<w:p><w:r><w:t>A</w:t><w:lastRenderedPageBreak/><w:t>B</w:t></w:r></w:p>";
        String nested = "<w:tbl><w:tr><w:tc>"+split+"</w:tc></w:tr></w:tbl>";
        var body = body(p+"<w:tbl><w:tr><w:tc>"+nested+"</w:tc><w:tc>"+split+"</w:tc></w:tr></w:tbl>"+p);
        var anchors = new java.util.IdentityHashMap<org.w3c.dom.Element,String>();
        var tables = body.getElementsByTagNameNS(body.getNamespaceURI(),"tbl");
        anchors.put((org.w3c.dom.Element)tables.item(0),"table");
        anchors.put((org.w3c.dom.Element)tables.item(1),"nested");
        anchors.put((org.w3c.dom.Element)body.getLastChild(),"end");
        var result = SavedWordPages.resolve(body,anchors,JsonNodeFactory.instance.objectNode(),2);
        for(String key : new String[]{"table","nested"}) {
            assertEquals(1,result.at("/byAnchor/"+key+"/startPage").asInt());
            assertEquals(2,result.at("/byAnchor/"+key+"/endPage").asInt());
        }
        assertEquals(2,result.at("/byAnchor/end/startPage").asInt());
    }

    @Test void doesNotInventASinglePageWhenSavedBreaksAreIncomplete() throws Exception {
        String p = "<w:p><w:r><w:t>A</w:t></w:r></w:p>";
        String br = "<w:p><w:r><w:lastRenderedPageBreak/><w:t>B</w:t></w:r></w:p>";
        var body = body(p+br+p+br+p);
        var anchors = new java.util.IdentityHashMap<org.w3c.dom.Element,String>();
        anchors.put((org.w3c.dom.Element)body.getChildNodes().item(2),"middle");
        var result = SavedWordPages.resolve(body,anchors,JsonNodeFactory.instance.objectNode(),4);
        assertEquals(4,result.path("pageCount").asInt());
        var middle=result.at("/byAnchor/middle");
        assertFalse(middle.has("startPage"));
        assertEquals(2,middle.path("earliestStartPage").asInt());
        assertEquals(3,middle.path("latestStartPage").asInt());
    }

    private static org.w3c.dom.Element body(String contents) throws Exception {
        String xml="<w:body xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'>"+contents+"</w:body>";
        return NativeWordReport.parser().parse(new java.io.ByteArrayInputStream(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getDocumentElement();
    }

    @Test void reconcilesAnExplicitAndSavedBreakAtTheSameTextBoundary() throws Exception {
        var body=body("<w:p><w:r><w:t>第一页</w:t><w:br w:type='page'/></w:r></w:p>"
                +"<w:p><w:r><w:lastRenderedPageBreak/><w:t>第二页</w:t></w:r></w:p>");
        var anchors=new java.util.IdentityHashMap<org.w3c.dom.Element,String>();
        anchors.put((org.w3c.dom.Element)body.getLastChild(),"second");
        var result=SavedWordPages.resolve(body,anchors,JsonNodeFactory.instance.objectNode(),2);
        assertEquals(2,result.at("/byAnchor/second/startPage").asInt());
        assertEquals(0,result.path("unlocatedBreakCount").asInt());
    }

    @Test void ignoresMissingOrIncompleteReferenceAndReusesCompleteReferenceForRenamedBytes() throws Exception {
        var library=new cn.bugstack.application.template.FileWordContentTemplates(dir.resolve("library"));
        byte[] bytes=Files.readAllBytes(original());
        var initial=library.importWord("原件.docx",".docx",bytes);
        String digest=initial.at("/source/sha256").asText();
        var reference=JsonNodeFactory.instance.objectNode().put("sourceSha256",digest)
                .put("pageCount",initial.at("/source/pagination/savedPageCount").asInt());
        var ranges=initial.at("/source/pagination/byAnchor");
        reference.set("byAnchor",ranges);
        Path file=Files.createDirectories(dir.resolve("library/.pagination-references")).resolve(digest+".json");
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.writeValue(file.toFile(),reference);
        assertNotEquals("VERIFIED_ORIGINAL_LAYOUT",library.importWord("改名.docx",".docx",bytes)
                .at("/source/pagination/method").asText());
        Path pdf=dir.resolve("reference.pdf");
        new Document(new java.io.ByteArrayInputStream(bytes)).save(pdf.toString(),SaveFormat.PDF);
        var hash=java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(pdf));
        String pdfDigest=String.format("%064x",new java.math.BigInteger(1,hash));
        Files.copy(pdf,file.resolveSibling(pdfDigest+".pdf"));
        reference.put("referenceSha256",pdfDigest).putObject("byAnchor");
        mapper.writeValue(file.toFile(),reference);
        assertNotEquals("VERIFIED_ORIGINAL_LAYOUT",library.importWord("改名.docx",".docx",bytes)
                .at("/source/pagination/method").asText());
        reference.set("byAnchor",ranges);
        mapper.writeValue(file.toFile(),reference);
        var renamed=library.importWord("改名.docx",".docx",bytes);
        assertEquals("VERIFIED_ORIGINAL_LAYOUT",renamed.at("/source/pagination/method").asText());
        assertEquals(ranges,renamed.at("/source/pagination/byAnchor"));
    }

    private Path original() throws Exception {
        Document doc=new Document();
        DocumentBuilder b=new DocumentBuilder(doc);
        b.insertTableOfContents("\\o \"1-3\" \\h"); b.writeln();
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("测试章节");
        b.getParagraphFormat().setStyleName("Normal");
        b.getParagraphFormat().setAlignment(ParagraphAlignment.JUSTIFY); b.writeln("保留原正文。");
        b.startTable(); b.insertCell(); b.write("原始单元格"); b.endRow(); b.endTable();
        doc.updateFields();
        for (Object p:doc.getChildNodes(NodeType.PARAGRAPH,true)) {
            Paragraph paragraph=(Paragraph)p;
            if (paragraph.getParagraphFormat().getStyleName().equalsIgnoreCase("TOC 1"))
                paragraph.getParagraphFormat().setAlignment(ParagraphAlignment.JUSTIFY);
        }
        Path file=dir.resolve("分页识别.docx"); doc.save(file.toString()); return file;
    }

    @Test void retriesOnlyTocResultAlignmentAndKeepsUploadedFormatting() throws Exception {
        Path file=original(); byte[] before=Files.readAllBytes(file);
        var record=JsonNodeFactory.instance.objectNode(); AtomicInteger calls=new AtomicInteger();
        WordContentReader.read(file,record,doc->{
            for(Object o:doc.getChildNodes(NodeType.PARAGRAPH,true)) {
                Paragraph p=(Paragraph)o;
                if (p.getText().contains("保留原正文")) assertEquals(ParagraphAlignment.JUSTIFY,p.getParagraphFormat().getAlignment());
                if(p.getParagraphFormat().getStyleName().equalsIgnoreCase("TOC 1")) {
                    if(calls.getAndIncrement()==0)throw new IllegalArgumentException("layout failed");
                    assertEquals(ParagraphAlignment.LEFT,p.getParagraphFormat().getAlignment());
                }
            }
            doc.updatePageLayout();
        });
        assertEquals(2,calls.get());
        assertEquals("TOC_COMPATIBLE_LAYOUT",record.at("/source/pagination/method").asText());
        var heading=record.at("/sections/0");
        assertEquals("测试章节",heading.path("title").asText());
        assertTrue(record.at("/source/pagination/byAnchor").has(heading.path("sourceAnchor").asText()));
        assertArrayEquals(before,Files.readAllBytes(file));
    }

    @Test void reportsUnavailablePageLocationsWithoutDiscardingContentOrStyleBindings() throws Exception {
        var record=JsonNodeFactory.instance.objectNode();
        WordContentReader.read(original(),record,doc->{throw new IllegalStateException("unavailable layout");});
        assertEquals("UNAVAILABLE",record.at("/source/pagination/method").asText());
        assertTrue(record.at("/source/pagination/byAnchor").isEmpty());
        assertEquals("测试章节",record.at("/sections/0/title").asText());
        assertTrue(record.at("/sections/0/blocks").toString().contains("原始单元格"));
        assertFalse(record.at("/format/bindings").isEmpty());
    }
}
