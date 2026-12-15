package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.bugstack.application.template.importer.WordContentReader.children;

/** 在原文档的 WordprocessingML 表格、题注和书签节点上应用可变行、可变表数的报告数据。 */
final class ReportTableExpansion {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Pattern CELL = Pattern.compile("r(0|[1-9][0-9]*)c(0|[1-9][0-9]*)");
    private static final Pattern CAPTION = Pattern.compile("^(表格|附表|表|Table)\\s*\\d+(?:[.-]\\d+)*\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern REFERENCE = Pattern.compile("(?i)^\\s*(?:(?:REF|PAGEREF)\\s+|HYPERLINK\\s+\\\\l\\s+)\"?([^\"\\s]+)");
    private final Set<String> usedIds = new HashSet<>();
    private final Set<String> usedNames = new HashSet<>();
    private int nextId = 1;

    private ReportTableExpansion(Element body) {
        for (Element e : descendants(body, "*")) {
            if (e.hasAttributeNS(W, "id")) usedIds.add(attr(e, "id"));
            if (e.hasAttribute("id")) usedIds.add(e.getAttribute("id"));
            if ("bookmarkStart".equals(e.getLocalName())) usedNames.add(attr(e, "name"));
            if ("id".equals(e.getLocalName())) usedIds.add(attr(e, "val"));
        }
    }

    /**
     * 按导入时的分节、块和单元格位置定位全部样表，再执行计划。
     * 计划的 templateRow 至 endRow（默认表尾）为数据区，固定区通过 r行c逻辑列 编辑。
     * 行值按可见单元格从左到右填充，合并续格不占用值。零行保留固定区。
     *
     * @param body 原件的 w:body，尚未增删段落
     * @param plans 表格计划数组，锚点必须唯一，且不能同时展开相互嵌套的表
     * @throws IllegalArgumentException 锚点、行列、题注或原生节点结构无效时抛出
     */
    static void apply(Element body, JsonNode plans) {
        ReportTableExpansion expansion = new ReportTableExpansion(body);
        Map<String,JsonNode> requests = new LinkedHashMap<>();
        for (JsonNode plan : plans) {
            String anchor = plan.path("tableAnchor").asText("");
            if (anchor.isBlank() || requests.putIfAbsent(anchor, plan) != null)
                throw new IllegalArgumentException("tableAnchor 为空或重复：" + anchor);
        }
        Map<String,Element> tables = new HashMap<>();
        int section = 0, index = 0;
        for (Element block : children(body, "p", "tbl")) {
            String anchor = "s" + section + "-b" + index++;
            if ("tbl".equals(block.getLocalName())) indexTable(block, anchor, requests.keySet(), tables);
            else if (!children(first(block, "pPr"), "sectPr").isEmpty()) { section++; index = 0; }
        }
        for (String anchor : requests.keySet()) {
            if (!tables.containsKey(anchor)) throw new IllegalArgumentException("未找到原件表格：" + anchor);
        }
        Set<String> removed = new HashSet<>(expansion.usedNames);
        requests.forEach((anchor, plan) -> expansion.expand(tables.get(anchor), plan));
        for (Element bookmark : descendants(body, "bookmarkStart")) removed.remove(attr(bookmark,"name"));
        if (!removed.isEmpty()) {
            for (WordTocCache.Range field : WordTocCache.fields(body)) {
                Matcher ref = REFERENCE.matcher(field.code);
                if (ref.find() && removed.contains(ref.group(1)))
                    throw new IllegalArgumentException("删除的表格或行仍被域引用：" + ref.group(1));
            }
            for (Element link : descendants(body,"hyperlink")) {
                if (removed.contains(attr(link,"anchor")))
                    throw new IllegalArgumentException("删除的表格或行仍被超链接引用：" + attr(link,"anchor"));
            }
        }
    }

    private static void indexTable(Element table, String anchor, Set<String> requested, Map<String,Element> result) {
        boolean nested = requested.stream().anyMatch(key -> key.startsWith(anchor + "-r"));
        if (requested.contains(anchor)) {
            if (nested) throw new IllegalArgumentException("不能同时展开父表及其嵌套表：" + anchor);
            result.put(anchor, table);
        }
        if (!nested) return;
        List<Element> rows = children(table, "tr");
        for (int row = 0; row < rows.size(); row++) {
            Element tr = rows.get(row);
            int column = number(first(first(tr, "trPr"), "gridBefore"), 0);
            int block = 0;
            String prefix = "";
            for (Element cell : children(tr, "tc")) {
                Element props = first(cell, "tcPr");
                if (!continues(first(props, "hMerge"))) {
                    prefix = anchor + "-r" + row + "c" + column + "-b";
                    block = 0;
                }
                for (Element item : children(cell, "p", "tbl")) {
                    if ("tbl".equals(item.getLocalName())) indexTable(item, prefix + block, requested, result);
                    block++;
                }
                column += number(first(props, "gridSpan"), 1);
            }
        }
    }

