package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** 以不可变原件的原生节点为锚点编辑报告正文，并核对交付包的结构及版式。 */
public final class NativeWordReport {
    private static final String MAIN = "word/document.xml";
    private static final Set<String> OMIT = Set.of("del", "moveFrom", "drawing", "pict", "object",
            "fldSimple", "pPr", "rPr", "sdtPr", "txbxContent");
    private final Map<String,Element> targets = new HashMap<>();
    private final Map<Element,List<String>> paragraphs = new IdentityHashMap<>();
    private int fields;

    NativeWordReport(Element body) {
        index(body, null);
    }

    static DocumentBuilder parser() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory.newDocumentBuilder();
    }

    private void index(Element element, Element paragraph) {
        String name = element.getLocalName();
        if (OMIT.contains(name)) return;
        if ("fldChar".equals(name)) {
            String kind = element.getAttributeNS(element.getNamespaceURI(), "fldCharType");
            if ("begin".equals(kind)) fields++;
            if ("end".equals(kind) && fields > 0) fields--;
            return;
        }
        if ("p".equals(name)) {
            paragraph = element;
            if (fields == 0 && onlyProperties(element, "pPr")) register(element, element);
        }
        if ("r".equals(name) && paragraph != null && fields == 0 && onlyProperties(element, "rPr"))
            register(paragraph, element);
        if ("t".equals(name) && fields == 0 && paragraph != null) {
            register(paragraph, element);
            return;
        }
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && element.getNamespaceURI().equals(n.getNamespaceURI()))
                index((Element)n, paragraph);
        }
    }

    private static boolean onlyProperties(Element p, String properties) {
        for (Node n = p.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && !properties.equals(n.getLocalName())) return false;
        }
        return true;
    }

    private void register(Element paragraph, Element target) {
        String id = "text-" + (targets.size() + 1);
        targets.put(id, target);
        paragraphs.computeIfAbsent(paragraph, key -> new ArrayList<>()).add(id);
    }

    boolean hasTextPosition(Element paragraph) { return paragraphs.containsKey(paragraph); }

    void bind(Element paragraph, String anchor, ObjectNode bindings, NativeWordStyles styles) {
        for (String id : paragraphs.getOrDefault(paragraph, List.of())) {
            Element target = targets.get(id);
            Element owner = "t".equals(target.getLocalName()) ? (Element)target.getParentNode() : target;
            bindings.putObject(id).put("anchor", anchor).put("styleRef", styles.ref(owner))
                    .put("text", originalText(target));
        }
    }

    private static String originalText(Element target) {
        return "t".equals(target.getLocalName()) ? target.getTextContent() : "";
    }

    static void validateText(String value) {
        if (!value.codePoints().allMatch(c -> c == 9 || c == 10 || c == 13
                || c >= 32 && c <= 0xd7ff || c >= 0xe000 && c <= 0xfffd || c >= 0x10000 && c <= 0x10ffff))
            throw new IllegalArgumentException("内容含 Word 无法保存的字符");
    }

    /**
     * 导出只修改文字绑定的报告。
     *
     * @param source 与导入绑定一致的 DOCX 文件
     * @param format 原文文字绑定与原生版式快照
     * @param edits 原文字位置与新值的映射
     * @return 核验后的完整 DOCX 字节
     * @throws IOException 读取、排版或核验导出包失败时抛出
     * @throws IllegalArgumentException 编辑位置或内容无效时抛出
     */
    public static byte[] export(Path source, JsonNode format, JsonNode edits) throws IOException {
        return export(source,format,edits,new WordSectionEdits(format.path("sectionTextGroups"),
                com.fasterxml.jackson.databind.node.MissingNode.getInstance()));
    }

    /**
     * 导出含章节编辑的报告。
     *
     * @param source 与导入绑定一致的 DOCX 文件
     * @param format 原文文字绑定与原生版式快照
     * @param edits 原文字位置与新值的映射
     * @param sections 已校验的章节编辑
     * @return 核验后的完整 DOCX 字节
     * @throws IOException 读取、排版或核验导出包失败时抛出
     * @throws IllegalArgumentException 编辑位置或内容无效时抛出
     */
    public static byte[] export(Path source, JsonNode format, JsonNode edits, WordSectionEdits sections) throws IOException {
        return export(source, format, edits, sections, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
    }

    /**
     * 导出含章节和段落样式编辑的报告。
     *
     * @param source 与导入绑定一致的 DOCX 文件
     * @param format 原文文字绑定与原生版式快照
     * @param edits 原文字位置与新值的映射
     * @param sections 已校验的章节编辑
     * @param paragraphStyles 按段落锚点提交的样式覆盖
     * @return 核验后的完整 DOCX 字节
     * @throws IOException 读取、排版或核验导出包失败时抛出
     * @throws IllegalArgumentException 编辑位置或内容无效时抛出
     */
    public static byte[] export(Path source, JsonNode format, JsonNode edits, WordSectionEdits sections,
                                JsonNode paragraphStyles) throws IOException {
        return export(source, format, edits, sections, paragraphStyles,
                com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    }

    /**
     * 根据原始 Word 锚点导出可编辑报告，先核对原件版式，再展开表格并重算域。
     *
     * @param source 导入时保存的 DOCX 原件或同结构的版式修订
     * @param format 与原件一致的原生样式和文字绑定
     * @param edits 原始文字位置与新值的映射
     * @param sections 已校验的章节编辑
     * @param paragraphStyles 按段落锚点提交的样式覆盖
     * @param tablePlans 原表扩展计划数组，缺省或空数组表示保留原表
     * @return 含原生可编辑表格及域的完整 DOCX 字节
     * @throws IOException 读取、排版或核对导出包失败时抛出，保留底层异常
     * @throws IllegalArgumentException 编辑数据不符合原件结构时抛出
     */
    public static byte[] export(Path source, JsonNode format, JsonNode edits, WordSectionEdits sections,
                                JsonNode paragraphStyles, JsonNode tablePlans) throws IOException {
        return export(source,format,edits,sections,paragraphStyles,tablePlans,com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    }

    public static byte[] export(Path source, JsonNode format, JsonNode edits, WordSectionEdits sections,
                                JsonNode paragraphStyles, JsonNode tablePlans,JsonNode proseGuards) throws IOException {
        if (!tablePlans.isMissingNode() && !tablePlans.isArray())
            throw new IllegalArgumentException("tablePlans 必须是数组");
        boolean expandTables = !tablePlans.isMissingNode() && !tablePlans.isEmpty();
        JsonNode bindings = format.required("bindings");
        if (!edits.isObject()) throw new IllegalArgumentException("edits 应为文字位置与新内容的映射");
        Map<String,String> changes = new HashMap<>();
        edits.fields().forEachRemaining(entry -> {
            var slot = bindings.get(entry.getKey());
            if (slot == null || !entry.getValue().isTextual()) throw new IllegalArgumentException("无效的原文文字位置或内容");
            String value = entry.getValue().textValue();
            validateText(value);
            if (!value.equals(slot.required("text").asText())) changes.put(entry.getKey(), value);
        });
        if (changes.isEmpty() && !sections.changesStructure() && paragraphStyles.isEmpty() && !expandTables) {
            byte[] output = Files.readAllBytes(source);
            NativeWordStyles.verify(output, format.required("native"), Set.of(), null);
            return output;
        }
        try (ZipFile zip = new ZipFile(source.toFile());
             InputStream main = zip.getInputStream(zip.getEntry(MAIN))) {
            Document xml = parser().parse(main);
            Element root = xml.getDocumentElement();
            Element body = (Element) root.getElementsByTagNameNS(root.getNamespaceURI(), "body").item(0);
            NativeWordReport index = new NativeWordReport(body);
            Map<String,Element> positions = new HashMap<>();
            if (sections.changesStructure() || !paragraphStyles.isEmpty() || !proseGuards.isEmpty()) index.paragraphs.forEach((paragraph,ids) -> {
                for (String id : ids) {
                    if (bindings.has(id)) positions.put(bindings.get(id).required("anchor").asText(),paragraph);
                }
            });
            proseGuards.fieldNames().forEachRemaining(anchor -> {
                Element target=positions.get(anchor);
                if(target==null || !WordSectionEdits.isProse(target))
                    throw new IllegalArgumentException("不能覆盖带有域、书签、图片或修订记录的单元格："+anchor);
            });
            JsonNode extra=format.path("styleParagraphRefs");
            if(!extra.isEmpty()) {
                var requested=new java.util.HashSet<String>();
                extra.forEach(ref -> requested.add(ref.asText()));
                var resolved=NativeWordStyles.paragraphElements(root,requested);
                extra.fields().forEachRemaining(e -> {
                    Element p=resolved.get(e.getValue().asText());
                    if(p!=null) positions.putIfAbsent(e.getKey(),p);
                });
            }
            Set<String> filledParagraphs = new java.util.HashSet<>();
            for (var edit : changes.entrySet()) {
                Element target = index.targets.get(edit.getKey());
                if (target == null || !originalText(target).equals(bindings.get(edit.getKey()).required("text").textValue()))
                    throw new IllegalArgumentException("文字位置与原件不一致，请重新载入模板");
                if ("p".equals(target.getLocalName())) filledParagraphs.add(bindings.get(edit.getKey()).required("styleRef").textValue());
                replace(target, edit.getValue());
            }
            JsonNode expected = format.required("native");
            boolean hasToc = WordTocCache.hasToc(root);
            boolean hasTableCaptions = WordTocCache.hasTableCaptions(root);
            if (sections.changesStructure() || hasToc || hasTableCaptions || !paragraphStyles.isEmpty() || expandTables) {
                NativeWordStyles.verifyBody(root,expected,filledParagraphs);
                paragraphStyles.fields().forEachRemaining(entry -> {
                    Element paragraph=positions.get(entry.getKey());
                    if(paragraph==null) throw new IllegalArgumentException("段落样式与当前原件不匹配");
                    WordParagraphStyle.apply(paragraph,entry.getValue());
                });
                if (expandTables) ReportTableExpansion.apply(body, tablePlans);
                sections.apply(positions);
                if (expandTables) hasTableCaptions = WordTocCache.hasTableCaptions(root);
                if (!changes.isEmpty() || sections.changesStructure() || expandTables) {
                    if (hasTableCaptions) WordTocCache.refreshTableReferences(zip,xml);
                    if (hasToc) WordTocCache.refresh(zip,xml);
                    else if (hasTableCaptions) WordTocCache.refreshPages(zip,xml);
                } else WordTocCache.refreshPages(zip,xml,true);
                expected = NativeWordStyles.expectedAfterReflow(root,expected);
                filledParagraphs.clear();
            }
            byte[] output = packageWithMain(zip,xml);
            NativeWordStyles.verify(output, expected, filledParagraphs, root);
            return output;
        } catch (RuntimeException | IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("无法按原样式生成 Word", e);
        }
    }

    static byte[] packageWithMain(ZipFile zip, Document xml) throws Exception {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(result)) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                ZipEntry copy = new ZipEntry(entry.getName());
                if (entry.getTime() >= 0) copy.setTime(entry.getTime());
                out.putNextEntry(copy);
                if (MAIN.equals(entry.getName())) {
                    TransformerFactory factory = TransformerFactory.newInstance();
                    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
                    factory.newTransformer().transform(new DOMSource(xml), new StreamResult(out));
                } else {
                    try (InputStream input = zip.getInputStream(entry)) { input.transferTo(out); }
                }
                out.closeEntry();
            }
        }
        return result.toByteArray();
    }

    static Element child(Element parent, String name) {
        String prefix = parent.getPrefix();
        return parent.getOwnerDocument().createElementNS(parent.getNamespaceURI(),
                prefix == null ? name : prefix + ":" + name);
    }

    static void replace(Element target, String value) {
        if ("p".equals(target.getLocalName())) {
            Element run = child(target, "r");
            for (Node node = target.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (!"pPr".equals(node.getLocalName())) continue;
                for (Node prop = node.getFirstChild(); prop != null; prop = prop.getNextSibling())
                    if ("rPr".equals(prop.getLocalName())) run.appendChild(prop.cloneNode(true));
            }
            target.appendChild(run);
            target = run;
        }
        if ("r".equals(target.getLocalName())) {
            Element text = child(target, "t");
            target.appendChild(text);
            target = text;
        }
        Node run = target.getParentNode();
        // Word stores a tab or line break as a sibling of w:t inside the same formatted run.
        String[] lines = value.replace("\r\n", "\n").replace('\r', '\n').split("(?=[\\n\\t])|(?<=[\\n\\t])", -1);
        for (String part : lines) {
            if ("\n".equals(part) || "\t".equals(part)) {
                run.insertBefore(child(target, "\n".equals(part) ? "br" : "tab"), target);
            } else {
                Element text = (Element)target.cloneNode(false);
                text.setTextContent(part);
                if (!part.equals(part.strip())) text.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
                run.insertBefore(text, target);
            }
        }
        run.removeChild(target);
    }
}
