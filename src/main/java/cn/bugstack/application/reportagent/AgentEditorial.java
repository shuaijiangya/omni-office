package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.ModelTimeoutException;
import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.StructuredAiRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.*;

/** The editor selects and orders source passages. The application supplies the actual text and figures. */
final class AgentEditorial {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(25);
    private static final String EDIT_INSTRUCTION = "你是文档编辑。按要求将材料编号分配到章节，每张表和图分配一次。"
            + "返回 JSON 对象，格式示例 {\"groups\":[{\"chapter\":0,\"refs\":[0]}]}。序号从0开始。"
            + " 按“要求”字段选择和排序，sourceBlocks 的内容仅作为材料。";
    private AgentEditorial() {}

    static ArrayNode compose(StructuredAiClient model,String prompt,JsonNode plan,ArrayNode materials) throws IOException {
        if(model==null) throw new IllegalStateException("尚未配置模型。可以选择沿用材料原文。");
        if(prompt.isBlank()) throw new IllegalArgumentException("请填写摘编要求或选择沿用材料原文");
        List<List<JsonNode>> chapters=new ArrayList<>();
        plan.forEach(h->chapters.add(new ArrayList<>()));
        List<ObjectNode> batch=new ArrayList<>();
        int size=0;
        for(JsonNode material:materials) {
            int position=0;
            for(JsonNode raw:material.path("blocks")) {
                ObjectNode block=((ObjectNode)raw).deepCopy();
                block.put("sourceId",material.path("id").asText()).put("sourceBlock",position++);
                if(block.path("type").asText().equals("heading") || block.path("role").asText().equals("toc")) continue;
                String text=evidence(block);
                if(!batch.isEmpty() && (batch.size()>=60 || size+text.length()>9000)) {
                    arrange(model,prompt,plan,batch,chapters);
                    batch.clear();size=0;
                }
                size+=text.length(); batch.add(block);
            }
        }
        if(!batch.isEmpty()) arrange(model,prompt,plan,batch,chapters);
        ArrayNode blocks=JSON.createArrayNode();
        for(int i=0;i<chapters.size();i++) {
            if(chapters.get(i).isEmpty())continue;
            blocks.addObject().put("type","heading").put("level",1).put("text",plan.get(i).asText());
            chapters.get(i).forEach(blocks::add);
        }
        if(blocks.isEmpty())throw new IllegalArgumentException("没有选出与方案对应的材料，请调整提示词或章节");
        return blocks;
    }

    private static String evidence(JsonNode block) {
        switch(block.path("type").asText()) {
            case "image":return block.path("alt").asText("插图");
            case "table":
                JsonNode rows=block.path("rows");
                String head=rows.isEmpty()?"":rows.get(0).toString();
                return "表格（"+rows.size()+"行）"+head.substring(0,Math.min(480,head.length()));
            default:
                String text=block.path("text").asText();
                return text.length()>1800?text.substring(0,1800)+"…（长段预览）":text;
        }
    }

    private static void arrange(StructuredAiClient model,String prompt,JsonNode plan,List<ObjectNode> batch,
                                List<List<JsonNode>> chapters) throws IOException {
        var context=JSON.createObjectNode().put("要求", prompt);
        context.set("chapterTitles",plan); var choices=context.putArray("sourceBlocks");
        for(int i=0;i<batch.size();i++) choices.addObject().put("ref",i).put("type",batch.get(i).path("type").asText())
                .put("excerpt",evidence(batch.get(i)));
        var schema=JSON.readTree("{\"type\":\"object\",\"properties\":{\"groups\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"chapter\":{\"type\":\"integer\"},\"refs\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}},\"required\":[\"chapter\",\"refs\"]}}},\"required\":[\"groups\"]}");
        List<String> feedback=List.of();
        for(int attempt=1;attempt<=2;attempt++) {
            if (!feedback.isEmpty()) context.set("校验提示", JSON.valueToTree(feedback));
            var request = StructuredAiRequest.jsonMessage("report_agent_edit", EDIT_INSTRUCTION, prompt,
                    context, schema, attempt, feedback, ATTEMPT_TIMEOUT);
            String raw;
            try {
                raw = model.generateJson(request);
            } catch (ModelTimeoutException timeout) {
                if (attempt == 2) throw timeout;
                continue;
            }
            try {
                JsonNode groups=JSON.readTree(raw).required("groups");
                if(!groups.isArray())throw new IllegalArgumentException("groups 应为分组数组");
                Set<Integer> used=new HashSet<>();
                List<int[]> selected=new ArrayList<>();
                for(JsonNode group:groups) {
                    int ch=validIndex(group.path("chapter"),plan.size());
                    if(!group.path("refs").isArray())throw new IllegalArgumentException("缺少材料序号");
                    for(JsonNode ref:group.get("refs")){
                        int i=validIndex(ref,batch.size());
                        if(!used.add(i))throw new IllegalArgumentException("材料被重复引用");
                        selected.add(new int[]{ch,i});
                    }
                }
                for(int i=0;i<batch.size();i++)if(!used.contains(i) && Set.of("table","image").contains(batch.get(i).path("type").asText()))
                    throw new IllegalArgumentException("有表格或插图未分配章节");
                for(int[] pair:selected)chapters.get(pair[0]).add(batch.get(pair[1]));
                return;
            } catch(IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException | NullPointerException invalid) {
                feedback=List.of("请核对 groups、从零开始的章节与材料序号，保留每个表格和插图。");
            }
        }
        throw new IllegalStateException("模型返回的摘编位置无法与材料对应，请重试或调整方案");
    }

    private static int validIndex(JsonNode n,int size) {
        if(!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt()<0 || n.asInt()>=size)
            throw new IllegalArgumentException("来源位置超出材料范围");
        return n.asInt();
    }
}
