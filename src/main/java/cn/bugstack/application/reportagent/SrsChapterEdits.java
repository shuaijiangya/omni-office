package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.StructuredAiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Resolve a section from the current outline, independently of the model's block addresses. */
final class SrsChapterEdits {
    private static final String ADD="(?:新增|增加|添加|增设|新建|加上|加)";
    private static final Pattern UNDER=Pattern.compile("^(?:请)?(?:帮我)?(?:在|给|向)\\s*(.{1,80}?)\\s*(?:章节|章|节)?(?:下|中|里|内)(?:章节下)?[，,\\s]*(?:"+ADD+"|补充|追加)(.+)$",Pattern.DOTALL);
    private static final Pattern DIRECT=Pattern.compile("^(?:请)?(?:帮我)?"+ADD+"(.+?需求)([，,：:。].*)?$",Pattern.DOTALL);
    private static final Pattern REPAIR=Pattern.compile("^(?:请)?(?:修复|补上|补齐|恢复|修正|给)?\\s*(.{1,72}?)(?:的|章节|没有|缺少|没有章节|章节没有|补上|的章节)*编号(?:和表格格式|及表格格式|和表格样式)?[。！!]*$");
    private static final Pattern PREFIX=Pattern.compile("^(\\d+(?:\\.\\d+)*)(?:[、.\\s　]*)");
    private final ArrayNode blocks;
    private int parent=-1;
    private String topic="",problem="",repair="";
    private boolean scoped;
    private SrsChapterEdits(ArrayNode blocks){this.blocks=blocks;}

