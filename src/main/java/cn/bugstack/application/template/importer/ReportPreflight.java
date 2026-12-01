package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static cn.bugstack.application.template.importer.WordContentReader.children;

/** 按 Word 正文的原生块顺序检查导出结果，保留可追溯的原件问题。 */
public final class ReportPreflight {
    private static final String W14 = "http://schemas.microsoft.com/office/word/2010/wordml";
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final Pattern MARKER = Pattern.compile(
            "\\{\\{[^{}\\r\\n]{1,120}}}|\\$\\{[^{}\\r\\n]{1,120}}|待填写|待填充|待填|待补充|"
                    + "(?i)(?<![a-z0-9_])(?:TODO|TBD|XXX)(?![a-z0-9_])");
    private static final Pattern TOKEN = Pattern.compile("\"([^\"]*)\"|([^\\s\"]+)");
    private static final Pattern LABEL = Pattern.compile("(?i)^\\s*(Table|Figure|附表|附图|表格|表|图)\\s*"
            + "([0-9]+(?:[-.．－–][0-9]+)*)(?![0-9])");
    private static final Pattern FIELD_ERROR = Pattern.compile("(?i)(?:错误[!！]\\s*(?:未定义书签|未找到引用源)"
            + "|Error!\\s*(?:Bookmark not defined|Reference source not found))");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Set<String> SKIP = Set.of("del", "moveFrom", "pPr", "rPr", "sdtPr");

    private ReportPreflight() { }

    /**
     * 只读检查两份 DOCX 的正文、表格、书签、域及题注。未消除的原件问题标为 warning，
     * 本次引入的问题标为 error。章节取原大纲的 sourceAnchor，前置内容取空字符串；
     * anchor 指向结果中的位置，已删除书签使用原件位置。方法不会刷新域或修改文件。
     *
     * @param sourceDocx 导入时保存的原始 DOCX 文件
     * @param resultDocx 等待交付的 DOCX 文件，可与原件为同一文件
     * @param sourceRecord 导入记录，sections 中保存章节标题及 sourceAnchor
     * @return 带有 section、anchor、message、origin、severity、code 的问题数组，检查通过时为空
     * @throws IOException 文件不可读、缺少 Word 正文或 XML 无法解析时抛出
     * @throws NullPointerException 任一参数为空时抛出
     */
    public static ArrayNode inspect(Path sourceDocx, Path resultDocx, JsonNode sourceRecord) throws IOException {
        Objects.requireNonNull(sourceDocx, "原件路径不能为空");
        Objects.requireNonNull(resultDocx, "结果路径不能为空");
        Objects.requireNonNull(sourceRecord, "原导入记录不能为空");
        Snapshot source = read(sourceDocx);
        Outline outline = new Outline(source, sourceRecord.path("sections"));
        source.validate();
        Snapshot result = source;
        if (!sourceDocx.equals(resultDocx)) {
            result = read(resultDocx);
            outline.assign(result);
            result.validate();
        }
        ArrayNode issues = JsonNodeFactory.instance.arrayNode();
        Map<List<String>, List<Finding>> original = new HashMap<>();
        for (Finding finding : source.findings)
            original.computeIfAbsent(finding.key(), key -> new ArrayList<>()).add(finding);
        for (Finding finding : result.findings) {
            List<Finding> candidates = original.get(finding.key());
            finding.write(issues, candidates != null && finding.consume(candidates));
        }
        for (Map.Entry<String, Spot> entry : source.bookmarks.entrySet()) {
            if (!result.bookmarks.containsKey(entry.getKey()))
                new Finding(entry.getValue(), "BOOKMARK_LOST", entry.getKey(),
                        "原件书签已丢失：" + entry.getKey()).write(issues, false);
        }
        return issues;
    }

