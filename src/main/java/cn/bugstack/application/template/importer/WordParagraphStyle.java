package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.List;
import java.util.Set;

/** Direct formatting for a single paragraph and its own runs in the Word main story. */
public final class WordParagraphStyle {
    private WordParagraphStyle() {}
    private static final Set<String> EDITABLE = Set.of("eastAsia","latin","sizePt","color","alignment","bold",
            "italic","keepNext","keepLines","widowControl","pageBreakBefore","leftIndentChars","rightIndentChars",
            "specialIndent","lineSpacing","spaceBeforePt","spaceAfterPt");

    public static void validatePatch(JsonNode patch) {
        if(patch == null || !patch.isObject()) throw new IllegalArgumentException("样式修改应为属性对象");
        var values=((com.fasterxml.jackson.databind.node.ObjectNode)patch).deepCopy();
        patch.fields().forEachRemaining(field -> {
            if(!EDITABLE.contains(field.getKey())) throw new IllegalArgumentException("无效的段落样式属性："+field.getKey());
            if(field.getValue().isNull()) values.remove(field.getKey());
        });
        validate(values);
    }
    private static final List<String> PARAGRAPH_ORDER = List.of(("pStyle keepNext keepLines pageBreakBefore framePr " +
            "widowControl numPr suppressLineNumbers pBdr shd tabs suppressAutoHyphens kinsoku wordWrap overflowPunct " +
            "topLinePunct autoSpaceDE autoSpaceDN bidi adjustRightInd snapToGrid spacing ind contextualSpacing " +
            "mirrorIndents suppressOverlap jc textDirection textAlignment textboxTightWrap outlineLvl divId cnfStyle rPr sectPr pPrChange").split(" "));
    private static final List<String> RUN_ORDER = List.of(("rStyle rFonts b bCs i iCs caps smallCaps strike dstrike " +
            "outline shadow emboss imprint noProof snapToGrid vanish webHidden color spacing w kern position sz szCs " +
            "highlight u effect bdr shd fitText vertAlign rtl cs em lang eastAsianLayout specVanish oMath rPrChange").split(" "));

    public static void validate(JsonNode style) {
        if (style == null || !style.isObject()) throw new IllegalArgumentException("请选择段落样式");
        style.fields().forEachRemaining(field -> {
            JsonNode value=field.getValue();
            boolean valid;
            switch (field.getKey()) {
                case "eastAsia": case "latin":
                    valid=value.isTextual() && !value.asText().isBlank() && value.asText().length()<=100
                            && value.asText().codePoints().noneMatch(Character::isISOControl);
                    if(valid) NativeWordReport.validateText(value.asText());
                    break;
                case "sizePt":
                    double size=value.asDouble();
                    valid=value.isNumber() && size>=1 && size<=1638 && size*2==Math.rint(size*2);
                    break;
                case "color": valid=value.isTextual() && value.asText().matches("auto|#[0-9a-fA-F]{6}"); break;
                case "alignment": valid=Set.of("left","center","right","both","distribute").contains(value.asText()); break;
                case "bold": case "italic": case "keepNext": case "keepLines":
                case "widowControl": case "pageBreakBefore": valid=value.isBoolean(); break;
                case "leftIndentChars": case "rightIndentChars": valid=between(value,-100,100); break;
                case "specialIndent":
                    String mode=value.path("mode").asText();
                    valid=value.isObject() && ("none".equals(mode)?value.size()==1:
                            Set.of("firstLine","hanging").contains(mode) && value.size()==2 && between(value.path("chars"),.01,100));
                    break;
                case "lineSpacing":
                    String rule=value.path("rule").asText();
                    valid=value.isObject() && value.size()==2 && Set.of("auto","exact","atLeast").contains(rule)
                            && between(value.path("value"),.05,"auto".equals(rule)?132:1584);
                    break;
                case "spaceBeforePt": case "spaceAfterPt":
                    valid=value.isNumber() && value.asDouble()>=0 && value.asDouble()<=1584; break;
                default: valid=false;
            }
            if (!valid) throw new IllegalArgumentException("无效的段落样式属性："+field.getKey());
        });
    }

    private static boolean between(JsonNode value,double low,double high) {
        return value.isNumber() && value.asDouble()>=low && value.asDouble()<=high;
    }

    private static Element ensure(Element parent,String name,List<String> order) {
        Node before=null;
        int position=order.indexOf(name);
        for(Node n=parent.getFirstChild();n!=null;n=n.getNextSibling()) {
            if (!(n instanceof Element) || !parent.getNamespaceURI().equals(n.getNamespaceURI())) continue;
            if(name.equals(n.getLocalName())) return (Element)n;
            if(before==null && (order.isEmpty() || order.indexOf(n.getLocalName())>position)) before=n;
        }
        Element result=NativeWordReport.child(parent,name);
        parent.insertBefore(result,before);
        return result;
    }

    private static void attr(Element node,String key,String value) {
        node.setAttributeNS(node.getNamespaceURI(),"w:"+key,value);
    }

