package cn.bugstack.application.template;

import cn.bugstack.application.template.importer.WordParagraphStyle;
import cn.bugstack.office.docx.style.FormFormatStandard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Effective editing coordinates in a frozen Word and its current report draft. */
final class WordEditDocument {
    static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final JsonNode SIZES = FormFormatStandard.catalog().at("/options/namedSizesPt");
    private static final String FRONT = "frontMatter";
    private final ObjectNode source, draft;
    private final JsonNode nativeParagraphs, groups;
    private final WordEditStyles styles;
    private final Map<String, String> containingGroup = new HashMap<>();
    private final Map<String, JsonNode> originalBlocks = new HashMap<>();
    private final Map<String, Paragraph> paragraphs = new HashMap<>();
    private final Map<String, WordEditTable> tables = new HashMap<>();
    private final ObjectNode result = JSON.objectNode();

    static ObjectNode view(ObjectNode source, ObjectNode draft) {
        return new WordEditDocument(source, draft, new WordEditStyles(source, draft)).result;
    }

    static ObjectNode apply(ObjectNode source, ObjectNode draft, JsonNode operations) {
        if (!operations.isArray()) throw new IllegalArgumentException("编辑操作须为数组");
        ObjectNode working = draft.deepCopy();
        var seen = new HashSet<String>();
        // Check preconditions against the captured version. Adjacent appends can share its row
        // count.
        var initial = new WordEditDocument(source, working, null);
        for (JsonNode op : operations) {
            if (op.has("id") && !seen.add(op.path("id").asText()))
                throw new IllegalArgumentException("同一提案操作重复");
            initial.check(op);
        }
        // Fixed rows following an existing repeat range move when new rows are appended.
        // Resolve all edits to existing cells before inserting into that range.
        var insertions = new ArrayList<JsonNode>();
        var appends = new ArrayList<JsonNode>();
        for (JsonNode op : operations) {
            switch (op.path("type").asText()) {
                case "appendRow":
                    appends.add(op);
                    break;
                case "insertParagraphAfter":
                    insertions.add(op);
                    break;
                default:
                    initial.edit(op);
            }
        }
        for (JsonNode insert : insertions) initial.edit(insert);
        if (!appends.isEmpty()) {
            // A newly bound raw table seeds its retained row from the effective text after edits.
            var updated =
                    operations.size() == appends.size()
                            ? initial
                            : new WordEditDocument(source, working, null);
            for (JsonNode append : appends) updated.edit(append);
        }
        return working;
    }

    private WordEditDocument(ObjectNode source, ObjectNode draft, WordEditStyles styles) {
        this.source = source;
        this.draft = draft;
        this.styles = styles;
        nativeParagraphs = new WordReportParagraphs(source).paragraphs;
        groups = source.at("/format/sectionTextGroups");
        groups.fields()
                .forEachRemaining(
                        e ->
                                e.getValue()
                                        .path("anchors")
                                        .forEach(a -> containingGroup.put(a.asText(), e.getKey())));
        ArrayNode sections = result.putArray("sections");
        if (!source.path("frontMatter").isEmpty()) {
            var front =
                    JSON.objectNode()
                            .put("sourceAnchor", FRONT)
                            .put("title", "正文前内容")
                            .put("level", 1);
            front.set("blocks", source.path("frontMatter"));
            section(sections, front, new TreeMap<>());
        }
        var ancestry = new TreeMap<Integer, String>();
        for (JsonNode section : source.path("sections")) section(sections, section, ancestry);
        // Existing manually added chapters participate in coverage and can receive paragraph
        // corrections.
        for (int i = 0; i < draft.path("addedChapters").size(); i++) addChapter(sections, i);
    }

