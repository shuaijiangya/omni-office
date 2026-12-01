package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Paragraphs are the editing units. Native text positions remain the Word formatting units. */
final class WordReportParagraphs {
    private final JsonNode bindings;
    private final Map<String,List<String>> slots = new LinkedHashMap<>();
    final ObjectNode paragraphs = JsonNodeFactory.instance.objectNode();

    WordReportParagraphs(JsonNode record) {
        bindings = record.at("/format/bindings");
        Map<String,String> owners = new LinkedHashMap<>();
        for (JsonNode section : record.path("sections")) {
            String heading = section.required("sourceAnchor").asText();
            owners.put(heading,heading);
            for (JsonNode block : section.path("blocks")) owners.put(block.path("sourceAnchor").asText(),heading);
        }
        bindings.fields().forEachRemaining(entry -> slots.computeIfAbsent(entry.getValue().required("anchor").asText(),
                ignored -> new ArrayList<>()).add(entry.getKey()));
        slots.forEach((anchor, ids) -> {
            int cell = anchor.indexOf("-r");
            String owner = owners.getOrDefault(cell < 0 ? anchor : anchor.substring(0,cell), "");
            StringBuilder text = new StringBuilder();
            for (String id : ids) text.append(bindings.get(id).required("text").asText());
            paragraphs.putObject(anchor).put("section",owner).put("text",text.toString());
        });
    }

    ObjectNode modelContext(JsonNode sections, String prompt) {
        ObjectNode context = JsonNodeFactory.instance.objectNode();
        var outline = context.putArray("sections");
        var positions = context.putObject("bindings");
        // An explicit whole-section rewrite is scoped to its body and descendants. Other requests
        // may refer to several chapters or specify a new title, and need the complete outline.
        String requested = prompt.strip().replaceFirst("^(?:请|请帮我|帮我)?(?:修改|改写|重写|润色|完善|扩写)\\s*", "")
                .replaceFirst("(?:章节|一节|部分)?的内容[。！.! ]*$","").replaceAll("[《》「」“”\\s]","");
        int match = -1;
        for (int i = 0; i < sections.size(); i++) {
            String title = sections.get(i).path("title").asText().replaceAll("\\s","");
            String shortTitle = title.replaceFirst("^(?:[（(][一二三四五六七八九十百0-9]+[）)]|[一二三四五六七八九十百0-9]+[、.．])","");
            if (!requested.isEmpty() && (requested.equals(title) || requested.equals(shortTitle))) {
                if (match >= 0) { match = -1; break; }
                match = i;
            }
        }
        java.util.Set<String> included = new java.util.HashSet<>();
        for (int i = Math.max(0,match); i < sections.size(); i++) {
            JsonNode section = sections.get(i);
            if (match >= 0 && i > match && section.path("level").asInt() <= sections.get(match).path("level").asInt()) break;
            String anchor = section.required("sourceAnchor").asText();
            included.add(anchor);
            outline.addObject().put("anchor",anchor).put("title",section.path("title").asText());
        }
        final boolean scoped = match >= 0;
        paragraphs.fields().forEachRemaining(e -> {
            if (!scoped || (included.contains(e.getValue().path("section").asText()) && !included.contains(e.getKey())))
                positions.set(e.getKey(),e.getValue());
        });
        return context;
    }

    ObjectNode draftContext(JsonNode record, String prompt) {
        JsonNode sections=record.required("sections");
        var context=modelContext(sections,prompt);
        var positions=(ObjectNode)context.required("bindings");
        // Structural instructions often include additional details after a quoted chapter name.
        // Include its prose and the full outline for positioning without sending unrelated text.
        Set<String> named=new java.util.HashSet<>();
        String compact=prompt.replaceAll("\\s","");
        for (JsonNode section:sections) {
            String title=section.path("title").asText().replaceAll("\\s","");
            String shortTitle=title.replaceFirst("^(?:[（(][一二三四五六七八九十百0-9]+[）)]|[一二三四五六七八九十百0-9]+[、.．])","");
            if (!shortTitle.isEmpty() && (compact.contains(title) || compact.contains(shortTitle)))
                named.add(section.required("sourceAnchor").asText());
        }
        if (!named.isEmpty() && !compact.contains("全文") && compact.matches("(?s).*(扩写|压缩|缩写|拆分|合并|新增.{0,12}[章节]|增加.{0,12}[章节]).*")) {
            positions.removeAll();
            paragraphs.fields().forEachRemaining(e -> {
                if (named.contains(e.getValue().path("section").asText())) positions.set(e.getKey(),e.getValue());
            });
        }
        var outline=context.putArray("sections");
        for (JsonNode s:sections) outline.addObject().put("anchor",s.required("sourceAnchor").asText())
                .put("level",s.required("level").asInt()).put("title",s.required("title").asText());
        var groups=context.putObject("sectionTextGroups");
        record.at("/format/sectionTextGroups").fields().forEachRemaining(e->{
            var anchors=e.getValue().required("anchors");
            if (positions.has(anchors.isEmpty()?e.getKey():anchors.get(0).asText())) groups.set(e.getKey(),e.getValue());
        });
        return context;
    }

