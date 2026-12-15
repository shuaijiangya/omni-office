package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import java.util.*;

/** Replaces contiguous body prose without moving headings, tables or Word field ranges. */
public final class WordSectionEdits {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private final JsonNode groups;
    private final Map<String,JsonNode> structural = new LinkedHashMap<>();
    private final ObjectNode retained = JSON.objectNode();
    private final Set<String> covered = new HashSet<>();
    private final List<AddedChapter> chapters = new ArrayList<>();

    private static final class AddedChapter {
        final String heading, nextHeading, title;
        final List<String> donors = new ArrayList<>(), paragraphs = new ArrayList<>();
        final List<JsonNode> paragraphStyles = new ArrayList<>();
        AddedChapter(String heading, String nextHeading, String title) {
            this.heading=heading; this.nextHeading=nextHeading; this.title=title;
        }
    }

    static boolean isProse(Element p) {
        String ns = p.getNamespaceURI();
        if (p.getElementsByTagNameNS(ns,"sectPr").getLength()!=0
                || p.getElementsByTagNameNS(ns,"pPrChange").getLength()!=0
                || p.getElementsByTagNameNS(ns,"rPrChange").getLength()!=0) return false;
        for (Node n=p.getFirstChild(); n!=null; n=n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            if (!ns.equals(n.getNamespaceURI())) return false;
            if ("pPr".equals(n.getLocalName())) continue;
            if (!"r".equals(n.getLocalName())) return false;
            for (Node r=n.getFirstChild(); r!=null; r=r.getNextSibling())
                if (r instanceof Element && !(ns.equals(r.getNamespaceURI()) &&
                        Set.of("rPr","t","tab","lastRenderedPageBreak").contains(r.getLocalName()))) return false;
        }
        return true;
    }

    static ObjectNode groups(Element body, Map<Element,String> prose, Map<Element,String> headings, ArrayNode sections) {
        ObjectNode groups = JSON.objectNode();
        Set<String> emptySections = new HashSet<>();
        Map<String,String> owners=new HashMap<>();
        for (JsonNode s:sections) {
            String id=s.required("sourceAnchor").asText();
            if (s.path("blocks").isEmpty()) emptySections.add(id);
            for (JsonNode b:s.path("blocks")) owners.put(b.path("sourceAnchor").asText(),id);
        }
        String section = "";
        ArrayNode anchors = null;
        List<String> spacer = new ArrayList<>();
        for (Node n=body.getFirstChild(); n!=null; n=n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            if (headings.containsKey(n)) section=headings.get(n);
            String anchor=prose.get(n);
            if (anchor==null) {
                anchors=null;
                spacer.clear();
                if (headings.containsKey(n) && emptySections.contains(section))
                    groups.putObject(section).put("section",section).putArray("anchors");
                continue;
            }
            Element p=(Element)n;
            if (p.getElementsByTagNameNS(p.getNamespaceURI(),"t").getLength()==0 || p.getTextContent().isBlank()) {
                if (anchors!=null) spacer.add(anchor);
                continue;
            }
            String owner=owners.getOrDefault(anchor,"");
            if (!owner.equals(section)) { section=owner; anchors=null; spacer.clear(); }
            if (anchors==null) anchors=groups.putObject(anchor).put("section",section).putArray("anchors");
            spacer.forEach(anchors::add);
            spacer.clear();
            anchors.add(anchor);
        }
        return groups;
    }

    public WordSectionEdits(JsonNode groups, JsonNode requested) {
        this.groups=groups;
        if (requested.isMissingNode()) return;
        if (!requested.isObject()) throw new IllegalArgumentException("整节修改应按正文位置提交");
        requested.fields().forEachRemaining(entry -> {
            JsonNode group=groups.get(entry.getKey()), lines=entry.getValue();
            if (group==null || !lines.isArray()) throw new IllegalArgumentException("无效的整节正文位置");
            JsonNode anchors=group.required("anchors");
            anchors.forEach(id -> covered.add(id.asText()));
            int cursor=0;
            boolean resized=anchors.size()!=lines.size();
            for (JsonNode line:lines) {
                JsonNode text=line.path("text");
                if (!text.isTextual() || text.asText().contains("\n") || text.asText().contains("\r"))
                    throw new IllegalArgumentException("每个正文段落应单独提交");
                NativeWordReport.validateText(text.asText());
                if (line.has("style")) WordParagraphStyle.validate(line.get("style"));
                if (!line.has("anchor")) { resized=true; continue; }
                JsonNode anchor=line.get("anchor");
                while (cursor<anchors.size() && !anchors.get(cursor).equals(anchor)) cursor++;
                if (cursor==anchors.size()) throw new IllegalArgumentException("正文段落重复、越界或顺序不符");
                retained.set(anchor.asText(),text);
                cursor++;
            }
            if (resized) structural.put(entry.getKey(),lines);
        });
    }

