package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Physical page boundaries recorded by Word. Parallel cells occupy the same row of pages. */
final class SavedWordPages {
    private static final Pattern PAGEREF = Pattern.compile("\\bPAGEREF\\s+\"?([\\w-]+)",Pattern.CASE_INSENSITIVE);
    private final Map<Element,String> anchors;
    private final List<Span> spans = new ArrayList<>();
    private final String ns;

    private SavedWordPages(Element body, Map<Element,String> anchors) {
        this.anchors = anchors;
        this.ns = body.getNamespaceURI();
    }

    private static final class Span {
        final Element element;
        final String anchor;
        int first = Integer.MAX_VALUE, last;
        Span(Element element, String anchor) { this.element = element; this.anchor = anchor; }
        void include(int page) { first = Math.min(first,page); last = Math.max(last,page); }
    }

    private static final class Cursor {
        int page = 1;
        boolean manual;
        Cursor copy() { Cursor c=new Cursor(); c.page=page; c.manual=manual; return c; }
    }

    private void walk(Element e, Cursor c, Deque<Span> open) {
        if (!ns.equals(e.getNamespaceURI())) return;
        Span span = null;
        if (anchors.containsKey(e)) {
            span = new Span(e,anchors.get(e));
            open.push(span);
            spans.add(span);
        }
        switch (e.getLocalName()) {
            case "tr":
                int end = c.page;
                for (Element cell : WordContentReader.children(e,"tc")) {
                    Cursor column = c.copy();
                    walk(cell,column,open);
                    end = Math.max(end,column.page);
                }
                c.page=end; c.manual=false;
                break;
            case "lastRenderedPageBreak":
                if (!c.manual) c.page++;
                c.manual=false;
                break;
            case "br":
                if ("page".equals(e.getAttributeNS(ns,"type"))) { c.page++; c.manual=true; }
                break;
            case "t": case "drawing": case "pict": case "object": case "sym": case "noBreakHyphen":
                if (!"t".equals(e.getLocalName()) || !e.getTextContent().isBlank()) {
                    for (Span s : open) s.include(c.page);
                    c.manual=false;
                }
                break;
            case "del": case "moveFrom": case "pPr": case "rPr": case "sectPr":
            case "tblPr": case "tcPr": case "sdtPr": case "trPr": case "tblGrid":
                break;
            default:
                for (Node n=e.getFirstChild(); n!=null; n=n.getNextSibling())
                    if (n instanceof Element) walk((Element)n,c,open);
        }
        if (span!=null) {
            if (span.last==0) span.include(c.page);
            open.pop();
        }
    }

    static ObjectNode resolve(Element body, Map<Element,String> anchors, ObjectNode local, int saved) {
        return resolve(body,anchors,Collections.emptySet(),local,saved);
    }

