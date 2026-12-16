package cn.bugstack.application.template.importer;

import cn.bugstack.application.completion.SourceDocxStructureExtractor;
import com.aspose.words.CompositeNode;
import com.aspose.words.Document;
import com.aspose.words.Field;
import com.aspose.words.FieldToc;
import com.aspose.words.FolderFontSource;
import com.aspose.words.FontSettings;
import com.aspose.words.FontSourceBase;
import com.aspose.words.LayoutCollector;
import com.aspose.words.Paragraph;
import com.aspose.words.ParagraphAlignment;
import com.aspose.words.Run;
import com.aspose.words.Table;
import com.aspose.words.SaveFormat;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Read Word's logical table grid directly: gridSpan and vMerge are independent of display widths. */
public final class WordContentReader {
    /** 用于判断旧预览是否需要重新分页的算法版本。 */
    public static final int PAGINATION_VERSION = 3;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    static final FontSettings LAYOUT_FONTS = layoutFonts();
    private static final Pattern HEADING = Pattern.compile("(?i)(?:Heading|标题)\\s*(10|[1-9])");
    private static final Set<String> WRAPPERS = Set.of("sdt", "sdtContent", "customXml", "ins", "moveTo");
    private final Map<String, Element> styles = new HashMap<>();
    private final Map<String, com.aspose.words.Node> nativeBlocks = new HashMap<>();
    private final Deque<StringBuilder> fields = new ArrayDeque<>();
    private final LayoutCollector layout;
    private final Document layoutDocument;
    private final String paginationMethod;
    private final int pageCount;
    private final ObjectNode pages = JSON.objectNode();
    private final Map<Element,String> pageAnchors = new IdentityHashMap<>();
    private final Set<Element> tocEntries = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ObjectNode bindings = JSON.objectNode();
    private NativeWordReport nativeText;
    private NativeWordStyles nativeStyles;
    private boolean physicalPreview;

    private static FontSettings layoutFonts() {
        FontSettings defaults = FontSettings.getDefaultInstance();
        if (!System.getProperty("os.name", "").startsWith("Mac")) return defaults;
        List<FontSourceBase> sources = new ArrayList<>(Arrays.asList(defaults.getFontsSources()));
        // WPS records the alternate face in fontTable.xml; let the layout engine resolve
        // that name against installed fonts before falling back to a generic system face.
        for (Path directory : List.of(
                Path.of("/System/Library/Fonts"),
                Path.of("/System/Library/AssetsV2/com_apple_MobileAsset_Font8"),
                Path.of("/Applications/wpsoffice.app/Contents/Resources/office6/fonts"))) {
            if (Files.isDirectory(directory) && Files.isReadable(directory)) {
                sources.add(new FolderFontSource(directory.toString(), true));
            }
        }
        FontSettings settings = new FontSettings();
        settings.setFontsSources(sources.toArray(new FontSourceBase[0]));
        return settings;
    }

    @FunctionalInterface
    interface Paginate {
        void update(Document document) throws Exception;
    }

    private WordContentReader(Document document, String method, Paginate paginate) throws Exception {
        layoutDocument = document;
        paginationMethod = method;
        layout = paginate == null ? null : new LayoutCollector(document);
        if (layout == null) {
            pageCount = 0;
            return;
        }
        try {
            paginate.update(document);
            pageCount = document.getPageCount();
        } catch (Exception failure) {
            layout.setDocument(null);
            throw failure;
        }
    }

    private static WordContentReader paginate(Document original, Paginate paginate) throws Exception {
        try {
            return new WordContentReader(original, "DOCUMENT_LAYOUT", paginate);
        } catch (Exception firstFailure) {
            // Some justified TOC entries with mixed scripts and a right tab stop fail in Aspose's line layout.
            // Only change the cached TOC result in a layout copy. All content and formatting come from the upload.
            try {
                Document copy = original.deepClone();
                copy.setFontSettings(original.getFontSettings());
                if (alignTocForMeasurement(copy))
                    return new WordContentReader(copy, "TOC_COMPATIBLE_LAYOUT", paginate);
            } catch (Exception retryFailure) {
                firstFailure.addSuppressed(retryFailure);
            }
            java.util.logging.Logger.getLogger(WordContentReader.class.getName()).log(
                    java.util.logging.Level.WARNING, "Word pagination unavailable; importing original content", firstFailure);
            return new WordContentReader(original, "UNAVAILABLE", null);
        }
    }