    /**
     * 生成单个章节的模型上下文。正文策略只暴露可编辑正文，填表策略只暴露本章单元格。
     * @param record 与构造时相同的文档记录
     * @param chapter 原件中的章节标题锚点
     * @param mode 正文 rewrite 或填表 fill
     * @return 同时用于约束模型输入和验证返回锚点的上下文
     * @throws IllegalArgumentException 章节不存在或策略无效
     */
    ObjectNode chapterContext(JsonNode record,String chapter,String mode) {
        if (!Set.of("rewrite","fill").contains(mode)) throw new IllegalArgumentException("未知章节生成策略");
        var context=JsonNodeFactory.instance.objectNode().put("chapter",chapter);
        var outline=context.putArray("sections");
        for (JsonNode s:record.path("sections")) if (chapter.equals(s.path("sourceAnchor").asText()))
            outline.addObject().put("anchor",chapter).put("title",s.path("title").asText()).put("level",s.path("level").asInt());
        if (outline.isEmpty()) throw new IllegalArgumentException("所选章节不存在");
        var groups=context.putObject("sectionTextGroups");
        var positions=context.putObject("bindings");
        if ("rewrite".equals(mode)) {
            record.at("/format/sectionTextGroups").fields().forEachRemaining(entry -> {
                if (!chapter.equals(entry.getValue().path("section").asText())) return;
                groups.set(entry.getKey(),entry.getValue());
                for (JsonNode anchor:entry.getValue().path("anchors"))
                    if (paragraphs.has(anchor.asText())) positions.set(anchor.asText(),paragraphs.get(anchor.asText()));
            });
        } else paragraphs.fields().forEachRemaining(entry -> {
            if (entry.getKey().contains("-r") && chapter.equals(entry.getValue().path("section").asText()))
                positions.set(entry.getKey(),entry.getValue());
        });
        return context;
    }

    ObjectNode nativeEdits(JsonNode changes) {
        if (!changes.isObject()) throw new IllegalArgumentException("段落修改必须包含位置与新文字");
        var result = JsonNodeFactory.instance.objectNode();
        changes.fields().forEachRemaining(e -> {
            String anchor = e.getKey();
            if (!slots.containsKey(anchor) || !e.getValue().isTextual())
                throw new IllegalArgumentException("段落位置或文字无效");
            String oldText = paragraphs.get(anchor).required("text").asText();
            String newText = e.getValue().textValue();
            if (oldText.equals(newText)) return;
            List<String> ids = slots.get(anchor);
            if (ids.size()==1 || oldText.isEmpty()) {
                result.put(ids.get(0),newText);
                return;
            }
            // Preserve common prefix and suffix in their original runs, including a fragment
            // straddling either boundary. Split the replacement using Unicode code point offsets.
            int[] before = oldText.codePoints().toArray(), after = newText.codePoints().toArray();
            int prefix = 0, suffix = 0;
            while (prefix < before.length && prefix < after.length && before[prefix]==after[prefix]) prefix++;
            while (suffix < Math.min(before.length,after.length)-prefix
                    && before[before.length-1-suffix]==after[after.length-1-suffix]) suffix++;
            int oldEnd = 0, start = 0;
            for (String id : ids) {
                String original = bindings.get(id).required("text").asText();
                oldEnd += original.codePointCount(0,original.length());
                int end;
                if (oldEnd==before.length) end=after.length;
                else if (oldEnd<=prefix) end=oldEnd;
                else if (oldEnd>=before.length-suffix) end=after.length-(before.length-oldEnd);
                else end=prefix+(int)((long)(oldEnd-prefix)*(after.length-prefix-suffix)/(before.length-prefix-suffix));
                String part = new String(after,start,end-start);
                if (!original.equals(part)) result.put(id,part);
                start=end;
            }
        });
        return result;
    }
}
