package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.sql.*;
import java.util.*;

/** 将识别树和 Word 原生故事范围对齐。业务锚点与原生引用分别保留，折叠的合并格只存一次。 */
final class WordRecognitionRows implements AutoCloseable {
    private static final String MAIN="word/document.xml";
    private final Connection db;
    private final long revision;
    private final JsonNode doc, nativeData, definitions;
    private final WordRecognitionFormats formats;
    private final Map<String,PreparedStatement> statements=new LinkedHashMap<>();
    private final Map<JsonNode,Integer> directFormats=new HashMap<>(), effectiveFormats=new HashMap<>();
    private final Map<String,Meta> metadata=new HashMap<>();
    private final Map<String,JsonNode> bindings=new HashMap<>();
    private final Map<String,String> paragraphAnchors;
    private final Map<String,List<String>> children=new HashMap<>();
    private final Map<Integer,Integer> positions=new HashMap<>();
    private final Map<Integer,Integer> sectionNodes=new HashMap<>();
    private final Map<Integer,Integer> sectionParents=new HashMap<>();
    private String story;
    private JsonNode nodes, texts;
    private int nextNode, nextFormat;
    private static final String FORMAT_FIELDS="font_east_asia,font_latin,size_pt,bold,italic,color,alignment,before_pt,after_pt,indent_left_pt,indent_first_pt,line_rule,line_value,fill_color,vertical_align,width_value,width_unit,extra_properties,raw_ooxml";
    private static final class Meta {
        final JsonNode data; final String path; final int section; final boolean heading;
        Meta(JsonNode data,String path,int section,boolean heading) {
            this.data=data; this.path=path; this.section=section; this.heading=heading;
        }
    }
    private WordRecognitionRows(Connection db,long revision,JsonNode doc,String lang) {
        this.db=db;this.revision=revision;this.doc=doc;this.nativeData=doc.at("/format/native");
        this.definitions=nativeData.path("definitions");this.formats=new WordRecognitionFormats(doc,lang);
        this.paragraphAnchors=paragraphAnchors(doc);
    }
    /** Even a blank editable paragraph has a text binding when omitted from the content-block list. */
    static Map<String,String> paragraphAnchors(JsonNode document) {
        Map<String,String> result=new HashMap<>();
        JsonNode nodes=document.path("format").path("native").path("stories").path(MAIN).path("nodes");
        for(JsonNode binding:document.at("/format/bindings")) {
            String ref=binding.path("styleRef").textValue(), anchor=binding.path("anchor").textValue();
            if(ref==null || anchor==null)continue;
            if("r".equals(nodes.path(ref).path("type").asText())) {
                int cut=ref.lastIndexOf('/');
                if(cut<0)continue;
                ref=ref.substring(0,cut);
            }
            if("p".equals(nodes.path(ref).path("type").asText()))result.put(ref,anchor);
        }
        return result;
    }