    /**
     * 解析单个包，只保留核对所需的文字和位置。XML 解析器禁用外部实体。
     *
     * @param path 待检查的本地 DOCX
     * @return 可进行静态检查的正文快照
     * @throws IOException 打开、解析或读取失败时附带文件名并保留原因
     */
    private static Snapshot read(Path path) throws IOException {
        try (ZipFile zip = new ZipFile(path.toFile())) {
            Snapshot snap = new Snapshot();
            var parser = NativeWordReport.parser();
            if (zip.getEntry("word/styles.xml") != null) {
                try (InputStream in = zip.getInputStream(zip.getEntry("word/styles.xml"))) {
                    for (Element style : children(parser.parse(in).getDocumentElement(), "style"))
                        snap.styles.put(attr(style, "styleId"), val(child(style, "name")));
                }
            }
            ZipEntry main = zip.getEntry("word/document.xml");
            if (main == null) throw new IOException("缺少 word/document.xml");
            try (InputStream in = zip.getInputStream(main)) {
                Element body = child(parser.parse(in).getDocumentElement(), "body");
                if (body == null) throw new IOException("缺少 w:body");
                snap.blocks(body, "", true);
                return snap;
            }
        } catch (Exception cause) {
            throw new IOException("无法预检 Word 文件 " + path + "（" + cause.getMessage() + "）", cause);
        }
    }

    private static final class Spot {
        final String anchor, style, paraId;
        final boolean table;
        final List<Spot> siblings;
        final int index;
        String text = "", section = "";
        boolean graphic, inTable, contentPlaceholder;
        int level;
        Spot(String anchor, Element element, List<Spot> siblings) {
            this.anchor = anchor;
            this.siblings = siblings;
            index = siblings.size();
            siblings.add(this);
            table = element.getLocalName().equals("tbl");
            style = val(child(child(element, "pPr"), "pStyle"));
            paraId = element.getAttributeNS(W14, "paraId");
        }
        boolean nextObject(int step, boolean wantTable) {
            for (int i = index + step; i >= 0 && i < siblings.size(); i += step) {
                Spot other = siblings.get(i);
                if (other.table || other.graphic || !other.text.isBlank())
                    return wantTable ? other.table : other.graphic;
            }
            return false;
        }
    }

    /** 用原件标题的标识和文字映射结果章节，允许前文增删段落造成物理锚点移动。 */
    private static final class Outline {
        final Map<String, Spot> byAnchor = new HashMap<>();
        final Map<String, Spot> byId = new HashMap<>();
        final Map<List<String>, Deque<Spot>> byTitle = new HashMap<>();
        final Map<String, Spot> byBookmark = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        /**
         * 从原件实际块位置建立标题索引，同时为原件的前置内容、章节正文和表内段落标记归属。
         *
         * @param source 已解析的原件快照
         * @param records 导入记录中的 sections 数组，每项含 sourceAnchor 和可选的 level
         */
        Outline(Snapshot source, JsonNode records) {
            Map<String, Integer> levels = new HashMap<>();
            for (JsonNode row : records) levels.put(row.path("sourceAnchor").asText(), row.path("level").asInt(1));
            String section = "";
            for (Spot p : source.spots) {
                if (levels.containsKey(p.anchor)) {
                    section = p.anchor;
                    byAnchor.put(section, p);
                    p.level = levels.get(section);
                    if (!p.paraId.isEmpty()) byId.put(p.paraId, p);
                    byTitle.computeIfAbsent(List.of(p.style, p.text), k -> new ArrayDeque<>()).add(p);
                }
                p.section = section;
            }
            source.bookmarks.forEach((name, p) -> { if (p.level > 0) byBookmark.put(name, p); });
        }
        /**
         * 先通过书签、段落 ID 或相同样式及标题确定章节。仅对其余同位同样式的段落回退，
         * 以保留无 Word 段落 ID 的标题改名后的原章节位置。
         *
         * @param output 待附加原章节锚点的结果快照
         */
        void assign(Snapshot output) {
            Map<Spot, Spot> matches = new HashMap<>();
            output.bookmarks.forEach((name, p) -> { if (byBookmark.containsKey(name)) matches.put(p, byBookmark.get(name)); });
            Set<Spot> used = new HashSet<>();
            for (Spot p : output.spots) {
                if (p.table || p.inTable) continue;
                Spot original = matches.getOrDefault(p, byId.get(p.paraId));
                if (original != null && used.add(original)) matches.put(p, original);
                else matches.remove(p);
            }
            for (Spot p : output.spots) {
                if (p.table || p.inTable || matches.containsKey(p)) continue;
                Deque<Spot> titles = byTitle.get(List.of(p.style, p.text));
                if (titles == null) continue;
                while (!titles.isEmpty() && used.contains(titles.peek())) titles.remove();
                if (!titles.isEmpty()) {
                    Spot original = titles.remove();
                    used.add(original);
                    matches.put(p, original);
                }
            }
            String section = "";
            for (Spot p : output.spots) {
                Spot original = matches.get(p);
                if (original == null) {
                    Spot candidate = byAnchor.get(p.anchor);
                    if (candidate != null && candidate.style.equals(p.style) && used.add(candidate)) original = candidate;
                }
                if (original != null) {
                    section = original.anchor;
                    p.level = original.level;
                }
                p.section = section;
            }
        }
    }

