package cn.bugstack.application.external.http;

import cn.bugstack.application.external.security.RequestIdentity;
import cn.bugstack.application.external.security.StaticApiKeyAuthenticator;
import cn.bugstack.application.external.ExternalDocumentToolApplication;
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

    private Document sampleReport(String id, String key, JsonNode draft) throws Exception {
        var response = call("POST", "/v1/word-style-templates/"+id+"/export", key, draft);
        assertEquals(200, response.statusCode(), () -> new String(response.body()));
        assertEquals(ExternalDocumentToolApplication.DOCX_MEDIA_TYPE, response.headers().firstValue("Content-Type").orElse(""));
        assertTrue(response.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment"));
        return new Document(new ByteArrayInputStream(response.body()));
    }

    private Paragraph sampleParagraph(Document doc, String text) {
        for (Object node : doc.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) node;
            if (p.getText().contains(text) && !p.getParagraphFormat().getStyleName().startsWith("TOC")) return p;
        }
        throw new AssertionError(text);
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
            assertEquals("表 1 归档字段核对结果", table.getNextSibling().getText().strip());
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