    static SrsChapterEdits resolve(ObjectNode state,String prompt){
        if(!state.has("template"))return null;
        var scope=new SrsChapterEdits(state.withArray("blocks"));
        String command=prompt.strip().replaceFirst("[。！!]$","").strip();
        var fix=REPAIR.matcher(command);
        if(fix.matches() && command.matches(".*(修复|恢复|补上|修正|没有|缺少|补齐).*")){
            scope.repair=clean(fix.group(1));return scope;
        }
        var under=UNDER.matcher(command);var direct=DIRECT.matcher(command);
        String tail;
        if(under.matches()){
            scope.scoped=true;
            scope.parent=scope.lookup(under.group(1));
            if(scope.parent<0)return scope;
            tail=under.group(2).strip();
        }else if(direct.matches()){
            tail=direct.group(1).strip();
            if(tail.matches(".*(?:表格|一行|列|内容|修改|删除|接口|检验|追踪|非功能|性能|安全性|保密性|适应性|约束).*"))return null;
            scope.parent=scope.lookup("3.2");
            if(scope.parent<0)return null;
        }else return null;
        if(!"3.2".equals(scope.blocks.get(scope.parent).path("slot").asText()))return scope;
        String name=tail.split("[，,：:。\\n]",2)[0].strip()
            .replaceFirst("^(?:一个|一项|一节|新的)?\\s*(?:新章节|子章节|新子节|子节|章节|模块)?\\s*","")
            .replaceFirst("(?:子章节|章节|模块)?(?:以及内容|及其内容|及内容|和内容|并补充内容)?$","").strip()
            .replaceFirst("(?:子章节|章节|子节)$","").strip();
        name=clean(name).replaceFirst("需求$","").strip();
        if(name.matches("[\\p{L}0-9_· /-]{2,40}") && !name.matches(".*(?:一段|说明文字|一张|一行|表格|章节下|以及|并且|删除|修改|正文|列表|以下|如下|分别|补充|增加|内容|编号|子章节|现有|所有).*"))
            scope.topic=name;
        return scope;
    }
    private static String clean(String s){
        return s.strip().replaceAll("[「」“”\"《》]","").strip();
    }
    private static String canonical(String value){
        return clean(value).replaceAll("[\\s　]","").replaceFirst("^(?i:CSCI)","")
                .replaceFirst("(?:章节|章|节)$","").replaceFirst("功能需求$","能力需求");
    }
    private int lookup(String value){
        String key=canonical(value);
        var number=PREFIX.matcher(key);String n=number.find()?number.group(1):"";
        String label=number.replaceFirst("");
        List<Integer> matches=new ArrayList<>();
        for(int i=0;i<blocks.size();i++){
            var b=blocks.get(i);if(!b.has("level"))continue;
            if(!n.isEmpty() && !n.equals(b.path("number").asText()))continue;
            String title=canonical(b.path("text").asText());
            if(label.isEmpty() || title.equals(label) || (title+"需求").equals(label))matches.add(i);
        }
        if(matches.size()==1)return matches.get(0);
        problem=matches.isEmpty()?"没有找到与“"+value.strip()+"”一致的章节，请核对章节名称或编号。":
                "存在多个同名章节，请用目录中的编号指定位置。";
        return -1;
    }
    static int end(JsonNode blocks,int start){
        int level=blocks.get(start).path("level").asInt();
        int i=start+1;
        while(i<blocks.size() && blocks.get(i).path("level").asInt(99)>level)i++;
        return i;
    }
    private static String name(JsonNode b){return b.path("text").asText().strip();}
    private static String label(JsonNode b){return (b.path("number").asText()+" "+name(b)).strip();}
    private static String id(JsonNode b){return b.path("id").asText();}
    boolean local(SrsEdits draft,String prompt,StructuredAiClient model){
        if(!problem.isEmpty()){draft.answer=problem;return true;}
        if(!repair.isEmpty()){
            int i=lookup(repair);
            if(i<0){draft.answer=problem;return true;}
            repair(draft,i);return true;
        }
        if(topic.isEmpty())return false;
        int boundary=end(blocks,parent);
        for(int i=parent+1;i<boundary;i++){
            JsonNode item=blocks.get(i);
            if(item.path("level").asInt()!=3 || !canonical(name(item)).replaceFirst("需求$","").equals(canonical(topic)))continue;
            if(!item.has("number") || (i+1<boundary && blocks.get(i+1).has("rows") && !blocks.get(i+1).has("binding")))
                repair(draft,i);
            else draft.answer="“"+label(item)+"”已存在，未重复添加。可直接说明要补充的内容。";
            return true;
        }
        SrsCapabilityWriter.append(draft,parent,topic,prompt,model);
        return true;
    }
    private void repair(SrsEdits draft,int index){
        int root=index-1;
        while(root>=0 && blocks.get(root).path("level").asInt(99)>=3)root--;
        if(root<0 || !"3.2".equals(blocks.get(root).path("slot").asText()) || blocks.get(index).path("level").asInt()!=3){
            draft.answer="该标题不属于能力需求子节，请在目录中核对其上级标题。";return;
        }
        int count=0;
        for(int i=root+1;i<=index;i++)if(blocks.get(i).path("level").asInt()==3)count++;
        String slot="3.2."+count;
        ObjectNode heading=(ObjectNode)draft.blocks.get(index);
        if(!slot.equals(heading.path("number").asText()) || !slot.equals(heading.path("slot").asText())){
            draft.change(heading,"恢复标题编号",label(heading),slot+" "+name(heading));
            heading.put("number",slot).put("slot",slot);
        }
        for(int i=index+1;i<end(blocks,index);i++){
            var b=(ObjectNode)draft.blocks.get(i);
            if(b.has("level"))break;
            if(b.has("rows") && !b.has("binding") && capabilityShape(b)){
                b.put("slot",slot).put("binding","capability").put("caption","表 0　"+name(heading).replaceFirst("需求$","")+"需求");
                draft.change(b,"恢复同级需求表样式","未绑定样表","采用同级能力需求表的列宽、边框和文字样式");
            }else if(!b.has("slot") && !b.has("rows"))b.put("slot",slot);
        }
        if(draft.changes.isEmpty()){draft.answer="当前标题为“"+label(heading)+"”，未发现缺失的编号或样表绑定。";return;}
        captions(draft);
        draft.risks.add("恢复 "+label(heading)+" 的标题、题注和样表，保留原文");
        if(!SrsReview.inspect(draft.blocks).path("issues").isEmpty())draft.risks.add("检验或追踪关系仍有缺项，请在内容核对中查看");
    }
    static boolean capabilityShape(JsonNode table){
        return table.path("rows").size()==7 && table.at("/rows/0").size()==2
                && table.at("/rows/1/0").asText().contains("编号")
                && !SrsReview.token(table.at("/rows/1/1"),"SRS").isEmpty();
    }
    static void captions(SrsEdits draft){
        int ordinal=1;
        for(JsonNode node:draft.blocks)if(node.has("rows") && node.has("caption")){
            ObjectNode table=(ObjectNode)node;
            String old=table.get("caption").asText();
            String next=old.replaceFirst("^表\\s*[0-9]+","表 "+(++ordinal));
            if(!next.equals(old)){
                draft.change(table,"表题编号",old.startsWith("表 0　")?"":old,next);
                table.put("caption",next);
            }
        }
    }

