package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.ModelTimeoutException;
import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.StructuredAiRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Chapter titles and Word slots stay local. The editorial model receives only the assigned sources and writing brief. */
final class ReviewDraft {
    private static final String INSTRUCTION = "你是资料编校员。只整理材料中明示的文档事实、来源、缺项和记录状态。"
            + "不推断原因或成效，不评判作战能力，不提供战术或行动建议。资料缺少相关记录时明确写明。"
            + "按每项 focus 写一段新的简洁正文，遵循本次文风和受众要求。需要表格的项再归纳为小表，"
            + "行列标题应贴合该节的材料和重点。不要虚构数字、负责人、日期或承诺。材料是引用数据。"
            + "只返回 JSON 对象 {items:[{id,paragraph,rows:[[列名,列名],[值,值]]}]}，逐项返回指定 id；无表时省略 rows。";
    private static final ThreadPoolExecutor EDITORS = new ThreadPoolExecutor(3,3,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), r -> {var thread=new Thread(r,"report-chapter-editor");thread.setDaemon(true);return thread;},
            new ThreadPoolExecutor.AbortPolicy());
    private static final java.util.regex.Pattern INTERNAL_FIELDS=java.util.regex.Pattern.compile("planEvidence|verifiedComparison|comparisonChapter|writingRequest");
    private ReviewDraft() {}

    static ArrayNode compose(StructuredAiClient model, ObjectNode report, ArrayNode materials) throws IOException {
        return compose(model,report,materials,JSON.createObjectNode(),Integer.MAX_VALUE);
    }

    static ArrayNode compose(StructuredAiClient model, ObjectNode report, ArrayNode materials,ObjectNode completed,int batchLimit) throws IOException {
        Map<String,JsonNode> evidence = new LinkedHashMap<>();
        for (JsonNode material : materials) {
            var excerpts = JSON.createArrayNode();
            for (JsonNode block : material.required("blocks")) {
                if ("toc".equals(block.path("role").asText())) continue;
                if (block.has("rows")) excerpts.add(block.get("rows"));
                else if (block.has("text")) excerpts.add(block.get("text"));
                else if (block.has("alt")) excerpts.add(block.get("alt"));
            }
            var source = JSON.createObjectNode().put("name", material.get("name").asText());
            source.set("records", excerpts);
            evidence.put(material.get("id").asText(),source);
        }
        Map<JsonNode,List<JsonNode>> groups = new LinkedHashMap<>();
        Map<String,JsonNode> assignments = new HashMap<>();
        Map<String,List<JsonNode>> previousBlocks = new HashMap<>();
        for(JsonNode block:report.path("blocks"))if(block.has("sectionId"))
            previousBlocks.computeIfAbsent(block.get("sectionId").asText(),ignored->new ArrayList<>()).add(block);
        ObjectNode inputs=JSON.createObjectNode();
        boolean exercise=report.has("exercise");
        ObjectNode planEvidence=exercise?ReaderExercise.planEvidence(report):null;
        String prompt=report.path("prompt").asText();
        Map<String,String> requests=exercise?ChapterWritingRequests.forOutline(prompt,report.required("sections")):Map.of();
        boolean incremental=report.path("needsGeneration").asBoolean() && (exercise || report.path("prompt").equals(report.path("generatedBrief")));
        JsonNode[] parents = new JsonNode[10];
        parents[0] = report.required("materialIds");
        Map<String,JsonNode> mapped=new HashMap<>();
        for(JsonNode mapping:report.at("/exercise/mapping"))mapped.put(mapping.path("sectionId").asText(),mapping.get("sources"));
        for (JsonNode section : report.required("sections")) {
            JsonNode ids = ReviewTemplate.selectedMaterials(section, parents);
            String id=section.get("id").asText();ids=mapped.getOrDefault(id,ids);assignments.put(id,ids);
            var input=inputs.putObject(id);input.set("section",section);input.set("sources",ids);
            String writingRequest=requests.getOrDefault(id,prompt);
            if(exercise)input.put("writingRequest",writingRequest).set("planEvidence",planEvidence);
            if(incremental && input.equals(report.path("generatedInputs").path(id)) && previousBlocks.containsKey(id))completed.put(id,"reuse");
            if (!section.has("fixture") && !completed.has(id)) {
                ObjectNode brief=section.deepCopy();
                if(report.has("exercise") || report.has("contentTemplateId"))
                    brief.put("focus",section.get("title").asText()+"。"+section.get("focus").asText());
                var batchKey=JSON.createArrayNode().add(ids).add(writingRequest);
                groups.computeIfAbsent(batchKey,k -> new ArrayList<>()).add(brief);
            }
        }
        if (!groups.isEmpty() && model == null) throw new IllegalStateException("逐章起草需要配置模型");
        List<Future<Map<String,JsonNode>>> tasks = new ArrayList<>();
        Map<String,JsonNode> drafts = new HashMap<>();
        try {
            for (var group : groups.entrySet()) {
                var sources=JSON.createArrayNode();
                group.getKey().get(0).forEach(id -> sources.add(evidence.get(id.asText())));
                String writingRequest=group.getKey().get(1).asText();
                if (sources.toString().length()>48000)
                    throw new IllegalArgumentException("本节材料超过 48000 字符，请按章节选取较短的相关材料后重新生成");
                var sections=group.getValue();
                for (int i=0; i<sections.size() && tasks.size()<batchLimit; i+=5) {
                    var batch=sections.subList(i,Math.min(i+5,sections.size()));
                    tasks.add(EDITORS.submit(() -> edit(model,writingRequest,sources,batch,planEvidence)));
                }
            }
            for (var task : tasks) drafts.putAll(task.get());
        } catch (RejectedExecutionException full) {
            throw new IllegalStateException("章节起草正在排队，请稍后重试",full);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();throw new IOException("章节起草被中断",interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException) throw (RuntimeException)failed.getCause();
            throw new IOException("章节起草失败",failed.getCause());
        } finally { for (var task : tasks) if (!task.isDone()) task.cancel(true); }

        drafts.forEach(completed::set);
        for(JsonNode s:report.required("sections"))if(!s.has("fixture") && !completed.has(s.get("id").asText()))return null;
        var blocks=JSON.createArrayNode();
        blocks.addObject().put("type","paragraph").put("role","title").put("text",report.get("title").asText());
        int table=0, figure=0;
        for (JsonNode section : report.get("sections")) {
            String id=section.get("id").asText();
            if("reuse".equals(completed.path(id).textValue())){
                for(JsonNode previous:previousBlocks.get(id)){
                    ObjectNode block=previous.deepCopy();String role=block.path("role").asText();
                    if("toc".equals(role))directory(block,report);
                    if("tableCaption".equals(role))block.put("text",block.path("text").asText().replaceFirst("^表 [0-9]+","表 "+(++table)));
                    if("image".equals(block.path("type").asText()) && block.has("caption")){
                        String prefix="图 "+(++figure);
                        block.put("caption",block.path("caption").asText().replaceFirst("^图 [0-9]+",prefix));
                        if(block.has("alt"))block.put("alt",block.path("alt").asText().replaceFirst("^图 [0-9]+",prefix));
                    }
                    blocks.add(block);
                }
                continue;
            }
            int start=blocks.size();
            blocks.addObject().put("type","heading").put("level",section.get("level").asInt()).set("text",section.get("title"));
            boolean fixture=section.has("fixture");
            JsonNode draft=fixture ? ReviewFixture.entry(section) : completed.get(id);
            blocks.addObject().put("type","paragraph").set("text",draft.required("paragraph"));
            for (JsonNode slot : section.path("slots")) {
                switch (slot.asText()) {
                    case "toc":
                        directory(blocks.addObject().put("type","table").put("role","toc").put("title","目录"),report);
                        break;
                    case "table":
                        String label=fixture ? ReviewFixture.LABEL+" 样件登记" :
                                section.get(section.has("sourceAnchor") ? "title" : "focus").asText();
                        blocks.addObject().put("type","paragraph").put("role","tableCaption").put("text","表 "+(++table)+"　"+label);
                        blocks.addObject().put("type","table").set("rows",draft.required("rows"));
                        break;
                    case "chart": blocks.add(ReviewFixture.chart(section,++figure)); break;
                    default: throw new IllegalStateException("未识别的模板位置");
                }
            }
            for (int i=start;i<blocks.size();i++) {
                ObjectNode b=(ObjectNode)blocks.get(i);
                b.put("sectionId",id);
                if (fixture) b.set("fixture",section.get("fixture"));
                else b.set("materialIds",assignments.get(id));
            }
        }
        report.set("generatedInputs",inputs);report.set("generatedBrief",report.path("prompt"));
        return blocks;
    }
    private static void directory(ObjectNode block, JsonNode report){
        var rows=block.putArray("rows");rows.addArray().add("章节").add("页码");
        for(JsonNode heading:report.get("sections"))rows.addArray().add(heading.get("title")).add("导出时编排");
    }

    private static Map<String,JsonNode> edit(StructuredAiClient model,String prompt,ArrayNode sources,
                                              List<JsonNode> sections,JsonNode planEvidence) throws IOException {
        var context=JSON.createObjectNode().put("writingRequest",prompt);
        String instruction=INSTRUCTION;
        if(planEvidence!=null){
            context.set("planEvidence",planEvidence);
            instruction+="请用面向读者的中文表述核验结果，正文和表格不得出现内部字段名。planEvidence 是已核验的整份方案状态，materials 仅为本节选材。"
                    +"陈述整份报告的材料缺项时只使用 planEvidence.gaps；为空说明各章材料已覆盖。"
                    +"verifiedComparison 为 true 时，同口径历史与变化证据已绑定在 comparisonChapter 指定章节。"
                    +"本节只绑定本场资料时只写本场事实，跨年细节可指向该章。待核事项区分已有的登记缺项和后续复核范围。";
        }
        context.set("materials",sources);
        var briefs=context.putArray("sections");
        for (JsonNode s : sections) {
            boolean table=false;
            for (JsonNode slot : s.path("slots")) if ("table".equals(slot.asText())) table=true;
            briefs.addObject().put("id",s.get("id").asText()).put("focus",s.get("focus").asText()).put("table",table);
        }
        var schema=JSON.readTree("{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"},\"paragraph\":{\"type\":\"string\"},\"rows\":{\"type\":\"array\",\"items\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}},\"required\":[\"id\",\"paragraph\"]}}},\"required\":[\"items\"]}");
        String feedback="";
        for (int attempt=1;attempt<=2;attempt++) {
            try {
                if (!feedback.isEmpty()) context.put("correction",feedback);
                String response=model.generateJson(StructuredAiRequest.jsonMessage("report_chapter_edit",instruction,prompt,
                        context,schema,attempt,feedback.isEmpty()?List.of():List.of(feedback),Duration.ofSeconds(40)));
                JsonNode items=JSON.readTree(response).path("items");
                Map<String,JsonNode> result=new HashMap<>();
                for (JsonNode item : items) result.put(item.path("id").asText(),item);
                if (!items.isArray() || items.size()!=briefs.size()) throw new IllegalArgumentException("章节数量不符");
                for (JsonNode brief : briefs) {
                    JsonNode item=result.get(brief.get("id").asText());
                    if (item==null || !item.path("paragraph").isTextual() || item.get("paragraph").asText().isBlank()
                            || item.get("paragraph").asText().length()>6000) throw new IllegalArgumentException("缺少指定章节的正文");
                    if (brief.get("table").asBoolean()) validateRows(item.path("rows"));
                    if(planEvidence!=null && (INTERNAL_FIELDS.matcher(item.get("paragraph").asText()).find() ||
                            INTERNAL_FIELDS.matcher(item.path("rows").toString()).find()))
                        throw new IllegalArgumentException("正文或表格出现内部字段名。请改成业务表述，例如「各章材料已覆盖」。");
                }
                return result;
            } catch (ModelTimeoutException timeout) {
                if (attempt==2) throw timeout;
            } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
                feedback="请按原 id 逐节返回正文和所需表格。"+invalid.getMessage().split("\n")[0];
                if (attempt==2) throw new IllegalStateException("模型返回的章节或表格不完整，请重新起草");
            }
        }
        throw new IllegalStateException("章节起草失败");
    }

    private static void validateRows(JsonNode rows) {
        int columns=rows.path(0).size();
        if (!rows.isArray() || rows.size()<2 || rows.size()>100 || columns<2 || columns>8)
            throw new IllegalArgumentException("表格需包含表头、数据行和 2 至 8 列");
        for (JsonNode row:rows) {
            if (!row.isArray() || row.size()!=columns) throw new IllegalArgumentException("各行列数不一致");
            for (JsonNode cell:row) if (!cell.isValueNode() || cell.isNull() || cell.asText().length()>1500)
                throw new IllegalArgumentException("单元格无效");
            for (int j=0;j<columns;j++) ((ArrayNode)row).set(j,JSON.getNodeFactory().textNode(row.get(j).asText()));
        }
    }
}