    private void addChapter(ArrayNode sections, int index) {
        JsonNode chapter = draft.path("addedChapters").get(index);
        String owner = chapter.path("afterSection").asText();
        int pos = 0;
        while (pos < sections.size() && !owner.equals(sections.get(pos).path("anchor").asText()))
            pos++;
        if (pos == sections.size()) return;
        JsonNode sibling = sections.get(pos++);
        int level = sibling.path("level").asInt();
        while (pos < sections.size()
                && (sections.get(pos).path("level").asInt() > level
                        || owner.equals(sections.get(pos).path("afterSection").asText()))) pos++;
        String title = chapter.path("title").asText(), anchor = "chapter~" + index;
        String parent = sibling.path("path").asText();
        int slash = parent.lastIndexOf(" / ");
        ObjectNode target =
                JSON.objectNode()
                        .put("anchor", anchor)
                        .put("title", title)
                        .put("level", level)
                        .put("path", (slash < 0 ? "" : parent.substring(0, slash + 3)) + title)
                        .put("afterSection", owner);
        ArrayNode blocks = target.putArray("blocks");
        for (int i = 0; i < chapter.path("paragraphs").size(); i++) {
            String id = chapter.path("paragraphIds").path(i).asText(anchor + "~p" + i);
            var p =
                    blocks.addObject()
                            .put("anchor", id)
                            .put("type", "paragraph")
                            .put("text", chapter.path("paragraphs").get(i).asText());
            JsonNode style = chapter.path("paragraphStyleById").path(id);
            if (style.isObject()) p.set("style", namedSize(((ObjectNode) style).deepCopy()));
            paragraphs.put(id, new Paragraph(p, null, index, i));
        }
        sections.insert(pos, target);
    }

    private void section(ArrayNode list, JsonNode section, TreeMap<Integer, String> ancestry) {
        String anchor = section.path("sourceAnchor").asText();
        String title = text(anchor, section.path("title").asText());
        String label = section.path("numberLabel").asText("").strip();
        if (!label.isEmpty() && !title.stripLeading().startsWith(label))
            title = label + " " + title;
        int level = section.path("level").asInt(1);
        ancestry.tailMap(level).clear();
        ancestry.put(level, title);
        var destination =
                list.addObject()
                        .put("anchor", anchor)
                        .put("title", title)
                        .put("path", String.join(" / ", ancestry.values()))
                        .put("level", level);
        var output = destination.putArray("blocks");
        JsonNode input = section.path("blocks");
        for (JsonNode b : input) originalBlocks.put(b.path("sourceAnchor").asText(), b);
        if (groups.has(anchor) && groups.get(anchor).path("anchors").isEmpty()) {
            paragraphs.put(
                    anchor,
                    new Paragraph(
                            JSON.objectNode().put("anchor", anchor).put("text", title),
                            anchor,
                            -1,
                            -1));
            emitGroup(anchor, output);
        }
        Set<String> emitted = new HashSet<>();
        String caption = "";
        for (JsonNode block : input) {
            String id = block.path("sourceAnchor").asText(), group = containingGroup.get(id);
            if ("table".equals(block.path("type").asText())) {
                WordEditTable.collect(
                        block,
                        caption,
                        draft,
                        nativeParagraphs,
                        source.at("/paragraphStyles/byAnchor"),
                        styles,
                        output,
                        tables);
                caption = "";
            } else {
                String body = text(id, block.path("text").asText());
                caption =
                        body.matches("(?is)^(?:表|table)\\s*(?:[0-9一二三四五六七八九十]+|[A-Za-z]\\d).*")
                                ? body.strip()
                                : "";
                if (group == null) emitParagraph(output, id, body, null, -1, block, null);
                else if (emitted.add(group)) emitGroup(group, output);
            }
        }
    }

    private void emitGroup(String group, ArrayNode output) {
        JsonNode lines = draft.path("sectionEdits").get(group);
        if (lines == null) {
            for (JsonNode id : groups.path(group).path("anchors")) {
                String a = id.asText();
                emitParagraph(
                        output,
                        a,
                        text(a, nativeParagraphs.path(a).path("text").asText()),
                        group,
                        -1,
                        originalBlocks.get(a),
                        null);
            }
            return;
        }
        String donor = groups.path(group).path("anchors").path(0).asText("");
        for (JsonNode line : lines)
            if (line.has("anchor")) {
                donor = line.path("anchor").asText();
                break;
            }
        for (int i = 0; i < lines.size(); i++) {
            JsonNode line = lines.get(i);
            String a =
                    line.path("anchor").asText(line.path("editAnchor").asText(group + "~line" + i));
            JsonNode inherited = line.get("style");
            if (styles != null && !line.has("anchor")) {
                var previous = paragraphs.get(line.path("afterAnchor").asText(donor));
                ObjectNode combined = styles.paragraph(donor);
                if (previous != null) merge(combined, previous.block.get("style"));
                merge(combined, inherited);
                inherited = combined;
            }
            emitParagraph(
                    output,
                    a,
                    line.path("text").asText(),
                    group,
                    i,
                    originalBlocks.get(a),
                    inherited);
            donor = a;
        }
    }

