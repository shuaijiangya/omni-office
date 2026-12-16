package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从报告的有效正文和实际表实例中定位待补资料，按字段保留原文摘录和手工出处。 */
final class ReportMaterialReview {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final Pattern MARKER = Pattern.compile(
            "\\{\\{[^{}\\r\\n]{1,120}}}|\\$\\{[^{}\\r\\n]{1,120}}|待填写|待填充|待补充|待补齐|待提供|待填|待补录|待补|"
                    + "(?i)(?<![a-z0-9_])(?:TODO|TBD|XXX)(?![a-z0-9_])");
    private static final String NAMES = "需求编号|需求标识|需求ID|职责|方法名称|方法名|方法|接口名称|接口名|模块名称|模块名|模块|类名称|类名|指标名称|指标值|指标|响应时间|成功率|及时率|负责人|责任人|项目名称|项目编号";
    private static final Pattern METADATA = Pattern.compile("负责人|责任人|项目名称|项目编号|模块名称|模块名|类名称|类名");
    private static final Pattern NAME = Pattern.compile("(?i)(?:" + NAMES + ")");
    private static final Pattern NAMED = Pattern.compile("(?i)(" + NAMES + ")[ \\t]*[：:][ \\t]*([^，,。；;\\r\\n]{0,120})");
    private static final Pattern FACT = Pattern.compile(
            "(?i)(?<![a-z0-9_])((?:REQ|SRS|FR|NFR|RQ)[-_][a-z0-9]+(?:[-_.][a-z0-9]+)*)"
                    + "|(?<![0-9.])([<>≤≥≈]?[ \\t]*[0-9]+(?:\\.[0-9]+)?[ \\t]*(?:[%％]|ms\\b|s\\b|毫秒|秒|分钟|小时|次/秒))");
    private static final Pattern CELL_PARAGRAPH = Pattern.compile("(.+)-r([0-9]+)c([0-9]+)-b[0-9]+$");

    private static final Pattern MODULE_CLASS = Pattern.compile("^([^·—–/／-]{1,80}模块)\\s*[-·—–/／]\\s*([^·—–/／-]{1,80}类)$");
    private static final Pattern PREFIX = Pattern.compile("([\\p{L}]{1,16})[：:]\\s*$");
    private final JsonNode source;
    private final ObjectNode draft;
    private final Map<String,Slot> slots = new LinkedHashMap<>();
    private final Map<String,ObjectNode> plans = new HashMap<>();
    private final Map<String,JsonNode> blocks = new HashMap<>();
    private final Map<String,Map<Integer,String>> originalHeaders = new HashMap<>();
    private final Set<String> covered = new HashSet<>();

    private ReportMaterialReview(JsonNode source, ObjectNode draft) {
        this(source,draft,false);
    }

    private ReportMaterialReview(JsonNode source, ObjectNode draft, boolean requiredTablesOnly) {
        if (source == null || !source.path("sections").isArray() || draft == null)
            throw new IllegalArgumentException("需要原件的章节索引和报告草稿");
        this.source = source;
        this.draft = draft;
        for (JsonNode plan : draft.path("tablePlans"))
            if (plan.isObject())
                plans.put(plan.path("tableAnchor").asText(), (ObjectNode) plan);
        if (requiredTablesOnly && plans.values().stream().noneMatch(ReportMaterialReview::hasRequiredColumns)) return;
        for (JsonNode block : source.path("frontMatter")) indexBlock("", block,requiredTablesOnly);
        for (JsonNode section : source.path("sections")) {
            String owner = section.required("sourceAnchor").asText();
            for (JsonNode block : section.path("blocks")) indexBlock(owner, block,requiredTablesOnly);
        }
        if (requiredTablesOnly) return;
        sectionLines();
        addedChapters();
        var paragraphs = new WordReportParagraphs(source).paragraphs;
        paragraphs.fields().forEachRemaining(entry -> {
            String anchor = entry.getKey();
            if (!covered.contains(anchor)) originalParagraph(entry.getValue(), anchor);
        });
    }