    private static final class Field {
        final Spot spot;
        final StringBuilder instruction = new StringBuilder(), value = new StringBuilder();
        boolean separated;
        Field(Spot spot) { this.spot = spot; }
    }

    private static final class Finding {
        final Spot spot;
        final String code, detail, message;
        Finding(Spot spot, String code, String detail, String message) {
            this.spot = spot; this.code = code; this.detail = detail; this.message = message;
        }
        List<String> key() { return List.of(spot.section, code, detail); }
        /**
         * 在相同章节、代码及具体目标的问题中匹配一次原件记录。一个原件问题只抵扣一次，
         * 以便同一位置出现的第二个相同占位或引用仍被识别为新增问题。
         *
         * @param old 尚未匹配的同类原件记录，匹配成功时移除对应项
         * @return 找到相同段落文字、原生 ID 或块位置时返回 true
         */
        boolean consume(List<Finding> old) {
            for (int i = 0; i < old.size(); i++) {
                Spot p = old.get(i).spot;
                if (p.text.equals(spot.text) || p.anchor.equals(spot.anchor)
                        || !p.paraId.isEmpty() && p.paraId.equals(spot.paraId)) {
                    old.remove(i);
                    return true;
                }
            }
            return false;
        }
        void write(ArrayNode out, boolean original) {
            out.addObject().put("section", spot.section).put("anchor", spot.anchor).put("code", code)
                    .put("message", message).put("origin", original ? "source" : "generated")
                    .put("severity", original ? "warning" : "error");
        }
    }

    /** 捕获书签范围开头的显示文字，足以比较题注编号，避免累积跨章节书签的全部正文。 */
    private static final class Bookmark {
        final String name;
        final Spot start;
        final StringBuilder prefix = new StringBuilder();
        Bookmark(String name, Spot start) { this.name = name; this.start = start; }
        void append(String text) {
            int count = Math.min(text.length(), 128 - prefix.length());
            if (count > 0) prefix.append(text, 0, count);
        }
    }

    private static final class Snapshot {
        final List<Spot> spots = new ArrayList<>();
        final List<Finding> findings = new ArrayList<>();
        final Map<String, Spot> bookmarks = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<String, Bookmark> openBookmarks = new HashMap<>();
        final Map<String, String> bookmarkValues = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<Spot, List<Field>> fields = new HashMap<>();
        final Map<String, String> styles = new HashMap<>();
        final Deque<Field> stack = new ArrayDeque<>();
        final Map<String, Integer> sequence = new HashMap<>();
        final int[] chapter = new int[10];

        /**
         * 按导入器的物理节、块、表行和逻辑网格列编号，保留跨段复杂域及书签范围。
         *
         * @param container 正文根或表格单元格
         * @param prefix 单元格的原生位置前缀，正文根使用空串
         * @param body 是否位于正文根，只有正文根直接段落的分节符改变节编号
         */
        void blocks(Element container, String prefix, boolean body) {
            int section = 0, index = 0;
            List<Spot> siblings = new ArrayList<>();
            List<Element> pendingMarks = new ArrayList<>();
            for (Element element : children(container, "p", "tbl", "bookmarkStart", "bookmarkEnd")) {
                if (element.getLocalName().startsWith("bookmark")) {
                    pendingMarks.add(element);
                    continue;
                }
                String anchor = (body ? "s" + section : prefix) + "-b" + index++;
                Spot p = new Spot(anchor, element, siblings);
                p.inTable = !body;
                for (Element mark : pendingMarks) bookmark(mark, p);
                pendingMarks.clear();
                spots.add(p);
                if (p.table) {
                    int row = 0;
                    for (Element tr : children(element, "tr")) {
                        int column = integer(val(child(child(tr, "trPr"), "gridBefore")), 0);
                        for (Element tc : children(tr, "tc")) {
                            blocks(tc, anchor + "-r" + row + "c" + column, false);
                            column += Math.max(1, integer(val(child(child(tc, "tcPr"), "gridSpan")), 1));
                        }
                        row++;
                    }
                } else {
                    for (Node n = element.getParentNode(); n instanceof Element; n = n.getParentNode())
                        if ("sdt".equals(n.getLocalName()) && showingPlaceholder((Element)n)) p.contentPlaceholder = true;
                    StringBuilder visible = new StringBuilder();
                    visit(element, p, visible);
                    p.text = visible.toString().strip();
                    if (body && child(child(element, "pPr"), "sectPr") != null) { section++; index = 0; }
                }
            }
            if (!siblings.isEmpty()) for (Element mark : pendingMarks) bookmark(mark, siblings.get(siblings.size() - 1));
        }