    private void emitParagraph(
            ArrayNode output,
            String anchor,
            String text,
            String group,
            int index,
            JsonNode original,
            JsonNode style) {
        ObjectNode item =
                output.addObject()
                        .put("anchor", anchor)
                        .put("type", "paragraph")
                        .put("text", text)
                        .put("editable", group != null);
        if (original != null && original.has("styleRef"))
            item.set("styleRef", original.get("styleRef"));
        ObjectNode settings = styles == null ? JSON.objectNode() : styles.paragraph(anchor);
        merge(settings, source.at("/paragraphStyles/byAnchor").get(anchor));
        merge(settings, draft.at("/paragraphStyles/byAnchor").get(anchor));
        merge(settings, style);
        if (!settings.isEmpty()) item.set("style", namedSize(settings));
        paragraphs.put(anchor, new Paragraph(item, group, -1, index));
    }

    String text(String anchor, String fallback) {
        return draft.path("paragraphEdits").path(anchor).asText(fallback);
    }

    private static void merge(ObjectNode into, JsonNode settings) {
        if (settings != null && settings.isObject()) into.setAll((ObjectNode) settings);
    }

    static ObjectNode style(JsonNode op) {
        JsonNode requested = op.path("style");
        if (!requested.isObject() || requested.isEmpty())
            throw new IllegalArgumentException("需要指定样式属性");
        ObjectNode style = ((ObjectNode) requested).deepCopy();
        if (style.has("inheritFrom")
                && !style.remove("inheritFrom").asText().equals(op.path("anchor").asText()))
            throw new IllegalArgumentException("只能沿用选定位置的原样式");
        if (style.has("eastAsiaFont")) style.set("eastAsia", style.remove("eastAsiaFont"));
        if (style.has("latinFont")) style.set("latin", style.remove("latinFont"));
        if (style.has("namedSize")) {
            JsonNode size = SIZES.get(style.remove("namedSize").asText());
            if (size == null
                    || (style.has("sizePt") && style.path("sizePt").asDouble() != size.asDouble()))
                throw new IllegalArgumentException("字号不在样式字典中或与磅值冲突");
            style.set("sizePt", size);
        }
        WordParagraphStyle.validate(style);
        return style;
    }

    static ObjectNode namedSize(ObjectNode resolved) {
        resolved.remove("namedSize");
        if (!resolved.has("sizePt")) return resolved;
        var names = SIZES.fields();
        while (names.hasNext()) {
            var item = names.next();
            if (item.getValue().asDouble() == resolved.path("sizePt").asDouble()) {
                resolved.put("namedSize", item.getKey());
                break;
            }
        }
        return resolved;
    }

    private void check(JsonNode op) {
        String a = op.path("anchor").asText(), type = op.path("type").asText();
        if (op.has("style")) style(op);
        if (tables.containsKey(a)) {
            tables.get(a).check(op);
            return;
        }
        Paragraph p = paragraphs.get(a);
        if (p == null) throw new IllegalArgumentException("找不到当前段落或表格：" + a);
        if (!Set.of("setStyle", "replaceParagraph", "insertParagraphAfter").contains(type))
            throw new IllegalArgumentException("操作不适用于选定段落：" + type);
        if (p.group == null && p.chapter < 0)
            throw new IllegalArgumentException("段落包含域、题注或无法原位编辑的对象");
        if (op.has("expectedText") && !p.block.path("text").equals(op.get("expectedText")))
            throw new IllegalArgumentException("段落内容已变化，请重新核对：" + a);
        if (!"setStyle".equals(type)) singleLine(op.path("text"));
        if ("setStyle".equals(type)) style(op);
        if (a.equals(p.group)
                && groups.path(a).path("anchors").isEmpty()
                && !"insertParagraphAfter".equals(type))
            throw new IllegalArgumentException("空章节仅可插入正文");
    }

