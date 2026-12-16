package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.StructuredAiRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static cn.bugstack.application.reportagent.SrsTableLayout.*;

/** The model writes one capability. The server owns IDs, projected columns, location and Word bindings. */
final class SrsCapabilityWriter {
    private static final String WRITE="请只起草指定新能力的中文需求。仅依据本轮输入，既有章节名称仅用于区分范围，不能将其他模块的需求搬过来。"
            +"返回 JSON 对象 {condition:'适用角色和条件',input:'输入及触发',behavior:'具体正常操作和可观察输出',exception:'异常和边界行为',"
            +"checks:[{test:'测试输入和操作',expected:'可观察的通过判据'}]}。检验给出2至4条，覆盖正常和异常。"
            +"没有详细规则时按能力名称起草可供评审的具体建议，不虚构已确定的指标、审批、数据来源或外部系统。"
            +"各字段为单行文本，不要生成编号、标题、题注、表格或编辑操作。";
    private static final Pattern IDS=Pattern.compile("(?<![a-zA-Z0-9_-])(SRS|USR|V)-(\\d{1,9})(?![a-zA-Z0-9_-])");
    private final SrsEdits draft;
    private final Map<String,ObjectNode> tables=new HashMap<>();
    private final Map<String,Integer> maximum=new HashMap<>();
    private final List<String> names=new ArrayList<>();
    private final List<String> active=new ArrayList<>();