    static boolean alignTocForMeasurement(Document document) throws Exception {
        boolean changed = false;
        for (Field field : document.getRange().getFields()) {
            if (!(field instanceof FieldToc) || field.getSeparator() == null || field.getEnd() == null) continue;
            for (var node = field.getSeparator().nextPreOrder(document); node != null && node != field.getEnd();
                 node = node.nextPreOrder(document)) {
                if (!(node instanceof Run)) continue;
                var format = ((Run)node).getParentParagraph().getParagraphFormat();
                if (format.getAlignment() == ParagraphAlignment.JUSTIFY || format.getAlignment() == ParagraphAlignment.DISTRIBUTED) {
                    format.setAlignment(ParagraphAlignment.LEFT);
                    changed = true;
                }
            }
        }
        return changed;
    }

    static Document measureForPageFields(Document document) throws Exception {
        WordContentReader reader=paginate(document,Document::updatePageLayout);
        if(reader.pageCount==0) throw new java.io.IOException("无法计算目录页码");
        return reader.layoutDocument;
    }

    /**
     * 读取 Word 章节、段落、表格和分页位置。
     * @param source 已上传的 Word 文件
     * @param template 写入结构数据的目标对象
     * @throws IllegalArgumentException 文件或目标对象缺失
     * @throws Exception 文件无法解析或分页
     */
    public static void read(Path source, ObjectNode template) throws Exception {
        read(source, template, Document::updatePageLayout);
    }

    /**
     * 在同一份布局上渲染 PDF 并记录正文位置，包括跨页表格。
     * @param word 源 Word 文件
     * @param pdf 与源文件不同的 PDF 输出路径
     * @return 总页数和锚点对应的页码
     * @throws IllegalArgumentException 文件路径缺失或会覆盖源文件
     * @throws Exception 文件读取或渲染失败
     */
    public static ObjectNode renderPreview(Path word, Path pdf) throws Exception {
        if (word == null || pdf == null || word.toAbsolutePath().normalize().equals(pdf.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("请提供不同的 Word 来源和 PDF 输出路径");
        }
        Document doc=new SourceDocxStructureExtractor().openValidated(word);
        doc.setFontSettings(LAYOUT_FONTS);
        doc.updateListLabels();
        WordContentReader reader=paginate(doc, Document::updatePageLayout);
        if(reader.pageCount<1) throw new java.io.IOException("无法生成逐页版面，可切换到章节内容");
        reader.physicalPreview=true;
        reader.indexSections();
        reader.readPackage(word,JSON.objectNode(),JSON.objectNode(),0);
        var options=new com.aspose.words.PdfSaveOptions();
        options.setUpdateFields(false);
        reader.layoutDocument.save(pdf.toString(),options);
        return JSON.objectNode().put("method",reader.paginationMethod).put("pageCount",reader.pageCount)
                .set("byAnchor",reader.pages);
    }

    private void indexSections() {
        var sections = layoutDocument.getSections();
        for (int i = 0; i < sections.getCount(); i++)
            indexBlocks(sections.get(i).getBody(), "s" + i + "-b", 0);
    }

    static void read(Path source, ObjectNode template, Paginate paginate) throws Exception {
        if (source == null || template == null || paginate == null) {
            throw new IllegalArgumentException("缺少 Word 文件、模板对象或分页器");
        }
        Document doc = new SourceDocxStructureExtractor().openValidated(source);
        // Pagination updates the in-memory built-in Pages property. Capture the upload's value first.
        var properties = doc.getBuiltInDocumentProperties();
        int savedPages = properties.contains("Pages") ? properties.getPages() : 0;
        doc.setFontSettings(LAYOUT_FONTS);
        doc.updateListLabels();
        WordContentReader reader = paginate(doc, paginate);
        reader.indexSections();
        ObjectNode pagination = template.with("source").putObject("pagination").put("method", reader.paginationMethod);
        if (reader.pageCount > 0) pagination.put("pageCount", reader.pageCount);
        if (savedPages > 0) pagination.put("savedPageCount", savedPages);
        pagination.set("byAnchor", reader.pages);
        if (source.toString().endsWith(".doc")) {
            Path normalized = Files.createTempFile("word-content-", ".docx");
            try {
                doc.save(normalized.toString(), SaveFormat.DOCX);
                reader.readPackage(normalized, template, pagination, 0);
            } finally { Files.deleteIfExists(normalized); }
        } else {
            reader.readPackage(source, template, pagination, savedPages);
        }
        pagination.put("version", PAGINATION_VERSION);
    }

    private int indexBlocks(CompositeNode<?> container, String prefix, int index) {
        for (var node = container.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Paragraph || node instanceof Table) nativeBlocks.put(prefix + index++, node);
            else if (node instanceof CompositeNode) index = indexBlocks((CompositeNode<?>) node, prefix, index);
        }
        return index;
    }