    private void edit(JsonNode op) {
        String a = op.path("anchor").asText(), type = op.path("type").asText();
        if (tables.containsKey(a)) {
            tables.get(a).edit(op);
            return;
        }
        Paragraph p = paragraphs.get(a);
        if (p == null) throw new IllegalArgumentException("目标段落已变化：" + a);
        if (p.chapter >= 0) {
            var chapter = (ObjectNode) draft.path("addedChapters").get(p.chapter);
            var lines = (ArrayNode) chapter.required("paragraphs");
            var ids = chapter.withArray("paragraphIds");
            while (ids.size() < lines.size()) ids.add("chapter~" + p.chapter + "~p" + ids.size());
            String target = a;
            if ("insertParagraphAfter".equals(type)) {
                int at = 0;
                while (at < ids.size() && !a.equals(ids.get(at).asText())) at++;
                if (at == ids.size()) throw new IllegalArgumentException("新增章节段落已变化");
                at++;
                while (at < ids.size()
                        && a.equals(
                                chapter.path("paragraphAfter").path(ids.get(at).asText()).asText()))
                    at++;
                target = newId(a, op, lines.size());
                lines.insert(at, op.path("text").asText());
                ids.insert(at, target);
                chapter.with("paragraphAfter").put(target, a);
            } else if (!"setStyle".equals(type)) lines.set(p.index, op.path("text"));
            if (op.has("style")) chapter.with("paragraphStyleById").with(target).setAll(style(op));
            return;
        }
        boolean insertion = "insertParagraphAfter".equals(type);
        if (insertion || p.index >= 0) {
            ArrayNode lines = lines(p.group);
            int n = p.index;
            if (insertion || n < 0) {
                n = -1;
                for (int i = 0; i < lines.size(); i++)
                    if (a.equals(
                            lines.get(i)
                                    .path("anchor")
                                    .asText(lines.get(i).path("editAnchor").asText()))) {
                        n = i;
                        break;
                    }
                if (n < 0 && !groups.path(p.group).path("anchors").isEmpty())
                    throw new IllegalArgumentException("目标段落已变化");
            }
            if (insertion) {
                int at = n + 1;
                while (at < lines.size() && a.equals(lines.get(at).path("afterAnchor").asText()))
                    at++;
                ObjectNode line =
                        JSON.objectNode()
                                .put("editAnchor", newId(a, op, lines.size()))
                                .put("afterAnchor", a)
                                .put("text", op.path("text").asText());
                if (op.has("style")) line.set("style", style(op));
                lines.insert(at, line);
                return;
            }
            ObjectNode line = (ObjectNode) lines.get(n);
            if (!"setStyle".equals(type)) line.set("text", op.get("text"));
            if (op.has("style") && !line.has("anchor")) line.with("style").setAll(style(op));
            else if (op.has("style")) applyOriginalStyle(a, op);
        } else {
            if (!"setStyle".equals(type)) draft.with("paragraphEdits").set(a, op.get("text"));
            if (op.has("style")) applyOriginalStyle(a, op);
        }
    }

    private void applyOriginalStyle(String a, JsonNode op) {
        ObjectNode merged = JSON.objectNode();
        merge(merged, source.at("/paragraphStyles/byAnchor").get(a));
        merge(merged, draft.at("/paragraphStyles/byAnchor").get(a));
        merged.setAll(style(op));
        draft.with("paragraphStyles").with("byAnchor").set(a, merged);
    }

    private ArrayNode lines(String group) {
        var edits = draft.with("sectionEdits");
        if (edits.has(group)) {
            var existing = (ArrayNode) edits.get(group);
            for (int i = 0; i < existing.size(); i++) {
                var line = (ObjectNode) existing.get(i);
                if (!line.has("anchor") && !line.has("editAnchor"))
                    line.put("editAnchor", group + "~line" + i);
            }
            return existing;
        }
        var lines = edits.putArray(group);
        for (JsonNode key : groups.path(group).path("anchors")) {
            String a = key.asText();
            lines.addObject()
                    .put("anchor", a)
                    .put("text", text(a, nativeParagraphs.path(a).path("text").asText()));
            draft.with("paragraphEdits").remove(a);
        }
        return lines;
    }

    private static String newId(String a, JsonNode op, int position) {
        String key =
                a + "|" + op.path("id").asText() + "|" + op.path("text").asText() + "|" + position;
        return "new-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static void singleLine(JsonNode value) {
        if (!value.isTextual()
                || value.asText().isBlank()
                || value.asText().contains("\n")
                || value.asText().contains("\r"))
            throw new IllegalArgumentException("正文操作须提交一个非空段落");
    }

    private static class Paragraph {
        final ObjectNode block;
        final String group;
        final int chapter, index;

        Paragraph(ObjectNode block, String group, int chapter, int index) {
            this.block = block;
            this.group = group;
            this.chapter = chapter;
            this.index = index;
        }
    }
}
