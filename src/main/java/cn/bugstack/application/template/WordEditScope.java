package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves only unique addresses. Section IDs and table ordinals are interpreted inside the
 * selected document.
 */
final class WordEditScope {
    private static final Pattern SOURCE =
            Pattern.compile(
                    "(?:根据|依据|参照|参考|基于|取自|来源于|从|按照|识别|提取|读取|梳理)(.+?)(?:[,，。；;]|(?:来|以)?(?:补齐|补全|补到|补入|补充|填写|填入|填充|完善|生成|更新|修订|编辑|修改|改写|写入|追加|插入)|$)");
    private static final Pattern ORDINAL =
            Pattern.compile("第\\s*([0-9一二两三四五六七八九十]+)\\s*(?:张|个|份)?\\s*(?:样表|表格|表)");
    private static final Pattern TABLE_INTENT =
            Pattern.compile("填表|样表|附表|表格|[张个]表|表中|表内|表里|表的|表下|表单|列中|单元格");
    private static final Pattern QUOTED_TABLE =
            Pattern.compile("[《「“\\\"]([^》」”\\\"]+(?:表格|表))[》」”\\\"]");
    private static final Pattern IGNORE_PUNCT = Pattern.compile("[\\s“”‘’《》「」【】/／>＞→·]");

    private WordEditScope() {}