    /**
     * 读取原件匹配的当前草稿，按可见位置核对资料。旧草稿可省略补录索引。
     * @param source 建立编辑锚点的原件记录，须包含 sections
     * @param draft 对应原件的草稿，检查期间保持不变
     * @param supplements 服务端独立持久化的补录索引，可为空
     * @return 含可定位的资料项、缺项数及按必填单元格去重的缺陷数
     * @throws IllegalArgumentException 原件或草稿缺失或原生位置无效
     */
    static ObjectNode inspect(JsonNode source, ObjectNode draft, JsonNode supplements) {
        var review = new ReportMaterialReview(source, draft);
        var result = JSON.objectNode();
        var items = result.putArray("items");
        int missing = 0;
        Set<String> defectiveCells = new HashSet<>();
        for (Target target : review.targets(supplements)) {
            var item = target.slot.position.deepCopy().put("id", target.id()).put("label", target.label)
                    .put("value", target.value()).put("status", target.status);
            var evidence = item.putArray("evidence");
            if ("manual".equals(target.status)) {
                String citation=target.manual.path("evidence").asText();
                evidence.addObject().put("source", "supplement")
                        .put("label", citation.isBlank() ? "用户补录（未提供外部出处）" : "用户补录依据")
                        .put("quote", citation.isBlank() ? target.value() : citation);
            } else if ("missing".equals(target.status)) {
                missing++;
                if (target.firstRequiredDefect(defectiveCells)) item.put("isDefect",true);
                String rowName = item.path("rowEntity").asText();
                if (!rowName.isBlank()) {
                    var context = item.putArray("contextEvidence");
                    String owner = item.path("section").asText();
                    excerpt(context, "chapter", "本章资料", draft.path("strategies").path(owner).path("material").asText(), rowName);
                    excerpt(context, "shared", "全篇资料", draft.path("materials").asText(), rowName);
                }
            } else {
                String section = item.path("section").asText();
                excerpt(evidence, "chapter", "本章资料", draft.path("strategies").path(section).path("material").asText(), target.value());
                excerpt(evidence, "shared", "全篇资料", draft.path("materials").asText(), target.value());
                if (!evidence.isEmpty()) item.put("status", "matched");
            }
            items.add(item);
        }
        return result.put("missingCount", missing).put("defectCount",defectiveCells.size());
    }

    private static boolean hasRequiredColumns(JsonNode plan) {
        for (JsonNode rule : plan.path("columnRequirements"))
            if (ReportColumnRequirements.REQUIRED.equals(rule.asText())) return true;
        return false;
    }

    /**
     * 冻结当前草稿的必填缺陷，供版本检查使用。重复区以外的固定行及零行表不参加检查。
     * @param source 与草稿对应的原件记录
     * @param draft 定版时冻结的工作草稿
     * @return 每个有缺项的必填单元格一条问题，含章节、样表、副本、数据行和列位置
     */
    static ArrayNode requiredColumnIssues(JsonNode source,ObjectNode draft) {
        var issues = JSON.arrayNode();
        var review = new ReportMaterialReview(source,draft,true);
        Set<String> reported = new HashSet<>();
        for (Target target : review.targets(null)) {
            if (!target.firstRequiredDefect(reported)) continue;
            ObjectNode issue = target.slot.position.deepCopy();
            String entity = issue.path("entity").asText();
            String location = "第"+(issue.path("tableIndex").asInt()+1)+"张表第"+(issue.path("rowIndex").asInt()+1)+"条";
            issues.add(issue.put("code","REQUIRED_COLUMN_MISSING").put("severity","warning").put("origin","report")
                    .put("label",target.label).put("message",(entity.isBlank()?location:entity+"（"+location+"）")
                            +"的必填列“"+target.label+"”尚未填全"));
        }
        return issues;
    }

