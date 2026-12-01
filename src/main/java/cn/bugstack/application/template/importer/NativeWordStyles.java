package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Native format references are local to a Word story. Direct properties are kept separately
 * from named styles and package resources, so a missing explicit value keeps its inheritance. */
public final class NativeWordStyles {
    static final String MAIN = "word/document.xml";
    static final int VERSION = 1;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final Set<String> CONTENT = Set.of("p", "r", "tbl", "tr", "tc");
    private static final Set<String> PROPERTIES = Set.of("pPr","rPr","tblPr","tblGrid","trPr","tcPr","tblPrEx");
    private final Map<Element,String> mainRefs = new IdentityHashMap<>();
    private final Map<JsonNode,String> interned = new HashMap<>();
    private final ObjectNode snapshot = JSON.objectNode().put("version", VERSION);
    private final ObjectNode definitions = snapshot.putObject("definitions");
    private final ObjectNode stories = snapshot.putObject("stories");

    public static boolean current(JsonNode nativeFormat) {
        return nativeFormat.path("version").asInt() >= VERSION;
    }

    public static ObjectNode readSnapshot(java.nio.file.Path source) throws IOException {
        try (var zip = new ZipFile(source.toFile()); var input = zip.getInputStream(zip.getEntry(MAIN))) {
            Element root = NativeWordReport.parser().parse(input).getDocumentElement();
            return read(zip, root).snapshot();
        } catch (Exception e) {
            throw new IOException("无法读取报告版式修订", e);
        }
    }

