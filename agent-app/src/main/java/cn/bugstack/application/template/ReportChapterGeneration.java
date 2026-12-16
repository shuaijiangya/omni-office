package cn.bugstack.application.template;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.StructuredAiRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 在选定章节的边界内生成待审方案。保留原章是默认策略，资料不足时在草稿中记录缺项。 */
final class ReportChapterGeneration {
    private static final ObjectMapper JSON=new ObjectMapper();

    /** 修改内存中的工作副本，调用者负责检查版本并整体提交。
     * @param model 当前租户的模型客户端，可以未配置
     * @param library 报告独占的原件快照库
     * @param source 与快照对应的完整识别记录
     * @param draft 已经过结构校验的草稿
     * @throws IllegalArgumentException 章节、样行或生成要求无效
     * @throws IllegalStateException 模型不可用或返回值未通过验证
     * @throws IOException 原件读取失败
     */
    static void generate(StructuredAiClient model,FileWordContentTemplates library,JsonNode source,ObjectNode draft) throws IOException {
        if (draft.path("prompt").asText().isBlank()) throw new IllegalArgumentException("请输入生成要求");
        if (model==null) throw new IllegalStateException("当前服务尚未配置生成模型");
        var strategies=draft.required("strategies");
        var notes=new ArrayList<String>();
        Set<String> known=new HashSet<>();
        for (JsonNode section:source.required("sections")) known.add(section.required("sourceAnchor").asText());
        strategies.fieldNames().forEachRemaining(id->{if (!known.contains(id)) throw new IllegalArgumentException("选中的章节不存在");});
        if (strategies.isEmpty()) throw new IllegalArgumentException("请选择至少一个需要生成的章节和策略");
        var generated=draft.with("generatedChanges");
        for (String key:List.of("paragraphEdits","sectionEdits")) {
            var edits=draft.with(key);
            generated.path(key).fields().forEachRemaining(e->{if(e.getValue().equals(edits.get(e.getKey()))) edits.remove(e.getKey());});
            generated.putObject(key);
        }
        boolean active=false;
        for (JsonNode section:source.required("sections")) {
            String id=section.required("sourceAnchor").asText();
            JsonNode strategy=strategies.path(id);
            String mode=strategy.path("mode").asText("original");
            if ("original".equals(mode)) continue;
            active=true;
            var facts=JSON.createObjectNode().put("共享资料",draft.path("materials").asText())
                    .put("本章资料",strategy.path("material").asText());
            if ("repeat".equals(mode)) {
                expandTables(model,section,draft,facts,notes);
                continue;
            }
            var request=JSON.createObjectNode().put("chapter",id).put("mode",mode).put("prompt",draft.required("prompt").asText());
            request.set("facts",facts);
            var proposal=library.draft(source,request);
            mergeText(draft,proposal,source.at("/format/sectionTextGroups"),notes);
            String note=proposal.path("note").asText();
            if (!note.isBlank()) notes.add(section.path("title").asText()+"："+note);
        }
        if (!active) throw new IllegalArgumentException("所有章节都选择了沿用原文，可直接保存或定版");
        draft.put("note",String.join("\n",notes));
    }

    /** 按原段落归属合并模型提案，整节和逐段两种编辑形式均保护手工修改。
     * @param draft 已清理上一轮自动修改的草稿
     * @param proposal 已验证锚点范围的模型提案
     * @param definitions 定义每个正文段组所含锚点的原件索引
     * @param notes 收集保留手工修改的位置
     */
    private static void mergeText(ObjectNode draft,ObjectNode proposal,JsonNode definitions,List<String> notes) {
        Set<String> protectedParagraphs=new HashSet<>();
        draft.path("sectionEdits").fieldNames().forEachRemaining(key->{
            for(JsonNode anchor:definitions.path(key).path("anchors")) protectedParagraphs.add(anchor.asText());
        });
        for (String key:List.of("paragraphEdits","sectionEdits")) {
            var edits=draft.with(key);
            proposal.path(key).fields().forEachRemaining(e->{
                boolean conflict=edits.has(e.getKey()) || ("paragraphEdits".equals(key) && protectedParagraphs.contains(e.getKey()));
                if ("sectionEdits".equals(key)) {
                    for(JsonNode anchor:definitions.path(e.getKey()).path("anchors"))
                        if(draft.path("paragraphEdits").has(anchor.asText())) conflict=true;
                }
                if (conflict) {
                    notes.add("已保留手工修改 "+e.getKey());
                } else {
                    draft.with("generatedChanges").with(key).set(e.getKey(),e.getValue());
                    edits.set(e.getKey(),e.getValue());
                }
            });
        }
    }

