package cn.bugstack.application.reportagent;

import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentReportsTest {
    @TempDir Path dir;
    final ObjectMapper json=new ObjectMapper();
    ObjectNode rev(int n){return json.createObjectNode().put("revision",n);}

    @Test void savedGenerationChoiceOverridesThePromptDefaultWithoutChangingTheConfirmedDocument() throws Exception {
        var store = WordWorkspaceStores.open(dir, Map.of());
        var styles = new FileWordFormatTemplates(dir.resolve("styles"));
        var service = new AgentReports(dir.resolve("agent"), store, styles, null);
        var material = service.upload("周报.txt", "周报原文。".getBytes(StandardCharsets.UTF_8));
        var input = json.createObjectNode().put("prompt", "按章节摘编。");
        input.putArray("materialIds").add(material.get("id"));
        var plan = service.create(input);
        String id = plan.get("id").asText();
        assertThrows(IllegalArgumentException.class,
                () -> service.save(id, rev(1).put("generationPreference", "unknown")));
        var saved = service.save(id, rev(1).put("generationPreference", "source"));
        assertEquals("source", service.get(id).path("generationPreference").asText());
        var draft = service.generate(id, rev(saved.get("revision").asInt()));
        assertEquals("source", draft.get("mode").asText());
        var frozen = service.confirm(id, rev(draft.get("revision").asInt()).put("templateId", "SRS"));
        int version = frozen.get("confirmedRevision").asInt();
        byte[] word = service.version(id, version);
        var next = service.save(id, rev(version).put("generationPreference", "prompt"));
        assertEquals("confirmed", next.get("status").asText());
        assertEquals("source", next.get("mode").asText());
        assertArrayEquals(word, service.export(id, rev(next.get("revision").asInt())));
    }

    @Test void historyActionsPreserveConfirmedContentAndDeleteOnlyTheSelectedConversation() throws Exception {
        var store = WordWorkspaceStores.open(dir, Map.of());
        var styles = new FileWordFormatTemplates(dir.resolve("styles"));
        var service = new AgentReports(dir.resolve("agent"), store, styles, null);
        var material = service.upload("校对.txt", "校对记录。".getBytes(StandardCharsets.UTF_8));
        var create = json.createObjectNode().put("title", "周报");
        create.putArray("materialIds").add(material.get("id"));
        var plan = service.create(create);
        var other = service.create(create);
        String id = plan.get("id").asText(), path = "/reports/" + id;
        var draft = service.generate(id, rev(plan.get("revision").asInt()).put("mode", "source"));
        var approved = service.confirm(id, rev(draft.get("revision").asInt()).put("templateId", "SRS"));
        int version = approved.get("confirmedRevision").asInt();
        byte[] document = service.version(id, version);
        var renamed = AgentRoutes.dispatch(service, path + "/name", "PUT", rev(version).put("name", "已校对的周报")).json;
        assertEquals("周报", renamed.get("title").asText());
        assertEquals("已校对的周报", renamed.get("conversationName").asText());
        assertEquals("confirmed", renamed.get("status").asText());
        assertTrue(service.reports().findValuesAsText("conversationName").contains("已校对的周报"));
        assertArrayEquals(document, service.export(id, rev(renamed.get("revision").asInt())));
        assertThrows(ConcurrentModificationException.class,
                () -> AgentRoutes.dispatch(service, path, "DELETE", rev(version)));
        assertArrayEquals(document, service.version(id, version));
        var deletion = rev(renamed.get("revision").asInt());
        assertEquals(200, AgentRoutes.dispatch(service, path, "DELETE", deletion).status);
        assertEquals(200, AgentRoutes.dispatch(service, path, "DELETE", deletion).status);
        assertThrows(java.nio.file.NoSuchFileException.class, () -> service.version(id, version));
        assertFalse(java.nio.file.Files.exists(dir.resolve("agent/exports").resolve(id)));
        assertEquals(1, service.reports().size());
        assertEquals(other.get("id"), service.reports().get(0).get("id"));
        assertEquals(material.get("id"), service.material(material.get("id").asText()).get("id"));
    }

    @Test void worksAcrossRestartAndExportsOnlyConfirmedContent() throws Exception {
        var store=WordWorkspaceStores.open(dir,Map.of());
        var formats=new FileWordFormatTemplates(dir.resolve("word-style-templates"));
        var service=new AgentReports(dir.resolve("report-agent"),store,formats,null);
        var material=service.upload("检查.md","# 检查结果\n\n抽查六份。".getBytes(StandardCharsets.UTF_8));
        var request=json.createObjectNode().put("title","质量复盘").put("prompt","沿用原文");
        request.putArray("materialIds").add(material.path("id").asText());
        var plan=service.create(request);
        String id=plan.path("id").asText();int revision=plan.path("revision").asInt();
        var draft=service.generate(id,rev(revision).put("mode","source"));
        assertEquals("draft",draft.path("status").asText());
        assertThrows(ConcurrentModificationException.class,()->service.save(id,rev(revision).put("title","冲突")));
        assertThrows(IllegalArgumentException.class,()->service.export(id,rev(revision+1).put("templateId","SRS")));
        var edit=rev(revision+1);
        var blocks=draft.withArray("blocks").deepCopy();((ObjectNode)blocks.get(1)).put("text","人工确认五份通过。");
        edit.set("blocks",blocks);
        var saved=service.save(id,edit);assertEquals("人工确认五份通过。",saved.at("/blocks/1/text").asText());
        var frozen=service.confirm(id,rev(saved.path("revision").asInt()).put("templateId","SRS"));
        var latest=rev(frozen.path("revision").asInt()).put("templateId","SRS");
        var bytes=service.export(id,latest);
        var reopened=new AgentReports(dir.resolve("report-agent"),WordWorkspaceStores.open(dir,Map.of()),formats,null);
        assertArrayEquals(bytes,reopened.export(id,latest));
        assertThrows(IllegalArgumentException.class,()->reopened.export(id,latest.deepCopy().put("templateId","SDD")));
        assertEquals("confirmed",reopened.get(id).path("status").asText());
        assertEquals(1,reopened.reports().size());
        assertEquals(1,reopened.materials().size());
    }
}
