package cn.bugstack.application.template.importer;

import com.aspose.words.Field;
import com.aspose.words.FieldPageRef;
import com.aspose.words.FieldToc;
import com.aspose.words.NodeType;
import com.aspose.words.SaveFormat;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Updates Word's cached TOC in the original package. The layout copy never replaces the original document. */
final class WordTocCache {
    private static final String W="http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Pattern PAGE_TARGET=Pattern.compile("(?i)^\\s*PAGEREF\\s+(?:\"([^\"]+)\"|(\\S+))");
    private static final Pattern LOCAL_LINK=Pattern.compile("(?i)^\\s*HYPERLINK\\s+\\\\l\\s+(?:\"([^\"]+)\"|(\\S+))");
    private static final Pattern BOOKMARK_REF=Pattern.compile("(?i)^\\s*REF\\s+(?:\"([^\"]+)\"|(\\S+))");
    static final Pattern TABLE_SEQ=Pattern.compile("(?i)^\\s*SEQ\\s+\"?(Table|表格|附表|表)\"?(?:\\s|$)");
    private static String attr(Element e,String name) { return e.getAttributeNS(W,name); }
    private static void set(Element e,String key,String value) { e.setAttributeNS(W,"w:"+key,value); }
    private static List<Element> all(Element node,String tag) {
        List<Element> result=new ArrayList<>();
        var elements=node.getElementsByTagNameNS(W,tag);
        for (int i=0,n=elements.getLength();i<n;i++) result.add((Element)elements.item(i));
        return result;
    }
    private static Element paragraph(Element e) {
        for(Node n=e;n instanceof Element;n=n.getParentNode()) if ("p".equals(n.getLocalName())) return (Element)n;
        throw new IllegalArgumentException("目录域缺少 Word 段落");
    }
    private static Element direct(Element e,String tag) {
        for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element && W.equals(n.getNamespaceURI()) && tag.equals(n.getLocalName())) return (Element)n;
        return null;
    }

    /** Field boundaries can span paragraphs and nest HYPERLINK and PAGEREF fields. */
    static final class Range {
        final Element start;
        Element end;
        final StringBuilder code=new StringBuilder();
        final List<Element> text=new ArrayList<>();
        final List<Element> instructions=new ArrayList<>();
        boolean separated;
        Range(Element start){this.start=start;}
        String kind(){return code.toString().strip().split("\\s+",2)[0].toUpperCase(Locale.ROOT);}
        List<Element> rows(){
            Element last=paragraph(end),first=paragraph(start);
            if(first.getParentNode()!=last.getParentNode()) throw new IllegalArgumentException("目录跨越了不同的 Word 容器");
            List<Element> rows=new ArrayList<>();
            for(Node n=first;n!=null;n=n.getNextSibling()){
                if(n instanceof Element) {
                    if(!"p".equals(n.getLocalName())) throw new IllegalArgumentException("目录内含非段落对象");
                    rows.add((Element)n);
                }
                if(n==last) return rows;
            }
            throw new IllegalArgumentException("目录结束位置无效");
        }
    }
    static List<Range> fields(Element root) {
        List<Range> result=new ArrayList<>();
        Deque<Range> stack=new ArrayDeque<>();
        for(Element e:all(root,"*")){
            String name=e.getLocalName();
            if("fldSimple".equals(name)){
                Range f=new Range(e); f.end=e; f.code.append(attr(e,"instr")); f.text.addAll(all(e,"t"));result.add(f);
            }else if("fldChar".equals(name)){
                switch(attr(e,"fldCharType")){
                    case "begin": Range f=new Range(e); stack.push(f);result.add(f);break;
                    case "separate": if(!stack.isEmpty())stack.peek().separated=true;break;
                    case "end": if(!stack.isEmpty())stack.pop().end=e;break;
                    default: break;
                }
            }else if(!stack.isEmpty()){
                Range f=stack.peek();
                if("instrText".equals(name) && !f.separated){f.code.append(e.getTextContent());f.instructions.add(e);}
                if("t".equals(name) && f.separated)f.text.add(e);
            }
        }
        return result;
    }
    private static List<Range> tocs(Element root) {
        List<Range> tocs=new ArrayList<>();
        for(Range f:fields(root)) if("TOC".equals(f.kind())){
            if(f.end==null)throw new IllegalArgumentException("目录域缺少结束标记");
            tocs.add(f);
        }
        return tocs;
    }
    static boolean hasToc(Element root) { return !tocs(root).isEmpty(); }
    static boolean hasTableCaptions(Element root) {
        for(Range field:fields(root)) if(TABLE_SEQ.matcher(field.code).find())return true;
        return false;
    }

    static void refreshTableReferences(ZipFile zip,Document xml) throws Exception {
        var doc=layout(NativeWordReport.packageWithMain(zip,xml));
        Set<com.aspose.words.Paragraph> captions=Collections.newSetFromMap(new IdentityHashMap<>());
        Map<String,Deque<String>> values=new HashMap<>();
        for(Field f:doc.getRange().getFields()){
            if(!(f instanceof com.aspose.words.FieldSeq) || f.getStart().getAncestor(NodeType.BODY)==null)continue;
            Matcher seq=TABLE_SEQ.matcher(f.getFieldCode());
            if(!seq.find())continue;
            captions.add(f.getStart().getParentParagraph());
            if(!f.isLocked())f.update();
            values.computeIfAbsent("SEQ "+seq.group(1).toLowerCase(Locale.ROOT),k->new ArrayDeque<>()).add(f.getResult());
        }
        for(Field f:doc.getRange().getFields()){
            if(!(f instanceof com.aspose.words.FieldRef) || f.getStart().getAncestor(NodeType.BODY)==null)continue;
            String name=((com.aspose.words.FieldRef)f).getBookmarkName();
            var target=doc.getRange().getBookmarks().get(name);
            if(target==null)throw new IllegalArgumentException("正文交叉引用找不到书签 "+name);
            if(!captions.contains(target.getBookmarkStart().getParentNode()) &&
                    target.getBookmarkStart().getAncestor(NodeType.TABLE)==null)continue;
            if(!f.isLocked())f.update();
            values.computeIfAbsent("REF "+name,k->new ArrayDeque<>()).add(f.getResult());
        }
        for(Range f:fields(xml.getDocumentElement())){
            Matcher seq=TABLE_SEQ.matcher(f.code),ref=BOOKMARK_REF.matcher(f.code);
            String key;
            if(seq.find())key="SEQ "+seq.group(1).toLowerCase(Locale.ROOT);
            else if(ref.find())key="REF "+(ref.group(1)==null?ref.group(2):ref.group(1));
            else continue;
            Deque<String> queue=values.get(key);
            if(queue!=null && !queue.isEmpty())writeResult(f,queue.removeFirst());
        }
    }

    private static com.aspose.words.Document layout(byte[] bytes) throws Exception {
        var doc=new com.aspose.words.Document(new ByteArrayInputStream(bytes));
        doc.setFontSettings(WordContentReader.LAYOUT_FONTS);
        return doc;
    }

    static void refresh(ZipFile zip,Document original) throws Exception {
        Element root=original.getDocumentElement();
        List<Range> before=tocs(root);
        Set<Element> oldRows=Collections.newSetFromMap(new IdentityHashMap<>());
        for(Range toc:before)oldRows.addAll(toc.rows());
        var names=new HashSet<String>();
        int nextId=0;
        for(Element mark:all(root,"bookmarkStart")){
            names.add(attr(mark,"name"));
            try { nextId=Math.max(nextId,Integer.parseInt(attr(mark,"id"))+1); } catch(NumberFormatException ignored){}
        }
        // Anchor the layout copy to physical paragraphs, including duplicate headings and table captions.
        Map<String,Element> locations=new HashMap<>();
        List<Element> temporary=new ArrayList<>();
        String prefix="OmniPos"+UUID.randomUUID().toString().substring(0,8)+"_";
        byte[] input;
        try {
            for(Element p:all(root,"p")){
                if(oldRows.contains(p))continue;
                String name=prefix+locations.size(); locations.put(name,p);
                temporary.addAll(bookmark(p,name,nextId++,false));
            }
            input=NativeWordReport.packageWithMain(zip,original);
        } finally { for(Element e:temporary)e.getParentNode().removeChild(e); }
        var model=layout(input);
        try {
            updateTocModel(model,before.size());
        } catch (RuntimeException layoutFailure) {
            // 含两端对齐和右制表位的中英文目录可能令 Aspose 在更新域时分页失败。
            // 重试独立副本；下文仍以原件各目录级别的段落、字符格式生成交付包。
            model=layout(input);
            if (!WordContentReader.alignTocForMeasurement(model))
                throw new IOException("无法刷新 Word 目录域",layoutFailure);
            for(int level=com.aspose.words.StyleIdentifier.TOC_1; level<=com.aspose.words.StyleIdentifier.TOC_9; level++) {
                var style=model.getStyles().getByStyleIdentifier(level);
                if(style!=null) style.getParagraphFormat().setAlignment(com.aspose.words.ParagraphAlignment.LEFT);
            }
            try {
                updateTocModel(model,before.size());
            } catch (Exception retryFailure) {
                retryFailure.addSuppressed(layoutFailure);
                throw new IOException("兼容排版仍无法刷新 Word 目录域",retryFailure);
            }
        }
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();model.save(bytes,SaveFormat.DOCX);
        Map<String,Document> computed=new HashMap<>();
        try(ZipInputStream in=new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))){
            ZipEntry entry;
            while((entry=in.getNextEntry())!=null) if(Set.of("word/document.xml","word/styles.xml").contains(entry.getName()))
                computed.put(entry.getName(),NativeWordReport.parser().parse(new ByteArrayInputStream(in.readAllBytes())));
        }
        Element built=computed.get("word/document.xml").getDocumentElement();
        List<Range> after=tocs(built);
        if(before.size()!=after.size())throw new IOException("目录重建不完整");
        Map<String,Element> destinations=new HashMap<>();
        for(Element p:all(built,"p")){
            List<Element> marks=all(p,"bookmarkStart");Element originalParagraph=null;
            for(Element m:marks)if(locations.containsKey(attr(m,"name"))){originalParagraph=locations.get(attr(m,"name"));break;}
            if(originalParagraph!=null)for(Element m:marks)destinations.put(attr(m,"name"),originalParagraph);
        }
        Map<String,String> styles=new HashMap<>();
        if(zip.getEntry("word/styles.xml")!=null)try(InputStream in=zip.getInputStream(zip.getEntry("word/styles.xml"))){
            Map<String,String> originalStyles=styleIds(NativeWordReport.parser().parse(in).getDocumentElement());
            styleIds(computed.get("word/styles.xml").getDocumentElement()).forEach((name,id)->styles.put(id,originalStyles.get(name)));
        }
        Map<String,String> links=new HashMap<>();
        for(int i=0;i<before.size();i++){
            List<Element> old=before.get(i).rows(), fresh=after.get(i).rows();
            Map<Element,Element> existing=new IdentityHashMap<>();
            Map<String,Element> oldBookmarks=new HashMap<>();
            for(Element p:all(root,"p"))for(Element m:all(p,"bookmarkStart"))oldBookmarks.put(attr(m,"name"),p);
            for(Element row:old){
                String target=target(row);Element heading=oldBookmarks.get(target);
                if(heading!=null)existing.put(heading,row);
            }
            for(Element row:fresh){
                String target=target(row); Element heading=destinations.get(target);
                if(target!=null && heading==null)throw new IOException("无法定位目录书签 "+target);
                if(heading!=null && !links.containsKey(target)){
                    String name=null;
                    for(Element mark:all(heading,"bookmarkStart"))if(attr(mark,"name").startsWith("_Toc")){name=attr(mark,"name");break;}
                    if(name==null){
                        do {name="_TocOmni"+nextId++;}while(!names.add(name));
                        bookmark(heading,name,nextId++,true);
                    }
                    links.put(target,name);
                }
                Element copy=(Element)original.importNode(row,true);
                for(Element property:all(copy,"*")){
                    if(Set.of("pStyle","rStyle").contains(property.getLocalName())){
                        String id=styles.get(attr(property,"val"));
                        if(id==null)property.getParentNode().removeChild(property); else set(property,"val",id);
                    }
                    if("hyperlink".equals(property.getLocalName()) && links.containsKey(attr(property,"anchor")))
                        set(property,"anchor",links.get(attr(property,"anchor")));
                    if("instrText".equals(property.getLocalName()) && target!=null){
                        String code=property.getTextContent();
                        Matcher token=PAGE_TARGET.matcher(code);
                        if(!token.find()){token=LOCAL_LINK.matcher(code);if(!token.find())continue;}
                        int group=token.group(1)==null?2:1;
                        if(target.equals(token.group(group)))property.setTextContent(code.substring(0,token.start(group))+links.get(target)+code.substring(token.end(group)));
                    }
                    if("fldChar".equals(property.getLocalName()))property.removeAttributeNS(W,"dirty");
                }
                // Source TOCs may override TOC 1/2 styles, tabs, leaders and line spacing.
                Element donor=existing.get(heading);
                if(donor==null && heading!=null){
                    String style=paragraphStyle(heading);
                    for(Node n=heading.getPreviousSibling();n!=null;n=n.getPreviousSibling()){
                        if(existing.containsKey(n) && style.equals(paragraphStyle((Element)n))){donor=existing.get(n);break;}
                    }
                }
                if(donor!=null)copyEntryFormatting(donor,copy);
                old.get(0).getParentNode().insertBefore(copy,old.get(0));
            }
            Node lastResult=old.get(0).getPreviousSibling();
            if(fresh.size()>1 && lastResult instanceof Element && followedBySectionBreak(old.get(old.size()-1)))
                joinClosingFieldRun((Element)lastResult);
            for(Element e:old)e.getParentNode().removeChild(e);
        }
        refreshPages(zip,original);
    }

    private static void updateTocModel(com.aspose.words.Document model,int expected) throws Exception {
        List<FieldToc> calculated=new ArrayList<>();
        for(Field f:model.getRange().getFields())
            if(f instanceof FieldToc && f.getStart().getAncestor(NodeType.BODY)!=null) calculated.add((FieldToc)f);
        if(calculated.size()!=expected)throw new IOException("原 Word 与排版副本的目录数量不一致");
        for(FieldToc f:calculated){f.isLocked(false);f.update();}
        model.updatePageLayout();
        for(FieldToc f:calculated){f.updatePageNumbers();f.isDirty(false);}
    }

    private static boolean followedBySectionBreak(Element last) {
        Node current=last;
        while(current!=null && current.getNextSibling()==null)current=current.getParentNode();
        Node next=current==null?null:current.getNextSibling();
        while(next!=null && !(next instanceof Element))next=next.getNextSibling();
        return next instanceof Element && "p".equals(next.getLocalName())
                && all((Element)next,"t").isEmpty() && !all((Element)next,"sectPr").isEmpty();
    }

    /** Keep the field terminator on its last entry when an empty section-break paragraph follows.
     * A paragraph containing only the terminator otherwise occupies a full line and can create a blank page. */
    private static void joinClosingFieldRun(Element last) {
        Node previous=last.getPreviousSibling();
        if(!(previous instanceof Element) || !"p".equals(previous.getLocalName()))return;
        Element run=direct(last,"r");if(run==null)return;
        for(Node n=last.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element && n!=run && !"pPr".equals(n.getLocalName()))return;
        Element end=direct(run,"fldChar");
        if(end==null || !"end".equals(attr(end,"fldCharType")) || !all(last,"sectPr").isEmpty())return;
        for(Node n=run.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element && n!=end && !"rPr".equals(n.getLocalName()))return;
        previous.appendChild(run);last.getParentNode().removeChild(last);
    }

    private static List<Element> bookmark(Element p,String name,int id,boolean span){
        Element start=NativeWordReport.child(p,"bookmarkStart"),end=NativeWordReport.child(p,"bookmarkEnd");
        set(start,"name",name);set(start,"id",Integer.toString(id));set(end,"id",Integer.toString(id));
        Node at=p.getFirstChild(); Element props=direct(p,"pPr");if(props!=null)at=props.getNextSibling();
        p.insertBefore(start,at);p.insertBefore(end,span?null:at);
        return List.of(start,end);
    }

    private static void copyEntryFormatting(Element donor,Element entry) {
        copyProperties(donor,entry,"pPr");
        Map<String,List<Element>> source=visibleRuns(donor), target=visibleRuns(entry);
        target.forEach((role,runs)->{
            List<Element> originals=source.get(role);
            if(originals!=null)for(int i=0;i<runs.size();i++)
                copyProperties(originals.get(Math.min(i,originals.size()-1)),runs.get(i),"rPr");
        });
    }

    private static void copyProperties(Element from,Element to,String name) {
        Element old=direct(to,name),original=direct(from,name);
        if(old!=null)to.removeChild(old);
        if(original!=null)to.insertBefore(original.cloneNode(true),to.getFirstChild());
    }

    private static Map<String,List<Element>> visibleRuns(Element row) {
        Set<Element> pageText=Collections.newSetFromMap(new IdentityHashMap<>());
        for(Range field:fields(row))if("PAGEREF".equals(field.kind()))pageText.addAll(field.text);
        Map<String,List<Element>> groups=new HashMap<>();
        for(Element run:all(row,"r")){
            Element text=direct(run,"t");
            String role=text!=null?(pageText.contains(text)?"page":"title"):direct(run,"tab")!=null?"tab":null;
            if(role!=null)groups.computeIfAbsent(role,k->new ArrayList<>()).add(run);
        }
        return groups;
    }
    private static Map<String,String> styleIds(Element root){
        Map<String,String> styles=new HashMap<>();
        for(Element s:all(root,"style")){
            Element name=direct(s,"name");if(name!=null)styles.put(attr(s,"type")+"/"+attr(name,"val").toLowerCase(Locale.ROOT),attr(s,"styleId"));
        }
        return styles;
    }
    private static String paragraphStyle(Element p){
        Element props=direct(p,"pPr"),style=props==null?null:direct(props,"pStyle");
        return style==null?"":attr(style,"val");
    }
    private static String target(Element row){
        for(Element h:all(row,"hyperlink"))if(!attr(h,"anchor").isEmpty())return attr(h,"anchor");
        for(Element e:all(row,"instrText")){
            for(Pattern pattern:List.of(PAGE_TARGET,LOCAL_LINK)){
                Matcher m=pattern.matcher(e.getTextContent());if(m.find())return m.group(1)==null?m.group(2):m.group(1);
            }
        }
        return null;
    }

    /** Re-evaluate logical page numbers against the delivered TOC formatting and the original sections. */
    static void refreshPages(ZipFile zip,Document original)throws Exception {
        refreshPages(zip,original,false);
    }

    static void refreshPages(ZipFile zip,Document original,boolean preserveMissingTargets)throws Exception {
        List<Range> refs=new ArrayList<>();
        for(Range f:fields(original.getDocumentElement()))if("PAGEREF".equals(f.kind()))refs.add(f);
        if(refs.isEmpty())return;
        Set<String> sourceBookmarks=new HashSet<>();
        if(preserveMissingTargets) for(Element bookmark:all(original.getDocumentElement(),"bookmarkStart"))
            sourceBookmarks.add(attr(bookmark,"name"));
        for(int pass=0;pass<4;pass++){
            var doc=WordContentReader.measureForPageFields(layout(NativeWordReport.packageWithMain(zip,original)));
            Map<String,Deque<String>> values=new HashMap<>();
            for(Field f:doc.getRange().getFields())if(f instanceof FieldPageRef && f.getStart().getAncestor(NodeType.BODY)!=null){
                String name=((FieldPageRef)f).getBookmarkName();
                if(preserveMissingTargets && !sourceBookmarks.contains(name))continue;
                if(doc.getRange().getBookmarks().get(name)==null)throw new IOException("页码引用找不到书签 "+name);
                f.update();values.computeIfAbsent(name,k->new ArrayDeque<>()).add(f.getResult());
            }
            boolean changed=false;
            for(Range f:refs){
                Matcher m=PAGE_TARGET.matcher(f.code);if(!m.find())throw new IOException("无法识别页码引用 "+f.code);
                String name=m.group(1)==null?m.group(2):m.group(1);Deque<String> queue=values.get(name);
                if(preserveMissingTargets && !sourceBookmarks.contains(name))continue;
                if(queue==null || queue.isEmpty())throw new IOException("无法核验目录页码 "+name);
                String page=queue.removeFirst();
                if(page.isBlank())throw new IOException("未能计算页码 "+name);
                changed|=writeResult(f,page);
            }
            if(!changed)return;
        }
        throw new IOException("目录页码在分页后未稳定，请检查目录排版");
    }

    private static boolean writeResult(Range field,String result)throws IOException {
        StringBuilder old=new StringBuilder();for(Element t:field.text)old.append(t.getTextContent());
        if(result.contentEquals(old))return false;
        if(field.end==null)throw new IOException("Word 引用缺少结束标记 "+field.code);
        if(result.codePoints().anyMatch(c->c<32 && c!=9 && c!=10 && c!=13))
            throw new IOException("引用结果含嵌套域，无法将其作为文字保存 "+field.code);
        if(field.text.isEmpty()){
            Element run=NativeWordReport.child(field.end,"r"), text=NativeWordReport.child(run,"t");
            run.appendChild(text);field.text.add(text);
            if("fldSimple".equals(field.end.getLocalName()))field.end.appendChild(run);
            else{
                Node endRun=field.end.getParentNode(),parent=endRun.getParentNode();
                if(!field.separated){
                    Element control=NativeWordReport.child(field.end,"r"),separator=NativeWordReport.child(control,"fldChar");
                    set(separator,"fldCharType","separate");control.appendChild(separator);parent.insertBefore(control,endRun);
                }
                parent.insertBefore(run,endRun);
            }
        }
        field.text.get(0).setTextContent(result);
        for(int j=1;j<field.text.size();j++)field.text.get(j).setTextContent("");
        return true;
    }
}