    static void write(Connection db,long revision,JsonNode doc,String lang) throws SQLException,IOException {
        try(var writer=new WordRecognitionRows(db,revision,doc,lang)) {writer.populate();}
    }
    private void populate() throws SQLException,IOException {
        var names=nativeData.path("namedStyles");
        var styles=names.fields();
        while(styles.hasNext()) {
            var entry=styles.next(); JsonNode def=definitions.path(entry.getValue().asText());
            String type=def.at("/attributes/w:type").asText("paragraph");
            String base=prop(def,"w:basedOn","w:val");
            add("wc_style","style_id,style_type,display_name,based_on_id,is_default,raw_ooxml",
                    entry.getKey(),type,prop(def,"w:name","w:val"),base!=null && names.has(base)?base:null,
                    entry.getKey().equals(nativeData.path("defaultStyles").path(type).asText())?1:0,WordRecognitionFormats.xml(def));
        }
        doc.at("/format/bindings").forEach(v->bindings.put(v.path("styleRef").asText(),v));
        index(doc.path("frontMatter"),"/frontMatter",-1);
        var levels=new TreeMap<Integer,Integer>(); JsonNode sections=doc.path("sections");
        for(int i=0;i<sections.size();i++) {
            JsonNode sec=sections.get(i);int level=sec.path("level").asInt(1);
            levels.tailMap(level,true).clear();sectionParents.put(i,levels.isEmpty()?-2:levels.lastEntry().getValue());levels.put(level,i);
            if(sec.hasNonNull("styleRef")) metadata.put(sec.get("styleRef").asText(),new Meta(sec,null,i,true));
            index(sec.path("blocks"),"/sections/"+i+"/blocks",i);
        }
        var stories=nativeData.path("stories").fields();
        while(stories.hasNext()) {
            var e=stories.next();story=e.getKey();nodes=e.getValue().path("nodes");texts=e.getValue().path("text");
            children.clear();
            nodes.fieldNames().forEachRemaining(ref->{int i=ref.lastIndexOf('/');children.computeIfAbsent(i<0?"":ref.substring(0,i),k->new ArrayList<>()).add(ref);});
            int active=-1;
            int storyRoot=MAIN.equals(story)?0:section(-1,"story_root",null,null,0,0);
            for(String ref:children.getOrDefault("",Collections.emptyList())) {
                Meta m=MAIN.equals(story)?metadata.get(ref):null;
                if(m!=null) active=m.section;
                int parent=MAIN.equals(story)?ensureSection(active):storyRoot;
                visit(ref,parent,"section",null,0,0);
            }
            if(MAIN.equals(story)) for(int i=0;i<sections.size();i++) ensureSection(i);
        }
        // 识别记录应完整对应原生节点，无法映射时中止迁移，保留原数据库。
        if(!sourcePaths.containsAll(expectedPaths)) throw new IOException("Word 识别节点缺少可回读的原生位置："+doc.path("name").asText()+" "+difference());
        for(String t:List.of("wc_style","wc_format","wc_node","wc_section","wc_paragraph","wc_table","wc_table_row","wc_cell","wc_run")) {
            PreparedStatement ps=statements.get(t);if(ps!=null)ps.executeBatch();
        }
    }
    private final Set<String> expectedPaths=new LinkedHashSet<>(),sourcePaths=new HashSet<>();
    private String difference() {var diff=new LinkedHashSet<>(expectedPaths);diff.removeAll(sourcePaths);return diff.stream().findFirst().orElse("");}
    private void index(JsonNode items,String path,int section) {
        for(int i=0;i<items.size();i++) {
            JsonNode item=items.get(i);String at=path+"/"+i;
            expectedPaths.add(at);
            if(item.hasNonNull("styleRef")) metadata.put(item.get("styleRef").asText(),new Meta(item,at,section,false));
            for(String field:List.of("rows","cells","blocks")) if(item.path(field).isArray())index(item.get(field),at+"/"+field,section);
        }
    }
    private int ensureSection(int i) throws SQLException {
        Integer known=sectionNodes.get(i);if(known!=null)return known;
        JsonNode sec=i<0?null:doc.path("sections").get(i);
        int parentIndex=sectionParents.getOrDefault(i,-2);
        int parent=parentIndex==-2?0:ensureSection(parentIndex);
        int id=section(i,i<0?"front_matter":"chapter",sec,i<0?null:"/sections/"+i,parent,i<0?0:sec.path("level").asInt(1));
        sectionNodes.put(i,id);return id;
    }
    private int section(int index,String role,JsonNode data,String path,int parent,int level) throws SQLException {
        String anchor=data==null?null:data.path("sourceAnchor").textValue();
        int id=node("section",parent,parent==0?null:"section",null,anchor,data,path);
        add("wc_section","node_id,level,role",id,level,role);return id;
    }
    private void visit(String ref,int parent,String parentKind,String fallbackAnchor,int col,int rowIndex) throws SQLException {
        JsonNode nativeNode=nodes.path(ref);String type=nativeNode.path("type").asText();
        Meta m=MAIN.equals(story)?metadata.get(ref):null;JsonNode data=m==null?null:m.data;
        String anchor=data==null?fallbackAnchor:data.path("sourceAnchor").asText(fallbackAnchor);
        if (m==null && MAIN.equals(story) && "p".equals(type)) anchor=paragraphAnchors.getOrDefault(ref,anchor);
        String name;
        switch(type) {
            case "p": name="paragraph";break;case "tbl":name="table";break;case "tr":name="row";break;
            case "tc":name="cell";break;case "r":name="run";break;default:return;
        }
        // 文本框等内容在原生树中可能挂在 run 下，其段落归入本故事独立的逻辑分组。
        if (!(parentKind.equals("section") || parentKind.equals("cell")) && (type.equals("p") || type.equals("tbl"))) {
            parent=section(-1,"story_root",null,null,0,0);parentKind="section";
        }
        int id=node(name,parent,parentKind,ref,anchor,m!=null && !m.heading?data:null,m==null?null:m.path);
        List<String> kids=children.getOrDefault(ref,Collections.emptyList());
        if(type.equals("p")) {
            String role=m!=null && m.heading?"heading":"body";
            if(!role.equals("heading") && nativeNode.path("styleId").asText().matches("(?i).*caption.*|.*题注.*"))role="caption";
            String plain;
            if(data!=null) plain=data.path(m.heading?"title":"text").asText();
            else {var value=new StringBuilder();for(String child:kids)value.append(texts.path(child).asText(""));plain=value.toString();}
            add("wc_paragraph","node_id,role,plain_text",id,role,plain);
        } else if(type.equals("r")) {
            add("wc_run","node_id,text_value",id,texts.path(ref).asText(""));
        } else if(type.equals("tbl")) {
            JsonNode grid=definitions.path(nativeNode.path("tblGrid").asText());
            int count=data==null?grid.path("children").size():data.path("columnCount").asInt(1);
            add("wc_table","node_id,grid_columns,grid_definition",id,Math.max(1,count),grid.isMissingNode()?null:WordRecognitionFormats.xml(grid));
        } else if(type.equals("tr")) {
            String flag=prop(definitions.path(nativeNode.path("trPr").asText()),"w:tblHeader","w:val");
            boolean header=data!=null?"header".equals(data.path("role").asText()):
                    child(definitions.path(nativeNode.path("trPr").asText()),"w:tblHeader")!=null && !Set.of("false","off","0").contains(Objects.toString(flag,""));
            add("wc_table_row","node_id,repeat_header",id,header?1:0);
        } else {
            int logical=data==null?col:data.path("columnIndex").asInt(col);
            add("wc_cell","node_id,recognized_text,logical_column,row_span,col_span",id,data==null?null:data.path("text").asText(),logical,
                    data==null?1:data.path("rowSpan").asInt(1),data==null?span(ref):data.path("colSpan").asInt(1));
        }
        int logical=0;
        if(type.equals("tr")) logical=integer(prop(definitions.path(nativeNode.path("trPr").asText()),"w:gridBefore","w:val"),0);
        for(int i=0;i<kids.size();i++) {
            String child=kids.get(i);String childAnchor=null;
            if(type.equals("tbl")) childAnchor=anchor;
            if(type.equals("tr")&&anchor!=null) childAnchor=anchor+"-r"+rowIndex+"c"+logical;
            if(type.equals("tc")&&anchor!=null) childAnchor=anchor+"-b"+i;
            if(type.equals("p")) childAnchor=bindings.getOrDefault(child,MissingNode.getInstance()).path("anchor").asText(anchor);
            if(!type.equals("tr") || data==null || metadata.containsKey(child))visit(child,id,name,childAnchor,logical,type.equals("tbl")?i:rowIndex);
            if(type.equals("tr"))logical+=span(child);
        }
    }
    private int span(String ref){return Math.max(1,integer(prop(definitions.path(nodes.path(ref).path("tcPr").asText()),"w:gridSpan","w:val"),1));}
    private static int integer(String text,int fallback){try{return Integer.parseInt(text);}catch(NumberFormatException e){return fallback;}}
    private int node(String type,int parent,String parentKind,String ref,String anchor,JsonNode data,String path) throws SQLException {
        String style=ref==null?null:formats.named(story,ref);String origin=style==null?null:formats.origin(story,ref);
        if(style!=null && !nativeData.path("namedStyles").has(style)){style=null;origin=null;}
        Integer direct=ref==null?null:format(formats.direct(story,ref),true);
        JsonNode override=anchor!=null && MAIN.equals(story) && (type.equals("paragraph") || type.equals("run"))
                ? doc.at("/paragraphStyles/byAnchor").get(anchor) : null;
        Integer effective=ref==null?null:format(formats.effective(story,ref,override),false);
        JsonNode pages=anchor==null || !MAIN.equals(story)?null:doc.at("/source/pagination/byAnchor").get(anchor);
        ObjectNode fields=null;
        if(data!=null && path!=null) {
            fields=((ObjectNode)data).deepCopy();
            for(String key:List.of("blocks","rows","cells"))if(fields.has(key))fields.putArray(key);
            if(fields.has("text") && (type.equals("paragraph")||type.equals("cell")))fields.putNull("text");
            sourcePaths.add(path);
        }
        boolean exact=hasExactPages(pages);
        int id=++nextNode;
        add("wc_node","node_id,node_kind,parent_id,parent_kind,story,position,source_anchor,native_ref,start_page,end_page,named_style_id,style_origin,direct_format_id,effective_format_id,recognition_path,source_fields",
            id,type,parent==0?null:parent,parentKind,story,positions.merge(parent,1,Integer::sum)-1,anchor,ref,
            exact?pages.get("startPage").intValue():null,exact?pages.get("endPage").intValue():null,style,origin,direct,effective,path,fields==null?null:fields.toString());
        return id;
    }