    /**
     * 给当前仍缺失的字段补入一个值。段落内按字符区间替换；表格使用可见列写回原计划。
     * 调用方须在同一修订的工作副本上执行，并与补录索引一同提交。
     * @param source 与草稿对应的冻结原件记录
     * @param draft 本次修改的草稿工作副本
     * @param supplements 服务端的可写补录索引
     * @param targetId 当前核对结果给出的缺项编号
     * @param value 单行字段值，须有实际内容
     * @param evidence 人工提供的原始出处或摘录，可为空
     * @throws IllegalArgumentException 缺项已经变化、编号无效或新值不能作为单行 Word 文字
     * @throws IllegalStateException 写回结果与原定位不一致
     */
    static void fill(JsonNode source, ObjectNode draft, ObjectNode supplements, String targetId, String value, String evidence) {
        if (supplements == null || targetId == null || value == null || value.isBlank()
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) || c>=0xd800 && c<=0xdfff || c==0xfffe || c==0xffff) || MARKER.matcher(value).find())
            throw new IllegalArgumentException("请提供有效的缺项编号和单行补录内容");
        var review = new ReportMaterialReview(source, draft);
        List<Target> targets = review.targets(supplements);
        Target target = targets.stream().filter(t -> t.id().equals(targetId) && "missing".equals(t.status)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("缺项已变化或该位置无需补录，请重新核对"));
        String replacement = value.strip();
        Slot edited = target.slot;
        edited.write.accept(edited.text.substring(0, target.start) + replacement + edited.text.substring(target.end));
        var current = new ReportMaterialReview(source, draft);
        var records = JSON.objectNode();
        for (Target prior : targets) {
            if (prior.manual == null) continue;
            int start = prior.start;
            if (prior.slot == edited && start >= target.end) start += replacement.length() - (target.end - target.start);
            remember(records, prior.id(), current.slots.get(prior.slot.key), start, prior.value(), prior.label, prior.manual.path("evidence").asText());
        }
        remember(records, "m-" + UUID.randomUUID(), current.slots.get(edited.key), target.start, replacement, target.label, evidence == null ? "" : evidence.strip());
        supplements.removeAll();
        supplements.setAll(records);
    }

    /**
     * 永久移除与当前正文、行实体或位置不再相符的补录记录，供普通保存和重新生成时调用。
     * @param source 与草稿匹配的原件
     * @param draft 刚保存或生成的有效草稿工作副本
     * @param supplements 服务端可写记录；索引内的有效记录保留原编号
     * @throws IllegalArgumentException 草稿或原件缺失
     */
    static void prune(JsonNode source, ObjectNode draft, ObjectNode supplements) {
        if (supplements == null) throw new IllegalArgumentException("缺少补录索引");
        if (supplements.isEmpty()) return;
        var review = new ReportMaterialReview(source, draft);
        var entries = supplements.fields();
        while (entries.hasNext()) {
            JsonNode entry = entries.next().getValue();
            if (!valid(review.slots.get(entry.path("slot").asText()), entry)) entries.remove();
        }
    }

    /**
     * 用写入后的实际位置记录字段值、来源及上下文摘要。
     * @param records 本次提交的新索引
     * @param id 补录记录编号
     * @param slot 写回后的有效字段
     * @param start 补入文字在字段中的 UTF-16 偏移
     * @param value 已写入的文字
     * @param label 补录时的字段名称
     * @param evidence 可选的人工出处
     * @throws IllegalStateException 写入后的目标或文字与请求不符
     */
    private static void remember(ObjectNode records, String id, Slot slot, int start, String value, String label, String evidence) {
        if (slot == null || !slot.text.startsWith(value, start)) throw new IllegalStateException("补录后的草稿位置与预期不一致");
        records.putObject(id).put("slot", slot.key).put("guard", slot.guard()).put("start", start)
                .put("value", value).put("label", label).put("evidence", evidence);
    }

    /**
     * 核对当前字段的上下文、完整原值和补录字符范围，避免旧依据串到新实体。
     * @param slot 由服务端重新解析的当前字段，实体删除后可能为空
     * @param entry 待核对的持久化记录
     * @return 当前位置仍可证明这条补录的归属时返回真
     */
    private static boolean valid(Slot slot, JsonNode entry) {
        String value = entry.path("value").asText();
        return slot != null && !value.isBlank()
                && slot.guard().equals(entry.path("guard").asText()) && slot.text.startsWith(value, entry.path("start").asInt(-1));
    }

    private static final class Slot {
        final ObjectNode position;
        final String key, text, label, context;
        final Consumer<String> write;
        final boolean scalar;
        Slot(ObjectNode position, String text, String label, String context, boolean scalar, Consumer<String> write) {
            this.position = position;
            this.text = text;
            this.label = label;
            this.context = context;
            this.scalar = scalar;
            this.write = write;
            key = String.join("/", position.path("kind").asText(), position.path("section").asText(), position.path("anchor").asText(),
                    position.path("tableIndex").asText(), position.path("rowIndex").asText(), position.path("columnIndex").asText(),
                    position.path("lineIndex").asText(), position.path("chapterIndex").asText());
        }
        String guard() { return digest(context + "\u0000" + text); }
    }

    private static final class Target {
        final Slot slot;
        final int start, end;
        final String label, status, manualId;
        final JsonNode manual;
        Target(Slot slot, int start, int end, String label, String status, String manualId, JsonNode manual) {
            this.slot=slot; this.start=start; this.end=end; this.label=label;
            this.status=status; this.manualId=manualId; this.manual=manual;
        }
        String value() { return slot.text.substring(start,end); }
        boolean firstRequiredDefect(Set<String> reported) {
            return "missing".equals(status)
                    && ReportColumnRequirements.REQUIRED.equals(slot.position.path("columnRequirement").asText())
                    && reported.add(slot.key);
        }
        String id() { return manualId != null ? manualId : digest(slot.key + "/" + start + "/" + end + "/" + value()); }
    }

    private static String digest(String text) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("不能生成字段定位摘要", e); }
    }

    private void add(ObjectNode position, String text, String label, String context, boolean scalar, Consumer<String> write) {
        Slot slot = new Slot(position, text, label, context, scalar, write);
        slots.put(slot.key, slot);
    }

    private static ObjectNode position(String kind, String section, String anchor, String entity) {
        return JSON.objectNode().put("kind",kind).put("section",section).put("anchor",anchor).put("entity",entity);
    }

    private void indexBlock(String section, JsonNode block, boolean requiredTablesOnly) {
        String anchor = block.path("sourceAnchor").asText();
        blocks.put(anchor, block);
        if (!"table".equals(block.path("type").asText())) return;
        ObjectNode plan = plans.get(anchor);
        if (plan != null && plan.path("tables").isArray()) {
            if (!requiredTablesOnly || hasRequiredColumns(plan)) plannedTable(section, block, plan);
        } else {
            for (JsonNode row : block.path("rows"))
                for (JsonNode cell : row.path("cells"))
                    for (JsonNode child : cell.path("blocks")) indexBlock(section, child,requiredTablesOnly);
        }
    }

    private void sectionLines() {
        draft.path("sectionEdits").fields().forEachRemaining(entry -> {
            String group = entry.getKey();
            JsonNode definition = source.at("/format/sectionTextGroups").path(group);
            definition.path("anchors").forEach(a -> covered.add(a.asText()));
            for (int i=0; i<entry.getValue().size(); i++) {
                JsonNode line = entry.getValue().path(i);
                if (!line.isObject() || !line.path("text").isTextual()) continue;
                String section=definition.path("section").asText();
                var pos=position("sectionLine",section,group,"").put("lineIndex",i);
                String anchor = line.path("anchor").asText();
                if (!anchor.isEmpty()) pos.put("paragraphAnchor",anchor);
                String guard=anchor.isEmpty()?duplicateLineGuard(entry.getValue(),line):anchor;
                add(pos,line.path("text").asText(),"正文",guard,false,v -> {
                    ((ObjectNode)line).put("text",v);
                    protectText("sectionEdits",group);
                    if (draft.path("paragraphEdits").has(anchor)) draft.with("paragraphEdits").put(anchor,v);
                });
            }
        });
    }

    private void addedChapters() {
        var chapters = draft.path("addedChapters");
        for (int c=0; c<chapters.size(); c++) {
            if (!chapters.get(c).isObject()) continue;
            var chapter=(ObjectNode)chapters.get(c);
            String owner=chapter.path("afterSection").asText(), title=chapter.path("title").asText();
            var heading=position("addedTitle",owner,owner,title).put("chapterIndex",c);
            add(heading,title,"新增章节标题","",false,v -> chapter.put("title",v));
            if (!chapter.path("paragraphs").isArray()) continue;
            var lines=(ArrayNode)chapter.get("paragraphs");
            for (int i=0; i<lines.size(); i++) {
                int line=i;
                var pos=position("addedParagraph",owner,owner,title).put("chapterIndex",c).put("lineIndex",i);
                add(pos,lines.get(i).asText(),"正文",title+"/"+duplicateLineGuard(lines,lines.get(i)),false,v -> lines.set(line,JSON.textNode(v)));
            }
        }
    }

    private static String duplicateLineGuard(JsonNode siblings, JsonNode line) {
        int count=0;
        for (JsonNode sibling:siblings) if (line.equals(sibling)) count++;
        return String.valueOf(count);
    }

    private void protectText(String field,String anchor) {
        var history=draft.path("generatedChanges").path(field);
        if (history.isObject()) ((ObjectNode)history).remove(anchor);
    }

    /**
     * 按原生绑定区分正文、原表单元格和已被展开计划取代的原表段落。
     * @param paragraph 含正文归属和原始文字的绑定段落
     * @param anchor 可写回 Word 的段落锚点
     */
    private void originalParagraph(JsonNode paragraph, String anchor) {
        String section = paragraph.path("section").asText();
        String text = draft.path("paragraphEdits").path(anchor).asText(paragraph.path("text").asText());
        Consumer<String> write = v -> {
            draft.with("paragraphEdits").put(anchor,v);
            protectText("paragraphEdits",anchor);
        };
        Matcher cellAnchor = CELL_PARAGRAPH.matcher(anchor);
        if (!cellAnchor.matches()) {
            add(position("paragraph",section,anchor,""),text,"正文","",false,write);
            return;
        }
        String tableAnchor=cellAnchor.group(1);
        for (String planned:plans.keySet()) {
            if ((tableAnchor.equals(planned) || tableAnchor.startsWith(planned+"-r")) && plans.get(planned).path("tables").isArray()) return;
        }
        JsonNode block=blocks.get(tableAnchor);
        if (block==null) return;
        int row=Integer.parseInt(cellAnchor.group(2)), logical=Integer.parseInt(cellAnchor.group(3));
        var cells=block.path("rows").path(row).path("cells");
        int col=0;
        while (col<cells.size() && cells.path(col).path("columnIndex").asInt()!=logical) col++;
        if (col==cells.size()) return;
        var headers=originalHeaders.computeIfAbsent(tableAnchor,k -> originalHeaders(block));
        String field=row==0?"第"+(col+1)+"列":headers.getOrDefault(logical,"第"+(col+1)+"列");
        String left=col>0?cells.get(col-1).path("text").asText().strip():"";
        boolean metadata=METADATA.matcher(left).matches() && !NAME.matcher(cells.get(col).path("text").asText().strip()).matches();
        if (metadata) field=left;
        boolean actualData=row>0 && !"header".equals(block.path("rows").path(row).path("role").asText())
                && !cells.path(0).path("text").asText().isBlank();
        boolean scalar=(metadata || actualData && NAME.matcher(field).matches()) && !NAME.matcher(text.strip()).matches();
        var pos=position("sourceCell",section,anchor,"").put("tableAnchor",tableAnchor)
                .put("rowIndex",row).put("columnIndex",col).put("logicalColumn",logical);
        add(pos,text,field,"",scalar,write);
    }

    /** 对原表首行及标记为表头的行建立逻辑列名索引，合并表头覆盖的列共享名称。 */
    private static Map<Integer,String> originalHeaders(JsonNode block) {
        Map<Integer,String> result=new HashMap<>();
        var rows=block.path("rows");
        for (int r=0;r<rows.size();r++) {
            JsonNode row=rows.get(r);
            if (r!=0 && !"header".equals(row.path("role").asText())) continue;
            for (JsonNode cell:row.path("cells")) {
                String text=cell.path("text").asText().strip();
                if (text.isEmpty()) continue;
                int left=cell.path("columnIndex").asInt();
                for (int i=0;i<cell.path("colSpan").asInt(1);i++) result.put(left+i,text);
            }
        }
        return result;
    }

    /**
     * 只遍历草稿实际存在的表副本和数据行；表内位置同时记录可见列和 Word 逻辑列。
     * @param section 原件中所属章节锚点
     * @param block 导入时冻结的样表
     * @param plan 当前草稿为这份样表保存的展开计划
     */
    private void plannedTable(String section,JsonNode block,ObjectNode plan) {
        String anchor=block.required("sourceAnchor").asText();
        int start=plan.path("templateRow").asInt(-1);
        int end=plan.path("endRow").asInt(block.path("rows").size()-1);
        if (start<0 || start>=block.path("rows").size()) return; // 尚未选择有效样行的草案没有可定位的数据区。
        var copies=plan.path("tables");
        Map<String,Integer> titles=new HashMap<>();
        for (JsonNode copy:copies) titles.merge(copy.path("title").asText(),1,Integer::sum);
        String duplicateTablesGuard=titles.size()<copies.size()?digest(copies.toString()):"";
        for (int t=0;t<copies.size();t++) {
            if (!copies.path(t).isObject()) continue;
            ObjectNode table=(ObjectNode)copies.get(t);
            String title=table.path("title").asText();
            String context=titles.get(title)>1?duplicateTablesGuard:title;
            var pos=position("tableTitle",section,anchor,title).put("tableIndex",t);
            add(pos,title,"表题",context,!title.isBlank(),v->{table.put("title",v);plan.put("manuallyEdited",true);});
            JsonNode columns=block.path("rows").path(start).path("cells");
            var values=table.path("values");
            var data=table.path("rows");
            var fields=new ArrayList<String>();
            int methodColumn=-1, requirementColumn=-1;
            for (int c=0;c<columns.size();c++) {
                String field=header(block,values,start,columns.path(c).path("columnIndex").asInt(c),c);
                fields.add(field);
                if (methodColumn<0 && field.matches("方法|方法名称|方法名|接口|接口名称|接口名")) methodColumn=c;
                if (requirementColumn<0 && field.matches("(?i)需求编号|需求标识|需求ID|需求名称")) requirementColumn=c;
            }
            int identityColumn=methodColumn>=0?methodColumn:requirementColumn;
            Map<String,Integer> occurrences=new HashMap<>();
            for (JsonNode row:data) occurrences.merge(row.path(identityColumn).asText().strip(),1,Integer::sum);
            for (int r=0;r<data.size();r++) {
                if (!data.path(r).isArray()) continue;
                ArrayNode row=(ArrayNode)data.get(r);
                String rowName=row.path(identityColumn).asText().strip();
                boolean named=!rowName.isEmpty() && !MARKER.matcher(rowName).find();
                String entity=named && !title.isBlank()?title+" · "+rowName:(named?rowName:title);
                // 同名行须核对整行和同名行数；唯一方法的其他列可单独修订。
                String guard=context+"/"+(named && occurrences.get(rowName)==1?rowName:row+"/"+occurrences.get(rowName));
                for (int c=0;c<Math.max(columns.size(),row.size());c++) {
                    int column=c;
                    int logical=columns.path(c).path("columnIndex").asInt(c);
                    String rule=plan.path("columnRequirements").path(Integer.toString(logical)).asText("");
                    if (c>=row.size() && !ReportColumnRequirements.REQUIRED.equals(rule)) continue;
                    String label=c<fields.size()?fields.get(c):"第"+(c+1)+"列";
                    var cell=position("tableCell",section,anchor,entity).put("tableIndex",t)
                            .put("rowIndex",r).put("columnIndex",c).put("logicalColumn",logical);
                    if (named && identityColumn>=0) cell.put("rowEntity",rowName);
                    if (!rule.isEmpty()) cell.put("columnRequirement",rule);
                    add(cell,row.path(c).asText(""),label,guard+"/"+label,true,v->{
                        while (row.size()<=column) row.add("");
                        row.set(column,JSON.textNode(v)); plan.put("manuallyEdited",true);
                    });
                }
            }
            for (int r=0;r<block.path("rows").size();r++) {
                if (r>=start && r<=end) continue;
                var cells=block.path("rows").get(r).path("cells");
                for (int c=0;c<cells.size();c++) {
                    var cell=cells.get(c);
                    int logical=cell.path("columnIndex").asInt(c);
                    String key="r"+r+"c"+logical;
                    String original=cell.path("text").asText(), text=values.path(key).asText(original);
                    String left=c>0?cells.get(c-1).path("text").asText().strip():"";
                    boolean labelValue=METADATA.matcher(left).matches() && !NAME.matcher(original.strip()).matches();
                    boolean scalar=labelValue || (values.has(key) && !text.equals(original) && !text.isBlank() && !NAME.matcher(original.strip()).matches());
                    var fixed=position("fixedCell",section,anchor,title).put("tableIndex",t)
                            .put("rowIndex",r).put("columnIndex",c).put("logicalColumn",logical).put("fixedKey",key);
                    add(fixed,text,labelValue?left:header(block,values,r,logical,c),context,scalar,v->{
                        table.with("values").put(key,v);plan.put("manuallyEdited",true);
                    });
                }
            }
        }
    }

    /** 按逻辑列寻找最近的正式表头。未指定表头时取最近的非空标签，支持副本内的表头覆盖。 */
    private static String header(JsonNode block, JsonNode values, int before, int logical, int visible) {
        String fallback=null;
        for (int r=before-1;r>=0;r--) {
            var row=block.path("rows").path(r);
            boolean declared="header".equals(row.path("role").asText());
            if (fallback!=null && !declared) continue;
            var cells=row.path("cells");
            for (int c=0;c<cells.size();c++) {
                JsonNode cell=cells.get(c);
                int left=cell.path("columnIndex").asInt(c);
                if (left>logical || logical>=left+cell.path("colSpan").asInt(1)) continue;
                String text=values.path("r"+r+"c"+left).asText(cell.path("text").asText()).strip();
                if (text.isEmpty() || MARKER.matcher(text).find()) continue;
                if (declared) return text;
                fallback=text;
                break;
            }
        }
        return fallback!=null?fallback:"第"+(visible+1)+"列";
    }

    /**
     * 先恢复仍有效的人工出处，再按有效文本逐个识别占位符、需求编号及指标。
     * @param supplements 与草稿分开保存的补录元数据，可为空
     * @return 各字段内按字符顺序排列的核对项
     */
    private List<Target> targets(JsonNode supplements) {
        Map<String,List<Target>> manual=new HashMap<>();
        if (supplements!=null) supplements.fields().forEachRemaining(e -> {
            var entry=e.getValue();
            Slot slot=slots.get(entry.path("slot").asText());
            if (!valid(slot,entry)) return;
            int start=entry.required("start").asInt();
            manual.computeIfAbsent(slot.key,k->new ArrayList<>()).add(new Target(slot,start,
                    start+entry.required("value").asText().length(),entry.required("label").asText(),"manual",e.getKey(),entry));
        });
        var result=new ArrayList<Target>();
        for (Slot slot:slots.values()) {
            if (slot.text.isBlank() && ReportColumnRequirements.OPTIONAL.equals(slot.position.path("columnRequirement").asText()))
                continue;
            var items=new ArrayList<>(manual.getOrDefault(slot.key,Collections.emptyList()));
            Matcher marker=MARKER.matcher(slot.text);
            while (marker.find()) {
                String label=slot.label;
                String token=marker.group();
                if ("正文".equals(label) || label.startsWith("第")) {
                    if (token.startsWith("{{") || token.startsWith("${")) label=token.replaceAll("^[${]+|}+$","").strip();
                    else {
                        Matcher prefix=PREFIX.matcher(slot.text.substring(0,marker.start()));
                        if (prefix.find()) label=prefix.group(1);
                    }
                }
                addRange(items,slot,marker.start(),marker.end(),label,"missing");
            }
            if (slot.scalar && items.isEmpty()) {
                addRange(items,slot,0,slot.text.length(),slot.label,slot.text.isBlank()?"missing":"unverified");
                if ("tableTitle".equals(slot.position.path("kind").asText())) {
                    Matcher parts=MODULE_CLASS.matcher(slot.text);
                    if (parts.matches()) {
                        items.add(new Target(slot,parts.start(1),parts.end(1),"模块","unverified",null,null));
                        items.add(new Target(slot,parts.start(2),parts.end(2),"类名","unverified",null,null));
                    }
                }
            } else if (!slot.scalar) {
                Matcher facts=FACT.matcher(slot.text);
                while (facts.find()) {
                    int group=facts.group(1)!=null?1:2;
                    int start=facts.start(group);
                    while(start<facts.end(group) && Character.isWhitespace(slot.text.charAt(start))) start++;
                    addRange(items,slot,start,facts.end(group),group==1?"需求编号":"指标","unverified");
                }
                Matcher named=NAMED.matcher(slot.text);
                while (named.find()) {
                    int start=named.start(2), end=named.end(2);
                    while (end>start && Character.isWhitespace(slot.text.charAt(end-1))) end--;
                    addRange(items,slot,start,end,named.group(1),start==end?"missing":"unverified");
                }
            }
            items.sort(Comparator.comparingInt(i->i.start));
            result.addAll(items);
        }
        return result;
    }

    private static void addRange(List<Target> items,Slot slot,int start,int end,String label,String status) {
        for (Target item:items) if ((item.start<end && item.end>start) || (item.start==start && item.end==end)) return;
        items.add(new Target(slot,start,end,label,status,null,null));
    }

    /** 证据内容保留输入原文；英文标识和数值必须完整匹配，摘录不跨段落。 */
    private static void excerpt(ArrayNode evidence,String source,String label,String material,String rawValue) {
        String value=rawValue.strip();
        if (value.isEmpty() || material.isEmpty()) return;
        int start=material.indexOf(value);
        while (start>=0) {
            int end=start+value.length();
            if (tokenBoundary(material,start) && tokenBoundary(material,end)) {
                int left=start,right=end;
                while (left>0 && start-left<90 && "\r\n。！？".indexOf(material.charAt(left-1))<0) left--;
                while (right<material.length() && right-end<90 && "\r\n。！？".indexOf(material.charAt(right))<0) right++;
                if (right<material.length() && "。！？".indexOf(material.charAt(right))>=0) right++;
                evidence.addObject().put("source",source).put("label",label).put("quote",material.substring(left,right).strip());
                return;
            }
            start=material.indexOf(value,start+1);
        }
    }

    private static boolean tokenBoundary(String text,int split) {
        if (split==0 || split==text.length()) return true;
        char left=text.charAt(split-1), right=text.charAt(split);
        if (tokenChar(left) && tokenChar(right)) return false;
        if (tokenChar(right) && ".-".indexOf(left)>=0 && split>=2 && tokenChar(text.charAt(split-2))) return false;
        return !tokenChar(left) || ".-".indexOf(right)<0 || split+1==text.length() || !tokenChar(text.charAt(split+1));
    }

    private static boolean tokenChar(char value) {
        return value<128 && (Character.isLetterOrDigit(value) || value=='_');
    }
}
