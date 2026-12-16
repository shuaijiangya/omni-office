package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDeliveryCheck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.*;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Read-only checks for one immutable version or one revision of the working draft. */
final class ExportQuality {
    private final ObjectNode result=JSON.createObjectNode().put("status","ready");
    private ExportQuality(String label){result.put("version",label);}
    private void add(String key,String name,String status,String detail){
        result.withArray("checks").addObject().put("key",key).put("name",name).put("status",status).put("detail",detail);
        if("blocked".equals(status) || "review".equals(status) && !"blocked".equals(result.path("status").asText()))
            result.put("status",status);
    }
    private AgentRoutes.Result response(){return new AgentRoutes.Result(200,result,null);}
    static AgentRoutes.Result blocked(String label,String message){
        var q=new ExportQuality(label);
        q.add("document","Word 文件","blocked",message);
        return q.response();
    }

    static AgentRoutes.Result inspect(ObjectNode state,ObjectNode doc,JsonNode baseline,byte[] bytes,String label,boolean working)throws IOException{
        var q=new ExportQuality(label);
        var blocks=doc.required("blocks");
        boolean nativeDraft=doc.has("contentTemplate");
        boolean original=nativeDraft && !working && !doc.has("verification");
        JsonNode layout;
        try{
            if(nativeDraft && working)layout=doc.required("verification");
            else if(nativeDraft && !original)layout=WordDeliveryCheck.inspect(bytes,blocks,state.required("templateBlocks"));
            else layout=WordDeliveryCheck.paginate(bytes);
        }catch(WordDeliveryCheck.Rejected e){return blocked(label,e.getMessage());}
        q.result.put("sha256",SrsAuthoring.digest(bytes)).put("working",working).put("pages",layout.path("pages").asInt());
        String style=doc.at("/contentTemplate/profile").asText("原稿样式");
        String checked=original?"原稿摘要与存档一致":nativeDraft?"已回读核对正文和表格":"已回读 Word 文件";
        q.add("document","文件与模板","pass",checked+" · "+style);
        var notes=layout.path("warnings");
        int splits=layout.path("splitTables").asInt();
        q.add("layout","分页与表格",notes.isEmpty() && splits==0?"pass":"review",
                layout.path("pages").asInt()+" 页，"+splits+" 张跨页表"+(notes.isEmpty()?"":"。"+notes.get(0).asText()));
        if(notes.isArray())q.result.set("warnings",notes);
        int placeholders=0,duplicates=0;
        var seen=new HashSet<String>();
        for(var b:blocks){
            if(WordDeliveryCheck.placeholder(b.toString()))placeholders++;
            if(!WordDraft.rememberParagraph(seen,b))duplicates++;
        }
        String required="";
        try{SrsEdits.checkPublication(blocks);}catch(IllegalArgumentException missing){required=missing.getMessage();}
        var review=SrsReview.inspect(blocks);
        int pending=review.path("pending").size();
        q.add("required","必填项与占位符",required.isEmpty() && placeholders+pending==0?"pass":"review",
                pending+" 处待确认，"+placeholders+" 个内容块含占位符。"+required);
        int business=review.path("business").size(),issues=review.path("issues").size();
        q.add("business","编号与业务规则",business+issues+duplicates==0?"pass":"review",
                issues+" 项编号或追踪问题，"+business+" 项业务提示，"+duplicates+" 处重复长段落。");
        q.requirements(doc,baseline);
        var trace=SourceTrace.inspect(state,doc);
        int links=trace.get("links").size(),files=trace.get("sources").size();
        int claims=working?WordDraft.claims(blocks,state).size():doc.path("claims").size();
        int truncated=0,simulated=0;
        Set<String> referenced=new HashSet<>();
        for(var link:trace.get("links"))referenced.add(link.get("source").asText());
        for(var file:trace.get("sources")){
            if(file.path("truncated").asBoolean())truncated++;
            if(file.path("simulated").asBoolean())simulated++;
        }
        q.result.put("linkCount",links);
        String source=files==0?"未使用资料，需对照用户要求和原稿。":files+" 份资料，"+links+" 处原文可定位，"+(files-referenced.size())+" 份未定位。";
        if(truncated>0)source+=truncated+" 份仅用节选。";
        if(simulated>0)source+=simulated+" 份为模拟数据。";
        if(claims>0)source+=claims+" 项来源或结论待核实。";
        q.add("sources","资料与结论",claims+truncated+simulated>0 || referenced.size()<files?"review":files==0?"info":"pass",source);
        return q.response();
    }

    private void requirements(JsonNode doc,JsonNode baseline){
        var items=baseline.at("/verification/coverage");
        if(items.isEmpty()){
            add("requirements","需求与引文","info","该稿没有逐项引文记录，请对照原始要求检查。");
            return;
        }
        Map<String,JsonNode> old=index(baseline),current=index(doc);
        int gaps=0,changed=0;
        for(var item:items){
            if(item.has("gap")){gaps++;continue;}
            Iterable<JsonNode> refs=item.has("evidence")?item.get("evidence"):List.of(item);
            for(var ref:refs){
                var before=value(old,ref);
                var after=value(current,ref);
                if(!before.isTextual() || !after.equals(before) || ref.path("quote").asText().isBlank()
                        || !after.asText().contains(ref.get("quote").asText())){changed++;break;}
            }
        }
        result.put("gaps",gaps).put("changed",changed);
        add("requirements","需求与引文",gaps+changed>0?"review":"pass",
                "初稿 "+items.size()+" 项要求，"+gaps+" 项初稿缺口，"+changed+" 项引文变化。未重新判断业务含义。");
    }
    private static Map<String,JsonNode> index(JsonNode doc){
        Map<String,JsonNode> positions=new HashMap<>();
        for(var b:doc.path("blocks"))positions.put(b.path("id").asText(),b);
        return positions;
    }
    private static JsonNode value(Map<String,JsonNode> map,JsonNode ref){
        var b=map.get(ref.path("id").asText());
        if(b==null)return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        return ref.has("row")?b.path("rows").path(ref.path("row").asInt()).path(ref.path("column").asInt()):b.path("text");
    }
}