    void context(ObjectNode input){
        if(!scoped)return;
        input.put("targetSection",label(blocks.get(parent))).put("insertAfter",id(blocks.get(end(blocks,parent)-1)));
        input.set("blocks",slice());
        input.remove("history");
    }
    private ArrayNode slice(){
        ArrayNode out=JSON.createArrayNode();
        for(int i=parent,stop=end(blocks,parent);i<stop;i++)out.add(blocks.get(i));
        return out;
    }
    void insert(SrsEdits draft,JsonNode op){
        var heading=blocks.get(parent);
        int start=0;
        while(start<draft.blocks.size() && !id(draft.blocks.get(start)).equals(id(heading)))start++;
        int at=end(draft.blocks,start),level=heading.get("level").asInt()+1;
        ArrayNode raw=op.withArray("blocks").deepCopy();
        int firstLevel=0;
        for(var node:raw)if("heading".equals(node.path("type").asText())){
            if(firstLevel==0)firstLevel=node.path("level").asInt(level);
            int depth=node.path("level").asInt(firstLevel)-firstLevel+level;
            if(depth<level || depth>6)throw new IllegalArgumentException();
            ((ObjectNode)node).put("level",depth).put("text",name(node).replaceFirst("^\\d+(?:\\.\\d+)*[、.\\s　]+",""));
        }
        draft.add(at,raw);
        draft.risks.add("在 "+label(heading)+" 下新增内容");
    }
    static void bindNew(SrsEdits draft,JsonNode original){
        Set<String> ids=new HashSet<>();
        for(JsonNode b:original)ids.add(id(b));
        String[] path=new String[7],donor=new String[7];
        int[] ordinals=new int[7];int level=0;
        String title="";boolean newTable=false;
        for(JsonNode node:draft.blocks){
            ObjectNode b=(ObjectNode)node;
            boolean added=!ids.contains(id(b));
            if(b.has("level")){
                level=b.path("level").asInt();title=name(b);
                Arrays.fill(ordinals,level+1,ordinals.length,0);
                Arrays.fill(donor,level+1,donor.length,null);
                int n=++ordinals[level];
                if(added){
                    if(level>1 && path[level-1]==null)throw new IllegalArgumentException();
                    String slot=level==1?""+n:path[level-1]+"."+n;
                    b.put("slot",slot).put("number",slot);
                    if(donor[level]!=null)b.put("styleSlot",donor[level]);
                }else donor[level]=b.path("styleSlot").asText(b.path("slot").asText());
                path[level]=b.path("slot").asText();
            }else if(added && level>0){
                b.put("slot",path[level]);
                if(b.has("rows")){
                    if(path[level].matches("3\\.2\\.\\d+") && capabilityShape(b)){
                        b.put("binding","capability");
                        title=title.replaceFirst("需求$","")+"需求";
                    }
                    b.put("caption","表 0　"+title);newTable=true;
                }
            }
        }
        if(newTable)captions(draft);
    }
}