    private void recordPages(String anchor, com.aspose.words.Node node) throws Exception {
        if (node == null || layout == null) return;
        int start = layout.getStartPageIndex(node);
        int end = layout.getEndPageIndex(node);
        if (start > 0 && end >= start) pages.putObject(anchor).put("startPage", start).put("endPage", end);
    }

    private void readPackage(Path source, ObjectNode template, ObjectNode pagination, int savedPages) throws Exception {
        try (ZipFile zip = new ZipFile(source.toFile())) {
            var parser = NativeWordReport.parser();
            if (zip.getEntry("word/styles.xml") != null) {
                try (InputStream input = zip.getInputStream(zip.getEntry("word/styles.xml"))) {
                    for (Element style : children(parser.parse(input).getDocumentElement(), "style"))
                        styles.put(attr(style,"styleId"), style);
                }
            }
            try (InputStream input = zip.getInputStream(zip.getEntry("word/document.xml"))) {
                Element body = first(parser.parse(input).getDocumentElement(), "body");
                if (body == null) throw new IllegalArgumentException("Word 文件缺少正文");
                nativeText = new NativeWordReport(body);
                nativeStyles = NativeWordStyles.read(zip, body.getOwnerDocument().getDocumentElement());
                template.with("format").set("native", nativeStyles.snapshot());
                template.with("format").set("bindings", bindings);
                ArrayNode sections = template.putArray("sections");
                ArrayNode blocks = template.putArray("frontMatter");
                var prose = new IdentityHashMap<Element,String>();
                var headings = new IdentityHashMap<Element,String>();
                int section = 0, index = 0;
                for (Element element : children(body, "p", "tbl")) {
                    String anchor = "s" + section + "-b" + index++;
                    if (element.getLocalName().equals("tbl")) {
                        blocks.add(table(element, anchor));
                        continue;
                    }
                    Element properties = first(element, "pPr");
                    if (first(properties, "sectPr") != null) { section++; index = 0; }
                    String text = text(element);
                    if (inTocField(element,fields)) { tocEntries.add(element); continue; }
                    String style = val(first(properties, "pStyle"));
                    String styleName = val(first(styles.get(style), "name"));
                    if (style.matches("(?i)TOC(?:Heading|[1-9])") || styleName.matches("(?i)TOC\\s*(?:Heading|[1-9])")) continue;
                    nativeText.bind(element, anchor, bindings, nativeStyles);
                    if (!text.contains("\t") && !text.contains("\n") && nativeText.hasTextPosition(element) && WordSectionEdits.isProse(element)
                            && !styleName.matches("(?i).*caption.*|.*题注.*"))
                        prose.put(element,anchor);
                    if (text.isBlank()) continue;
                    pageAnchors.put(element,anchor);
                    int level = level(properties, style);
                    var nativeBlock = nativeBlocks.get(anchor);
                    Paragraph paragraph = nativeBlock instanceof Paragraph ? (Paragraph) nativeBlock : null;
                    recordPages(anchor, paragraph);
                    if (paragraph != null && !paragraph.getText().strip().equals(text.strip())) paragraph = null;
                    boolean inferred = false;
                    if (level == 0 && paragraph != null) {
                        String role = ReportWordStyleImporter.role(paragraph, text.strip());
                        if (role != null && role.matches("\\?heading(?:[1-9]|10)")) {
                            level = Integer.parseInt(role.substring("?heading".length()));
                            inferred = true;
                        }
                    }
                    ObjectNode item;
                    if (level > 0) {
                        headings.put(element,anchor);
                        prose.remove(element);
                        item = sections.addObject().put("id", "sec-" + anchor).put("title", text)
                                .put("level", level).put("sourceAnchor", anchor);
                        if (inferred) item.put("headingEvidence", "NUMBERED_TEXT");
                        blocks = item.putArray("blocks");
                    } else {
                        item = blocks.addObject().put("id", "blk-" + anchor).put("type", "paragraph")
                                .put("sourceAnchor", anchor).put("text", text);
                    }
                    if (paragraph != null && paragraph.getListFormat().isListItem())
                        item.put("numberLabel", paragraph.getListLabel().getLabelString());
                    item.put("styleRef", nativeStyles.ref(element));
                }
                template.with("format").set("sectionTextGroups",WordSectionEdits.groups(body,prose,headings,sections));
                ObjectNode saved=physicalPreview ? null : SavedWordPages.resolve(body,pageAnchors,tocEntries,pagination,savedPages);
                if(saved!=null) { pagination.removeAll(); pagination.setAll(saved); }
            }
        }
    }

