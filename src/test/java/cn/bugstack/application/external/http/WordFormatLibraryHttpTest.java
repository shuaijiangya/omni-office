package cn.bugstack.application.external.http;

import cn.bugstack.application.template.WordWorkspaceStores;
import cn.bugstack.application.template.WordWorkspaceStore;
import cn.bugstack.application.external.security.RequestIdentity;
import cn.bugstack.application.external.security.StaticApiKeyAuthenticator;
import cn.bugstack.application.external.ExternalDocumentToolApplication;
import cn.bugstack.application.template.FileWordContentTemplates;
import com.aspose.words.Document;
import com.aspose.words.DocumentBuilder;
import com.aspose.words.StyleType;
import com.aspose.words.SaveFormat;
import com.aspose.words.Table;
import com.aspose.words.TableStyle;
import java.io.ByteArrayOutputStream;
import java.awt.Color;
import com.aspose.words.LineSpacingRule;
import com.aspose.words.NodeType;
import com.aspose.words.Paragraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class WordFormatLibraryHttpTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();
    URI base;

    McpHttpServer start() {
        var config = new McpHttpServerConfig(new InetSocketAddress("127.0.0.1",0), root,
                Set.of(), 2000000, 500, 4, Duration.ofSeconds(30), Duration.ofMinutes(5));
        var auth = new StaticApiKeyAuthenticator(Map.of("alpha-test-key", identity("alpha"), "beta-test-key", identity("beta")));
        var server = new McpHttpServer(config, auth);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        return server;
    }
    RequestIdentity identity(String tenant) {
        return new RequestIdentity(tenant,"user",Set.of("templates:read","templates:write","generation:create","generation:read","artifacts:read"));
    }
    HttpResponse<byte[]> call(String method, String path, String key, JsonNode body) throws Exception {
        var req = HttpRequest.newBuilder(base.resolve(path));
        if (key != null) req.header("X-API-Key", key);
        req.header("Content-Type","application/json").method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()));
        return http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
    JsonNode result(String method,String path,String key,JsonNode body,int expected) throws Exception {
        var response=call(method,path,key,body);
        assertEquals(expected,response.statusCode(),new String(response.body()));
        return json.readTree(response.body());
    }

    @Test void supplementsOnlyOneMissingMethodCellAndRetainsItsEvidenceAfterRestart() throws Exception {
        String path;
        String url;
        byte[] originalVersion;
        var word=new Document(); var b=new DocumentBuilder(word);
        b.getParagraphFormat().setStyleIdentifier(com.aspose.words.StyleIdentifier.HEADING_1);
        b.writeln("类设计"); b.getParagraphFormat().clearFormatting();
        b.startTable();
        for(String[] row:new String[][]{{"方法","职责"},{"样例","处理样例"}}) {
            for(String cell:row) { b.insertCell(); b.write(cell); } b.endRow();
        }
        b.endTable();
        var bytes=new ByteArrayOutputStream(); word.save(bytes,SaveFormat.DOCX);
        try(var server=start()) {
            var upload=HttpRequest.newBuilder(base.resolve("/v1/word-content-templates/import?fileName=design.docx"))
                    .header("Content-Type",ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
            var record=json.readTree(http.send(upload,HttpResponse.BodyHandlers.ofByteArray()).body());
            var report=result("POST","/v1/word-reports",null,json.createObjectNode()
                    .put("name","资料核对").put("sourceId",record.required("templateId").asText()),201);
            path="/v1/word-reports/"+report.required("id").asText();
            url=path+"/material-review";
            var draft=(ObjectNode)report.required("draft");
            draft.put("materials","校验类包含检查和定位方法。");
            var tables=draft.withArray("tablePlans").addObject().put("mode","tables").put("templateRow",1)
                    .put("tableAnchor",record.at("/sections/0/blocks/0/sourceAnchor").asText()).putArray("tables");
            var methods=tables.addObject().put("title","校验类").putArray("rows");
            methods.addArray().add("检查").add("");
            methods.addArray().add("定位").add("保留人工说明");
            tables.addObject().put("title","标记类").putArray("rows");
            var save=json.createObjectNode().put("expectedRevision",0);
            save.set("draft",draft);
            var rules=((ObjectNode)draft.at("/tablePlans/0")).putObject("columnRequirements");
            rules.put("1","sometimes");
            result("PUT",path,null,save,422);
            rules.removeAll().put("2","required");
            result("PUT",path,null,save,422);
            rules.removeAll().put("1","required");
            result("PUT",path,null,save,200);
            var firstVersion=result("POST",path+"/versions",null,json.createObjectNode().put("expectedRevision",1),201);
            assertEquals(1,firstVersion.at("/versions/0/columnDefectCount").asInt(-1));
            assertTrue(java.util.stream.StreamSupport.stream(firstVersion.at("/versions/0/issues").spliterator(),false)
                    .anyMatch(i->"REQUIRED_COLUMN_MISSING".equals(i.path("code").asText()) && i.path("columnIndex").asInt()==1));
            originalVersion=call("GET",path+"/versions/1/document.docx",null,null).body();
            var before=result("GET",url,null,null,200);
            assertEquals(1,before.required("missingCount").asInt());
            assertEquals(1,before.required("defectCount").asInt());
            var missing=java.util.stream.StreamSupport.stream(before.required("items").spliterator(),false)
                    .filter(i->"missing".equals(i.path("status").asText())).findFirst().orElseThrow();
            assertEquals("职责",missing.path("label").asText());
            assertEquals(0,missing.path("rowIndex").asInt(-1));
            assertEquals(1,missing.path("columnIndex").asInt(-1));
            var fill=json.createObjectNode().put("targetId",missing.required("id").asText())
                    .put("expectedRevision",before.required("revision").asInt()).put("value","逐条检查必填信息")
                    .put("evidence","接口评审纪要第 2 项");
            result("GET",url,"alpha-test-key",null,404);
            var filled=result("POST",url,null,fill,200);
            assertEquals(0,filled.at("/review/missingCount").asInt(-1));
            assertEquals(0,filled.at("/review/defectCount").asInt(-1));
            assertEquals("逐条检查必填信息",filled.at("/report/draft/tablePlans/0/tables/0/rows/0/1").asText());
            assertEquals("保留人工说明",filled.at("/report/draft/tablePlans/0/tables/0/rows/1/1").asText());
            result("POST",url,null,fill,409);
            result("POST",url,null,fill.put("expectedRevision",3),422);
        }
        try(var server=start()) {
            var review=result("GET",url,null,null,200);
            assertTrue(java.util.stream.StreamSupport.stream(review.required("items").spliterator(),false).anyMatch(i->
                    "manual".equals(i.path("status").asText()) && "逐条检查必填信息".equals(i.path("value").asText())
                            && i.path("evidence").toString().contains("接口评审纪要第 2 项")));
            var afterPublish=result("POST",path+"/versions",null,json.createObjectNode().put("expectedRevision",3),201);
            assertEquals(1,afterPublish.at("/versions/0/columnDefectCount").asInt(-1));
            assertEquals(0,afterPublish.at("/versions/1/columnDefectCount").asInt(-1));
            var out=call("GET",path+"/versions/2/document.docx",null,null);
            assertEquals(200,out.statusCode());
            assertArrayEquals(originalVersion,call("GET",path+"/versions/1/document.docx",null,null).body());
            var before=zipParts(originalVersion);
            var after=zipParts(out.body());
            assertEquals(before.keySet(),after.keySet());
            for(String part:before.keySet()) if(!"word/document.xml".equals(part))
                assertArrayEquals(before.get(part),after.get(part),part);
            var actual=new Document(new ByteArrayInputStream(out.body()));
            var t=(Table)actual.getChildNodes(NodeType.TABLE,true).get(0);
            assertTrue(t.getRows().get(1).getCells().get(1).getText().contains("逐条检查必填信息"));
            assertTrue(t.getRows().get(2).getCells().get(1).getText().contains("保留人工说明"));
        }
    }

    private Document sampleReport(String id, String key, JsonNode draft) throws Exception {
        var response = call("POST", "/v1/word-style-templates/"+id+"/export", key, draft);
        assertEquals(200, response.statusCode(), () -> new String(response.body()));
        assertEquals(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, response.headers().firstValue("Content-Type").orElse(""));
        assertTrue(response.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment"));
        return new Document(new ByteArrayInputStream(response.body()));
    }

    @Test void correctsAnInvalidModelPositionBeforeExportingTheWholeDraft() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var library = new FileWordContentTemplates(root, request -> {
            assertEquals(attempts.incrementAndGet(), request.getAttempt());
            String id = request.getContext().required("bindings").fieldNames().next();
            var result = json.createObjectNode().put("note", "");
            var change = result.putArray("changes").addObject().put("text", "需求归档验收报告");
            if (request.getAttempt() == 1) {
                change.put("id", "unknown-position");
            } else {
                assertFalse(request.getValidationFeedback().isEmpty());
                change.put("id", id);
            }
            return result.toString();
        });
        try (var sample = getClass().getResourceAsStream("/word-content/login-requirements.docx")) {
            var template = library.importWord("sample.docx", ".docx", sample.readAllBytes());
            String id = template.required("templateId").asText();
            var draft = library.draft(id, json.createObjectNode().put("prompt", "修改报告标题"));
            assertEquals(2, attempts.get());
            assertEquals(1, draft.required("edits").size());
            var doc = new Document(new ByteArrayInputStream(library.export(id, draft)));
            assertTrue(doc.getText().contains("需求归档验收报告"));
        }
    }

    @Test void rewritesOnlyTheNamedSectionUsingWholeParagraphsAndRejectsUnchangedDrafts() throws Exception {
        var doc = new Document();
        var builder = new DocumentBuilder(doc);
        builder.getParagraphFormat().setStyleName("Heading 1"); builder.writeln("（五）校园生活");
        builder.getParagraphFormat().setStyleName("Normal"); builder.write("教师观察");
        builder.getFont().setBold(true); builder.writeln("课间互动。"); builder.getFont().setBold(false);
        builder.getParagraphFormat().setStyleName("Heading 1"); builder.writeln("家庭教育");
        builder.getParagraphFormat().setStyleName("Normal"); builder.write("家校沟通。");
        var bytes = new ByteArrayOutputStream(); doc.save(bytes,SaveFormat.DOCX);
        var library = new FileWordContentTemplates(root, request -> {
            var positions = request.getContext().required("bindings");
            assertEquals(1,positions.size());
            var entry = positions.fields().next();
            assertEquals("教师观察课间互动。",entry.getValue().required("text").asText());
            var response = json.createObjectNode().put("note","");
            response.putArray("changes").addObject().put("id",entry.getKey()).put("text",entry.getValue().get("text").asText());
            return response.toString();
        });
        var record = library.importWord("章节.docx",".docx",bytes.toByteArray());
        var id = record.get("templateId").asText();
        assertThrows(IllegalStateException.class, () -> library.draft(id,json.createObjectNode().put("prompt","修改校园生活的内容")));
        var anchor = record.at("/sections/0/blocks/0/sourceAnchor").asText();
        var edit = json.createObjectNode().put("sourceSha256",record.at("/source/sha256").asText());
        edit.putObject("paragraphEdits").put(anchor,"教师观察学生的课间互动。");
        var output = new Document(new ByteArrayInputStream(library.export(id,edit)));
        assertTrue(output.getText().contains("教师观察学生的课间互动。"));
        assertTrue(output.getText().contains("家校沟通。"));
    }

    @Test void savesTocAndLiveTableReferencesBeforeTheReaderOpensWord() throws Exception {
        Document source=new Document(); DocumentBuilder b=new DocumentBuilder(source);
        b.insertTableOfContents("\\o \"1-3\" \\h"); b.writeln();
        b.insertTableOfContents("\\c \"表\" \\h"); b.writeln();
        b.insertBreak(com.aspose.words.BreakType.PAGE_BREAK);
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("调查结果");
        b.getParagraphFormat().setStyleName("Normal"); b.writeln("这里记录调查结果。");
        b.startBookmark("SurveyTable"); b.write("表 "); b.insertField("SEQ 表 \\* ARABIC","1"); b.endBookmark("SurveyTable"); b.writeln(" 班级统计");
        b.startTable(); b.insertCell(); b.write("人数"); b.endRow(); b.endTable(); b.writeln();
        b.write("明细见"); b.insertField("REF SurveyTable \\h","表 1"); b.writeln();
        b.getParagraphFormat().setStyleName("Heading 1"); b.write("参考文献");
        source.updateFields(); source.updatePageLayout();
        for(var f:source.getRange().getFields()) if(f instanceof com.aspose.words.FieldRef) f.setResult("旧表号");
        var buffer=new ByteArrayOutputStream(); source.save(buffer,SaveFormat.DOCX);
        var library=new FileWordContentTemplates(root);
        var record=library.importWord("调查.docx",".docx",buffer.toByteArray());
        var req=json.createObjectNode().put("sourceSha256",record.at("/source/sha256").asText());
        req.putArray("addedChapters").addObject().put("afterSection",record.at("/sections/0/sourceAnchor").asText())
                .put("title","实践建议").putArray("paragraphs").add("进行下一轮观察。");
        Document result=new Document(new ByteArrayInputStream(library.export(record.get("templateId").asText(),req)));
        var fields=result.getRange().getFields();
        var toc=(com.aspose.words.FieldToc)java.util.stream.StreamSupport.stream(fields.spliterator(),false)
                .filter(f->f instanceof com.aspose.words.FieldToc).findFirst().orElseThrow();
        assertTrue(toc.getResult().contains("实践建议"));
        assertTrue(toc.getResult().indexOf("实践建议")<toc.getResult().indexOf("参考文献"));
        assertFalse(toc.isDirty());
        assertEquals(1,result.getChildNodes(NodeType.TABLE,true).getCount());
        boolean seq=false,ref=false,captionIndex=false;
        for (var f:fields) {
            if(f instanceof com.aspose.words.FieldToc && "表".equals(((com.aspose.words.FieldToc)f).getTableOfFiguresLabel()))
                captionIndex=f.getResult().contains("班级统计");
            if (f instanceof com.aspose.words.FieldSeq) seq="1".equals(f.getResult());
            if (f instanceof com.aspose.words.FieldRef) {
                var name=((com.aspose.words.FieldRef)f).getBookmarkName();
                ref=result.getRange().getBookmarks().get(name)!=null && "表 1".equals(f.getResult());
            }
        }
        assertTrue(seq && ref && captionIndex);
    }

    @Test void exportsGeneratedSectionReplacementAndNewSiblingChapterInOneDraft() throws Exception {
        var doc = new Document(); var b = new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("教学观察");
        b.getParagraphFormat().setStyleName("Body Text"); b.getFont().setSize(12);
        b.writeln("原第一段"); b.writeln("原第二段"); b.writeln("原第三段");
        b.getParagraphFormat().setStyleName("Heading 2"); b.writeln("子节");
        b.getParagraphFormat().setStyleName("Body Text"); b.writeln("子节下文");
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("参考资料");
        var bytes = new ByteArrayOutputStream(); doc.save(bytes,SaveFormat.DOCX);
        var library = new FileWordContentTemplates(root, req -> {
            var ctx=req.getContext(); String group=ctx.required("sectionTextGroups").fieldNames().next();
            var response=json.createObjectNode().put("note",""); response.putArray("changes");
            var lines=response.putArray("replacements").addObject().put("group",group).putArray("lines");
            lines.addObject().put("anchor",group).put("text","改写原第一段");
            if (req.getAttempt()>1) lines.addObject().put("text","压缩后的第二段");
            response.putArray("addedChapters").addObject().put("afterSection",ctx.at("/sections/0/anchor").asText())
                    .put("title","教学反思").putArray("paragraphs").add("反思第一段").add("反思第二段");
            return response.toString();
        });
        var record=library.importWord("章节生成.docx",".docx",bytes.toByteArray());
        String id=record.get("templateId").asText();
        var draft=library.draft(id,json.createObjectNode().put("prompt","将教学观察正文压缩成两段，同时在教学观察后新增同级章节教学反思。"));
        var result=new Document(new ByteArrayInputStream(library.export(id,draft)));
        var ps=result.getFirstSection().getBody().getParagraphs();
        var texts=java.util.stream.IntStream.range(0,ps.getCount()).mapToObj(i->ps.get(i).getText().strip())
                .collect(java.util.stream.Collectors.toList());
        assertEquals(java.util.List.of("教学观察","改写原第一段","压缩后的第二段","子节","子节下文","教学反思","反思第一段","反思第二段","参考资料",""),texts);
        assertEquals(ps.get(0).getParagraphFormat().getStyleName(),ps.get(5).getParagraphFormat().getStyleName());
        assertEquals(ps.get(1).getParagraphFormat().getStyleName(),ps.get(6).getParagraphFormat().getStyleName());
    }

    @Test void editsAWholeSectionWithRealParagraphsAndDonorFormatting() throws Exception {
        var doc = new Document();
        var b = new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("班级活动");
        b.getParagraphFormat().setStyleName("Normal"); b.getParagraphFormat().setSpaceAfter(15);
        b.getFont().setSize(14); b.writeln("第一段"); b.writeln("第二段");
        b.getFont().setSize(12); b.getParagraphFormat().setSpaceAfter(8); b.writeln("第三段");
        b.getParagraphFormat().setStyleName("Heading 1"); b.writeln("下节");
        b.getParagraphFormat().setStyleName("Normal"); b.write("保留正文");
        var bytes = new ByteArrayOutputStream(); doc.save(bytes,SaveFormat.DOCX);
        var library = new FileWordContentTemplates(root);
        var record = library.importWord("整节.docx",".docx",bytes.toByteArray());
        var section = record.at("/sections/0");
        String first = section.at("/blocks/0/sourceAnchor").asText();
        String third = section.at("/blocks/2/sourceAnchor").asText();
        var request = json.createObjectNode().put("sourceSha256",record.at("/source/sha256").asText());
        request.putObject("paragraphEdits");
        var lines = request.putObject("sectionEdits").putArray(first);
        lines.addObject().put("text","新增首段");
        lines.addObject().put("anchor",first).put("text","改写第一段");
        lines.addObject().put("text","新增中段");
        lines.addObject().put("anchor",third).put("text","第三段");
        lines.addObject().put("text","新增末段");
        String id=record.get("templateId").asText();
        var out = new Document(new ByteArrayInputStream(library.export(id,request)));
        var ps = out.getFirstSection().getBody().getParagraphs();
        assertEquals(java.util.List.of("班级活动","新增首段","改写第一段","新增中段","第三段","新增末段","下节","保留正文"),
                java.util.stream.IntStream.range(0,ps.getCount()).mapToObj(i -> ps.get(i).getText().strip()).collect(java.util.stream.Collectors.toList()));
        assertEquals(14,ps.get(1).getRuns().get(0).getFont().getSize());
        assertEquals(15,ps.get(3).getParagraphFormat().getSpaceAfter());
        assertEquals(12,ps.get(5).getRuns().get(0).getFont().getSize());
        assertEquals(8,ps.get(5).getParagraphFormat().getSpaceAfter());
        lines.removeAll();
        var empty = new Document(new ByteArrayInputStream(library.export(id,request)));
        assertEquals(3,empty.getFirstSection().getBody().getParagraphs().getCount());
        lines.addObject().put("anchor",record.at("/sections/1/blocks/0/sourceAnchor").asText()).put("text","越界");
        assertThrows(IllegalArgumentException.class,()->library.export(id,request));
    }

    @Test void readsRecognizedHeadingAndMixedCellFormattingFromTheImportedWord() throws Exception {
        // The fixture defines Heading1 as 16pt Arial bold and Normal as 12pt Times New Roman.
        // A paragraph-mark override and two runs with different local properties exercise each layer.
        Map<String,byte[]> parts;
        try (var original = getClass().getResourceAsStream("/word-content/paginated-table.docx")) {
            parts = zipParts(original.readAllBytes());
        }
        String document = "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:body>"
                + "<w:p><w:pPr><w:pStyle w:val='Heading1'/><w:rPr><w:b w:val='0'/></w:rPr></w:pPr>"
                + "<w:r><w:t>模块类设计</w:t></w:r></w:p>"
                + "<w:tbl><w:tblPr><w:tblStyle w:val='TableNormal'/></w:tblPr><w:tblGrid>"
                + "<w:gridCol w:w='2400'/><w:gridCol w:w='2400'/></w:tblGrid><w:tr>"
                + "<w:tc><w:p><w:r><w:t>方法</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>功能</w:t></w:r><w:r><w:rPr>"
                + "<w:rFonts w:ascii='Courier New' w:eastAsia='楷体'/><w:b/><w:color w:val='993366'/>"
                + "<w:sz w:val='27'/></w:rPr><w:t>说明</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
                + "<w:sectPr/></w:body></w:document>";
        parts.put("word/document.xml", document.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var bytes = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(part.getKey()));
                zip.write(part.getValue());
                zip.closeEntry();
            }
        }
        String api = "/v1/word-content-templates";
        try (var server = start()) {
            var upload = HttpRequest.newBuilder(base.resolve(api + "/import?fileName=recognized.docx"))
                    .header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
            var response = http.send(upload, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(201, response.statusCode(), () -> new String(response.body()));
            String id = json.readTree(response.body()).required("templateId").asText();
            String endpoint = api + "/" + id + "/recognized-styles";
            String query = endpoint + "?anchor=s0-b0&table=s0-b1&row=0&column=1";
            JsonNode recognized = result("GET", query, null, null, 200);
            assertEquals(id, recognized.required("documentId").asText());
            assertEquals(1, recognized.required("recognitionNo").asInt());
            assertEquals(1, recognized.required("paragraphs").size());
            JsonNode heading = recognized.at("/paragraphs/0");
            assertEquals("模块类设计", heading.required("plain_text").asText());
            assertEquals("Heading1", heading.required("named_style_id").asText());
            assertEquals("explicit", heading.required("style_origin").asText());
            assertEquals("Arial", heading.required("font_latin").asText());
            assertEquals(16, heading.required("size_pt").asDouble());
            assertEquals(0, heading.required("bold").asInt(-1));
            assertEquals(2, recognized.required("cellText").size());
            JsonNode plain = recognized.at("/cellText/0"), local = recognized.at("/cellText/1");
            assertEquals("TableNormal", plain.required("table_style_id").asText());
            assertEquals("功能", plain.required("text_value").asText());
            assertEquals("Times New Roman", plain.required("font_latin").asText());
            assertEquals(12, plain.required("size_pt").asDouble());
            assertEquals("说明", local.required("text_value").asText());
            assertEquals("Courier New", local.required("font_latin").asText());
            assertEquals("楷体", local.required("font_east_asia").asText());
            assertEquals(13.5, local.required("size_pt").asDouble());
            assertEquals(1, local.required("bold").asInt(-1));

            String dbUrl = "jdbc:sqlite:" + root.resolve("tenants/public/word-workspace.sqlite");
            try (var db = java.sql.DriverManager.getConnection(dbUrl);
                 var stmt = db.prepareStatement("SELECT d.format_kind,d.font_east_asia,d.bold,d.color,d.size_pt "
                         + "FROM wc_node n JOIN wc_format d ON d.revision_id=n.revision_id AND d.format_id=n.direct_format_id "
                         + "WHERE n.revision_id=? AND n.node_id=?")) {
                stmt.setLong(1, recognized.required("revisionId").asLong());
                stmt.setLong(2, local.required("run_id").asLong());
                try (var row = stmt.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals("direct", row.getString(1));
                    assertEquals("楷体", row.getString(2));
                    assertEquals(1, row.getInt(3));
                    assertEquals("#993366", row.getString(4));
                    assertEquals(13.5, row.getDouble(5));
                    assertFalse(row.next());
                }
            }
            assertEquals("INVALID_STYLE_QUERY", result("GET", query.replace("row=0", "row=-1"), null, null, 400).required("code").asText());
            assertEquals(400, call("GET", query.replace("column=1", "column=-1"), null, null).statusCode());
            var noParagraph = result("GET", query.replace("anchor=s0-b0", "anchor=s0-b80"), null, null, 200);
            assertTrue(noParagraph.required("paragraphs").isEmpty());
            assertEquals(recognized.required("cellText"), noParagraph.required("cellText"));
            var noCell = result("GET", query.replace("row=0", "row=80"), null, null, 200);
            assertEquals(recognized.required("paragraphs"), noCell.required("paragraphs"));
            assertTrue(noCell.required("cellText").isEmpty());
            assertEquals(404, call("GET", query, "beta-test-key", null).statusCode());
        }
    }

    @Test void editsOnlyTheClickedCellsOwnParagraphsAndPreservesOtherOverrides() throws Exception {
        var word=new Document();
        var b=new DocumentBuilder(word);
        b.writeln("模块类设计");
        b.startTable();
        b.insertCell();b.write("方法");
        b.insertCell();b.getFont().setSize(11);b.writeln("功能");
        b.getFont().setBold(true);b.write("第二段");b.endRow();b.endTable();
        var bytes=new ByteArrayOutputStream();
        word.save(bytes,SaveFormat.DOCX);
        try (var server=start()) {
            String api="/v1/word-content-templates";
            var upload=HttpRequest.newBuilder(base.resolve(api+"/import?fileName=cell.docx"))
                    .header("Content-Type",ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
            var source=json.readTree(http.send(upload,HttpResponse.BodyHandlers.ofByteArray()).body());
            String path=api+"/"+source.required("templateId").asText(),get=path+"/recognized-styles";
            String cell=get+"?table=s0-b1&row=0&column=1";
            String p0="s0-b1-r0c1-b0",p1="s0-b1-r0c1-b1";
            assertEquals("功能",result("GET",get+"?anchor="+p0,null,null,200).at("/runs/0/text_value").asText());
            var para=json.createObjectNode().put("anchor",p0).put("revision",0);
            para.putObject("patch").put("color","#AA2244");
            result("PUT",path+"/paragraph-style",null,para,200);
            var both=json.createObjectNode().put("table","s0-b1").put("row",0).put("column",1).put("revision",1);
            both.putObject("patch").put("sizePt",12);
            var state=result("PUT",path+"/paragraph-style",null,both,200);
            assertEquals(2,state.at("/byAnchor").size());
            assertEquals("#AA2244",state.at("/byAnchor/"+p0+"/color").asText());
            assertFalse(state.at("/byAnchor/"+p1).has("color"));
            var rows=result("GET",cell,null,null,200);
            assertEquals(2,rows.required("styleRevision").asInt());
            assertEquals(12,rows.at("/cellText/0/size_pt").asDouble());
            assertEquals(p1,rows.at("/cellText/1/paragraph_anchor").asText());
            assertEquals(1,rows.at("/cellText/1/bold").asInt());
            result("PUT",path+"/paragraph-style",null,both,409);
            var draft=json.createObjectNode().put("sourceSha256",source.at("/source/sha256").asText());
            draft.putObject("edits");
            var exported=call("POST",path+"/export",null,draft);
            assertEquals(200,exported.statusCode());
            var saved=new Document(new ByteArrayInputStream(exported.body()));
            var table=saved.getFirstSection().getBody().getTables().get(0);
            var selected=table.getFirstRow().getCells().get(1);
            assertEquals(12,selected.getFirstParagraph().getRuns().get(0).getFont().getSize());
            assertEquals(new java.awt.Color(0xAA2244),selected.getFirstParagraph().getRuns().get(0).getFont().getColor());
            assertEquals(12,selected.getLastParagraph().getRuns().get(0).getFont().getSize());
            assertTrue(selected.getLastParagraph().getRuns().get(0).getFont().getBold());
            assertEquals(word.getFirstSection().getBody().getTables().get(0).getFirstRow().getFirstCell().getFirstParagraph()
                    .getRuns().get(0).getFont().getSize(),table.getFirstRow().getFirstCell().getFirstParagraph().getRuns().get(0).getFont().getSize());
            both.put("revision",2);both.putObject("patch").putNull("sizePt");
            var removed=result("PUT",path+"/paragraph-style",null,both,200);
            assertEquals(1,removed.required("byAnchor").size());
            assertEquals(11,result("GET",cell,null,null,200).at("/cellText/0/size_pt").asDouble());
            both.remove("patch");both.put("reset",true).put("revision",3);
            assertTrue(result("PUT",path+"/paragraph-style",null,both,200).required("byAnchor").isEmpty());
            assertArrayEquals(bytes.toByteArray(),call("POST",path+"/export",null,draft).body());
            assertEquals(400,call("GET",get+"?row=0",null,null).statusCode());
            assertEquals(400,call("GET",get+"?table=s0-b1&row=0",null,null).statusCode());
        }
    }

    @Test void previewsPhysicalPagesAndPersistsOnlyTheSelectedParagraphStyle() throws Exception {
        String api="/v1/word-content-templates";
        byte[] source=getClass().getResourceAsStream("/word-content/paginated-table.docx").readAllBytes();
        String path,anchor;
        JsonNode record;
        try (var server=start()) {
            var upload=HttpRequest.newBuilder(base.resolve(api+"/import?fileName=pages.docx"))
                    .header("Content-Type",ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(source)).build();
            record=json.readTree(http.send(upload,HttpResponse.BodyHandlers.ofByteArray()).body());
            path=api+"/"+record.required("templateId").asText();
            var preview=result("GET",path+"/preview",null,null,200);
            assertTrue(preview.path("pageCount").asInt()>=3);
            anchor=record.at("/sections/0/sourceAnchor").asText();
            assertTrue(preview.path("byAnchor").path(anchor).path("startPage").asInt()>0);
            var pdf=call("GET",path+"/preview.pdf?revision=0",null,null);
            assertEquals(200,pdf.statusCode());
            assertEquals("%PDF-",new String(pdf.body(),0,5,java.nio.charset.StandardCharsets.US_ASCII));
            var save=json.createObjectNode().put("revision",0).put("anchor",anchor);
            var style=save.putObject("style").put("sizePt",22).put("alignment","right").put("bold",true)
                    .put("leftIndentChars",2).put("rightIndentChars",1).put("keepNext",true);
            style.putObject("specialIndent").put("mode","hanging").put("chars",1.5);
            style.putObject("lineSpacing").put("rule","exact").put("value",24);
            assertEquals(1,result("PUT",path+"/paragraph-style",null,save,200).path("revision").asInt());
            result("PUT",path+"/paragraph-style",null,save,409);
            save.put("revision",1).with("style").put("sizePt",-1);
            result("PUT",path+"/paragraph-style",null,save,400);
        }
        try (var server=start()) {
            var restored=result("GET",path,null,null,200).path("paragraphStyles");
            assertEquals(22,restored.path("byAnchor").path(anchor).path("sizePt").asInt());
            assertEquals(1,result("GET",path+"/preview",null,null,200).path("revision").asInt());
            assertEquals(409,call("GET",path+"/preview.pdf?revision=0",null,null).statusCode());
            assertArrayEquals(source,call("GET",path+"/source",null,null).body());
            var draft=json.createObjectNode().put("sourceSha256",record.at("/source/sha256").asText());
            draft.putObject("edits");
            var export=call("POST",path+"/export",null,draft);
            assertEquals(200,export.statusCode());
            Document before=new Document(new ByteArrayInputStream(source)), after=new Document(new ByteArrayInputStream(export.body()));
            var original=before.getChildNodes(com.aspose.words.NodeType.PARAGRAPH,true);
            var changed=after.getChildNodes(com.aspose.words.NodeType.PARAGRAPH,true);
            int targets=0;
            for(int i=0;i<original.getCount();i++){
                var a=(com.aspose.words.Paragraph)original.get(i); var b=(com.aspose.words.Paragraph)changed.get(i);
                if(a.getRuns().getCount()==0)continue;
                if(a.getText().strip().equals(record.at("/sections/0/title").asText())){
                    targets++;
                    assertEquals(22,b.getRuns().get(0).getFont().getSize());
                    assertEquals(com.aspose.words.ParagraphAlignment.RIGHT,b.getParagraphFormat().getAlignment());
                    assertEquals(2,b.getParagraphFormat().getCharacterUnitLeftIndent());
                    assertEquals(1,b.getParagraphFormat().getCharacterUnitRightIndent());
                    assertEquals(-1.5,b.getParagraphFormat().getCharacterUnitFirstLineIndent());
                    assertEquals(com.aspose.words.LineSpacingRule.EXACTLY,b.getParagraphFormat().getLineSpacingRule());
                    assertEquals(24,b.getParagraphFormat().getLineSpacing());
                    assertTrue(b.getParagraphFormat().getKeepWithNext());
                } else assertEquals(a.getRuns().get(0).getFont().getSize(),b.getRuns().get(0).getFont().getSize());
            }
            assertEquals(1,targets);
            var reset=json.createObjectNode().put("revision",1).put("anchor",anchor);
            reset.putObject("style");
            assertTrue(result("PUT",path+"/paragraph-style",null,reset,200).path("byAnchor").isEmpty());
            assertArrayEquals(source,call("POST",path+"/export",null,draft).body());
        }
    }

    @Test void deletesOnlyTheSelectedContentRecordAndItsFilesAcrossRestart() throws Exception {
        String api="/v1/word-content-templates";
        String removed, kept;
        byte[] bytes;
        try(var sample=getClass().getResourceAsStream("/word-content/paginated-table.docx")) {
            bytes=sample.readAllBytes();
        }
        try(var server=start()) {
            var upload=HttpRequest.newBuilder(base.resolve(api+"/import?fileName=sample.docx"))
                    .header("Content-Type",ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            removed=json.readTree(http.send(upload,HttpResponse.BodyHandlers.ofByteArray()).body()).required("templateId").asText();
            kept=json.readTree(http.send(upload,HttpResponse.BodyHandlers.ofByteArray()).body()).required("templateId").asText();
            String path=api+"/"+removed;
            result("GET",path+"/preview",null,null,200);
            Path libraryDir=root.resolve("tenants/public/word-content-templates");
            assertTrue(java.nio.file.Files.isRegularFile(libraryDir.resolve(removed).resolve("preview.pdf")));
            var foreign=HttpRequest.newBuilder(base.resolve(path)).header("Origin","http://192.0.2.17:5175").DELETE();
            var deleted=http.send(foreign.build(),HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(204,deleted.statusCode());
            assertEquals("*",deleted.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            assertEquals(0,deleted.body().length);
            try(var dirs=java.nio.file.Files.list(libraryDir)) {
                assertEquals(java.util.List.of(kept),dirs.map(d->d.getFileName().toString()).collect(java.util.stream.Collectors.toList()));
            }
            assertEquals(404,call("DELETE",path,null,null).statusCode());
        }
        try(var server=start()) {
            assertEquals(java.util.List.of(kept),result("GET",api,null,null,200).findValuesAsText("templateId"));
            assertArrayEquals(bytes,call("GET",api+"/"+kept+"/source",null,null).body());
            for(String suffix:java.util.List.of("","/source","/preview","/preview.pdf?revision=0"))
                assertEquals(404,call("GET",api+"/"+removed+suffix,null,null).statusCode());
            assertEquals(204,call("DELETE",api+"/"+kept,null,null).statusCode());
            assertTrue(result("GET",api,null,null,200).required("templates").isEmpty());
        }
    }

    @Test void storesAndReopensOrderedWordContentWithMergedCells() throws Exception {
        byte[] bytes;
        try (var sample = getClass().getResourceAsStream("/word-content/login-requirements.docx")) {
            bytes = sample.readAllBytes();
        }
        String route = "/v1/word-content-templates";
        JsonNode imported;
        try (var server = start()) {
            var request = HttpRequest.newBuilder(base.resolve(route + "/import?fileName=sample.docx"))
                    .header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(201, response.statusCode(), () -> new String(response.body()));
            imported = json.readTree(response.body());
            assertEquals("WORD_IMPORT", imported.at("/source/type").asText());
            assertEquals("sample.docx", imported.at("/source/fileName").asText());
            assertEquals("登录需求与验收记录", imported.at("/frontMatter/0/text").asText());
            assertEquals(java.util.List.of("功能需求","用户登录","验证记录","用户登录"),
                    imported.path("sections").findValuesAsText("title"));
            assertEquals(2, imported.at("/sections/1/level").asInt());
            assertNotEquals(imported.at("/sections/1/id"), imported.at("/sections/3/id"));
            JsonNode blocks = imported.at("/sections/1/blocks");
            assertEquals(java.util.List.of("paragraph","table","paragraph"), blocks.findValuesAsText("type"));
            assertTrue(blocks.at("/2/text").asText().startsWith("表后说明"));
            JsonNode rows = blocks.at("/1/rows");
            assertEquals(3, rows.at("/0/cells").size());
            assertEquals("header", rows.at("/0/role").asText());
            assertEquals(2, rows.at("/0/cells/0/colSpan").asInt());
            assertEquals("账号校验", rows.at("/1/cells/0/text").asText());
            assertEquals(2, rows.at("/1/cells/0/rowSpan").asInt());
            assertEquals(2, rows.at("/1/cells/0/colSpan").asInt());
            assertEquals(2, rows.at("/2/cells").size());
            assertEquals(2, rows.at("/2/cells/0/columnIndex").asInt());
            assertEquals(2, imported.at("/sections/3/blocks/0/rows/0/cells/0/rowSpan").asInt());
            assertEquals(1, rows.findValuesAsText("text").stream().filter("账号校验"::equals).count());
        }
        try (var server = start()) {
            String id = imported.required("templateId").asText();
            assertEquals(id, result("GET",route,null,null,200).at("/templates/0/templateId").asText());
            assertEquals(imported, result("GET",route+"/"+id,null,null,200));
            assertArrayEquals(bytes, call("GET",route+"/"+id+"/source",null,null).body());
            assertEquals(404, call("GET",route+"/"+id,"beta-test-key",null).statusCode());
            var invalid = HttpRequest.newBuilder(base.resolve(route+"/import?fileName=broken.docx"))
                    .header("Content-Type",ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1})).build();
            assertEquals(422,http.send(invalid,HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(1,result("GET",route,null,null,200).path("templates").size());
        }
    }

    @Test void generatesFromTheRecognizedOriginalWithAllWordFormatting() throws Exception {
        byte[] source;
        try (var input = getClass().getResourceAsStream("/word-content/rich-template.docx")) {
            source = input.readAllBytes();
        }
        try (var server = start()) {
            String library = "/v1/word-content-templates";
            var request = HttpRequest.newBuilder(base.resolve(library + "/import?fileName=rich.docx"))
                    .header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(source)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(201, response.statusCode());
            var record = json.readTree(response.body());
            var format = record.path("format");
            assertTrue(format.path("rules").isObject(), "same upload must identify Word styles");
            var nativeFormat = format.required("native");
            var story = nativeFormat.required("stories").required("word/document.xml");
            assertEquals(2,story.required("sections").size());
            assertTrue(nativeFormat.required("parts").has("word/fonts/fixture.odttf"));
            assertTrue(nativeFormat.required("resources").has("word/theme/theme1.xml"));
            assertTrue(nativeFormat.required("resources").has("word/numbering.xml"));
            assertTrue(nativeFormat.required("stories").has("word/header1.xml"));
            var section = record.required("sections").get(0);
            assertEquals("Heading1", story.required("nodes").required(section.required("styleRef").asText()).path("styleId").asText());
            var table = section.required("blocks").findParents("columnCount").get(0);
            var cell = table.required("rows").get(2).required("cells").get(1);
            var tc = story.required("nodes").required(cell.required("styleRef").asText());
            assertTrue(nativeFormat.required("definitions").required(tc.required("tcPr").asText())
                    .findValuesAsText("tag").contains("w:shd"));
            for (JsonNode slot : format.required("bindings")) {
                assertNotEquals("字段结果", slot.path("text").asText());
                if (!slot.path("text").asText().equals("旧项目名称")) continue;
                var run = story.required("nodes").required(slot.required("styleRef").asText());
                assertTrue(nativeFormat.required("namedStyles").has(run.required("styleId").asText()));
                var pr = nativeFormat.required("definitions").required(run.required("rPr").asText());
                assertTrue(pr.findValuesAsText("tag").containsAll(java.util.List.of("w:sz","w:i","w:rStyle")));
                assertTrue(pr.findValuesAsText("w:val").contains("34"));
            }
            var styleRequest = HttpRequest.newBuilder(base.resolve("/v1/word-style-templates/import?name=rich"))
                    .header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(source)).build();
            var style = json.readTree(http.send(styleRequest, HttpResponse.BodyHandlers.ofByteArray()).body());
            assertEquals(style.required("rules"), format.required("rules"));
            assertEquals(style.required("regions"), format.required("regions"));
            String url = library + "/" + record.path("templateId").asText();
            ObjectNode plan = json.createObjectNode().put("sourceSha256", record.at("/source/sha256").asText());
            ObjectNode edits = plan.putObject("edits");
            var original = call("POST", url+"/export", null, plan);
            assertEquals(200, original.statusCode());
            assertArrayEquals(source, original.body());
            format.required("bindings").fields().forEachRemaining(entry -> {
                String value = entry.getValue().path("text").asText();
                if (value.equals("旧项目名称")) edits.put(entry.getKey(), "设备巡检项目");
                if (value.equals("原说明")) edits.put(entry.getKey(), "巡检任务说明");
            });
            assertEquals(2, edits.size());
            var exported = call("POST", url+"/export", null, plan);
            assertEquals(200, exported.statusCode());
            var before = zipParts(source);
            var after = zipParts(exported.body());
            assertEquals(before.keySet(), after.keySet());
            for (String key : before.keySet()) {
                if (!key.equals("word/document.xml")) assertArrayEquals(before.get(key), after.get(key), key);
            }
            var parser = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            parser.setNamespaceAware(true);
            var builder = parser.newDocumentBuilder();
            var expected = builder.parse(new ByteArrayInputStream(before.get("word/document.xml")));
            var texts = expected.getElementsByTagNameNS(
                    "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "t");
            for (int i = 0; i < texts.getLength(); i++) {
                var node = texts.item(i);
                if (node.getTextContent().equals("旧项目名称")) node.setTextContent("设备巡检项目");
                if (node.getTextContent().equals("原说明")) node.setTextContent("巡检任务说明");
            }
            assertTrue(expected.getDocumentElement().isEqualNode(builder.parse(
                    new ByteArrayInputStream(after.get("word/document.xml"))).getDocumentElement()));
            assertArrayEquals(source, call("GET", url + "/source", null, null).body());
            var emptySlot = new String[1];
            format.required("bindings").fields().forEachRemaining(entry -> {
                if (!entry.getValue().path("text").asText().isEmpty()) return;
                var node = story.required("nodes").required(entry.getValue().required("styleRef").asText());
                JsonNode prop = nativeFormat.required("definitions").path(node.path("pPr").asText());
                if (prop.findValuesAsText("tag").contains("w:rPr") && prop.findValuesAsText("w:val").contains("34"))
                    emptySlot[0] = entry.getKey();
            });
            assertNotNull(emptySlot[0]);
            edits.put(emptySlot[0],"第一行\n第二行\t内容");
            var filled = call("POST", url+"/export", null, plan);
            assertEquals(200, filled.statusCode());
            var filledXml = builder.parse(new ByteArrayInputStream(zipParts(filled.body()).get("word/document.xml")));
            var xp = javax.xml.xpath.XPathFactory.newInstance().newXPath();
            assertEquals("34",xp.evaluate("//*[local-name()='r'][*[local-name()='t']='第一行']/*[local-name()='rPr']/*[local-name()='sz']/@*[local-name()='val']",filledXml));
            assertEquals("1",xp.evaluate("count(//*[local-name()='r'][*[local-name()='t']='第二行']/*[local-name()='br'])",filledXml));
            edits.put("nonexistent","失败的修改");
            assertEquals(400,call("POST",url+"/export",null,plan).statusCode());
            edits.remove("nonexistent");
            plan.put("sourceSha256", "stale");
            assertEquals(400, call("POST", url+"/export", null, plan).statusCode());
        }
    }

    @Test void exportsWithTheTemplatesRevisedTocNumberingAndRetainsTheUpload() throws Exception {
        var library = new FileWordContentTemplates(root);
        var document = new Document();
        var builder = new DocumentBuilder(document);
        builder.write("目录");
        builder.getPageSetup().setRestartPageNumbering(true);
        builder.getPageSetup().setPageStartingNumber(1);
        builder.moveToHeaderFooter(com.aspose.words.HeaderFooterType.FOOTER_PRIMARY);
        builder.insertField("PAGE", "1");
        builder.moveToDocumentEnd();
        builder.insertBreak(com.aspose.words.BreakType.SECTION_BREAK_NEW_PAGE);
        builder.write("正文占位");
        var bytes = new ByteArrayOutputStream();
        document.save(bytes, SaveFormat.DOCX);
        byte[] upload = bytes.toByteArray();
        var record = library.importWord("分页.docx", ".docx", upload);
        String id = record.required("templateId").asText(), sourceHash = record.at("/source/sha256").asText();
        var draft = json.createObjectNode().put("sourceSha256", sourceHash);
        var edits = draft.putObject("edits");
        assertArrayEquals(upload, library.export(id, draft));

        document.getFirstSection().getPageSetup().setPageNumberStyle(com.aspose.words.NumberStyle.UPPERCASE_ROMAN);
        bytes.reset();
        document.save(bytes, SaveFormat.DOCX);
        byte[] revised = bytes.toByteArray();
        String hash = String.format("%064x", new java.math.BigInteger(1,
                java.security.MessageDigest.getInstance("SHA-256").digest(revised)));
        var directory = root.resolve(id);
        var master = directory.resolve("report-layout-" + hash + ".docx");
        java.nio.file.Files.write(master, revised);
        record.putObject("reportLayout").put("sourceSha256", sourceHash).put("sha256", hash);
        updateStoredDocument(id,record);
        assertArrayEquals(revised, library.export(id, draft));
        record.at("/format/bindings").fields().forEachRemaining(entry -> {
            if ("正文占位".equals(entry.getValue().path("text").asText())) edits.put(entry.getKey(), "正文已生成");
        });
        var output = new Document(new ByteArrayInputStream(library.export(id, draft)));
        assertEquals(com.aspose.words.NumberStyle.UPPERCASE_ROMAN, output.getFirstSection().getPageSetup().getPageNumberStyle());
        assertEquals(com.aspose.words.NumberStyle.ARABIC, output.getLastSection().getPageSetup().getPageNumberStyle());
        assertTrue(output.getText().contains("正文已生成"));
        assertArrayEquals(upload, java.nio.file.Files.readAllBytes(library.source(id)));
        java.nio.file.Files.write(master, upload);
        assertThrows(IllegalStateException.class, () -> library.export(id, draft));
    }

    private Map<String,byte[]> zipParts(byte[] document) throws Exception {
        var parts = new java.util.TreeMap<String,byte[]>();
        try (var zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(document))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
                parts.put(entry.getName(), zip.readAllBytes());
        }
        return parts;
    }

    @Test void usesExternalInstructionAndKeepsTheBinaryWordSource() throws Exception {
        var original = new Document();
        var builder = new DocumentBuilder(original);
        builder.getParagraphFormat().setStyleName("Heading 1"); builder.writeln("项目概述");
        builder.getParagraphFormat().setStyleName("Normal"); builder.write("项目名称：");
        builder.getFont().setBold(true); builder.getFont().setColor(Color.RED); builder.write("待填写");
        ByteArrayOutputStream doc = new ByteArrayOutputStream();
        original.save(doc,SaveFormat.DOC);
        var library = new cn.bugstack.application.template.FileWordContentTemplates(root, request -> {
            assertEquals("将项目名称设为巡检系统",request.getUserInstruction());
            ObjectNode result = json.createObjectNode().put("note","");
            var changes = result.putArray("changes");
            request.getContext().required("bindings").fields().forEachRemaining(entry -> {
                if (entry.getValue().path("text").asText().equals("项目名称：待填写"))
                    changes.addObject().put("id",entry.getKey()).put("text","项目名称：巡检系统");
            });
            return result.toString();
        });
        var record = library.importWord("旧版文档.doc",".doc",doc.toByteArray());
        String id=record.required("templateId").asText();
        var draft = library.draft(id,json.createObjectNode().put("prompt","将项目名称设为巡检系统"));
        assertEquals(1,draft.required("edits").size());
        byte[] bytes=library.export(id,draft);
        var output = new Document(new ByteArrayInputStream(bytes));
        var para=sampleParagraph(output,"巡检系统");
        assertEquals("巡检系统",para.getRuns().get(1).getText());
        assertEquals(Color.RED,para.getRuns().get(1).getFont().getColor());
        assertTrue(para.getRuns().get(1).getFont().getBold());
        assertArrayEquals(doc.toByteArray(),java.nio.file.Files.readAllBytes(library.source(id)));
        var stored=record.deepCopy();
        stored.remove("format");
        var heading=(ObjectNode)stored.required("sections").get(0);
        heading.remove("styleRef");
        heading.put("title","用户调整的章节名");
        updateStoredDocument(id,stored);
        var reopened=new cn.bugstack.application.template.FileWordContentTemplates(root).read(id);
        assertEquals(record.at("/format/native"),reopened.at("/format/native"));
        assertEquals(record.at("/sections/0/styleRef"),reopened.at("/sections/0/styleRef"));
        assertEquals("用户调整的章节名",reopened.at("/sections/0/title").asText());
        // A resource differing from its recorded fingerprint must not be delivered.
        ((ObjectNode)reopened.at("/format/native/parts")).put("word/styles.xml","different");
        updateStoredDocument(id,reopened);
        assertThrows(java.io.IOException.class,()->library.export(id,draft));
    }

    private void updateStoredDocument(String id,ObjectNode doc) throws java.io.IOException {
        WordWorkspaceStores.forDocuments(root).write(WordWorkspaceStore.Change.update(WordWorkspaceStore.Kind.DOCUMENT,"",id,doc));
    }

    private Paragraph sampleParagraph(Document doc, String text) {
        for (Object node : doc.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) node;
            if (p.getText().contains(text) && !p.getParagraphFormat().getStyleName().startsWith("TOC")) return p;
        }
        throw new AssertionError(text);
    }

    @Test void reportsPhysicalSourcePagesAndUpgradesPreviouslySavedContent() throws Exception {
        var library = new cn.bugstack.application.template.FileWordContentTemplates(root);
        byte[] source;
        try (var in = getClass().getResourceAsStream("/word-content/paginated-table.docx")) {
            source = in.readAllBytes();
        }
        var imported = library.importWord("分页验收.docx", ".docx", source);
        var pagination = imported.at("/source/pagination");
        assertEquals(4, pagination.path("pageCount").asInt());
        // The package's cached property says one page, although rows 7–11 visibly spill onto page 3.
        assertEquals(1, pagination.path("savedPageCount").asInt());
        JsonNode section = imported.at("/sections/0");
        assertPageRange(pagination, imported.at("/frontMatter/0"), 1, 1);
        assertPageRange(pagination, section, 2, 2);
        assertPageRange(pagination, section.at("/blocks/0"), 2, 2);
        assertEquals("table", section.at("/blocks/1/type").asText());
        assertPageRange(pagination, section.at("/blocks/1"), 2, 3);
        assertPageRange(pagination, section.at("/blocks/2"), 3, 3);
        assertPageRange(pagination, section.at("/blocks/3"), 3, 4);

        String id = imported.path("templateId").asText();
        ((ObjectNode) imported.required("source")).remove("pagination");
        ((ObjectNode) section).put("title","保留原有章节信息");
        updateStoredDocument(id,imported);
        var reopened = library.read(id);
        assertEquals(pagination, reopened.at("/source/pagination"));
        assertEquals("保留原有章节信息", reopened.at("/sections/0/title").asText());
        assertEquals(reopened, WordWorkspaceStores.forDocuments(root).get(WordWorkspaceStore.Kind.DOCUMENT,"",id));
        var stale = imported.with("source").putObject("pagination");
        stale.put("method", "DOCUMENT_LAYOUT").put("pageCount", 15).put("savedPageCount", 13);
        stale.putObject("byAnchor").putObject(section.path("sourceAnchor").asText())
                .put("startPage", 6).put("endPage", 6);
        updateStoredDocument(id,imported);
        var refreshed = library.read(id);
        assertEquals(pagination, refreshed.at("/source/pagination"));
        assertEquals("保留原有章节信息", refreshed.at("/sections/0/title").asText());
        assertEquals(refreshed, library.read(id));
        assertArrayEquals(source, java.nio.file.Files.readAllBytes(library.source(id)));
    }

    private void assertPageRange(JsonNode pagination, JsonNode block, int start, int end) {
        JsonNode pages = pagination.path("byAnchor").path(block.path("sourceAnchor").asText());
        assertEquals(start, pages.path("startPage").asInt(), block.toString());
        assertEquals(end, pages.path("endPage").asInt(), block.toString());
    }

    @Test void recognizesNumberedReportHeadingsWithoutImportingTheGeneratedTocTwice() throws Exception {
        try (var server = start()) {
            var bytes = call("POST", "/v1/word-style-templates/SRS/export", null, null).body();
            var request = HttpRequest.newBuilder(base.resolve("/v1/word-content-templates/import?fileName=numbered.docx"))
                    .header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(201,response.statusCode());
            JsonNode data = json.readTree(response.body());
            assertEquals(java.util.List.of("归档记录抽查","字段完整性","补录复核"),data.path("sections").findValuesAsText("title"));
            assertEquals("1.1",data.at("/sections/1/numberLabel").asText());
            assertFalse(data.path("frontMatter").findValuesAsText("text").stream().anyMatch(t -> t.contains("字段完整性")));
        }
    }

    @Test void downloadsSelectedPresetAndUnsavedFormatWithoutCredentials() throws Exception {
        try (var server = start()) {
            Document preset = sampleReport("SRS", null, null);
            Paragraph heading = sampleParagraph(preset, "归档记录抽查");
            assertEquals(12, heading.getRuns().get(0).getFont().getSize());
            preset.updateListLabels();
            assertEquals("1", heading.getListLabel().getLabelString());
            assertEquals("Times New Roman", heading.getListLabel().getFont().getNameAscii());
            assertEquals(12, heading.getListLabel().getFont().getSize());
            Table table = (Table) preset.getChild(NodeType.TABLE, 0, true);
            assertEquals("表 1 归档字段核对结果", table.getNextSibling().toString(SaveFormat.TEXT).strip());
            assertTrue(table.getNextSibling().getNextSibling().getText().startsWith("补录完成后"));
            assertEquals("宋体", sampleParagraph(preset, "本次抽取").getRuns().get(0).getFont().getNameFarEast());
            String route = "/v1/word-style-templates/SRS";
            ObjectNode draft = ((ObjectNode)result("GET", route, null, null, 200)).retain("rules","regions");
            ((ObjectNode)draft.at("/rules/heading2/size")).put("enabled",true).put("value","小二");
            Document edited = sampleReport("SRS", null, draft);
            assertEquals(18, sampleParagraph(edited, "字段完整性").getRuns().get(0).getFont().getSize());
            edited.updateListLabels();
            assertEquals(18, sampleParagraph(edited, "字段完整性").getListLabel().getFont().getSize());
            assertNotEquals("小二", result("GET", route, null, null, 200).at("/rules/heading2/size/value").asText());
            ((ObjectNode)draft.at("/rules/tableCaption/spaceAfterPt")).put("enabled",true).put("value",7);
            ((ObjectNode)draft.at("/rules/figureCaption/spaceAfterPt")).put("enabled",true).put("value",15);
            String custom = result("POST","/v1/word-style-templates",null,draft.put("name","独立表注"),201).path("id").asText();
            assertEquals(7, sampleParagraph(sampleReport(custom,null,null), "归档字段核对结果").getParagraphFormat().getSpaceAfter());
            result("POST", route+"/export", null, json.createObjectNode().put("styleTemplateBaseId","bad"), 400);
            result("POST", "/v1/word-style-templates/"+java.util.UUID.randomUUID()+"/export", null, null, 404);
        }
    }

    @Test void importingRenamedReportPreservesObservedHeadingsAndTocSpacing() throws Exception {
        try (var server = start()) {
            String route = "/v1/word-style-templates";
            ObjectNode original = ((ObjectNode) result("GET", route + "/SRS", null, null, 200)).retain("rules","regions");
            ((ObjectNode) original.at("/rules/toc/depth")).put("value",2);
            ((ObjectNode) original.at("/rules/heading2/spaceAfterPt")).put("enabled",true).put("value",7.5);
            byte[] bytes = call("POST", route + "/SRS/export", null, original).body();
            Document first = new Document(new ByteArrayInputStream(bytes));
            var uploaded = upload(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, bytes);
            assertEquals(201, uploaded.statusCode(), new String(uploaded.body()));
            JsonNode imported = json.readTree(uploaded.body());
            assertEquals(2, imported.at("/rules/toc/depth/value").asInt());
            assertFalse(imported.path("rules").has("heading4"));
            assertTrue(imported.path("rules").has("heading3"));
            assertEquals(7.5, imported.at("/rules/heading2/spaceAfterPt/value").asDouble());
            assertEquals(1.15, imported.at("/rules/tocEntry/lineSpacing/value/multiple").asDouble());
            Document again = sampleReport(imported.required("id").asText(), "alpha-test-key", null);
            assertTrue(tocParagraphs(again, "TOC 3").isEmpty());
            for (String name : new String[]{"归档记录抽查", "字段完整性", "补录复核"}) {
                var before = sampleParagraph(first, name).getParagraphFormat();
                var after = sampleParagraph(again, name).getParagraphFormat();
                assertEquals(before.getSpaceBefore(), after.getSpaceBefore());
                assertEquals(before.getSpaceAfter(), after.getSpaceAfter());
                assertEquals(before.getLineSpacing(), after.getLineSpacing());
            }
            for (String style : new String[]{"TOC 1", "TOC 2"}) {
                var before = tocParagraphs(first, style).get(0).getParagraphFormat();
                var after = tocParagraphs(again, style).get(0).getParagraphFormat();
                assertEquals(before.getLineSpacingRule(), after.getLineSpacingRule());
                assertEquals(before.getLineSpacing(), after.getLineSpacing());
            }
        }
    }

    private Document generate(ObjectNode spec) throws Exception {
        ObjectNode request=json.createObjectNode().put("mode","DOCUMENT_SPEC").put("outputFormat","DOCX");
        request.set("documentSpec",spec);
        var job=result("POST","/v1/generation-jobs","alpha-test-key",request,202);
        String path="/v1/generation-jobs/"+job.get("jobId").asText();
        for(int i=0;i<240 && !job.path("status").asText().equals("SUCCEEDED");i++){
            assertNotEquals("FAILED",job.path("status").asText(),job.toString());
            Thread.sleep(100); job=result("GET",path,"alpha-test-key",null,200);
        }
        assertEquals("SUCCEEDED",job.path("status").asText(),job.toString());
        String artifact=job.at("/artifacts/0/artifactId").asText();
        assertFalse(artifact.isEmpty(),job.toString());
        var download=call("GET","/artifacts/"+artifact,"alpha-test-key",null);
        assertEquals(200,download.statusCode());
        return new Document(new ByteArrayInputStream(download.body()));
    }

    @Test void importsActualPagePartsAndParagraphSpacingThroughTheLibrary() throws Exception {
        try (var server = start()) {
            String route = "/v1/word-style-templates";
            ObjectNode draft = ((ObjectNode) result("GET", route + "/SRS", null, null, 200)).retain("rules", "regions");
            Document source = sampleReport("SRS", null, draft);
            var toc = source.getSections().get(1);
            var body = source.getLastSection();
            toc.getPageSetup().setPageNumberStyle(com.aspose.words.NumberStyle.LOWERCASE_ROMAN);
            int footer = com.aspose.words.HeaderFooterType.FOOTER_PRIMARY;
            int header = com.aspose.words.HeaderFooterType.HEADER_PRIMARY;
            toc.getHeadersFooters().getByHeaderFooterType(footer).getFirstParagraph().getParagraphFormat()
                    .setAlignment(com.aspose.words.ParagraphAlignment.RIGHT);
            body.getHeadersFooters().getByHeaderFooterType(footer).getFirstParagraph().getParagraphFormat()
                    .setAlignment(com.aspose.words.ParagraphAlignment.LEFT);
            DocumentBuilder builder = new DocumentBuilder(source);
            builder.moveToSection(source.getSections().getCount() - 1);
            builder.moveToHeaderFooter(header);
            builder.getParagraphFormat().setSpaceAfter(3.5);
            builder.write("源文件页眉");
            Table table = (Table) source.getChild(NodeType.TABLE, 0, true);
            for (var row : table.getRows()) for (var cell : row.getCells())
                cell.getFirstParagraph().getParagraphFormat().setSpaceAfter(row.isFirstRow() ? 7.5 : 9);
            for (var p : body.getBody().getParagraphs()) {
                if ("Body Text".equals(p.getParagraphFormat().getStyleName())) {
                    p.getParagraphFormat().setSpaceBefore(4.5);
                    p.getParagraphFormat().setSpaceAfter(8);
                }
            }
            ((Paragraph) table.getNextSibling()).getParagraphFormat().setSpaceAfter(6.5);
            builder.moveToDocumentEnd();
            builder.writeln();
            builder.getParagraphFormat().setStyleName("Caption");
            builder.getParagraphFormat().setSpaceAfter(12.5);
            builder.write("图 1 样图");
            var bytes = new ByteArrayOutputStream();
            source.save(bytes, SaveFormat.DOCX);

            var upload = upload(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, bytes.toByteArray());
            assertEquals(201, upload.statusCode(), new String(upload.body()));
            JsonNode imported = json.readTree(upload.body());
            assertEquals("小写罗马数字", imported.at("/rules/toc/pageNumberFormat/value").asText());
            assertEquals("右对齐", imported.at("/rules/toc/pageNumberAlignment/value").asText());
            assertEquals(4.5, imported.at("/rules/body/spaceBeforePt/value").asDouble());
            assertEquals(8, imported.at("/rules/body/spaceAfterPt/value").asDouble());
            assertEquals(7.5, imported.at("/rules/tableHeader/spaceAfterPt/value").asDouble());
            assertEquals(9, imported.at("/rules/tableBody/spaceAfterPt/value").asDouble());
            assertEquals(6.5, imported.at("/rules/tableCaption/spaceAfterPt/value").asDouble());
            assertEquals(12.5, imported.at("/rules/figureCaption/spaceAfterPt/value").asDouble());
            assertEquals(java.util.List.of("页眉", "页脚"), imported.get("regions").findValuesAsText("area"));
            assertEquals(3.5, imported.at("/regions/0/fields/spaceAfterPt/value").asDouble());
            assertEquals("左对齐", imported.at("/regions/1/fields/alignment/value").asText());
            String id = imported.required("id").asText();
            Document again = sampleReport(id, "alpha-test-key", null);
            var againToc = again.getSections().get(1);
            assertEquals(com.aspose.words.NumberStyle.LOWERCASE_ROMAN, againToc.getPageSetup().getPageNumberStyle());
            assertEquals(com.aspose.words.ParagraphAlignment.RIGHT, againToc.getHeadersFooters()
                    .getByHeaderFooterType(footer).getFirstParagraph().getParagraphFormat().getAlignment());
            var againBody = again.getLastSection().getHeadersFooters();
            assertEquals(com.aspose.words.ParagraphAlignment.LEFT,
                    againBody.getByHeaderFooterType(footer).getFirstParagraph().getParagraphFormat().getAlignment());
            assertEquals(3.5, againBody.getByHeaderFooterType(header).getFirstParagraph().getParagraphFormat().getSpaceAfter());
            assertFalse(againBody.getByHeaderFooterType(header).getText().strip().isEmpty());
            var againTable = (Table) again.getChild(NodeType.TABLE, 0, true);
            assertEquals(7.5, againTable.getFirstRow().getFirstCell().getFirstParagraph().getParagraphFormat().getSpaceAfter());
            assertEquals(9, againTable.getLastRow().getFirstCell().getFirstParagraph().getParagraphFormat().getSpaceAfter());
            assertEquals(6.5, ((Paragraph) againTable.getNextSibling()).getParagraphFormat().getSpaceAfter());
            assertEquals(table.getNextSibling().getText(), againTable.getNextSibling().getText());
            var para = sampleParagraph(again, "本次抽取").getParagraphFormat();
            assertEquals(4.5, para.getSpaceBefore());
            assertEquals(8, para.getSpaceAfter());
            String figureStyle = imported.at("/wordImport/layout/wordStyles/figureCaption").asText();
            assertEquals(12.5, again.getStyles().get(figureStyle).getParagraphFormat().getSpaceAfter());
        }
    }

    private java.util.List<Paragraph> tocParagraphs(Document document, String style) {
        var matches = new java.util.ArrayList<Paragraph>();
        for (Object node : document.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) node;
            if (style.equals(p.getParagraphFormat().getStyleName())) matches.add(p);
        }
        return matches;
    }

    @Test void exportsConfiguredTocContentAndRegionSizes() throws Exception {
        try (var server = start()) {
            String route = "/v1/word-style-templates";
            assertEquals(1, tocParagraphs(sampleReport("SRS", null, null), "TOC 3").size());
            ObjectNode draft = ((ObjectNode) result("GET", route + "/SRS", null, null, 200)).retain("rules", "regions");
            ((ObjectNode) draft.at("/rules/tocTitle/size")).put("value", "二号");
            ((ObjectNode) draft.at("/rules/tocEntry/size")).put("value", "小二");
            ((ObjectNode) draft.at("/rules/tocEntry/spaceAfterPt")).put("enabled", true).put("value", 7);
            ((ObjectNode) draft.at("/rules/tocEntry/color")).put("value", "#1234AB");
            ((ObjectNode) draft.at("/rules/toc/depth")).put("value", 1);
            Document edited = sampleReport("SRS", null, draft);
            var entry = tocParagraphs(edited, "TOC 1").get(0);
            assertEquals(22, tocParagraphs(edited, "TOC Heading").get(0).getRuns().get(0).getFont().getSize());
            assertTrue(tocParagraphs(edited, "TOC 2").isEmpty());
            assertTrue(entry.getText().contains("归档记录抽查"));
            assertEquals(18, entry.getParagraphBreakFont().getSize());
            assertEquals(7, entry.getParagraphFormat().getSpaceAfter());
            for (var run : entry.getRuns()) {
                assertEquals(18, run.getFont().getSize());
                assertEquals(Color.decode("#1234AB"), run.getFont().getColor());
            }
            draft.withArray("regions").addObject().put("area","目录条目").put("scope","整个区域")
                    .putObject("fields").putObject("sizePt").put("enabled",true).put("value",10.5).put("severity","提示");
            String id = result("POST", route, null, draft.put("name","目录测试"), 201).required("id").asText();
            Document saved = sampleReport(id, null, null);
            assertEquals(10.5, tocParagraphs(saved, "TOC 1").get(0).getParagraphBreakFont().getSize());
            saved.updateFields();
            assertEquals(10.5, tocParagraphs(saved, "TOC 1").get(0).getRuns().get(0).getFont().getSize());
        }
    }

    private HttpResponse<byte[]> upload(String mediaType, byte[] content) throws Exception {
        var req = HttpRequest.newBuilder(base.resolve("/v1/word-style-templates/import?name=Example"))
                .header("X-API-Key", "alpha-test-key").header("Content-Type", mediaType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content)).build();
        return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test void publicWorkspaceAcceptsBrowserOriginsForAnonymousReadsAndPreflight() throws Exception {
        try(var server=start()) {
            String origin="http://192.0.2.17:5175";
            for(String route:java.util.List.of("/v1/word-content-templates","/v1/word-style-templates",
                    "/v1/word-reports","/v1/document-specs/word-styles")) {
                var url=base.resolve(route);
                var read=HttpRequest.newBuilder(url).header("Origin",origin).GET().build();
                var data=http.send(read,HttpResponse.BodyHandlers.discarding());
                assertEquals(200,data.statusCode(),route);
                assertEquals("*",data.headers().firstValue("Access-Control-Allow-Origin").orElse(""),route);
                String method=route.endsWith("document-specs/word-styles")?"GET":"PUT";
                var preflight=HttpRequest.newBuilder(url).header("Origin","https://[2001:db8::17]:9443")
                        .header("Access-Control-Request-Method",method)
                        .header("Access-Control-Request-Headers","content-type")
                        .method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build();
                var options=http.send(preflight,HttpResponse.BodyHandlers.discarding());
                assertEquals(204,options.statusCode(),route);
                assertTrue(options.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains(method));
                assertTrue(options.headers().firstValue("Access-Control-Allow-Headers").orElse("").toLowerCase(java.util.Locale.ROOT).contains("content-type"));
                assertEquals("*",options.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            }
            var scoped=HttpRequest.newBuilder(base.resolve("/v1/word-content-templates"))
                    .header("Origin",origin).header("X-API-Key","alpha-test-key").GET().build();
            assertEquals(403,http.send(scoped,HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test void browsersCanImportEditAndShareTemplatesWithoutCredentials() throws Exception {
        String route = "/v1/word-style-templates";
        String id, copyId;
        try (var server = start()) {
            var page = call("GET", "/word-style-templates", null, null);
            assertEquals(200, page.statusCode());
            assertFalse(new String(page.body(), java.nio.charset.StandardCharsets.UTF_8).contains("访问凭据"));
            assertEquals(6, result("GET", route, null, null, 200).get("templates").size());
            var bytes = new ByteArrayOutputStream();
            new Document().save(bytes, SaveFormat.DOCX);
            var req = HttpRequest.newBuilder(base.resolve(route+"/import?name=public-example"))
                    .header("Origin", base.toString()).header("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
            var upload = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(201, upload.statusCode(), new String(upload.body()));
            var imported = (ObjectNode) json.readTree(upload.body());
            id = imported.required("id").asText();
            imported.put("name", "共享模板");
            result("PUT", route+"/"+id, null, imported, 200);
            copyId = result("POST", route, null, imported.put("sourceTemplateId", id), 201).required("id").asText();
            result("GET", route+"/"+id, "beta-test-key", null, 404);
            result("DELETE", route+"/"+id, "beta-test-key", null, 404);
            assertEquals("内置模板无法删除", result("DELETE", route+"/SRS", null, null, 400).required("detail").asText());
            assertEquals(401, call("GET", route, "invalid-key", null).statusCode());
        }
        try (var server = start()) {
            assertEquals(8, result("GET", route, null, null, 200).get("templates").size());
            assertEquals("共享模板", result("GET", route+"/"+id, null, null, 200).required("name").asText());
            assertEquals(204, call("DELETE", route+"/"+id, null, null).statusCode());
            result("DELETE", route+"/"+id, null, null, 404);
            result("GET", route+"/"+id, null, null, 404);
        }
        try (var server = start()) {
            var remaining = result("GET", route, null, null, 200).required("templates").findValuesAsText("id");
            assertEquals(7, remaining.size());
            assertTrue(remaining.contains("SRS"));
            assertFalse(remaining.contains(id));
            assertTrue(remaining.contains(copyId));
            ObjectNode spec = json.createObjectNode().put("schemaVersion", "1.0");
            spec.putObject("metadata").put("title", "公共样式测试");
            spec.putObject("layout").put("styleTemplateId", copyId);
            spec.putArray("sections").addObject().put("title", "共享样式章节").putArray("blocks")
                    .addObject().put("type", "paragraph").put("text", "使用共享样式的正文");
            assertTrue(generate(spec).getText().contains("使用共享样式的正文"));
            assertEquals(204, call("DELETE", route+"/"+copyId, null, null).statusCode());
            assertEquals(6, result("GET", route, null, null, 200).required("templates").size());
        }
    }

    @Test void importsWordAndUsesEditedCopyAfterRestart() throws Exception {
        Document source = new Document();
        source.getTheme().getColors().setAccent1(Color.MAGENTA);
        source.getFirstSection().getPageSetup().setTopMargin(90);
        var heading = source.getStyles().add(StyleType.PARAGRAPH, "项目章标题");
        heading.setBaseStyleName("Heading 1");
        var tableStyle = (TableStyle) source.getStyles().add(StyleType.TABLE, "项目表格");
        tableStyle.setLeftPadding(11);
        DocumentBuilder builder = new DocumentBuilder(source);
        builder.getParagraphFormat().setStyle(heading);
        builder.getFont().setSize(22);
        builder.writeln("原件的标题");
        builder.getFont().clearFormatting();
        builder.getParagraphFormat().clearFormatting();
        builder.getParagraphFormat().setLineSpacingRule(LineSpacingRule.EXACTLY);
        builder.getParagraphFormat().setLineSpacing(27);
        builder.writeln("原件的正文");
        Table table = builder.startTable();
        builder.insertCell();
        builder.write("原件的表格");
        builder.endTable();
        table.setStyle(tableStyle);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        source.save(bytes, SaveFormat.DOCX);
        String route = "/v1/word-style-templates";
        String copyId;
        try (var server = start()) {
            assertEquals(415, upload("text/plain", bytes.toByteArray()).statusCode());
            assertEquals(422, upload(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, new byte[]{1}).statusCode());
            assertEquals(6, result("GET",route,"alpha-test-key",null,200).get("templates").size());
            var response = upload(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, bytes.toByteArray());
            assertEquals(201, response.statusCode(), new String(response.body()));
            ObjectNode imported = (ObjectNode) json.readTree(response.body());
            assertTrue(imported.get("imported").asBoolean());
            assertEquals("项目章标题", imported.at("/wordImport/templateStyles/heading1/sourceStyleName").asText());
            assertEquals("二号", imported.at("/rules/heading1/size/value").asText());
            assertEquals(27, imported.at("/rules/body/lineSpacing/value/valuePt").asInt());
            assertFalse(imported.toString().contains("原件的"));
            String id = imported.get("id").textValue();
            result("GET", route+"/"+id, "beta-test-key", null, 404);
            ObjectNode edited = imported.retain("name","rules","regions");
            ((ObjectNode) edited.at("/rules/heading1/size")).put("value","小二");
            result("PUT",route+"/"+id,"alpha-test-key",edited,200);
            edited.put("name","复制的项目模板").put("sourceTemplateId",id);
            result("POST",route,"beta-test-key",edited,404);
            copyId = result("POST",route,"alpha-test-key",edited,201).get("id").asText();
            ((ObjectNode) edited.at("/rules/heading1/size")).put("value","小四");
            result("PUT",route+"/"+id,"alpha-test-key",edited,200);
            bytes.reset();
            source.save(bytes, SaveFormat.DOC);
            var legacy = upload(ExternalDocumentToolApplication.DOC_MEDIA_TYPE, bytes.toByteArray());
            assertEquals(201, legacy.statusCode(), new String(legacy.body()));
        }
        try (var server = start()) {
            assertEquals(9, result("GET",route,"alpha-test-key",null,200).get("templates").size());
            var copy = result("GET",route+"/"+copyId,"alpha-test-key",null,200);
            assertTrue(copy.get("imported").asBoolean());
            Document sample = sampleReport(copyId, "alpha-test-key", json.createObjectNode());
            assertEquals(90, sample.getLastSection().getPageSetup().getTopMargin());
            assertEquals(18, sampleParagraph(sample, "归档记录抽查").getRuns().get(0).getFont().getSize());
            sample.updateListLabels();
            assertEquals(18, sampleParagraph(sample, "归档记录抽查").getListLabel().getFont().getSize());
            assertEquals(27, sampleParagraph(sample, "本次抽取").getParagraphFormat().getLineSpacing());
            assertEquals("项目表格", ((Table)sample.getChild(NodeType.TABLE, 0, true)).getStyleName());
            ObjectNode tocDraft = ((ObjectNode) copy).deepCopy().retain("rules", "regions");
            ObjectNode rules = (ObjectNode) tocDraft.get("rules");
            rules.with("tocEntry").putObject("size").put("enabled",true).put("value","小二").put("severity","提示");
            Document withToc = sampleReport(copyId, "alpha-test-key", tocDraft);
            assertEquals(18, tocParagraphs(withToc, "TOC 1").get(0).getParagraphBreakFont().getSize());
            rules.with("toc").putObject("depth").put("enabled",false).put("value",3).put("severity","提示");
            assertTrue(tocParagraphs(sampleReport(copyId, "alpha-test-key", tocDraft), "TOC 1").isEmpty());
            result("POST", route+"/"+copyId+"/export", "beta-test-key", null, 404);
            ObjectNode spec = json.createObjectNode().put("schemaVersion","1.0");
            spec.putObject("metadata").put("title","新报告");
            spec.putObject("layout").put("styleTemplateId",copyId);
            var blocks = spec.putArray("sections").addObject().put("title","新章节").putArray("blocks");
            blocks.addObject().put("type","paragraph").put("text","新的正文");
            var grid = blocks.addObject().put("type","table");
            grid.putArray("headers").add("新表头");
            grid.putArray("rows").addArray().add("新数据");
            Document word = generate(spec);
            assertFalse(word.getText().contains("原件的"));
            assertEquals(Color.MAGENTA, word.getTheme().getColors().getAccent1());
            assertEquals(90, word.getLastSection().getPageSetup().getTopMargin());
            Table outputTable = (Table) word.getChild(NodeType.TABLE, 0, true);
            assertEquals("项目表格", outputTable.getStyleName());
            assertEquals(11, ((TableStyle) outputTable.getStyle()).getLeftPadding());
            boolean foundHeading = false, foundBody = false;
            for (Object node : word.getChildNodes(NodeType.PARAGRAPH, true)) {
                Paragraph paragraph = (Paragraph) node;
                if (paragraph.getText().contains("新章节")) {
                    assertEquals(18, paragraph.getRuns().get(0).getFont().getSize());
                    foundHeading = true;
                }
                if (paragraph.getText().contains("新的正文")) {
                    assertEquals(27, paragraph.getParagraphFormat().getLineSpacing());
                    foundBody = true;
                }
            }
            assertTrue(foundHeading && foundBody);
        }
    }

    @Test void savesListsUpdatesAndExportsAfterRestart() throws Exception {
        String route="/v1/word-style-templates";
        String id;
        try (var server=start()) {
            var presets=result("GET",route,"alpha-test-key",null,200).get("templates");
            assertEquals(6,presets.size());
            for (var preset:presets) {
                var definition=result("GET",route+"/"+preset.get("id").asText(),"alpha-test-key",null,200);
                cn.bugstack.office.docx.style.WordFormatConfig.validate(((ObjectNode)definition).retain("rules","regions"));
            }
            ObjectNode doc=(ObjectNode)result("GET",route+"/SRS","alpha-test-key",null,200);
            doc.put("name","评估报告测试");
            ObjectNode heading=(ObjectNode)doc.path("rules").path("heading1");
            heading.with("size").put("value","四号");
            ((ObjectNode)doc.get("rules")).set("heading10",heading.deepCopy());
            ObjectNode region=doc.withArray("regions").addObject().put("area","正文").put("scope","具名局部规则").put("name","仅本段");
            ObjectNode fields=region.putObject("fields");
            fields.putObject("italic").put("enabled",true).put("value",true).put("severity","提示");
            fields.putObject("lineSpacing").put("enabled",true).put("severity","提示").putObject("value").put("mode","最小值").put("valuePt",19);
            doc.withArray("regions").addObject().put("area","各级标题").put("scope","具名局部规则")
                    .put("name","次章").putObject("fields").putObject("sizePt")
                    .put("enabled",true).put("value",18).put("severity","提示");
            id=result("POST",route,"alpha-test-key",doc,201).get("id").textValue();
            assertEquals(6,result("GET",route,"beta-test-key",null,200).get("templates").size());
            result("GET",route+"/"+id,"beta-test-key",null,404);
            doc.put("name","已更新");
            result("PUT",route+"/"+id,"alpha-test-key",doc,200);
            heading.with("size").put("value","不存在的字号");
            result("PUT",route+"/"+id,"alpha-test-key",doc,400);
        }
        try(var server=start()) {
            assertEquals("已更新",result("GET",route+"/"+id,"alpha-test-key",null,200).get("name").asText());
            assertEquals(7,result("GET",route,"alpha-test-key",null,200).get("templates").size());
            ObjectNode spec=json.createObjectNode().put("schemaVersion","1.0");
            spec.putObject("metadata").put("title","样式测试");
            spec.putObject("layout").put("styleTemplateId",id);
            var blocks=spec.putArray("sections").addObject().put("title","首章").putArray("blocks");
            for(String text:new String[]{"仅本段","其他段落"}) blocks.addObject().put("type","paragraph").put("text",text);
            blocks.addObject().put("type","paragraph").put("styleName","Heading 10").put("text","自定义标题");
            spec.withArray("sections").addObject().put("title","次章").putArray("blocks")
                    .addObject().put("type","paragraph").put("text","第二章正文");
            Document word = generate(spec);
            word.updateListLabels();
            assertEquals(14, sampleParagraph(word, "首章").getListLabel().getFont().getSize());
            Paragraph secondHeading = sampleParagraph(word, "次章");
            assertEquals(18, secondHeading.getRuns().get(0).getFont().getSize());
            assertEquals(18, secondHeading.getListLabel().getFont().getSize());
            assertEquals("2", secondHeading.getListLabel().getLabelString());
            assertEquals(14,word.getStyles().get("Heading 1").getFont().getSize());
            assertEquals(14,word.getStyles().get("Heading 10").getFont().getSize());
            boolean found=false;
            for(Object node:word.getChildNodes(NodeType.PARAGRAPH,true)){
                Paragraph p=(Paragraph)node;
                if(p.getText().strip().equals("仅本段")){
                    assertTrue(p.getRuns().get(0).getFont().getItalic());
                    assertEquals(LineSpacingRule.AT_LEAST,p.getParagraphFormat().getLineSpacingRule());
                    assertEquals(19,p.getParagraphFormat().getLineSpacing()); found=true;
                }
            }
            assertTrue(found);
        }
    }
}