    static ObjectNode resolve(ObjectNode src, ObjectNode dst, ObjectNode request) {
        String prompt = request.required("prompt").asText().strip();
        Matcher m = SOURCE.matcher(prompt);
        boolean hasClause = m.find();
        String sourcePhrase = hasClause ? m.group(1) : "";
        String targetPhrase =
                hasClause
                        ? prompt.substring(0, m.start()) + " " + prompt.substring(m.end(1))
                        : prompt;
        boolean usesPrompt = request.path("sourceMode").asText().equals("prompt");
        List<String> topics = List.of();
        // A reference to an inline list names the material just supplied, even if the
        // document happens to contain a chapter named “需求”. Explicit sources take priority.
        if (hasClause && !request.hasNonNull("sourceSection") && !request.hasNonNull("sourceDocumentId")
                && sourcePhrase.strip().matches("(?:这(?:些|几[个项条])|上述|以上|前述)(?:需求|要求)")
                && prompt.substring(0, m.start()).matches("(?s).*[^，,、；;\\s][，,、；;].*[^，,、；;\\s].*")) {
            usesPrompt = true;
            String instruction = prompt.substring(m.end(1)).strip();
            if (instruction.matches("(?s)^[，,、：:\\s]*(?:补充|完善|补全|补齐|生成|拟写|编写|填写|填入|写入|追加).*"))
                topics = namedTopics(prompt.substring(0, m.start()));
            if (!instruction.matches("(?s).*(?:当前|本|这份)(?:报告|文档)(?:的)?(?:内容)?[。！!\\s]*$"))
                targetPhrase = instruction;
        }
        List<JsonNode> sourceSections = list(src.path("sections")),
                targetSections = list(dst.path("sections"));
        List<JsonNode> matches = find(sourceSections, sourcePhrase);
        // "按照宋体小四…" specifies formatting, so it must not consume a chapter or table name as a
        // source.
        if (hasClause
                && m.group().startsWith("按照")
                && matches.isEmpty()
                && sourcePhrase.matches(".*(?:字号|字体|小四|宋体|仿宋|样式|格式).*")) {
            hasClause = false;
            targetPhrase = prompt;
        }
        // Direct edits with no source chapter may be based on instructions alone.
        if (!request.hasNonNull("sourceSection")
                && !usesPrompt
                && !request.hasNonNull("sourceDocumentId")
                && matches.isEmpty()
                && (!hasClause || sourcePhrase.matches(".*(?:提示词|提示|如下要求|以下要求|以下资料|以下内容).*")))
            usesPrompt = true;
        String read = "";
        if (!usesPrompt) {
            if (request.hasNonNull("sourceSection")
                    && !request.path("sourceSection").asText().isBlank())
                read = explicit(sourceSections, request.get("sourceSection"), "来源章");
            else if (matches.size() == 1) read = anchor(matches.get(0));
            else if (matches.isEmpty() && sourceSections.size() == 1)
                read = anchor(sourceSections.get(0));
            else
                return choices(
                        "sourceSections",
                        matches.isEmpty() ? sourceSections : matches,
                        "请选择提供需求或依据的来源章节");
        }
        String write;
        if (request.hasNonNull("targetSection")
                && !request.path("targetSection").asText().isBlank())
            write = explicit(targetSections, request.get("targetSection"), "目标章");
        else {
            List<JsonNode> targets = find(targetSections, targetPhrase, true);
            if (targets.size() == 1) write = anchor(targets.get(0));
            else if (targets.isEmpty() && targetSections.size() == 1)
                write = anchor(targetSections.get(0));
            else
                return choices(
                        "targetSections",
                        targets.isEmpty() ? targetSections : targets,
                        "请选择要修改的章节");
        }
        boolean descendants = request.path("includeDescendants").asBoolean(true);
        var tables = new ArrayList<JsonNode>();
        for (JsonNode section : subtree(dst, write, descendants))
            for (JsonNode b : section.path("blocks"))
                if ("table".equals(b.path("type").asText())) tables.add(b);
        String table = "";
        if (!request.path("targetTable").asText("").isBlank())
            table = explicit(tables, request.get("targetTable"), "目标表格");
        else {
            var named = find(tables, targetPhrase);
            Matcher ordinal = ORDINAL.matcher(targetPhrase);
            Matcher tableName = QUOTED_TABLE.matcher(targetPhrase);
            if (tableName.find()) {
                named = find(tables, tableName.group(1));
                if (named.isEmpty()) return choices("targetTables", tables, "找不到指令中指定的表名，请核对目标表格");
            }
            if (ordinal.find()) {
                int n = number(ordinal.group(1));
                if (n < 1 || n > tables.size())
                    return choices("targetTables", tables, "目标章节中没有对应序号的表格");
                table = anchor(tables.get(n - 1));
                String ordinalAnchor = table;
                if (!named.isEmpty()
                        && named.stream().noneMatch(v -> anchor(v).equals(ordinalAnchor)))
                    return choices("targetTables", tables, "名称和序号指向不同表格，请确认");
            } else if (named.size() == 1) table = anchor(named.get(0));
            else if (named.size() > 1) return choices("targetTables", named, "同名表格有多张，请确认要填写的表格");
            else if (TABLE_INTENT.matcher(targetPhrase).find()) {
                if (tables.size() == 1) table = anchor(tables.get(0));
                else
                    return choices(
                            "targetTables",
                            tables,
                            tables.isEmpty() ? "目标章节没有可填写的表格" : "请选择要填写的表格");
            }
        }
        ObjectNode scope =
                WordEditPlanner.M.createObjectNode()
                        .put("sourceMode", usesPrompt ? "prompt" : "document")
                        .put("sourceSection", read)
                        .put("targetSection", write)
                        .put("targetTable", table)
                        .put("includeDescendants", descendants);
        if (!topics.isEmpty()) topics.forEach(scope.putArray("promptTopics")::add);
        for (JsonNode section : sourceSections)
            if (anchor(section).equals(read))
                scope.put("sourcePath", section.path("path").asText());
        for (JsonNode section : targetSections)
            if (anchor(section).equals(write))
                scope.put("targetPath", section.path("path").asText());
        for (JsonNode b : tables)
            if (anchor(b).equals(table)) scope.put("tableTitle", b.path("title").asText());
        return scope;
    }

    static List<JsonNode> subtree(ObjectNode view, String key, boolean descendants) {
        var selected = new ArrayList<JsonNode>();
        int level = -1;
        for (JsonNode section : view.path("sections")) {
            if (level >= 0 && (!descendants || section.path("level").asInt(1) <= level)) break;
            if (key.equals(anchor(section))) level = section.path("level").asInt(1);
            if (level >= 0) selected.add(section);
        }
        return selected;
    }