    private void expand(Element table, JsonNode plan) {
        String mode = plan.path("mode").asText();
        JsonNode instances = plan.path("tables");
        if (!Set.of("rows","tables").contains(mode) || !instances.isArray() ||
                ("rows".equals(mode) && instances.size() != 1))
            throw new IllegalArgumentException("表格计划须使用 rows（一个表）或 tables 模式及 tables 数组");
        List<Element> rows = children(table, "tr");
        int start = index(plan.path("templateRow"), rows.size(), "templateRow");
        int end = plan.has("endRow") ? index(plan.get("endRow"), rows.size(), "endRow") : rows.size() - 1;
        if (end < start) throw new IllegalArgumentException("endRow 不能小于 templateRow");

        Node previous = table.getPreviousSibling();
        while (previous != null && !(previous instanceof Element)) previous = previous.getPreviousSibling();
        Element sourceCaption = !plan.path("preserveOriginalCaption").asBoolean() && previous instanceof Element
                && isCaption((Element)previous) ? (Element)previous : null;
        Node parent = table.getParentNode();
        int copyIndex = 0;
        for (JsonNode instance : instances) {
            if (!instance.isObject()) throw new IllegalArgumentException("表格实例须为对象");
            Element copy = (Element)table.cloneNode(true);
            fill(copy, start, end, instance, !plan.path("columnRequirements").isEmpty());
            Element caption = sourceCaption == null ? null : (Element)sourceCaption.cloneNode(true);
            if (caption != null || instance.has("title") || "tables".equals(mode)) {
                if (caption == null) caption = NativeWordReport.child(table, "p");
                caption(caption, instance);
            }
            if (copyIndex++ > 0) {
                if (caption != null) {
                    WordTocCache.Range seq = sequence(caption);
                    String advancing = seq.code.toString().replaceAll("(?i)\\\\r\\s+-?\\d+|\\\\c(?=\\s|$)", "");
                    updateCode(seq, advancing);
                    seq.start.removeAttributeNS(W,"fldLock");
                }
                renew(caption == null ? List.of(copy) : List.of(caption,copy));
            }
            if (caption != null) parent.insertBefore(caption, table);
            parent.insertBefore(copy, table);
        }
        if (sourceCaption != null) parent.removeChild(sourceCaption);
        parent.removeChild(table);
    }