    static ObjectNode resolve(Element body, Map<Element,String> anchors, Set<Element> toc, ObjectNode local, int saved) {
        if (saved < 2) return null;
        String ns=body.getNamespaceURI();
        int markers=body.getElementsByTagNameNS(ns,"lastRenderedPageBreak").getLength();
        if (markers==0) return null;
        // Multi-column text can advance a column without advancing the physical page.
        var columns=body.getElementsByTagNameNS(ns,"cols");
        for(int i=0;i<columns.getLength();i++) {
            String count=((Element)columns.item(i)).getAttributeNS(ns,"num");
            if (!count.isEmpty() && !"1".equals(count)) return null;
        }
        SavedWordPages reader=new SavedWordPages(body,anchors);
        Cursor c=new Cursor();
        reader.walk(body,c,new ArrayDeque<>());
        int missing=saved-c.page;
        if (missing<0 || reader.spans.isEmpty()) return null;
        // A few incidental marks in a long document cannot locate its paragraphs.
        if (missing>0 && markers < (saved-1)/2) return null;
        ObjectNode result=JsonNodeFactory.instance.objectNode();
        result.put("method","SAVED_WORD_BREAKS").put("pageCount",saved).put("savedPageCount",saved)
                .put("renderedBreakCount",markers).put("unlocatedBreakCount",missing);
        ObjectNode pages=result.putObject("byAnchor");
        JsonNode layout=local.path("byAnchor");
        int localPages=local.path("pageCount").asInt();
        Front front=new Front();
        if(missing>0 && body.getElementsByTagNameNS(ns,"pgNumType").getLength()==0)
            front=reader.front(toc,layout,missing);
        int suffix=reader.spans.size();
        if(missing>0 && localPages>0) {
            // Walk backwards only while BOTH endpoints agree with independent layout
            // relative to the last physical page. Stop at the first contrary boundary.
            while(suffix>0) {
                Span s=reader.spans.get(suffix-1);
                JsonNode l=layout.path(s.anchor);
                if (!agrees(s,l,missing+localPages-saved)) break;
                suffix--;
            }
            if(suffix<reader.spans.size() && reader.spans.get(suffix).first==c.page)
                suffix=reader.spans.size();
        }
        boolean prefix=true;
        for(int i=0;i<reader.spans.size();i++) {
            Span s=reader.spans.get(i);
            JsonNode l=layout.path(s.anchor);
            prefix=prefix && agrees(s,l,0);
            int lo=i>=front.first ? front.offset : 0;
            int hi=i<front.first && front.last>=0 ? front.offset : missing;
            String basis="WORD_BREAKS";
            if(missing>0) {
                if(i<front.first && prefix) { hi=0; basis="FRONT_LAYOUT"; }
                else if(i>=front.first && i<=front.last) { hi=lo; basis="TOC_AND_BREAKS"; }
                else if(i>=suffix) { lo=hi; basis="END_LAYOUT_AND_BREAKS"; }
            }
            ObjectNode range=pages.putObject(s.anchor);
            if(lo==hi) {
                range.put("startPage",s.first+lo).put("endPage",s.last+hi);
                if(missing>0) range.put("basis",basis);
            } else {
                range.put("earliestStartPage",s.first+lo).put("latestStartPage",s.first+hi)
                     .put("earliestEndPage",s.last+lo).put("latestEndPage",s.last+hi);
            }
        }
        return result;
    }

    private static boolean agrees(Span s,JsonNode local,int offset) {
        return local.path("startPage").asInt(-1)==s.first+offset && local.path("endPage").asInt(-1)==s.last+offset;
    }

    private static final class Front {
        int first=Integer.MAX_VALUE, last=-1, offset;
    }

    /** Cached TOCs may be stale. Use only the opening, consecutive matching bookmarks,
     * starting at a locally corroborated physical page and spanning at least two pages. */
    private Front front(Set<Element> toc,JsonNode layout,int missing) {
        Map<String,Integer> cached=new HashMap<>();
        for(Element entry:toc) {
            var codes=entry.getElementsByTagNameNS(ns,"instrText");
            StringBuilder code=new StringBuilder();
            for(int i=0;i<codes.getLength();i++) code.append(codes.item(i).getTextContent());
            Matcher key=PAGEREF.matcher(code);
            var texts=entry.getElementsByTagNameNS(ns,"t");
            if(!key.find() || texts.getLength()==0) continue;
            String number=texts.item(texts.getLength()-1).getTextContent().strip();
            if(number.matches("[1-9][0-9]{0,6}")) cached.put(key.group(1),Integer.parseInt(number));
        }
        Front front=new Front();
        int firstPage=0,lastPage=0;
        for(int i=0;!cached.isEmpty() && i<spans.size();i++) {
            Span s=spans.get(i);
            if(!"p".equals(s.element.getLocalName())) continue;
            var bookmarks=s.element.getElementsByTagNameNS(ns,"bookmarkStart");
            Integer page=null;
            for(int j=0;j<bookmarks.getLength() && page==null;j++)
                page=cached.get(((Element)bookmarks.item(j)).getAttributeNS(ns,"name"));
            if(page==null) continue;
            if(front.last<0) {
                int offset=page-s.first;
                if(offset<0 || offset>missing || !agrees(s,layout.path(s.anchor),offset)) break;
                front.first=i; front.offset=offset; firstPage=page;
            }
            if(page!=s.first+front.offset || page<lastPage) break;
            front.last=i; lastPage=page;
        }
        return lastPage>firstPage ? front : new Front();
    }
}
