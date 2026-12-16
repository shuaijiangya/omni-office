package cn.bugstack.application.reportagent;

import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ReviewOutlineTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();

    @Test void outlineUsesSelectedMaterialsAndLocksFixturesToTheirSlots() throws Exception {
        var service = new AgentReports(dir.resolve("agent"), WordWorkspaceStores.open(dir, Map.of()),
                new FileWordFormatTemplates(dir.resolve("formats")), request -> {
            var response = json.createObjectNode();
            var items = response.putArray("items");
            for (JsonNode section : request.getContext().path("sections")) {
                assertFalse(section.has("title"));
                var entry = items.addObject().put("id", section.get("id").asText())
                        .put("paragraph", "根据本次提供的文档整理。" + section.get("id").asText());
                if (section.path("table").asBoolean()) {
                    var rows = entry.putArray("rows");
                    rows.addArray().add("材料").add("核对结果");
                    rows.addArray().add("周报").add("已记录");
                }
            }
            return response.toString();
        });
        var defaults = AgentRoutes.dispatch(service, "/review-template/materials", "POST", json.createObjectNode()).json;
        assertEquals(2, defaults.path("materials").size());
        var input = json.createObjectNode().put("contentTemplate", "review").put("title", "模板联测");
        var ids = input.putArray("materialIds");
        defaults.path("materials").forEach(m -> ids.add(m.get("id")));
        var report = service.create(input);
        var sections = report.withArray("sections");
        assertEquals(60, sections.size());
        String id = report.path("id").asText();
        var one = (ObjectNode) sections.get(1);
        one.put("title", "新版阅读说明").putArray("materialIds").add(ids.get(1));
        var save = json.createObjectNode().put("revision", 1);
        save.set("sections", sections);
        var saved = service.save(id, save);
        var blocks = service.generate(id, json.createObjectNode().set("revision", saved.get("revision"))).withArray("blocks");
        assertEquals(60, count(blocks,"heading"));
        assertEquals(30, count(blocks,"table"));
        assertEquals(2, count(blocks,"image"));
        assertTrue(blocks.findValuesAsText("text").contains("新版阅读说明"));
        assertEquals(Set.of("QA-A","QA-B","QA-C"), blocks.findValuesAsText("fixture").stream().collect(Collectors.toSet()));
        assertTrue(blocks.findValuesAsText("caption").stream().allMatch(c -> c.contains("固定模拟数据")));
        var bad = json.createObjectNode().put("revision", 3);
        one.putArray("materialIds").add("unknown");bad.set("sections", sections);
        assertThrows(IllegalArgumentException.class, () -> service.save(id,bad));
        var revised=service.save(id,json.createObjectNode().put("revision",3).put("prompt","改写为交付摘要"));
        assertTrue(revised.path("needsGeneration").asBoolean());
        assertThrows(IllegalArgumentException.class, () -> service.confirm(id,json.createObjectNode().put("revision",4)));
    }

    private static long count(JsonNode blocks, String type) {
        return blocks.findValuesAsText("type").stream().filter(type::equals).count();
    }
}