        private boolean showingPlaceholder(Element control) {
            Element flag = child(child(control, "sdtPr"), "showingPlcHdr");
            return flag != null && !Set.of("0", "off", "false").contains(val(flag));
        }

        /**
         * 按 Word 的数值 ID 配对起止位置，按保留原始拼写的名称建立引用索引。
         *
         * @param mark 书签起点或终点元素
         * @param p 标记所属段落，段间标记优先归于随后的块
         */
        void bookmark(Element mark, Spot p) {
            String id = attr(mark, "id");
            if ("bookmarkStart".equals(mark.getLocalName())) {
                String name = attr(mark, "name");
                bookmarks.putIfAbsent(name, p);
                openBookmarks.put(id, new Bookmark(name, p));
            } else {
                Bookmark start = openBookmarks.remove(id);
                if (start == null) findings.add(new Finding(p, "BOOKMARK_RANGE", id,
                        "书签结束位置缺少对应的起点，编号 " + id));
                else bookmarkValues.put(start.name, start.prefix.toString().strip());
            }
        }

        Field field(Spot p) {
            Field f = new Field(p);
            fields.computeIfAbsent(p, key -> new ArrayList<>()).add(f);
            return f;
        }

        /**
         * 顺序拼接跨 run 的域指令，独立处理嵌套域的指令区和缓存结果区。
         *
         * @param e 当前处理的 Word 元素
         * @param p 对应的正文段或单元格段落
         * @param visible 当前段落的可见文本缓冲区
         */
        void visit(Element e, Spot p, StringBuilder visible) {
            String tag = e.getLocalName();
            if (SKIP.contains(tag)) return;
            switch (tag) {
                case "drawing": case "pict": case "object": p.graphic = true; return;
                case "bookmarkStart": case "bookmarkEnd": bookmark(e, p); return;
                case "hyperlink":
                    if (e.hasAttributeNS(e.getNamespaceURI(), "anchor") && !e.hasAttributeNS(REL, "id")) {
                        Field link = field(p);
                        link.instruction.append("HYPERLINK \\l \"").append(attr(e, "anchor")).append('"');
                    }
                    break;
                case "fldSimple":
                    Field simple = field(p);
                    simple.instruction.append(attr(e, "instr"));
                    simple.separated = true;
                    stack.push(simple);
                    break;
                case "fldChar":
                    String boundary = attr(e, "fldCharType");
                    if ("begin".equals(boundary)) stack.push(field(p));
                    if (!stack.isEmpty() && "separate".equals(boundary)) stack.peek().separated = true;
                    if (!stack.isEmpty() && "end".equals(boundary)) closeField();
                    return;
                case "instrText":
                    if (!stack.isEmpty() && !stack.peek().separated) stack.peek().instruction.append(e.getTextContent());
                    return;
                case "sdt":
                    if (showingPlaceholder(e)) p.contentPlaceholder = true;
                    break;
                case "tab": case "br": case "cr": visible.append(' '); return;
                case "t":
                    String text = e.getTextContent();
                    visible.append(text);
                    for (Bookmark bookmark : openBookmarks.values()) bookmark.append(text);
                    if (!stack.isEmpty() && stack.peek().separated) stack.peek().value.append(text);
                    return;
                default: break;
            }
            for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
                if (n instanceof Element && e.getNamespaceURI().equals(n.getNamespaceURI())) visit((Element)n, p, visible);
            if ("fldSimple".equals(tag)) closeField();
        }

        void closeField() {
            Field done = stack.pop();
            if (!stack.isEmpty()) {
                Field parent = stack.peek();
                (parent.separated ? parent.value : parent.instruction).append(done.value);
            }
        }

