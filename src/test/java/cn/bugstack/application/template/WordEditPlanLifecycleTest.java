package cn.bugstack.application.template;

import static org.junit.jupiter.api.Assertions.*;

import cn.bugstack.application.ai.StructuredAiClient;

import com.aspose.words.Document;
import com.aspose.words.DocumentBuilder;
import com.aspose.words.StyleIdentifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.Map;

class WordEditPlanLifecycleTest {
    @TempDir Path dir;

    @Test
    void selectedOperationsCommitAtomicallyAndRejectAnOlderDraft() throws Exception {
        var json = JsonNodeFactory.instance;
        StructuredAiClient model =
                request -> {
                    var context = request.getContext();
                    var answer = json.objectNode();
                    switch (request.getOperation()) {
                        case "word_edit_extract":
                            {
                                var reviewed = answer.putArray("reviewed");
                                var requirements = answer.putArray("requirements");
                                for (JsonNode unit : context.required("source")) {
                                    reviewed.add(unit.get("key"));
                                    if (unit.path("text").asText().startsWith("应")) {
                                        var entry = requirements.addObject();
                                        for (String name : new String[] {"text", "quote"})
                                            entry.set(name, unit.get("text"));
                                        entry.set("key", unit.get("key"));
                                    }
                                }
                                break;
                            }
                        case "word_edit_compare":
                            {
                                var verdicts = answer.putArray("verdicts");
                                for (JsonNode r : context.required("requirements"))
                                    verdicts.addObject()
                                            .put("id", r.get("id").asText())
                                            .put("status", "missing")
                                            .put("reason", "原设计只包含人工备注")
                                            .putArray("evidence");
                                break;
                            }
                        case "word_edit_propose":
                            {
                                var ops = answer.putArray("proposals");
                                for (JsonNode r : context.required("requirements"))
                                    ops.addObject()
                                            .put("requirementId", r.get("id").asText())
                                            .put("type", "insertParagraphAfter")
                                            .put("anchor", context.at("/target/0/anchor").asText())
                                            .put("text", r.get("text").asText());
                                break;
                            }
                        default:
                            throw new IllegalArgumentException(request.getOperation());
                    }
                    return answer.toString();
                };
        var store = WordWorkspaceStores.open(dir, Map.of());
        var library = new FileWordContentTemplates(dir.resolve("records"), model, store);
        Document document = new Document();
        var builder = new DocumentBuilder(document);
        for (String[] part : new String[][] {{"需求", "应记录借出日期。", "应记录归还日期。"}, {"设计", "我的人工备注。"}}) {
            builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);
            builder.writeln(part[0]);
            builder.getParagraphFormat().clearFormatting();
            for (int i = 1; i < part.length; i++) builder.writeln(part[i]);
        }
        Path source = dir.resolve("library.docx");
        document.save(source.toString());
        var record = library.importWord("借阅.docx", ".docx", Files.readAllBytes(source));
        var reports = library.reports();
        var report = reports.create(record.required("templateId").asText(), "借阅");
        String reportId = report.required("id").asText();
        var scope = reports.editPlans().scope(reportId);
        var request =
                json.objectNode()
                        .put("prompt", "按来源需求补齐设计")
                        .put("expectedRevision", 0)
                        .put("sourceSection", scope.at("/sections/0/anchor").asText())
                        .put("targetSection", scope.at("/sections/1/anchor").asText());
        var first = ready(reports, reportId, request);
        var stale = ready(reports, reportId, request);
        var all = first.required("operations");
        assertEquals(2, all.size(), first.toString());
        String planId = first.required("id").asText();
        Path candidate = reports.editPlans().artifact(reportId, planId, false);
        String originalDigest = FileWordContentTemplates.sha256(candidate);
        var receipt = json.objectNode().put("expectedRevision", 0);
        receipt.putArray("operationIds").add(all.get(0).required("id"));
        var restored = new FileWordContentTemplates(dir.resolve("records"), model, store).reports();
        assertThrows(
                IllegalArgumentException.class,
                () -> {
                    var invalid = receipt.deepCopy();
                    invalid.withArray("operationIds").add("unknown");
                    restored.editPlans().apply(reportId, planId, invalid);
                });
        assertEquals(0, restored.read(reportId).required("revision").asInt());
        assertEquals(
                1,
                restored.editPlans().apply(reportId, planId, receipt).required("revision").asInt());
        assertEquals(
                1,
                reports.editPlans().apply(reportId, planId, receipt).required("revision").asInt());
        assertThrows(
                ConcurrentModificationException.class,
                () -> restored.editPlans().apply(reportId, stale.required("id").asText(), receipt));
        assertEquals(
                originalDigest,
                FileWordContentTemplates.sha256(
                        restored.editPlans().artifact(reportId, planId, false)));
        var detail = restored.read(reportId);
        var snapshot = restored.snapshot(detail).read(record.required("templateId").asText());
        String changed =
                WordEditDocument.view(snapshot, (ObjectNode) detail.required("draft"))
                        .at("/sections/1")
                        .toString();
        assertTrue(changed.contains(all.get(0).required("text").asText()));
        assertFalse(changed.contains(all.get(1).required("text").asText()));
        assertTrue(changed.contains("我的人工备注。"));
    }

    private static ObjectNode ready(WordReports reports, String reportId, ObjectNode request)
            throws Exception {
        ObjectNode plan = reports.editPlans().create(reportId, request);
        String id = plan.required("id").asText();
        for (int i = 0;
                i < 300
                        && java.util.Set.of("queued", "running")
                                .contains(plan.path("status").asText());
                i++) {
            Thread.sleep(25);
            plan = reports.editPlans().get(reportId, id);
        }
        assertEquals("ready", plan.path("status").asText(), plan.toString());
        return plan;
    }

    @Test
    void planFailuresAreDurableAndLeaveTheReportEditable() throws Exception {
        var store = WordWorkspaceStores.open(dir, Map.of());
        var library = new FileWordContentTemplates(dir.resolve("records"), null, store);
        Document doc = new Document();
        DocumentBuilder builder = new DocumentBuilder(doc);
        for (String chapter : new String[] {"登录需求", "登录设计"}) {
            builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);
            builder.writeln(chapter);
            builder.getParagraphFormat().clearFormatting();
            builder.writeln("登录资料");
        }
        Path source = dir.resolve("s.docx");
        doc.save(source.toString());
        var imported = library.importWord("样本.docx", ".docx", Files.readAllBytes(source));
        var reports = library.reports();
        var report = reports.create(imported.required("templateId").asText(), "样本");
        String id = report.required("id").asText();
        var request =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("expectedRevision", 0)
                        .put("prompt", "根据登录需求补齐登录设计")
                        .put("sourceSection", imported.at("/sections/0/sourceAnchor").asText())
                        .put("targetSection", imported.at("/sections/1/sourceAnchor").asText());
        assertThrows(
                ConcurrentModificationException.class,
                () ->
                        reports.editPlans()
                                .create(id, request.deepCopy().put("expectedRevision", 3)));
        ObjectNode queued = reports.editPlans().create(id, request);
        String planId = queued.required("id").asText();
        var restored = new FileWordContentTemplates(dir.resolve("records"), null, store).reports();
        ObjectNode result = queued;
        for (int i = 0; i < 200 && !result.path("status").asText().equals("failed"); i++) {
            Thread.sleep(20);
            result = restored.editPlans().get(id, planId);
        }
        assertEquals("failed", result.path("status").asText());
        assertFalse(result.has("checkpoint"));
        assertTrue(result.path("message").asText().contains("模型"), result.toString());
        assertEquals(1, restored.editPlans().list(id).size());
        assertEquals(0, restored.read(id).required("revision").asInt());
        assertThrows(
                IllegalArgumentException.class,
                () -> restored.editPlans().artifact(id, planId, false));
    }
}