    private int level(Element properties, String style) {
        Element outline = first(properties, "outlineLvl");
        Set<String> seen = new HashSet<>();
        while (outline == null && styles.containsKey(style) && seen.add(style)) {
            Element definition = styles.get(style);
            String name = val(first(definition, "name"));
            Matcher heading = HEADING.matcher(name);
            if (heading.matches()) return Integer.parseInt(heading.group(1));
            outline = first(first(definition,"pPr"),"outlineLvl");
            style = val(first(definition, "basedOn"));
        }
        if (outline == null) return 0;
        int value = integer(outline, 9);
        return value < 9 ? value + 1 : 0;
    }

    // TOC results can span many paragraphs and include nested hyperlink or page-reference fields.
    static boolean inTocField(Element paragraph,Deque<StringBuilder> fields) {
        boolean toc = fields.stream().anyMatch(code -> tocCode(code.toString()));
        var elements = paragraph.getElementsByTagNameNS(paragraph.getNamespaceURI(), "*");
        for (int i = 0; i < elements.getLength(); i++) {
            Element e = (Element) elements.item(i);
            if ("fldSimple".equals(e.getLocalName()) && tocCode(attr(e, "instr"))) toc = true;
            if ("instrText".equals(e.getLocalName()) && !fields.isEmpty()) {
                fields.peek().append(e.getTextContent());
                toc |= tocCode(fields.peek().toString());
            }
            if ("fldChar".equals(e.getLocalName())) {
                String kind = attr(e, "fldCharType");
                if ("begin".equals(kind)) fields.push(new StringBuilder());
                if ("end".equals(kind) && !fields.isEmpty()) fields.pop();
            }
        }
        return toc;
    }

    private static boolean tocCode(String value) { return value.stripLeading().matches("(?is)^TOC(?:\\s.*|$)"); }

    private ObjectNode table(Element element, String anchor) throws Exception {
        pageAnchors.put(element,anchor);
        var nativeBlock = nativeBlocks.get(anchor);
        Table nativeTable = nativeBlock instanceof Table ? (Table) nativeBlock : null;
        recordPages(anchor, nativeTable);
        ObjectNode result = JSON.objectNode().put("id", "blk-" + anchor).put("type", "table").put("sourceAnchor", anchor);
        result.put("styleRef", nativeStyles.ref(element));
        ArrayNode rows = result.putArray("rows");
        Map<Integer, ObjectNode> previous = Collections.emptyMap();
        int width = children(first(element, "tblGrid"), "gridCol").size();
        for (Element row : children(element, "tr")) {
            Element properties = first(row, "trPr");
            int column = integer(first(properties, "gridBefore"), 0);
            int rowIndex = rows.size();
            Element header = first(properties,"tblHeader");
            boolean isHeader = header != null && !Set.of("0","false","off").contains(val(header));
            ArrayNode cells = rows.addObject().put("role", isHeader ? "header" : "body")
                    .put("styleRef", nativeStyles.ref(row)).putArray("cells");
            Map<Integer, ObjectNode> continued = new HashMap<>();
            List<Element> raw = children(row, "tc");
            for (int i = 0; i < raw.size();) {
                int start = i++;
                Element tc = raw.get(start), tcPr = first(tc, "tcPr");
                int span = Math.max(1, integer(first(tcPr, "gridSpan"), 1));
                if ("restart".equals(val(first(tcPr, "hMerge")))) {
                    while (i < raw.size() && continues(first(first(raw.get(i), "tcPr"), "hMerge"))) {
                        span += Math.max(1, integer(first(first(raw.get(i++), "tcPr"), "gridSpan"), 1));
                    }
                }
                Element vertical = first(tcPr, "vMerge");
                ObjectNode owner = previous.get(column);
                if (continues(vertical) && owner != null && owner.path("colSpan").asInt() == span) {
                    owner.put("rowSpan", owner.path("rowSpan").asInt() + 1);
                } else {
                    owner = cells.addObject().put("columnIndex", column).put("colSpan", span).put("rowSpan", 1)
                            .put("styleRef", nativeStyles.ref(tc));
                    var nativeRow = nativeTable != null && rowIndex < nativeTable.getRows().getCount()
                            ? nativeTable.getRows().get(rowIndex) : null;
                    cellContent(raw.subList(start, i), owner, anchor + "-r" + rowIndex + "c" + column, nativeRow, start);
                }
                if (vertical != null) continued.put(column, owner);
                column = Math.addExact(column, span);
            }
            width = Math.max(width, Math.addExact(column, integer(first(properties, "gridAfter"), 0)));
            previous = continued;
        }
        return result.put("columnCount", width);
    }