        /**
         * 在所有段落及书签建索引后调用一次，按出现次序核对前向引用、未填位置和题注。
         * 核对结果追加至当前快照的 findings；原件、结果使用相同规则。
         */
        void validate() {
            for (Bookmark start : openBookmarks.values()) findings.add(new Finding(start.start, "BOOKMARK_RANGE",
                    start.name, "书签缺少对应的结束位置：" + start.name));
            for (Spot p : spots) {
                if (p.table) continue;
                if (p.level > 0) for (int i = p.level; i < chapter.length; i++) chapter[i]++;
                Matcher markers = MARKER.matcher(p.text);
                while (markers.find()) placeholder(p, markers.group());
                if (p.contentPlaceholder) placeholder(p, "Word 内容控件");
                boolean seq = false;
                for (Field f : fields.getOrDefault(p, List.of())) {
                    List<String> tokens = tokens(f.instruction);
                    if (tokens.size() < 2) continue;
                    String kind = tokens.get(0).toUpperCase(Locale.ROOT);
                    if ("SEQ".equals(kind) && captionKind(tokens.get(1)) != null) {
                        seq = true;
                        caption(p, tokens.get(1), tokens, f.value.toString().strip(), "");
                    } else if ("REF".equals(kind) || "PAGEREF".equals(kind)) {
                        reference(p, kind, tokens.get(1));
                        if ("REF".equals(kind)) checkCaptionReference(f, tokens);
                    } else if ("HYPERLINK".equals(kind) && tokens.get(1).startsWith("\\")) {
                        String target = option(tokens, "\\l");
                        if (target != null) reference(p, kind, target);
                    } else if ("MERGEFIELD".equals(kind)) {
                        String value = f.value.toString().strip();
                        if (value.isEmpty() || value.equals("«" + tokens.get(1) + "»"))
                            placeholder(p, "MERGEFIELD " + tokens.get(1));
                    }
                }
                Matcher error = FIELD_ERROR.matcher(p.text);
                if (error.find()) findings.add(new Finding(p, "WORD_FIELD_ERROR", error.group(),
                        "正文含有 Word 域显示错误：" + error.group()));
                if (!seq) {
                    Matcher label = LABEL.matcher(p.text);
                    String style = styles.getOrDefault(p.style, p.style).toLowerCase(Locale.ROOT);
                    if (label.find() && (style.contains("caption") || style.contains("题注"))) {
                        String number = label.group(2);
                        Matcher digits = DIGITS.matcher(number);
                        int last = 0;
                        while (digits.find()) last = digits.start();
                        caption(p, label.group(1), List.of(), number.substring(last), number.substring(0, last));
                    }
                }
            }
        }

        void placeholder(Spot p, String marker) {
            findings.add(new Finding(p, "UNFILLED_PLACEHOLDER", marker, "仍有未填写的占位：" + marker));
        }

        void reference(Spot p, String kind, String name) {
            if (!name.isBlank() && !bookmarks.containsKey(name))
                findings.add(new Finding(p, "BROKEN_BOOKMARK_REFERENCE", kind + "/" + name,
                        kind + " 找不到目标书签 " + name));
        }

        /**
         * 比较 REF 的显示编号和被引用书签范围内的题注编号，跳过相对位置和段落编号等开关。
         *
         * @param field 带有可见缓存结果的 REF 域
         * @param tokens 域指令，第二项为目标书签名
         */
        void checkCaptionReference(Field field, List<String> tokens) {
            for (String token : tokens)
                if (Set.of("\\p", "\\n", "\\r", "\\w", "\\f").contains(token.toLowerCase(Locale.ROOT))) return;
            String target = bookmarkValues.get(tokens.get(1));
            if (target == null) return;
            Matcher expected = LABEL.matcher(target), actual = LABEL.matcher(field.value.toString());
            if (expected.find() && actual.find() && (!captionKind(expected.group(1)).equals(captionKind(actual.group(1)))
                    || !expected.group(2).equals(actual.group(2))))
                findings.add(new Finding(field.spot, "CAPTION_REFERENCE_MISMATCH", tokens.get(1) + "/" + actual.group(),
                        "交叉引用显示为 " + actual.group().strip() + "，书签 " + tokens.get(1) + " 对应 " + expected.group().strip()));
        }

