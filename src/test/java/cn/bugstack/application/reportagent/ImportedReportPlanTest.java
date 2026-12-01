package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.aspose.words.Document;
import com.aspose.words.DocumentBuilder;
import com.aspose.words.NodeType;
import com.aspose.words.Paragraph;
import com.aspose.words.SaveFormat;
import com.aspose.words.StyleIdentifier;
import com.aspose.words.Table;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class ImportedReportPlanTest {
    @TempDir Path dir;

    @Test void bindsRecognizedHeadingsAndKeepsDecisionsAcrossReloadAndTemplateChanges() throws Exception {
        var store = WordWorkspaceStores.open(dir, Map.of());
        var styles = new FileWordFormatTemplates(dir.resolve("styles"));
        var contents = new FileWordContentTemplates(dir.resolve("word-content-templates"), null, store);
        String first = importTemplate(contents, "login-requirements");
        String second = importTemplate(contents, "rich-template");
        StructuredAiClient model = request -> {
            var result = JSON.createObjectNode();
            var items = result.putArray("items");
            for (JsonNode section : request.getContext().path("sections")) {
                String name = request.getContext().at("/materials/0/name").asText();
                var item = items.addObject().put("id", section.path("id").asText()).put("paragraph", name);
                if (section.path("table").asBoolean()) {
                    var rows = item.putArray("rows");
                    rows.addArray().add("资料").add("状态");
                    rows.addArray().add(name).add("已记录");
                }
            }
            return result.toString();
        };
        var service = new AgentReports(dir.resolve("agent"), store, styles, model);
        var summary = service.upload("摘要.txt", "材料摘要".getBytes(StandardCharsets.UTF_8));
        var detail = service.upload("明细.txt", "材料明细".getBytes(StandardCharsets.UTF_8));
        var input = JSON.createObjectNode().put("contentTemplateId", first).put("templateId", "SRS")
                .put("prompt", "按章说明资料核对结果，表格列出资料名称和状态。");
        input.putArray("materialIds").add(summary.get("id")).add(detail.get("id"));
        var plan = service.create(input);
        String id = plan.get("id").asText();
        assertEquals(first, plan.path("contentTemplateId").asText());
        assertEquals("login-requirements", plan.path("contentTemplateName").asText());
        assertEquals("SRS", plan.path("templateId").asText());
        assertFalse(plan.has("documentStandard"));
        var sections = plan.withArray("sections");
        assertEquals(List.of("功能需求", "用户登录", "验证记录", "用户登录"), sections.findValuesAsText("title"));
        assertEquals(2, sections.at("/1/level").asInt());
        assertEquals("s0-b4", sections.at("/1/sourceAnchor").asText());
        assertNotEquals(sections.at("/1/id"), sections.at("/3/id"));
        assertEquals("table", sections.at("/1/slots/0").asText());
        ((ObjectNode)sections.get(1)).putArray("materialIds").add(detail.get("id"));
        var edit = revision(plan).put("contentTemplateId", first);
        edit.set("sections", sections);
        var saved = service.save(id, edit);
        var reopened = new AgentReports(dir.resolve("agent"), WordWorkspaceStores.open(dir, Map.of()), styles, model);
        assertEquals(saved.get("sections"), reopened.get(id).get("sections"));

        var job = reopened.advance(id, revision(saved), "start");
        assertThrows(IllegalArgumentException.class, () -> reopened.save(id, revision(job).put("contentTemplateId", second)));
        assertThrows(IllegalArgumentException.class, () -> reopened.save(id, revision(job).put("templateId", "SDD")));
        var draft = job;
        while (draft.has("generation")) {
            int previous = draft.at("/generation/done").asInt();
            draft = reopened.advance(id, revision(draft), "next");
            if (draft.has("generation")) assertTrue(draft.at("/generation/done").asInt() > previous);
        }
        assertEquals("draft", draft.path("status").asText());
        boolean found = false;
        for (JsonNode block : draft.path("blocks")) {
            if ("paragraph".equals(block.path("type").asText()) && !block.has("role")
                    && block.path("sectionId").equals(sections.at("/1/id"))) {
                assertEquals("明细.txt", block.path("text").asText());
                found = true;
            }
        }
        assertTrue(found);
        var reviewedBlocks = draft.withArray("blocks").deepCopy();
        ArrayNode reviewedRow = null;
        for (JsonNode block : reviewedBlocks) {
            if ("table".equals(block.path("type").asText()) && sections.at("/1/id").equals(block.get("sectionId"))) {
                reviewedRow = (ArrayNode) block.required("rows").required(1);
                break;
            }
        }
        assertNotNull(reviewedRow);
        assertEquals("明细.txt", reviewedRow.get(0).asText());
        assertEquals("已记录", reviewedRow.get(1).asText());
        reviewedRow.set(1, reviewedRow.textNode("人工复核通过"));
        var reviewed = reopened.save(id, revision(draft).set("blocks", reviewedBlocks));

        var confirmed = reopened.confirm(id, revision(reviewed));
        int version = confirmed.path("confirmedRevision").asInt();
        byte[] published = reopened.export(id, revision(confirmed));
        assertArrayEquals(published, reopened.version(id, version));
        var word = new Document(new ByteArrayInputStream(published));
        int reviewedRows = 0;
        for (Object node : word.getChildNodes(NodeType.TABLE, true)) {
            for (var row : ((Table) node).getRows()) {
                if (row.getCells().getCount() == 2
                        && "人工复核通过".equals(row.getLastCell().toString(SaveFormat.TEXT).strip())) {
                    assertEquals("明细.txt", row.getFirstCell().toString(SaveFormat.TEXT).strip());
                    reviewedRows++;
                }
            }
        }
        assertEquals(1, reviewedRows);
        var switched = reopened.save(id, revision(confirmed).put("contentTemplateId", second));
        assertEquals(List.of("项目概述"), switched.path("sections").findValuesAsText("title"));
        assertTrue(switched.at("/sections/0/materialIds").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> reopened.confirm(id, revision(switched)));
        assertThrows(IllegalArgumentException.class, () -> reopened.preview(id));
        assertArrayEquals(published, reopened.version(id, version));
    }

    @Test void preservesOriginalWordDepthAndUsesNearestSurvivingParentForMaterialSelection() throws Exception {
        var store = WordWorkspaceStores.open(dir, Map.of());
        var styles = new FileWordFormatTemplates(dir.resolve("styles"));
        var contents = new FileWordContentTemplates(dir.resolve("word-content-templates"), null, store);
        var doc = new Document();
        var builder = new DocumentBuilder(doc);
        int[] levels = {2, 1, 3, 1, 3};
        var titles = List.of("首节", "编目", "编目明细", "索引", "索引明细");
        for (int i = 0; i < levels.length; i++) {
            builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1 + levels[i] - 1);
            builder.writeln(titles.get(i));
        }
        var bytes = new ByteArrayOutputStream();
        doc.save(bytes, SaveFormat.DOCX);
        var template = contents.importWord("分级目录.docx", ".docx", bytes.toByteArray());
        var service = new AgentReports(dir.resolve("agent"), store, styles, request -> {
            var result = JSON.createObjectNode();
            var items = result.putArray("items");
            for (JsonNode section : request.getContext().path("sections"))
                items.addObject().put("id", section.get("id").asText()).put("paragraph", "依据所选目录资料编写。");
            return result.toString();
        });
        var first = service.upload("登记.txt", "目录登记".getBytes(StandardCharsets.UTF_8)).get("id");
        var second = service.upload("明细.txt", "编目明细".getBytes(StandardCharsets.UTF_8)).get("id");
        var input = JSON.createObjectNode().put("templateId", "SRS");
        input.set("contentTemplateId", template.get("templateId"));
        input.putArray("materialIds").add(first).add(second);
        var plan = service.create(input);
        String id = plan.get("id").asText();
        var sections = plan.withArray("sections");
        ((ObjectNode)sections.get(1)).putArray("materialIds").add(second);
        var manual = JSON.createObjectNode().put("id", "custom-bridge").put("title", "中间标题").put("level", 2);
        manual.put("fixture", "QA-A").putArray("slots").add("chart");
        manual.putArray("materialIds").add(first);
        sections.insert(2, manual);
        var saved = service.save(id, revision(plan).set("sections", sections));
        assertFalse(saved.at("/sections/2").has("fixture"));
        assertFalse(saved.at("/sections/2").has("slots"));
        var withBridge = service.generate(id, revision(saved));
        JsonNode bridgeChild = null;
        for (JsonNode block : withBridge.path("blocks"))
            if ("编目明细".equals(block.path("text").asText())) bridgeChild = block;
        assertNotNull(bridgeChild);
        assertEquals(JSON.createArrayNode().add(first), bridgeChild.get("materialIds"));

        sections = saved.withArray("sections");
        sections.remove(2);
        ((ObjectNode)sections.get(2)).put("level", 1);
        var shallower = service.save(id, revision(withBridge).set("sections", sections));
        ((ObjectNode)sections.get(2)).put("level", 3);
        var restored = service.save(id, revision(shallower).set("sections", sections));
        var draft = service.generate(id, revision(restored));
        int i = 0;
        for (JsonNode block : draft.path("blocks")) {
            if (!"heading".equals(block.path("type").asText())) continue;
            assertEquals(titles.get(i), block.get("text").asText());
            assertEquals(levels[i], block.get("level").asInt());
            assertEquals(i == 1 || i == 2 ? JSON.createArrayNode().add(second) : input.get("materialIds"), block.get("materialIds"));
            i++;
        }
        assertEquals(5, i);
        var frozen = service.confirm(id, revision(draft));
        var word = new Document(new ByteArrayInputStream(service.version(id, frozen.get("confirmedRevision").asInt())));
        int headings = 0;
        for (Object node : word.getChildNodes(NodeType.PARAGRAPH, true)) {
            var p = (Paragraph) node;
            int titleIndex = titles.indexOf(p.toString(SaveFormat.TEXT).strip());
            if (titleIndex < 0) continue;
            assertEquals(levels[titleIndex] - 1, p.getParagraphFormat().getOutlineLevel());
            headings++;
        }
        assertEquals(5, headings);
    }

    private String importTemplate(FileWordContentTemplates contents, String name) throws Exception {
        try (var input = getClass().getResourceAsStream("/word-content/" + name + ".docx")) {
            return contents.importWord(name + ".docx", ".docx", input.readAllBytes()).get("templateId").asText();
        }
    }

    private ObjectNode revision(JsonNode report) {
        return JSON.createObjectNode().put("revision", report.get("revision").asInt());
    }
}