    /** Materialize the same paragraph and run overrides that the DOCX exporter writes. */
    public static JsonNode nativeProperties(JsonNode style) {
        try {
            var factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();
            var doc=factory.newDocumentBuilder().newDocument();
            Element paragraph=doc.createElementNS("http://schemas.openxmlformats.org/wordprocessingml/2006/main","w:p");
            apply(paragraph,style);
            return NativeWordStyles.xml((Element) paragraph.getFirstChild());
        } catch(javax.xml.parsers.ParserConfigurationException e) {
            throw new IllegalStateException("无法生成段落格式",e);
        }
    }

    static void apply(Element paragraph,JsonNode style) {
        Element pPr=ensure(paragraph,"pPr",List.of());
        if(style.has("alignment")) attr(ensure(pPr,"jc",PARAGRAPH_ORDER),"val",style.get("alignment").asText());
        for(String key:List.of("keepNext","keepLines","widowControl","pageBreakBefore"))
            if(style.has(key)) attr(ensure(pPr,key,PARAGRAPH_ORDER),"val",style.get(key).asBoolean()?"1":"0");
        for(String side:List.of("left","right")) {
            JsonNode distance=style.get(side+"IndentChars");
            if(distance==null)continue;
            Element ind=ensure(pPr,"ind",PARAGRAPH_ORDER);
            String logical=side.equals("left")?"start":"end";
            for(String attr:List.of(side,logical,logical+"Chars")) ind.removeAttributeNS(ind.getNamespaceURI(),attr);
            attr(ind,side+"Chars",Long.toString(Math.round(distance.asDouble()*100)));
        }
        if(style.has("specialIndent")) {
            JsonNode special=style.get("specialIndent");
            Element ind=ensure(pPr,"ind",PARAGRAPH_ORDER);
            for(String key:List.of("firstLine","hanging","firstLineChars","hangingChars")) ind.removeAttributeNS(ind.getNamespaceURI(),key);
            String type="hanging".equals(special.path("mode").asText())?"hangingChars":"firstLineChars";
            attr(ind,type,Long.toString(Math.round(special.path("chars").asDouble()*100)));
        }
        if(style.has("lineSpacing")) {
            JsonNode line=style.get("lineSpacing");
            Element spacing=ensure(pPr,"spacing",PARAGRAPH_ORDER);
            String rule=line.required("rule").asText();
            attr(spacing,"lineRule",rule);
            attr(spacing,"line",Long.toString(Math.round(line.required("value").asDouble()*(rule.equals("auto")?240:20))));
        }
        for(String edge:List.of("before","after")) {
            String key=edge.equals("before")?"spaceBeforePt":"spaceAfterPt";
            if(!style.has(key)) continue;
            Element spacing=ensure(pPr,"spacing",PARAGRAPH_ORDER);
            spacing.removeAttributeNS(spacing.getNamespaceURI(),edge+"Lines");
            attr(spacing,edge+"Autospacing","0");
            attr(spacing,edge,Long.toString(Math.round(style.get(key).asDouble()*20)));
        }
        if (!style.has("sizePt") && !style.has("bold") && !style.has("italic") && !style.has("eastAsia") && !style.has("latin") && !style.has("color")) return;
        setFont(ensure(pPr,"rPr",PARAGRAPH_ORDER),style);
        var runs=paragraph.getElementsByTagNameNS(paragraph.getNamespaceURI(),"r");
        for(int i=0;i<runs.getLength();i++) {
            Element run=(Element)runs.item(i);
            Node owner=run.getParentNode();
            while(owner!=null && !"p".equals(owner.getLocalName())) owner=owner.getParentNode();
            if(owner==paragraph) setFont(ensure(run,"rPr",List.of()),style);
        }
    }

    private static void setFont(Element rPr,JsonNode style) {
        if(style.has("color")) {
            Element color=ensure(rPr,"color",RUN_ORDER);
            for(String key:List.of("themeColor","themeTint","themeShade")) color.removeAttributeNS(color.getNamespaceURI(),key);
            String value=style.get("color").asText();
            attr(color,"val",value.equals("auto")?value:value.substring(1).toUpperCase(java.util.Locale.ROOT));
        }
        if(style.has("eastAsia") || style.has("latin")) {
            Element fonts=ensure(rPr,"rFonts",RUN_ORDER);
            for(String key:List.of("eastAsia","ascii","hAnsi")) {
                JsonNode face=style.get(key.equals("eastAsia")?key:"latin");
                if(face==null) continue;
                fonts.removeAttributeNS(fonts.getNamespaceURI(),key+"Theme");
                attr(fonts,key,face.asText());
            }
        }
        for(String key:List.of("sz","szCs","b","bCs","i","iCs")) {
            JsonNode value=style.get(key.startsWith("sz")?"sizePt":key.startsWith("b")?"bold":"italic");
            if(value!=null) attr(ensure(rPr,key,RUN_ORDER),"val",value.isNumber()
                    ? Long.toString(Math.round(value.asDouble()*2)) : value.asBoolean()?"1":"0");
        }
    }
}