    private static String explicit(List<JsonNode> items, JsonNode key, String label) {
        if (!key.isTextual() || items.stream().noneMatch(s -> anchor(s).equals(key.asText())))
            throw new IllegalArgumentException(label + "与选定文档或章节不符");
        return key.asText();
    }

    private static List<JsonNode> find(List<JsonNode> items, String segment) {
        return find(items, segment, false);
    }

    private static List<String> namedTopics(String prefix) {
        var topics = new LinkedHashSet<String>();
        for (String part : prefix.strip().split("[，,、；;\\n]+")) {
            String name = part.strip();
            if (!name.matches("[\\p{L}\\p{N}（）()· /_-]{1,64}(?:需求|要求)")) return List.of();
            topics.add(name);
        }
        return topics.size() >= 2 ? List.copyOf(topics) : List.of();
    }

    private static List<JsonNode> find(List<JsonNode> items, String segment, boolean matchSectionSubject) {
        var best = new ArrayList<JsonNode>();
        int score = 0;
        String full = normalize(segment);
        for (JsonNode s : items) {
            int rank = 0;
            for (String key : List.of("title", "path")) {
                String v = normalize(s.path(key).asText());
                if (v.length() > 0 && full.contains(v)) rank = Math.max(rank, v.length());
            }
            String shortTitle =
                    normalize(s.path("title").asText())
                            .replaceFirst("^(?:第?[一二三四五六七八九十]+[章节、.]|\\d+(?:[.．]\\d+)*[.．、]?)", "");
            if ("table".equals(s.path("type").asText()))
                shortTitle =
                        shortTitle.replaceFirst(
                                "^(?:表|table)(?:[a-z]?\\d+(?:[.．-]\\d+)*|[一二三四五六七八九十]+)[、:：.．-]?",
                                "");
            if (shortTitle.length() > 1 && full.contains(shortTitle))
                rank = Math.max(rank, shortTitle.length());
            if (matchSectionSubject) {
                String subject = shortTitle.replaceFirst("^csci", "").replaceFirst("(?:需求|要求)$", "");
                if (subject.length() >= 2 && full.contains(subject))
                    rank = Math.max(rank, subject.length());
            }
            if (rank > score) {
                score = rank;
                best.clear();
            }
            if (rank > 0 && rank == score) best.add(s);
        }
        return best;
    }

    private static String normalize(String value) {
        return IGNORE_PUNCT.matcher(value).replaceAll("").toLowerCase(java.util.Locale.ROOT);
    }

    private static String anchor(JsonNode s) {
        return s.path("anchor").asText();
    }

    private static List<JsonNode> list(JsonNode nodes) {
        var result = new ArrayList<JsonNode>();
        nodes.forEach(result::add);
        return result;
    }

    private static ObjectNode choices(String key, List<JsonNode> items, String message) {
        var out =
                WordEditPlanner.M.createObjectNode()
                        .put("status", "needsInput")
                        .put("message", message);
        ArrayNode a = out.putObject("choices").putArray(key);
        for (JsonNode s : items)
            a.addObject()
                    .put("anchor", anchor(s))
                    .put("title", s.path("title").asText())
                    .put("path", s.path("path").asText());
        out.putArray("coverage");
        out.putArray("operations");
        return out;
    }

    private static int number(String value) {
        if (value.matches("[0-9]+"))
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException bad) {
                return -1;
            }
        String s = value.replace("两", "二"), digits = "〇一二三四五六七八九";
        int tens = s.indexOf('十');
        if (tens < 0) return s.length() == 1 ? digits.indexOf(s.charAt(0)) : -1;
        if (s.length() > 3) return -1;
        return (tens == 0 ? 1 : digits.indexOf(s.charAt(0))) * 10
                + (tens == s.length() - 1 ? 0 : digits.indexOf(s.charAt(tens + 1)));
    }
}