    static NativeWordStyles read(ZipFile zip, Element main) throws Exception {
        NativeWordStyles result = new NativeWordStyles();
        result.stories.set(MAIN, result.story(main, result.mainRefs));
        ObjectNode parts = result.snapshot.putObject("parts");
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || MAIN.equals(name)) continue;
            try (var input = zip.getInputStream(entry)) { parts.put(name, hash(input)); }
            if ("word/styles.xml".equals(name) || name.matches("word/(header[^/]*|footer[^/]*|footnotes|endnotes|comments|glossary/document)\\.xml")) {
                try (var input = zip.getInputStream(entry)) {
                    Element root = NativeWordReport.parser().parse(input).getDocumentElement();
                    if (name.equals("word/styles.xml")) result.readStyles(root);
                    else result.stories.set(name, result.story(root, null));
                }
            } else if (name.equals("word/fontTable.xml") || name.equals("word/numbering.xml")
                    || name.matches("word/theme/[^/]+\\.xml")) {
                try (var input = zip.getInputStream(entry)) {
                    Element root = NativeWordReport.parser().parse(input).getDocumentElement();
                    result.snapshot.with("resources").put(name, result.intern(root));
                }
            }
        }
        return result;
    }

    private void readStyles(Element root) {
        ObjectNode styles = snapshot.putObject("namedStyles");
        ObjectNode defaults = snapshot.putObject("defaultStyles");
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            Element e = (Element)n;
            if ("style".equals(e.getLocalName())) {
                String id = e.getAttributeNS(e.getNamespaceURI(), "styleId");
                styles.put(id, intern(e));
                if (Set.of("1","true","on").contains(e.getAttributeNS(e.getNamespaceURI(), "default")))
                    defaults.put(e.getAttributeNS(e.getNamespaceURI(), "type"), id);
            } else if ("docDefaults".equals(e.getLocalName())) snapshot.put("docDefaults", intern(e));
        }
    }

    ObjectNode snapshot() { return snapshot; }
    String ref(Element e) { return mainRefs.get(e); }

    static Map<String,Element> paragraphElements(Element root, Set<String> requested) {
        Map<Element,String> refs=new IdentityHashMap<>();
        new NativeWordStyles().story(root,refs);
        Map<String,Element> result=new HashMap<>();
        refs.forEach((node,ref) -> {
            if("p".equals(node.getLocalName()) && requested.contains(ref)) result.put(ref,node);
        });
        return result;
    }

    private ObjectNode story(Element root, Map<Element,String> refs) {
        ObjectNode story = JSON.objectNode();
        story.putObject("nodes");
        story.putObject("text");
        story.putArray("sections");
        walk(root, root.getNamespaceURI(), "", new HashMap<>(), story, refs);
        return story;
    }

    private void walk(Element e, String ns, String parent, Map<String,Integer> siblings,
                      ObjectNode story, Map<Element,String> refs) {
        String kind = e.getLocalName();
        String current = parent;
        if (ns.equals(e.getNamespaceURI())) {
            if (CONTENT.contains(kind)) {
                String local = kind + siblings.merge(kind, 1, Integer::sum);
                current = parent.isEmpty() ? local : parent + "/" + local;
                if (refs != null) refs.put(e, current);
                ObjectNode format = story.with("nodes").putObject(current).put("type", kind);
                if ("r".equals(kind)) {
                    StringBuilder text = new StringBuilder();
                    for (Node child=e.getFirstChild(); child!=null; child=child.getNextSibling()) {
                        if (!ns.equals(child.getNamespaceURI())) continue;
                        switch (child.getLocalName()) {
                            case "t": case "delText": text.append(child.getTextContent()); break;
                            case "tab": text.append('\t'); break;
                            case "br": case "cr": text.append('\n'); break;
                            default: break;
                        }
                    }
                    if (text.length()>0) story.with("text").put(current,text.toString());
                }
                for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (!(n instanceof Element) || !ns.equals(n.getNamespaceURI()) || !PROPERTIES.contains(n.getLocalName())) continue;
                    format.put(n.getLocalName(), intern((Element)n));
                    for (Node prop = n.getFirstChild(); prop != null; prop = prop.getNextSibling()) {
                        if (!(prop instanceof Element) || !ns.equals(prop.getNamespaceURI())) continue;
                        if (Set.of("pStyle","rStyle","tblStyle").contains(prop.getLocalName()))
                            format.put("styleId", ((Element)prop).getAttributeNS(ns,"val"));
                        if ("sectPr".equals(prop.getLocalName())) story.withArray("sections").add(intern((Element)prop));
                    }
                }
                siblings = new HashMap<>();
            } else if ("sectPr".equals(kind)) {
                story.withArray("sections").add(intern(e));
                return;
            } else if (PROPERTIES.contains(kind)) return;
        }
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element) walk((Element)n, ns, current, siblings, story, refs);
    }

    private String intern(Element e) {
        ObjectNode value = xml(e);
        return interned.computeIfAbsent(value, item -> {
            String key = propertyKey(item);
            definitions.set(key, item);
            return key;
        });
    }

    private static String propertyKey(JsonNode value) {
        return hex(digest().digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    }

    /** Independently read the completed package before offering it for download. */
    static void verify(byte[] output, JsonNode original, Set<String> filledParagraphs, Element expectedBody) throws IOException {
        Set<String> seen = new HashSet<>();
        try (var zip = new ZipInputStream(new java.io.ByteArrayInputStream(output))) {
            for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (!seen.add(name)) throw mismatch(name);
                if (!MAIN.equals(name)) {
                    if (!hash(zip).equals(original.required("parts").path(name).textValue()))
                        throw mismatch(name);
                    continue;
                }
                Element root = NativeWordReport.parser().parse(
                        new java.io.ByteArrayInputStream(zip.readAllBytes())).getDocumentElement();
                if (expectedBody != null && !sameMarkup(expectedBody,root)) throw mismatch(MAIN);
                verifyBody(root,original,filledParagraphs);
            }
        } catch (IOException e) { throw e; }
        catch (Exception e) { throw new IOException("无法核对导出包的原生格式",e); }
        if (!seen.contains(MAIN) || seen.size() != original.required("parts").size()+1)
            throw mismatch("Word 资源清单");
    }

    static void verifyBody(Element root, JsonNode original, Set<String> filledParagraphs) throws IOException {
        JsonNode expectedStory = original.required("stories").required(MAIN);
        ObjectNode actual = new NativeWordStyles().story(root, null);
        ObjectNode nodes = actual.with("nodes");
        for (String parent : filledParagraphs) {
            // An originally empty paragraph needs a first run. It must inherit exactly
            // the source paragraph-mark properties, including any character style.
            JsonNode paragraph = expectedStory.required("nodes").required(parent);
            ObjectNode expectedRun = JSON.objectNode().put("type","r");
            JsonNode properties = original.required("definitions").path(paragraph.path("pPr").asText());
            for (JsonNode child : properties.path("children")) {
                if (!"w:rPr".equals(child.path("tag").asText())) continue;
                expectedRun.put("rPr", propertyKey(child));
                for (JsonNode prop : child.path("children"))
                    if ("w:rStyle".equals(prop.path("tag").asText()))
                        expectedRun.put("styleId", prop.at("/attributes/w:val").asText());
            }
            if (!expectedRun.equals(nodes.remove(parent+"/r1"))) throw mismatch(parent);
        }
        if (!expectedStory.required("nodes").equals(nodes)
                || !expectedStory.required("sections").equals(actual.required("sections"))) throw mismatch(MAIN);
    }

    static ObjectNode expectedAfterReflow(Element root, JsonNode original) throws IOException {
        ObjectNode main = new NativeWordStyles().story(root, null);
        if (!main.required("sections").equals(original.required("stories").required(MAIN).required("sections")))
            throw mismatch("Word 分节");
        ObjectNode expected = JSON.objectNode().setAll((ObjectNode)original);
        ObjectNode stories = JSON.objectNode().setAll((ObjectNode)original.required("stories"));
        stories.set(MAIN,main);
        expected.set("stories",stories);
        return expected;
    }

    // Compare the complete edited main part, including drawings, field codes, hyperlinks,
    // content controls and extension markup. Namespace declaration placement may differ.
    private static boolean sameMarkup(Node a, Node b) {
        if (a.getNodeType() != b.getNodeType() || !Objects.equals(a.getLocalName(),b.getLocalName())
                || !Objects.equals(a.getNamespaceURI(),b.getNamespaceURI())
                || !Objects.equals(a.getNodeValue(),b.getNodeValue())) return false;
        if (a.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE && !a.getNodeName().equals(b.getNodeName())) return false;
        if (a instanceof Element && (!attributesMatch(a,b) || !attributesMatch(b,a))) return false;
        Node x = a.getFirstChild(), y = b.getFirstChild();
        while (x != null && y != null) {
            if (!sameMarkup(x,y)) return false;
            x = x.getNextSibling(); y = y.getNextSibling();
        }
        return x == null && y == null;
    }

    private static boolean attributesMatch(Node a, Node b) {
        for (int i=0; i<a.getAttributes().getLength(); i++) {
            Node attr = a.getAttributes().item(i);
            if (XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attr.getNamespaceURI())) continue;
            Node other = b.getAttributes().getNamedItemNS(attr.getNamespaceURI(), attr.getLocalName());
            if (other == null || !attr.getNodeValue().equals(other.getNodeValue())) return false;
        }
        return true;
    }

    private static IOException mismatch(String part) {
        return new IOException("导出后原生格式比对不一致：" + part);
    }

    // Use namespace names and sorted attributes so equivalent XML is comparable after serialization.
    static ObjectNode xml(Element e) {
        ObjectNode node = JSON.objectNode().put("tag", name(e));
        NamedNodeMap attrs = e.getAttributes();
        Map<String,String> values = new TreeMap<>();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node a = attrs.item(i);
            if (!XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(a.getNamespaceURI())) values.put(name(a),a.getNodeValue());
        }
        if (!values.isEmpty()) values.forEach(node.putObject("attributes")::put);
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element) node.withArray("children").add(xml((Element)n));
            else if (n.getNodeType() == Node.TEXT_NODE && !n.getNodeValue().isBlank())
                node.withArray("children").add(n.getNodeValue());
        }
        return node;
    }

    private static String name(Node n) {
        String ns = n.getNamespaceURI();
        if (ns == null) return n.getNodeName();
        if (ns.equals("http://schemas.openxmlformats.org/wordprocessingml/2006/main")
                || ns.equals("http://purl.oclc.org/ooxml/wordprocessingml/main")) return "w:"+n.getLocalName();
        if (ns.equals("http://schemas.openxmlformats.org/officeDocument/2006/relationships")
                || ns.equals("http://purl.oclc.org/ooxml/officeDocument/relationships")) return "r:"+n.getLocalName();
        return "{"+ns+"}"+n.getLocalName();
    }

    static String hash(InputStream input) throws IOException {
        MessageDigest digest = digest();
        // The caller owns the input stream.
        new DigestInputStream(input, digest).transferTo(java.io.OutputStream.nullOutputStream());
        return hex(digest.digest());
    }
    private static String hex(byte[] digest) {
        return String.format(Locale.ROOT,"%064x",new java.math.BigInteger(1,digest));
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