    /** 仅发送本章指定样表与给定资料。表锚、重复区间和列数始终由原件控制。
     * @param model 已配置的模型
     * @param section 已选重复策略的章节
     * @param draft 存有样表及重复区设置的草稿
     * @param facts 用户输入的共享资料与本章资料
     * @param notes 收集无法从资料获得的项目
     * @throws IllegalArgumentException 样表定位或区间错误
     * @throws IllegalStateException 模型返回格式不合法
     */
    private static void expandTables(StructuredAiClient model,JsonNode section,ObjectNode draft,JsonNode facts,List<String> notes) {
        boolean found=false;
        for (JsonNode plan:draft.path("tablePlans")) {
            for (JsonNode block:section.path("blocks")) {
                if (!"table".equals(block.path("type").asText()) ||
                        !block.required("sourceAnchor").equals(plan.path("tableAnchor"))) continue;
                found=true;
                var history=draft.with("generatedChanges").with("tables");
                String anchor=plan.required("tableAnchor").asText();
                if (plan.path("manuallyEdited").asBoolean() ||
                        (history.has(anchor) && !history.get(anchor).equals(plan.path("tables")))) {
                    notes.add("已保留手工修改的表格："+section.path("title").asText());
                    continue;
                }
                var row=plan.path("templateRow");
                if (!row.isIntegralNumber() || !block.path("rows").has(row.asInt())) throw new IllegalArgumentException("样表的重复行不存在");
                int end=plan.path("endRow").asInt(block.path("rows").size()-1);
                if (end<row.asInt() || end>=block.path("rows").size()) throw new IllegalArgumentException("样表的重复区间无效");
                var context=JSON.createObjectNode().put("section",section.path("title").asText())
                        .put("mode",plan.path("mode").asText()).put("templateRow",row.asInt()).put("endRow",end);
                context.set("facts",facts);
                var sample=context.putArray("sampleRows");
                var fixed=context.putObject("fixedCells");
                for (JsonNode original:block.path("rows")) {
                    int index=sample.size();
                    var cells=sample.addArray();
                    for (JsonNode cell:original.path("cells")) {
                        cells.add(cell.path("text").asText());
                        if (index<row.asInt() || index>end)
                            fixed.put("r"+index+"c"+cell.path("columnIndex").asInt(),cell.path("text").asText());
                    }
                }
                var columns=sample.get(row.asInt()).size();
                String instruction="仅根据资料填写当前样表。mode=rows 生成一个表，mode=tables 每个实体一个表，用标题体现模块和类。"
                        +"每一条方法或需求用一个 rows 数组，按重复样行可见列数填写字符串；没有方法时 rows 为空。"
                        +"values 仅可使用 fixedCells 中的坐标填写固定信息；未知资料留空并在 note 中列明。保留事实，不补造条目。";
                String raw=model.generateJson(new StructuredAiRequest("word_report_tables",instruction,draft.required("prompt").asText(),
                        context,tableSchema(columns),1,List.of()));
                var answer=parseTables(raw,"rows".equals(plan.path("mode").asText()),columns,fixed);
                var tables=answer.required("tables");
                if(!tables.isEmpty()) {
                    ((ObjectNode)plan).set("tables",tables);
                    history.set(anchor,tables.deepCopy());
                }
                String note=answer.required("note").asText();
                if(!note.isBlank() || tables.isEmpty()) notes.add(section.path("title").asText()+"："+(note.isBlank()?"缺少重复表所需数据":note));
            }
        }
        if (!found) throw new IllegalArgumentException("请为章节“"+section.path("title").asText()+"”选择样表和重复行");
    }

    private static ObjectNode tableSchema(int columns) {
        var schema=JSON.createObjectNode().put("type","object");
        var props=schema.putObject("properties");
        var one=props.putObject("tables").put("type","array").putObject("items").put("type","object");
        var cells=one.putObject("properties");
        cells.putObject("title").put("type","string");
        cells.putObject("values").put("type","object").putObject("additionalProperties").put("type","string");
        cells.putObject("rows").put("type","array").putObject("items").put("type","array")
                .put("minItems",columns).put("maxItems",columns).putObject("items").put("type","string");
        one.putArray("required").add("title").add("rows");
        props.putObject("note").put("type","string");
        schema.putArray("required").add("tables").add("note");
        return schema;
    }

    /** 验证模型提议的表数与列数，禁止模型修改原表的定位和宽度。
     * @param raw 模型的 JSON 响应
     * @param single 是否为仅扩展单表行的模式
     * @param columns 原样行的可见列数
     * @param fixed 重复区之外可编辑的逻辑单元格坐标及原值
     * @return 带原生单元格数据和缺项说明的表方案
     * @throws IllegalStateException JSON 或表格结构无效，原因保留在异常链
     */
    private static JsonNode parseTables(String raw,boolean single,int columns,JsonNode fixed) {
        try {
            JsonNode answer=raw==null?null:JSON.readTree(raw);
            if (answer==null || !answer.path("tables").isArray() || !answer.path("note").isTextual())
                throw new IllegalArgumentException("缺少表格或资料说明");
            ArrayNode tables=(ArrayNode)answer.path("tables");
            if (single && tables.size()>1)
                throw new IllegalArgumentException("重复行模式只能生成一个表");
            for(JsonNode table:tables) {
                if (!table.path("title").isTextual() || !table.path("rows").isArray()) throw new IllegalArgumentException("表题或数据行无效");
                if (table.has("values") && !table.get("values").isObject()) throw new IllegalArgumentException("固定格必须包含坐标和文字");
                table.path("values").fields().forEachRemaining(e->{
                    if (!fixed.has(e.getKey()) || !e.getValue().isTextual()) throw new IllegalArgumentException("固定格坐标或文字无效");
                });
                for(JsonNode line:table.get("rows")) {
                    if(!line.isArray() || line.size()!=columns) throw new IllegalArgumentException("生成行与样行列数不同");
                    for(JsonNode value:line) if(!value.isTextual()) throw new IllegalArgumentException("单元格值应为文字");
                }
            }
            return answer;
        } catch(IOException | IllegalArgumentException e) { throw new IllegalStateException("模型表格方案未通过校验，请核对资料后重试",e); }
    }
}