        /**
         * 检查缓存序号和相邻的实际图表。显式重置、重复前一编号及按大纲重置均遵循 SEQ 开关。
         * 检测到跳号后从当前值继续，以免同一跳号引发后续所有题注重复报错。
         *
         * @param p 题注的实际段落位置
         * @param name 题注类别名称
         * @param tokens 完整域词元，手工题注使用空列表
         * @param value 当前序号缓存
         * @param prefix 手工多级序号的章节前缀
         */
        void caption(Spot p, String name, List<String> tokens, String value, String prefix) {
            String kind = captionKind(name);
            boolean table = "表".equals(kind);
            String series = name.toLowerCase(Locale.ROOT) + "/" + prefix;
            int level = integer(option(tokens, "\\s"), 0);
            if (level > 0 && level < chapter.length) series += "/" + chapter[level];
            int previous = sequence.getOrDefault(series, 0);
            boolean repeat = tokens.stream().anyMatch("\\c"::equalsIgnoreCase);
            int expected = integer(option(tokens, "\\r"), previous + (repeat ? 0 : 1));
            int actual = integer(value, -1);
            sequence.put(series, actual >= 0 ? actual : expected);
            if (tokens.stream().anyMatch("\\h"::equalsIgnoreCase)) return;
            String format = option(tokens, "\\*");
            boolean decimal = format == null || Set.of("ARABIC", "MERGEFORMAT", "CHARFORMAT").contains(format.toUpperCase(Locale.ROOT));
            if ((actual >= 0 || decimal || value.isEmpty()) && actual != expected)
                findings.add(new Finding(p, "CAPTION_NUMBER", name + "/" + prefix + value,
                        kind + "题注序号应为 " + expected + "，当前为 " + (value.isEmpty() ? "空" : value)));
            if (!(table && p.inTable || !table && p.graphic || p.nextObject(-1, table) || p.nextObject(1, table)))
                findings.add(new Finding(p, "CAPTION_OBJECT_MISSING", kind,
                        kind + "题注附近找不到对应的" + (table ? "表格" : "图形")));
        }
    }

    private static String captionKind(String name) {
        switch (name.toLowerCase(Locale.ROOT)) {
            case "table": case "表格": case "附表": case "表": return "表";
            case "figure": case "附图": case "图": return "图";
            default: return null;
        }
    }

    private static List<String> tokens(CharSequence instruction) {
        List<String> result = new ArrayList<>();
        Matcher m = TOKEN.matcher(instruction);
        while (m.find()) result.add(m.group(1) != null ? m.group(1) : m.group(2));
        return result;
    }

    private static String option(List<String> tokens, String name) {
        for (int i = 1; i + 1 < tokens.size(); i++)
            if (name.equalsIgnoreCase(tokens.get(i))) return tokens.get(i + 1);
        return null;
    }

    /**
     * 读取 Word 可选的十进制属性或数字域结果。缺省开关、罗马数字等非十进制显示格式
     * 和超出 int 范围的数字均返回调用点指定的缺省值。
     *
     * @param text 可含正负号的十进制文字，允许为 null
     * @param fallback 缺省、非十进制或越界时的结果
     * @return 已解析的 int 值，无法表示时返回 fallback
     */
    private static int integer(String text, int fallback) {
        if (text == null || text.isEmpty()) return fallback;
        boolean negative = text.charAt(0) == '-';
        int start = negative || text.charAt(0) == '+' ? 1 : 0;
        if (start == text.length()) return fallback;
        long limit = negative ? -(long)Integer.MIN_VALUE : Integer.MAX_VALUE;
        long value = 0;
        for (int i = start; i < text.length(); i++) {
            char digit = text.charAt(i);
            if (digit < '0' || digit > '9') return fallback;
            value = value * 10 + digit - '0';
            if (value > limit) return fallback;
        }
        return (int)(negative ? -value : value);
    }

    private static Element child(Element e, String name) {
        if (e != null) for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && name.equals(n.getLocalName()) && e.getNamespaceURI().equals(n.getNamespaceURI()))
                return (Element)n;
        return null;
    }

    private static String attr(Element e, String name) {
        return e == null ? "" : e.getAttributeNS(e.getNamespaceURI(), name);
    }

    private static String val(Element e) { return attr(e, "val"); }
}