    static boolean hasExactPages(JsonNode range) {
        if (range==null) return false;
        var start=range.path("startPage");
        var end=range.path("endPage");
        return start.isIntegralNumber() && start.canConvertToInt() && end.isIntegralNumber()
                && end.canConvertToInt() && start.intValue()>=1 && end.intValue()>=start.intValue();
    }
    private Integer format(ObjectNode value,boolean direct) throws SQLException {
        if(value==null || (direct && value.isEmpty())) return null;
        var cache=direct?directFormats:effectiveFormats;Integer known=cache.get(value);if(known!=null)return known;
        int id=++nextFormat;cache.put(value,id);
        List<Object> params=new ArrayList<>();params.add(id);params.add(direct?"direct":"effective");
        for(String key:FORMAT_FIELDS.split(",")) {
            JsonNode v=value.get(key);params.add(v==null||v.isNull()?null:v.isNumber()?v.numberValue():v.isBoolean()?(v.booleanValue()?1:0):v.isTextual()?v.textValue():v.toString());
        }
        add("wc_format","format_id,format_kind,"+FORMAT_FIELDS,params.toArray());return id;
    }
    static JsonNode child(JsonNode n,String tag){for(JsonNode e:n.path("children"))if(tag.equals(e.path("tag").asText()))return e;return null;}
    static String prop(JsonNode n,String tag,String attr){JsonNode e=child(n,tag);return e==null?null:e.path("attributes").path(attr).textValue();}
    private void add(String table,String columns,Object... values) throws SQLException {
        PreparedStatement ps=statements.get(table);
        if(ps==null) {
            String marks=String.join(",",Collections.nCopies(values.length+1,"?"));
            ps=db.prepareStatement("INSERT INTO "+table+"(revision_id,"+columns+") VALUES("+marks+")");statements.put(table,ps);
        }
        ps.setLong(1,revision); for(int i=0;i<values.length;i++)ps.setObject(i+2,values[i]);ps.addBatch();
    }
    public void close() throws SQLException { for(PreparedStatement ps:statements.values())ps.close(); }
}