    public ObjectNode retainedText() { return retained; }
    public boolean covers(String anchor) { return covered.contains(anchor); }
    boolean changesStructure() { return !structural.isEmpty() || !chapters.isEmpty(); }

    public void addChapters(JsonNode outline, JsonNode additions) {
        if (additions.isMissingNode()) return;
        if (!additions.isArray()) throw new IllegalArgumentException("新增章节必须按顺序提交");
        Map<String,Integer> indices=new HashMap<>();
        for (int i=0;i<outline.size();i++) indices.put(outline.get(i).required("sourceAnchor").asText(),i);
        for (JsonNode item:additions) {
            String after=item.path("afterSection").asText();
            Integer index=indices.get(after);
            if (index==null) throw new IllegalArgumentException("新增章节的 afterSection 必须取自原大纲");
            int next=index+1, level=outline.get(index).required("level").asInt();
            while (next<outline.size() && outline.get(next).required("level").asInt()>level) next++;
            var chapter=new AddedChapter(after,next<outline.size()?outline.get(next).required("sourceAnchor").asText():null,
                    singleLine(item.path("title")));
            JsonNode body=item.path("paragraphs");
            if (!body.isArray() || body.isEmpty()) throw new IllegalArgumentException("新增章节需要正文段落数组");
            for (JsonNode paragraph:body) {
                int i=chapter.paragraphs.size();
                JsonNode style=item.path("paragraphStyleById").path(item.path("paragraphIds").path(i).asText());
                if(!style.isMissingNode())WordParagraphStyle.validate(style);
                chapter.paragraphs.add(singleLine(paragraph));
                chapter.paragraphStyles.add(style);
            }
            // Prefer body prose from the same section; a heading with only subheadings can use a child's prose.
            for (int i=index;i<next && chapter.donors.isEmpty();i++) {
                String section=outline.get(i).required("sourceAnchor").asText();
                for (JsonNode group:groups) if (section.equals(group.path("section").asText()))
                    group.path("anchors").forEach(a->chapter.donors.add(a.asText()));
            }
            chapters.add(chapter);
        }
    }

