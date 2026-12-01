package cn.bugstack.application.reportagent;

import cn.bugstack.application.template.FileWordFormatTemplates;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

final class ReviewTemplate {
    private static final JsonNode TEMPLATE = load();
    private ReviewTemplate() {}

    private static JsonNode load() {
        try (InputStream in = ReviewTemplate.class.getResourceAsStream("/report-agent/review-template.json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取内置复盘报告结构", e);
        }
    }

    static ArrayNode sections() { return TEMPLATE.required("sections").deepCopy(); }
    static ArrayNode sections(JsonNode record) {
        if (record.has("contentTemplateId")) return record.required("sections").deepCopy();
        return "prototype-outline".equals(record.path("outlinePreset").asText())
                ? TEMPLATE.required("prototypeOutline").deepCopy() : sections();
    }

    static void bindImported(ObjectNode record, JsonNode template) {
        var outline = JSON.createArrayNode();
        String templateId = template.required("templateId").asText();
        for (JsonNode heading : template.required("sections")) {
            String anchor = heading.path("sourceAnchor").asText("");
            if (anchor.isBlank()) continue;
            String sourceId = heading.required("id").asText();
            String number = heading.path("numberLabel").asText("").strip();
            String title = heading.required("title").asText().strip();
            int level = heading.required("level").asInt();
            var section = outline.addObject().put("id", templateId + "-" + sourceId)
                    .put("sourceSectionId", sourceId).put("sourceAnchor", anchor)
                    .put("title", number.isEmpty() ? title : number + " " + title)
                    .put("level", level).put("sourceLevel", level)
                    .put("focus", "摘编所选材料中与本节标题相关的事实、来源和记录。");
            if (!number.isEmpty()) section.put("numberLabel", number);
            for (JsonNode block : heading.path("blocks")) {
                if ("table".equals(block.path("type").asText())) {
                    section.putArray("slots").add("table");
                    break;
                }
            }
        }
        if (outline.isEmpty()) throw new IllegalArgumentException("所选内容模板未识别到章节标题");
        record.put("contentTemplate", "review").put("generationPreference", "review")
                .put("contentTemplateId", templateId).set("contentTemplateName", template.required("name"));
        record.set("sections", outline);
        configure(record, outline);
    }
    static JsonNode documentStandard() { return TEMPLATE.required("documentStandard").deepCopy(); }

    static String sectionOrigin(String id) {
        if (id.equals(ReaderExercise.HISTORY) || id.equals(ReaderExercise.EVIDENCE)
                || id.matches("custom-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return "agent";
        if (!id.startsWith("custom-") || id.matches("custom-reader-[0-9]+")) return "template";
        return "manual";
    }

    static String style(FileWordFormatTemplates styles) throws IOException {
        JsonNode format = TEMPLATE.required("style");
        synchronized (styles) {
            for (JsonNode item : styles.list())
                if (item.path("name").equals(format.get("name"))) return item.get("id").asText();
            return styles.save(null, format).get("id").asText();
        }
    }

    static void configure(ObjectNode record, JsonNode input) {
        if (!input.isArray() || input.isEmpty() || input.size() > 200)
            throw new IllegalArgumentException("请保留 1 至 200 个章节");
        var originals = new java.util.HashMap<String,JsonNode>();
        sections(record).forEach(s -> originals.put(s.get("id").asText(),s));
        Set<String> seen = new HashSet<>(), allowed = new HashSet<>();
        record.get("materialIds").forEach(v -> allowed.add(v.asText()));
        var sections = JSON.createArrayNode();
        var plan = JSON.createArrayNode();
        int previous = 0;
        String[] parentFixtures = new String[10];
        for (JsonNode raw : input) {
            String id = raw.path("id").asText(), title = raw.path("title").asText("").strip();
            JsonNode source = originals.get(id);
            if ((source == null && !id.matches("custom-[a-zA-Z0-9-]{1,70}")) || !seen.add(id)
                    || title.isEmpty() || title.length() > 512 || !raw.path("level").isIntegralNumber())
                throw new IllegalArgumentException("请检查章节标识、标题和层级");
            int level = raw.get("level").asInt();
            boolean importedLevel = source != null && source.has("sourceAnchor")
                    && level == source.path("sourceLevel").asInt(source.path("level").asInt());
            if (level < 1 || level > 9 || (level > previous + 1 && !importedLevel))
                throw new IllegalArgumentException("章节层级不连续，请先设置上级标题");
            previous = level;
            ObjectNode section = source == null ? JSON.createObjectNode().put("id",id).put("focus","整理所选材料中的文档记录")
                    : source.deepCopy();
            section.put("title",title).put("level",level);
            if(record.has("exercise") && Set.of("custom-reader-3","custom-reader-5",ReaderExercise.HISTORY).contains(id))section.putArray("slots").add("table");
            if (!section.has("fixture") && parentFixtures[level-1] != null) section.put("fixture",parentFixtures[level-1]);
            parentFixtures[level] = section.path("fixture").textValue();
            if (!section.has("fixture")) {
                String focus = raw.path("focus").asText(section.path("focus").asText("核对本节来源文件的名称、版本和归档状态")).strip();
                if (focus.isEmpty() || focus.length() > 240) throw new IllegalArgumentException("请填写本节编写重点（240 字以内）");
                section.put("focus",focus);
            }
            var ids = section.putArray("materialIds");
            if(raw.has("requiredSources")){
                JsonNode required=raw.get("requiredSources");
                if(!required.isArray()||required.size()>25)throw new IllegalArgumentException("本节最多指定 25 个必需材料文件名");
                var names=section.putArray("requiredSources");Set<String> unique=new HashSet<>();
                for(JsonNode n:required){
                    if(!n.isTextual()||n.asText().isBlank()||n.asText().length()>180)throw new IllegalArgumentException("必需材料文件名无效");
                    if(unique.add(n.asText().strip()))names.add(n.asText().strip());
                }
            }
            if (raw.has("materialIds")) {
                if (!raw.get("materialIds").isArray()) throw new IllegalArgumentException("章节材料选择无效");
                var included = new HashSet<String>();
                for (JsonNode m : raw.get("materialIds")) {
                    if (!allowed.contains(m.asText()) || !included.add(m.asText())) throw new IllegalArgumentException("章节引用了未选用或重复的材料");
                    ids.add(m.asText());
                }
            }
            sections.add(section);plan.add(title);
        }
        record.set("sections",sections);record.set("plan",plan);
    }

    static JsonNode selectedMaterials(JsonNode section, JsonNode[] ancestors) {
        int level = section.required("level").asInt();
        java.util.Arrays.fill(ancestors, level, ancestors.length, null);
        JsonNode ids = section.path("materialIds");
        for (int parent = level - 1; ids.isEmpty() && parent >= 0; parent--) {
            if (ancestors[parent] != null) ids = ancestors[parent];
        }
        ancestors[level] = ids;
        return ids;
    }

    static void checkSources(JsonNode record,JsonNode materials){
        var names=new java.util.HashMap<String,String>();
        materials.forEach(m->names.put(m.path("id").asText(),m.path("name").asText()));
        JsonNode[] inherited=new JsonNode[10];inherited[0]=record.required("materialIds");
        for(JsonNode section:record.path("sections")){
            var ids=selectedMaterials(section,inherited);
            if(section.has("fixture"))continue;
            var bound=new HashSet<String>();ids.forEach(id->bound.add(names.get(id.asText())));
            for(JsonNode req:section.path("requiredSources"))if(!bound.contains(req.asText()))
                throw new IllegalArgumentException("「"+section.get("title").asText()+"」缺少必需材料："+req.asText());
        }
    }
}