    private static int index(JsonNode value, int size, String name) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0 || value.intValue() >= size)
            throw new IllegalArgumentException(name + " 超出样表行范围");
        return value.intValue();
    }

    private void fill(Element table, int start, int end, JsonNode instance, boolean allowOmittedTail) {
        List<Element> rows = children(table, "tr");
        JsonNode data = instance.path("rows");
        if (!data.isArray()) throw new IllegalArgumentException("每份表格的 rows 必须是数组");
        if (data.isEmpty() && start == 0 && end == rows.size() - 1)
            throw new IllegalArgumentException("零条数据的表格须保留至少一行表头或固定信息");
        JsonNode values = instance.path("values");
        if (!values.isMissingNode() && !values.isObject()) throw new IllegalArgumentException("values 须是固定单元格与文字的映射");
        values.fields().forEachRemaining(entry -> {
            Matcher match = CELL.matcher(entry.getKey());
            if (!match.matches()) throw new IllegalArgumentException("固定单元格地址应为 r行c逻辑列：" + entry.getKey());
            int row = Integer.parseInt(match.group(1)), column = Integer.parseInt(match.group(2));
            if (row >= rows.size() || (row >= start && row <= end))
                throw new IllegalArgumentException("固定单元格位置不在保留区：" + entry.getKey());
            Element cell = visibleCells(rows.get(row)).get(column);
            if (cell == null) throw new IllegalArgumentException("固定单元格位置不存在或是合并续格：" + entry.getKey());
            writeCell(cell, text(entry.getValue()));
        });
        Element donor = rows.get(start);
        Set<Integer> groupColumns = new HashSet<>();
        if (start < end) {
            Map<Integer,Element> following = gridCells(rows.get(start + 1));
            for (var entry : visibleCells(donor).entrySet()) {
                Element nextCell = following.get(entry.getKey());
                Element merge = first(first(entry.getValue(), "tcPr"), "vMerge");
                if (merge != null && nextCell != null && continues(first(first(nextCell, "tcPr"), "vMerge")))
                    groupColumns.add(entry.getKey());
            }
        }
        Map<Integer,String> previousGroups = new HashMap<>();
        int ordinal = 0;
        for (JsonNode valuesRow : data) {
            JsonNode origin=instance.path("rowOrigins").path(Integer.toString(ordinal));
            Element prototype=origin.has("row") ? rows.get(index(origin.get("row"),rows.size(),"样行")) : donor;
            boolean original=origin.path("retainOriginal").asBoolean();
            if (original && (ordinal!=0 || start!=end || prototype!=donor))
                throw new IllegalArgumentException("原样保留的行必须是单行重复区中的第一行");
            Element copy = (Element)prototype.cloneNode(true);
            if (!origin.isMissingNode() && !original)
                for (Element cell:children(copy,"tc")) {
                    // A partial vertical group is not a reusable row. Leave ambiguous layouts for review.
                    if (first(first(cell,"tcPr"),"vMerge")!=null || !children(cell,"tbl").isEmpty())
                        throw new IllegalArgumentException("样行包含跨行合并或嵌套表，请选择普通数据行");
                    for (Element p:children(cell,"p")) if (!WordSectionEdits.isProse(p))
                        throw new IllegalArgumentException("样行包含域、书签或图形，请选择普通数据行");
                }
            var cells = visibleCells(copy);
            if (!valuesRow.isArray() || valuesRow.size() > cells.size()
                    || (!allowOmittedTail && valuesRow.size() != cells.size()))
                throw new IllegalArgumentException("第 " + (ordinal+1) + " 条数据应有 " + cells.size() + " 个可见单元格");
            int column = 0;
            for (var entry : cells.entrySet()) {
                Element cell = entry.getValue();
                String value = column<valuesRow.size()?text(valuesRow.get(column)):"";
                column++;
                if (groupColumns.contains(entry.getKey()) && value.equals(previousGroups.put(entry.getKey(), value))) {
                    set(first(first(cell, "tcPr"), "vMerge"), "val", "continue");
                    value = "";
                }
                if (!original || !cellText(cell).equals(value)) writeCell(cell, value);
                JsonNode style=instance.path("cellStyles").path("r"+(start+ordinal)+"c"+entry.getKey());
                if(!style.isMissingNode()) for(Element p:children(cell,"p")) {
                    WordParagraphStyle.validate(style);
                    WordParagraphStyle.apply(p,style);
                }
            }
            if (ordinal++ > 0 || prototype!=donor) renew(List.of(copy));
            donor.getParentNode().insertBefore(copy, donor);
        }
        for (Element row : rows.subList(start, end + 1)) row.getParentNode().removeChild(row);
        instance.path("fixedCellStyles").fields().forEachRemaining(entry -> {
            Matcher key=CELL.matcher(entry.getKey());
            if (!key.matches()) throw new IllegalArgumentException("固定单元格样式地址无效");
            int row=Integer.parseInt(key.group(1)), column=Integer.parseInt(key.group(2));
            if(row>=rows.size() || (row>=start && row<=end)) throw new IllegalArgumentException("固定样式单元格行无效");
            Element cell=visibleCells(rows.get(row)).get(column);
            if(cell==null)throw new IllegalArgumentException("固定样式单元格不存在");
            WordParagraphStyle.validate(entry.getValue());
            for(Element p:children(cell,"p")) WordParagraphStyle.apply(p,entry.getValue());
        });
    }

    private static String cellText(Element cell) {
        java.util.StringJoiner lines=new java.util.StringJoiner("\n");
        for(Element p:children(cell,"p")) {
            StringBuilder line=new StringBuilder();
            for(Element element:descendants(p,"*")) {
                if(!W.equals(element.getNamespaceURI())) continue;
                switch(element.getLocalName()) {
                    case "t": line.append(element.getTextContent()); break;
                    case "tab": line.append('\t'); break;
                    case "br": case "cr": line.append('\n'); break;
                    default: break;
                }
            }
            lines.add(line);
        }
        return lines.toString();
    }

    private static Map<Integer,Element> visibleCells(Element row) {
        Map<Integer,Element> cells = gridCells(row);
        cells.values().removeIf(cell -> {
            Element props = first(cell, "tcPr");
            return continues(first(props, "vMerge")) || continues(first(props, "hMerge"));
        });
        return cells;
    }

    private static Map<Integer,Element> gridCells(Element row) {
        Map<Integer,Element> cells = new LinkedHashMap<>();
        int column = number(first(first(row, "trPr"), "gridBefore"), 0);
        for (Element cell : children(row, "tc")) {
            Element props = first(cell, "tcPr");
            cells.put(column, cell);
            column += number(first(props, "gridSpan"), 1);
        }
        return cells;
    }

    private static boolean continues(Element merge) {
        return merge != null && (attr(merge, "val").isEmpty() || "continue".equals(attr(merge, "val")));
    }

    private static int number(Element e, int fallback) {
        return e == null ? fallback : Integer.parseInt(attr(e, "val"));
    }

    private static String text(JsonNode value) {
        if (!value.isTextual()) throw new IllegalArgumentException("表题、固定单元格及行内容均须为字符串");
        NativeWordReport.validateText(value.textValue());
        return value.textValue();
    }

    static void writeCell(Element cell, String value) {
        List<Element> paragraphs = children(cell, "p");
        if (paragraphs.isEmpty() || !children(cell, "tbl").isEmpty())
            throw new IllegalArgumentException("不能用文字覆盖嵌套表或没有段落的单元格");
        Element target = null;
        for (Element p : paragraphs) {
            if (!WordTocCache.fields(p).isEmpty()) throw new IllegalArgumentException("不能用文字覆盖含域的单元格");
            for (Element e : descendants(p, "*")) {
                if (!W.equals(e.getNamespaceURI())) continue;
                String tag = e.getLocalName();
                if ("t".equals(tag) && target == null) target = e;
                else if (Set.of("t","tab","br","cr").contains(tag) && "r".equals(e.getParentNode().getLocalName()))
                    e.getParentNode().removeChild(e);
            }
        }
        if (target == null) {
            Element firstRun = first(paragraphs.get(0), "r");
            target = firstRun == null ? paragraphs.get(0) : firstRun;
        }
        NativeWordReport.replace(target, value);
    }

    private static boolean isCaption(Element p) {
        if (!"p".equals(p.getLocalName())) return false;
        return sequence(p) != null || CAPTION.matcher(visibleText(p).strip()).matches();
    }

    private static WordTocCache.Range sequence(Element p) {
        for (WordTocCache.Range field : WordTocCache.fields(p))
            if (WordTocCache.TABLE_SEQ.matcher(field.code).find()) return field;
        return null;
    }

    private static String visibleText(Element e) {
        StringBuilder text = new StringBuilder();
        for (Element t : descendants(e, "t")) text.append(t.getTextContent());
        return text.toString();
    }

    private void caption(Element p, JsonNode instance) {
        WordTocCache.Range field = sequence(p);
        String title = instance.has("title") ? text(instance.get("title")) : null;
        if (field == null) {
            Matcher old = CAPTION.matcher(visibleText(p).strip());
            boolean plain = old.matches();
            String label = plain ? old.group(1) : "表";
            if (title == null) title = plain ? old.group(2) : "";
            // 平面题注转为原生域，保留现有锚点及段落、首个文字 run 的直接样式。
            Element donor = first(p, "r"), prefix = run(p, donor, label + " ");
            Element nativeField = NativeWordReport.child(p, "fldSimple");
            set(nativeField, "instr", " SEQ " + label + " \\* ARABIC ");
            nativeField.appendChild(run(p, donor, "1"));
            Element suffix = run(p, donor, title.isEmpty() ? "" : " " + title);
            Node at = donor;
            p.insertBefore(prefix, at);
            p.insertBefore(nativeField, at);
            p.insertBefore(suffix, at);
            for (Element r : children(p, "r")) if (r != prefix && r != suffix) p.removeChild(r);
            if (descendants(p, "bookmarkStart").isEmpty()) addBookmark(p, prefix, nativeField);
            return;
        }
        if (field.end == null) throw new IllegalArgumentException("表格题注的 SEQ 域缺少结束标记");
        Node end = field.end;
        while (end.getParentNode() != p) end = end.getParentNode();
        if (title != null) {
            List<Element> suffix = new ArrayList<>();
            for (Node n = end.getNextSibling(); n != null; n = n.getNextSibling())
                if (n instanceof Element) suffix.addAll(descendants((Element)n, "t"));
            if (suffix.isEmpty()) p.appendChild(run(p, first(p, "r"), title.isEmpty() ? "" : " " + title));
            else {
                for (int i=1;i<suffix.size();i++) suffix.get(i).setTextContent("");
                NativeWordReport.replace(suffix.get(0), title.isEmpty() ? "" : " " + title);
            }
        }
        if (descendants(p, "bookmarkStart").isEmpty()) {
            Node first = p.getFirstChild();
            Element props = first(p, "pPr");
            if (props != null) first = props.getNextSibling();
            addBookmark(p, first, end);
        }
    }

    private static Element run(Element p, Element donor, String value) {
        Element r = NativeWordReport.child(p, "r");
        Element props = first(donor, "rPr");
        if (props != null) r.appendChild(props.cloneNode(true));
        NativeWordReport.replace(r, value);
        return r;
    }

    private void addBookmark(Element p, Node start, Node end) {
        Element opening = NativeWordReport.child(p, "bookmarkStart"), closing = NativeWordReport.child(p, "bookmarkEnd");
        String id = newId();
        set(opening, "id", id); set(closing, "id", id); set(opening, "name", newName(id));
        p.insertBefore(opening, start); p.insertBefore(closing, end.getNextSibling());
    }

    private String newId() {
        while (!usedIds.add(Integer.toString(nextId))) nextId++;
        return Integer.toString(nextId++);
    }

    private String newName(String id) {
        String name = "ReportTable_" + id;
        while (!usedNames.add(name)) name = "ReportTable_" + newId();
        return name;
    }

    /** 为复制区域分配新书签及对象标识，同时把区域内部的 REF、PAGEREF、超链接指向相应副本。 */
    private void renew(List<Element> roots) {
        Map<String,String> ids = new HashMap<>(), names = new HashMap<>();
        List<Element> elements = new ArrayList<>();
        for (Element root : roots) { elements.add(root); elements.addAll(descendants(root, "*")); }
        for (Element e : elements) {
            if ("bookmarkStart".equals(e.getLocalName()) && W.equals(e.getNamespaceURI())) {
                String id = newId(), name = newName(id);
                ids.put(attr(e,"id"),id); names.put(attr(e,"name"),name);
                set(e,"id",id); set(e,"name",name);
            }
        }
        Set<String> ends = new HashSet<>();
        for (Element e : elements) {
            String tag = e.getLocalName();
            if (W.equals(e.getNamespaceURI())) {
                if ("bookmarkEnd".equals(tag)) {
                    String old = attr(e, "id");
                    if (!ids.containsKey(old)) throw new IllegalArgumentException("跨越复制区域的书签无法重复展开：" + old);
                    ends.add(old); set(e,"id",ids.get(old));
                } else if ("hyperlink".equals(tag) && names.containsKey(attr(e,"anchor"))) {
                    set(e,"anchor",names.get(attr(e,"anchor")));
                } else if ("id".equals(tag) && "sdtPr".equals(e.getParentNode().getLocalName())) set(e,"val",newId());
            }
            if ("docPr".equals(tag) || "cNvPr".equals(tag)) e.setAttribute("id",newId());
            // Word 可自行分配可选的段落及绘图编辑标识，保留首份原件标识及其外部引用。
            for (int i=e.getAttributes().getLength()-1;i>=0;i--) {
                Node a=e.getAttributes().item(i);
                if (a.getNamespaceURI() != null && Set.of("paraId","textId","anchorId","editId").contains(a.getLocalName()))
                    e.removeAttributeNode((org.w3c.dom.Attr)a);
            }
        }
        if (ends.size() != ids.size()) throw new IllegalArgumentException("书签结束位置超出复制区域");
        if (names.isEmpty()) return;
        for (Element root : roots) for (WordTocCache.Range f : WordTocCache.fields(root)) {
            Matcher ref = REFERENCE.matcher(f.code);
            if (!ref.find() || !names.containsKey(ref.group(1))) continue;
            String code = f.code.substring(0,ref.start(1)) + names.get(ref.group(1)) + f.code.substring(ref.end(1));
            updateCode(f, code);
        }
    }

    private static void updateCode(WordTocCache.Range field, String code) {
        if (code.contentEquals(field.code)) return;
        if ("fldSimple".equals(field.start.getLocalName())) set(field.start,"instr",code);
        else {
            for (Element part : field.instructions) part.setTextContent("");
            field.instructions.get(0).setTextContent(code);
        }
    }

    private static Element first(Element parent, String tag) {
        List<Element> result = children(parent, tag);
        return result.isEmpty() ? null : result.get(0);
    }

    private static List<Element> descendants(Element parent, String tag) {
        var nodes = parent.getElementsByTagNameNS("*", tag);
        List<Element> result = new ArrayList<>(nodes.getLength());
        for (int i=0,n=nodes.getLength();i<n;i++) result.add((Element)nodes.item(i));
        return result;
    }

    private static String attr(Element e,String key) { return e.getAttributeNS(W,key); }
    private static void set(Element e,String key,String value) { e.setAttributeNS(W,"w:"+key,value); }
}