    private static String singleLine(JsonNode node) {
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().contains("\n") || node.textValue().contains("\r"))
            throw new IllegalArgumentException("章节标题或各段正文必须是单独的非空字符串");
        NativeWordReport.validateText(node.textValue());
        return node.textValue();
    }

    void apply(Map<String,Element> positions) {
        structural.forEach((key,lines) -> {
            JsonNode anchors=groups.required(key).required("anchors");
            Element first=positions.get(key);
            if (first==null || !"body".equals(first.getParentNode().getLocalName()))
                throw new IllegalArgumentException("正文位置与原 Word 不一致");
            Node body=first.getParentNode();
            Element last=first;
            for (JsonNode id:anchors) {
                last=positions.get(id.asText());
                if (last==null || last.getParentNode()!=body || !isProse(last))
                    throw new IllegalArgumentException("原 Word 中存在无法整段替换的内容");
            }
            Node end=last.getNextSibling();
            Element donor=anchors.isEmpty()?null:first;
            // At the beginning of a passage use the first surviving paragraph's formatting.
            for (JsonNode line:lines) if (line.has("anchor")) { donor=positions.get(line.get("anchor").asText()); break; }
            List<Element> ordered=new ArrayList<>();
            Map<String,Element> available=new HashMap<>();
            Set<Element> keep=Collections.newSetFromMap(new IdentityHashMap<>());
            for (JsonNode line:lines) {
                if (line.has("anchor")) {
                    donor=positions.get(line.get("anchor").asText());
                    available.put(line.get("anchor").asText(),donor);
                    keep.add(donor);
                    ordered.add(donor);
                } else {
                    Element inherited=available.getOrDefault(line.path("afterAnchor").asText(),donor);
                    Element inserted=newParagraph(first,inherited,line.required("text").asText());
                    if (line.has("style")) WordParagraphStyle.apply(inserted,line.get("style"));
                    ordered.add(inserted);
                    if(line.has("editAnchor"))available.put(line.get("editAnchor").asText(),inserted);
                    donor=inserted;
                }
            }
            for (int i=ordered.size()-1;i>=0;i--) {
                Element p=ordered.get(i);
                if (!keep.contains(p)) body.insertBefore(p,end);
                end=p;
            }
            for (JsonNode id:anchors) {
                Element p=positions.get(id.asText());
                if (!keep.contains(p)) body.removeChild(p);
            }
        });
        for (AddedChapter chapter:chapters) insertChapter(positions,chapter);
    }

    private static void insertChapter(Map<String,Element> positions, AddedChapter chapter) {
        Element heading=positions.get(chapter.heading);
        if (heading==null || !"body".equals(heading.getParentNode().getLocalName()))
            throw new IllegalArgumentException("新增章节的参照标题不在 Word 正文中");
        Node body=heading.getParentNode(), boundary=positions.get(chapter.nextHeading);
        if (chapter.nextHeading!=null && (boundary==null || boundary.getParentNode()!=body))
            throw new IllegalArgumentException("无法定位原 Word 的相邻章节");
        if (boundary==null) {
            for (Node n=body.getLastChild();n!=null;n=n.getPreviousSibling())
                if (n instanceof Element) { if ("sectPr".equals(n.getLocalName())) boundary=n; break; }
        }
        // Preserve trailing blank paragraphs and explicit page/section breaks before the next original heading.
        for (Node n=boundary==null?body.getLastChild():boundary.getPreviousSibling();n!=null && n!=heading;n=n.getPreviousSibling()) {
            if (!(n instanceof Element)) continue;
            Element p=(Element)n;
            if (!"p".equals(p.getLocalName()) || !p.getTextContent().isBlank()
                    || p.getElementsByTagNameNS(p.getNamespaceURI(),"drawing").getLength()>0
                    || p.getElementsByTagNameNS(p.getNamespaceURI(),"fldChar").getLength()>0) break;
            boundary=n;
        }
        Element title=newParagraph(heading,heading,chapter.title);
        // A section break is a physical page-layout boundary, not part of the new heading's style.
        var breaks=title.getElementsByTagNameNS(title.getNamespaceURI(),"sectPr");
        while (breaks.getLength()>0) breaks.item(0).getParentNode().removeChild(breaks.item(0));
        body.insertBefore(title,boundary);
        Element donor=chapter.donors.stream().map(positions::get).filter(Objects::nonNull).findFirst().orElse(null);
        for (int i=0;i<chapter.paragraphs.size();i++){
            Element inserted=newParagraph(title,donor,chapter.paragraphs.get(i));
            JsonNode style=chapter.paragraphStyles.get(i);
            if(!style.isMissingNode())WordParagraphStyle.apply(inserted,style);
            body.insertBefore(inserted,boundary);
        }
    }

    static Element newParagraph(Element context, Element donor, String text) {
        Element p=NativeWordReport.child(context,"p"), run=NativeWordReport.child(p,"r");
        if (donor!=null) {
            Element markStyle=null, runStyle=null;
            for (Node n=donor.getFirstChild();n!=null;n=n.getNextSibling()) {
                if ("pPr".equals(n.getLocalName())) {
                    p.appendChild(n.cloneNode(true));
                    for (Node prop=n.getFirstChild();prop!=null;prop=prop.getNextSibling())
                        if ("rPr".equals(prop.getLocalName())) markStyle=(Element)prop;
                }
                if (!"r".equals(n.getLocalName()) || ((Element)n).getElementsByTagNameNS(donor.getNamespaceURI(),"t").getLength()==0) continue;
                for (Node r=n.getFirstChild();r!=null;r=r.getNextSibling())
                    if ("rPr".equals(r.getLocalName())) runStyle=(Element)r;
                // An actual text run with inherited formatting has no direct rPr.
                markStyle=null;
                break;
            }
            Element sourceStyle=runStyle!=null?runStyle:markStyle;
            if (sourceStyle!=null) run.appendChild(sourceStyle.cloneNode(true));
        }
        p.appendChild(run);
        NativeWordReport.replace(run,text);
        return p;
    }
}