    private SrsCapabilityWriter(SrsEdits draft){
        this.draft=draft;
        for(JsonNode node:draft.blocks){
            String role=node.path("binding").asText();
            if(role.equals("capability")){
                String value=cell(node,1,1).asText();
                String key=SrsReview.token(cell(node,1,1),"SRS");
                if(!key.isEmpty()){active.add(key);names.add(value.substring(value.indexOf(key)+key.length()).strip());}
            }else if(node.has("rows") && !role.isEmpty())tables.put(role,(ObjectNode)node);
            var matcher=IDS.matcher(node.has("rows")?node.get("rows").toString():node.path("text").asText());
            while(matcher.find())maximum.merge(matcher.group(1),Integer.parseInt(matcher.group(2)),Math::max);
        }
    }
    static void append(SrsEdits draft,int parent,String name,String prompt,StructuredAiClient model){
        new SrsCapabilityWriter(draft).write(parent,name,prompt,model);
    }
    private static String code(String prefix,int n){return String.format(Locale.ROOT,"%s-%03d",prefix,n);}
    private static boolean valid(JsonNode node,String key,int limit){
        var value=node.path(key);
        return value.isTextual() && !value.asText().isBlank() && value.asText().length()<=limit
                && value.asText().chars().noneMatch(Character::isISOControl);
    }
    private ObjectNode generate(String name,String prompt,StructuredAiClient model){
        if(model==null)return null;
        var context=JSON.createObjectNode().put("instruction",prompt).put("capability",name).put("document",draft.title);
        context.set("existingCapabilities",JSON.valueToTree(names));
        try{
            String reply=model.generateJson(StructuredAiRequest.jsonMessage("srs_edit",WRITE,prompt,context,
                    JSON.createObjectNode().put("type","object"),1,List.of(),Duration.ofSeconds(50)));
            if(reply==null || reply.length()>20000)return null;
            var data=JSON.readTree(reply);
            if(data==null || !data.isObject())return null;
            for(String key:List.of("condition","input","behavior","exception"))if(!valid(data,key,900))return null;
            var checks=data.path("checks");
            if(!checks.isArray() || checks.size()<2 || checks.size()>4)return null;
            Set<String> used=new HashSet<>();
            for(var check:checks)if(!valid(check,"test",450) || !valid(check,"expected",450)
                    || !used.add(check.get("test").asText()))return null;
            return (ObjectNode)data;
        }catch(java.io.IOException | RuntimeException unavailable){return null;}
    }
    private void write(int parent,String name,String prompt,StructuredAiClient model){
        int boundary=SrsChapterEdits.end(draft.blocks,parent),order=1;
        for(int i=parent+1;i<boundary;i++)if(draft.blocks.get(i).path("level").asInt()==3)order++;
        String slot="3.2."+order;
        int n=Math.max(maximum.getOrDefault("SRS",0),maximum.getOrDefault("USR",0))+1;
        String req=code("SRS",n),usr=code("USR",n),loc=req+"，第 "+slot+" 条";
        var q=tables.get("qualification");
        if(q==null || col(q,0)<0 || col(q,4)<0 || !tables.containsKey("forward") || !tables.containsKey("reverse")
                || col(tables.get("forward"),0)<0 || col(tables.get("forward"),2)<0
                || col(tables.get("reverse"),0)<0 || col(tables.get("reverse"),1)<0){
            draft.answer="当前模板缺少检验或双向追踪的编号列。请先恢复相应表格或编号列，工作稿未更改。";return;
        }
        var data=generate(name,prompt,model);
        if(data==null){
            data=JSON.createObjectNode().put("condition","适用角色及前置条件待确认").put("input","输入范围和触发方式待确认")
                    .put("behavior",prompt+"。具体处理规则和输出待确认。").put("exception","失败处理及边界条件待确认");
            data.putArray("checks").addObject().put("test",name+"正常场景的输入待确认").put("expected","正常输出待确认");
            data.withArray("checks").addObject().put("test",name+"异常场景的输入待确认").put("expected","异常反馈待确认");
            draft.risks.add("模型未返回可用内容，仅列出原始要求和待确认项，尚未完成正文起草");
        }else{
            data.put("condition","【建议，待确认】"+data.get("condition").asText());
            draft.risks.add("新增能力和检验为评审建议，请核对未明确的业务规则");
        }
        List<String> ids=new ArrayList<>();
        int seq=maximum.getOrDefault("V",0);
        for(var check:data.path("checks"))ids.add(code("V",++seq));
        var raw=JSON.createArrayNode();
        raw.addObject().put("type","heading").put("text",name).put("level",3);
        var rows=raw.addObject().put("type","table").putArray("rows");
        rows.addArray().add("填写项").add("需求内容");
        SrsTemplateDraft.capabilityRows(rows,req,usr,name,data,ids);
        draft.add(boundary,raw);
        var heading=(ObjectNode)draft.blocks.get(boundary);
        heading.put("slot",slot).put("number",slot);
        var table=(ObjectNode)draft.blocks.get(boundary+1);
        table.put("slot",slot).put("binding","capability").put("caption","表 0　"+name+"需求");
        ((ObjectNode)draft.changes.get(0)).put("kind","新增子章节").put("after",slot+" "+name);
        var contents=new StringJoiner("\n");
        for(var row:rows)contents.add(row.get(0).asText()+"　"+row.get(1).asText());
        ((ObjectNode)draft.changes.get(1)).put("kind","新增能力需求表").put("after",contents.toString());
        extendScope(name,req);
        appendRow("priority",req,"待确认","待确认","未提供项目分级规则");
        int i=0;
        for(var check:data.path("checks"))
            appendRow("qualification",req,"测试",check.get("test").asText(),check.get("expected").asText(),ids.get(i++)+"　输入及输出记录");
        appendRow("forward",usr,prompt,loc);
        appendRow("reverse",loc,usr,"按本轮输入分配至"+name+"，检验见第 4 章。");
        SrsChapterEdits.captions(draft);
        draft.risks.add("在 3.2 下新增 "+slot+" "+name+"（"+req+"），同步 "+ids.size()+" 条检验和双向追踪");
    }
    private void appendRow(String binding,String... fields){
        ObjectNode b=tables.get(binding);if(b==null)return;
        ArrayNode grid=b.withArray("rows"),values=JSON.createArrayNode();
        if(grid.size()>=250)throw new IllegalArgumentException("表格行数超过限制");
        for(int i=0;i<grid.get(0).size();i++){
            int c=original(b,"sourceColumns",i);
            if(c>=fields.length || fields[c].length()>1500)throw new IllegalArgumentException("新增行与当前表格不匹配");
            values.add(fields[c]);
        }
        grid.add(values);appended(b);
        var line=new StringJoiner("　");for(var value:values)line.add(value.asText());
        draft.change(b,"新增行 · "+b.path("caption").asText(),"",line.toString());
    }
    private void extendScope(String name,String req){
        String prev=String.join("、",names),next=prev.isEmpty()?name:prev+"、"+name;
        for(var node:draft.blocks){
            var b=(ObjectNode)node;
            if("3".equals(b.path("slot").asText()) && !b.has("level") && !prev.isEmpty()
                    && b.path("text").asText().startsWith("本次范围包括"+prev+"。") && !b.has("manual")){
                String old=b.get("text").asText(),value=old.replace("本次范围包括"+prev+"。","本次范围包括"+next+"。");
                b.put("text",value);draft.change(b,"更新需求范围",old,value);
            }
        }
        ObjectNode external=tables.get("external");
        if(external!=null && !prev.isEmpty() && cell(external,2,1).asText().startsWith(prev+"的输入"))
            update(external,2,1,next+cell(external,2,1).asText().substring(prev.length()));
        var mode=tables.get("mode");
        if(mode!=null && !active.isEmpty()){
            String old=cell(mode,1,2).asText(),all=String.join("、",active);
            if(old.equals(all) || old.equals(active.get(0)+" 至 "+active.get(active.size()-1)))update(mode,1,2,all+"、"+req);
        }
    }
    private void update(ObjectNode b,int r,int c,String value){
        int i=row(b,r),j=col(b,c);
        if(b.path("manual").path(i+"-"+j).asBoolean())return;
        String before=cell(b,r,c).asText();
        ((ArrayNode)b.at("/rows/"+i)).set(j,JSON.getNodeFactory().textNode(value));
        draft.change(b,"更新适用范围",before,value);
    }
}