    private void cellContent(List<Element> group, ObjectNode cell, String anchor, com.aspose.words.Row row, int startCell) throws Exception {
        List<Element> contents = new ArrayList<>();
        for (Element part : group) contents.addAll(children(part, "p", "tbl"));
        boolean nested = contents.stream().anyMatch(block -> block.getLocalName().equals("tbl"));
        if ((nested || physicalPreview) && row != null && startCell + group.size() <= row.getCells().getCount()) {
            int index = 0;
            for (int c = startCell; c < startCell + group.size(); c++)
                index = indexBlocks(row.getCells().get(c), anchor + "-b", index);
        }
        ArrayNode blocks = nested ? cell.putArray("blocks") : null;
        StringJoiner lines = new StringJoiner("\n");
        for (int i = 0; i < contents.size(); i++) {
            Element block = contents.get(i);
            if (block.getLocalName().equals("tbl")) blocks.add(table(block, anchor + "-b" + i));
            else {
                String line = text(block);
                if (!WordSectionEdits.isProse(block)) cell.put("complexContent",true);
                lines.add(line);
                nativeText.bind(block, anchor + "-b" + i, bindings, nativeStyles);
                if(physicalPreview && !nested) recordPages(anchor+"-b"+i,nativeBlocks.get(anchor+"-b"+i));
                if (nested) {
                    String sourceAnchor = anchor + "-b" + i;
                    pageAnchors.put(block,sourceAnchor);
                    blocks.addObject().put("type", "paragraph").put("text", line).put("sourceAnchor", sourceAnchor)
                            .put("styleRef", nativeStyles.ref(block));
                    recordPages(sourceAnchor, nativeBlocks.get(sourceAnchor));
                }
            }
        }
        cell.put("text", lines.toString());
    }

    private static boolean continues(Element merge) {
        return merge != null && (val(merge).isEmpty() || "continue".equals(val(merge)));
    }

    static String text(Element e) {
        StringBuilder out = new StringBuilder();
        appendText(e, out);
        return out.toString();
    }

    private static void appendText(Element e, StringBuilder out) {
        switch (e.getLocalName()) {
            case "t": out.append(e.getTextContent()); return;
            case "tab": out.append('\t'); return;
            case "br": case "cr": out.append('\n'); return;
            case "noBreakHyphen": out.append('\u2011'); return;
            case "del": case "moveFrom": case "drawing": case "pict": case "pPr": case "rPr": return;
            default:
                for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
                    if (n instanceof Element && Objects.equals(n.getNamespaceURI(), e.getNamespaceURI())) appendText((Element)n, out);
        }
    }

    private static int integer(Element e, int fallback) {
        String n = val(e);
        return n.isEmpty() ? fallback : Math.max(0, Integer.parseInt(n));
    }
    private static String val(Element e) { return attr(e, "val"); }
    private static String attr(Element e, String key) { return e == null ? "" : e.getAttributeNS(e.getNamespaceURI(), key); }
    private static Element first(Element parent, String name) {
        if (parent != null) for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element && name.equals(n.getLocalName()) && Objects.equals(n.getNamespaceURI(), parent.getNamespaceURI())) return (Element)n;
        return null;
    }

    static List<Element> children(Element parent, String... names) {
        List<Element> result = new ArrayList<>();
        if (parent == null) return result;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element) || !Objects.equals(n.getNamespaceURI(), parent.getNamespaceURI())) continue;
            Element e = (Element)n;
            if (Arrays.asList(names).contains(e.getLocalName())) result.add(e);
            else if (WRAPPERS.contains(e.getLocalName())) result.addAll(children(e, names));
        }
        return result;
    }
}
