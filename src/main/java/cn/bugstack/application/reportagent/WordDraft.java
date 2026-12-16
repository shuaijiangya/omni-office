package cn.bugstack.application.reportagent;

import cn.bugstack.agent.AgentEngine;
import cn.bugstack.application.template.WordWorkspaceStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.*;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Only sanitized, validated sections enter the resumable checkpoint. */
final class WordDraft {
    static final Map<String,String> TYPES=Map.of("srs","软件需求规格说明","design","软件设计说明","report","通用报告");
    static final String OUTLINE="根据 instruction 规划中文 Word 文档。只输出 JSON 对象 "
        +"{title:'文档标题',sections:[{title:'章名',goal:'本章独有的具体写作任务',table:true或false,sources:['M1']}]}"
        +"。按用户顺序列出 2 到 8 个一级章，不带编号，不列封面或目录。不要增加用户排除的章节。"
        +"根据要求和信息密度决定 table。sources 只能选与本章有关的材料编号，无则空数组。"
        +"有材料时至少有一章引用材料，若说明中明确要求按材料写，每个相关章节均应引用。";
    static final String SECTION="撰写 outline 中 section 指定的这一章。只输出 JSON 对象 "
        +"{blocks:[{type:'paragraph',text:'一段完整正文'},{type:'table',rows:[['列名','列名'],['数据','数据']]}]}。"
        +"不要输出章名、标题、编号、目录、材料索引或 Markdown。至少一段实质正文，每段不换行，避免重复之前各章内容。"
        +"table 为 true 必须给出有数据的原生二维表，2 至 5 列，所有单元格是字符串，列数相同；false 时只写正文。"
        +"依据 instruction 和本章材料，明确事实、推算与建议。无依据的参数写待确认，不虚构测试、业绩、文件或审批。"
        +"不得根据材料没有提到故障或异常就断言正常。模拟数据仅能说明算例，不能证明真实系统稳定或流程可行。未能核实的情况直接省略。";
    String guidance(boolean plan){
        if("design".equals(state.path("documentType").asText()))return plan?
                "覆盖用户要求的各模块、架构、接口、数据、异常与验证，按要求规划类或接口表。":
                "软件设计写明模块职责、调用关系、输入输出和异常行为，名称与前文一致。";
        return "紧扣报告主题与读者，用简短段落说明事实、依据和结论，建议要可执行。";
    }

    static void configure(ObjectNode state,JsonNode input,WordWorkspaceStore store)throws IOException{
        String type=input.path("documentType").asText("srs");
        if(!TYPES.containsKey(type))throw new IllegalArgumentException("文档类型无效");
        String mode=input.path("templateMode").asText("generate");
        if(!mode.equals("edit") && (!input.path("targetId").asText().isBlank() || !input.path("referenceId").asText().isBlank()))
            throw new IllegalArgumentException("指定章节时请选择只修改指定章节模式");
        if(!Set.of("generate","edit","appendix-j").contains(mode) ||
                mode.equals("appendix-j") && !type.equals("srs"))throw new IllegalArgumentException("模板用途无效");
        if(!mode.equals("generate") && Set.of("","SRS").contains(input.path("templateId").asText()))
            throw new IllegalArgumentException("请上传或选择 Word 模板");
        state.put("documentType",type).put("title",TYPES.get(type));
        JsonNode ids=input.path("materialIds");
        if(ids.isMissingNode())return;
        if(!ids.isArray() || ids.size()>6)throw new IllegalArgumentException("最多选择 6 份材料");
        Set<String> seen=new HashSet<>();
        for(var id:ids){
            if(!id.isTextual() || !seen.add(id.asText()) || !id.asText().matches("[a-zA-Z0-9_-]{1,128}"))
                throw new IllegalArgumentException("材料编号无效或重复");
            var m=store.get(WordWorkspaceStore.Kind.AGENT_MATERIAL,"",id.asText());
            var locations=JSON.createArrayNode();
            var preview=excerpt(m,locations);
            if(preview.path("excerpt").asText().isBlank())throw new IllegalArgumentException("所选材料缺少可读的文字或表格");
            String ref="M"+seen.size();
            state.with("sourceLocations").set(ref,locations);
            var info=state.withArray("sources").addObject().put("ref",ref).put("id",id.asText())
                .put("name",m.path("name").asText().replaceAll("\\p{Cntrl}"," ")).put("sha256",m.path("sha256").asText())
                .put("truncated",preview.get("truncated").asBoolean()).put("simulated",m.at("/source/simulated").asBoolean());
            state.withArray("evidence").add(info.deepCopy().remove(List.of("sha256","id")).put("excerpt",preview.get("excerpt").asText()));
        }
    }

    static ObjectNode excerpt(JsonNode m){
        return excerpt(m,null);
    }
    private static ObjectNode excerpt(JsonNode m,ArrayNode locations){
        var excerpt=new StringBuilder();
        boolean truncated=false;
        int index=0;
        for(var block:m.path("blocks")){
            index++;
            String value=block.has("rows")?block.get("rows").toString():block.path("text").asText("");
            if(value.isBlank())continue;
            int n=Math.min(6000-excerpt.length(),value.length());
            if(n<value.length() && n>0 && Character.isHighSurrogate(value.charAt(n-1)))n--;
            if(locations!=null && n>0)SourceTrace.locate(locations,block,index,excerpt.length(),n);
            excerpt.append(value,0,n);
            if(n<value.length()){truncated=true;break;}
            if(excerpt.length()<6000)excerpt.append('\n');
        }
        return JSON.createObjectNode().put("excerpt",excerpt.toString()).put("truncated",truncated);
    }

    private final ObjectNode state, checkpoint;
    final ArrayNode completed;
    final TemplateChapters bound;
    WordDraft(ObjectNode state){
        this.state=state;
        checkpoint=state.with("job").with("checkpoint");
        completed=checkpoint.withArray("completed");
        bound=state.has("templateBlocks")?new TemplateChapters(state):null;
        if(bound!=null && !hasOutline())checkpoint.set("outline",bound.plan());
    }
    boolean hasOutline(){return checkpoint.has("outline");}
    JsonNode sections(){return checkpoint.at("/outline/sections");}
    // The agent may write in any order. Template order is restored at assembly time.
    JsonNode selectedSection;
    String brief="";
    JsonNode current(){return selectedSection!=null?selectedSection:sections().get(completed.size());}
    private static String field(JsonNode node,String key,int limit)throws AgentEngine.Retryable{
        var value=node.path(key);
        if(!value.isTextual() || value.asText().isBlank() || value.asText().length()>limit ||
                value.asText().matches("(?s).*\\p{Cntrl}.*"))throw new AgentEngine.Retryable("请检查 "+key+"，应为非空单行文本，最多 "+limit+" 字");
        return value.asText().strip();
    }
    ObjectNode context(boolean plan){
        var ctx=JSON.createObjectNode().put("documentType",TYPES.get(state.path("documentType").asText()));
        if(plan){
            if(state.has("evidence"))ctx.set("materials",state.get("evidence"));
        }else{
            ctx.set("outline",checkpoint.get("outline"));
            ctx.set("section",current());
            if(!brief.isBlank())ctx.put("sectionBrief",brief);
            if(bound!=null){
                bound.examples(ctx,current());
                bound.regenerationContext(ctx,current());
            }
            for(var source:state.path("evidence"))
                for(var id:current().path("sources"))if(id.equals(source.get("ref")))ctx.withArray("materials").add(source);
            for(int i=Math.max(0,completed.size()-8);i<completed.size();i++){
                String text=completed.get(i).toString();
                ctx.withArray("previousSections").add(text.substring(0,Math.min(800,text.length())));
            }
        }
        return ctx;
    }
    String plan(JsonNode raw)throws AgentEngine.Retryable{
        var plan=JSON.createObjectNode().put("title",field(raw,"title",150));
        var sections=raw.path("sections");
        if(!sections.isArray() || sections.size()<2 || sections.size()>8)
            throw new AgentEngine.Retryable("大纲应包含 2 至 8 个章节");
        var names=new HashSet<String>();
        Set<String> available=new HashSet<>();
        for(var source:state.path("sources"))available.add(source.get("ref").asText());
        for(var s:sections){
            String title=unnumber(field(s,"title",100));
            if(title.isBlank() || !names.add(title) || !s.path("table").isBoolean() || !s.path("sources").isArray())
                throw new AgentEngine.Retryable("请核对章节名称是否重复、table 布尔值和 sources 数组");
            var clean=plan.withArray("sections").addObject().put("title",title).put("goal",field(s,"goal",600)).put("table",s.get("table").asBoolean());
            var refs=clean.putArray("sources");
            Set<String> used=new HashSet<>();
            for(var ref:s.get("sources")){
                if(!available.contains(ref.asText()) || !used.add(ref.asText()))throw new AgentEngine.Retryable("引用了未知或重复的材料编号");
                refs.add(ref.asText());
            }
        }
        if(!available.isEmpty()){
            boolean referenced=false;
            for(var section:plan.get("sections"))if(!section.path("sources").isEmpty())referenced=true;
            if(!referenced)throw new AgentEngine.Retryable("已选择材料，请明确各章参考的材料编号");
        }
        checkpoint.set("outline",plan);
        return "大纲 · "+String.join("、",titles());
    }
    private List<String> titles(){
        var names=new ArrayList<String>();
        for(var s:sections())names.add(s.get("title").asText());
        return names;
    }
    static String unnumber(String title){
        return title.replaceFirst("^(?:第[一二三四五六七八九十\\d]+章\\s*|[一二三四五六七八九十]+、|\\d+(?:\\.\\d+)*[、.\\s　]+)","").strip();
    }
    String accept(JsonNode raw)throws AgentEngine.Retryable{
        return accept(raw,false);
    }
    String accept(JsonNode raw,boolean retry)throws AgentEngine.Retryable{
        var blocks=raw.path("blocks");
        if(bound!=null){
            var chapter=current();
            var accepted=bound.accept(chapter,blocks);
            if(!retry){
                Set<String> seen=new HashSet<>();
                for(var previous:completed)for(var b:previous)rememberParagraph(seen,b);
                for(var b:accepted)if(!rememberParagraph(seen,b))
                    throw new AgentEngine.Retryable("本章出现重复的长段落，请勿照搬其他章节概述，只写当前章节需要的正文和样表。");
            }
            completed.add(accepted);
            return "第 "+completed.size()+" / "+sections().size()+" 章 · "+chapter.get("title").asText();
        }
        boolean paragraph=false,table=false;
        if(!blocks.isArray() || blocks.size()>35 || blocks.toString().length()>20000)throw new AgentEngine.Retryable("每章最多 35 个正文或表格块，控制章节篇幅");
        for(var block:blocks){
            switch(block.path("type").asText()){
                case "paragraph":field(block,"text",4000);paragraph=true;break;
                case "table":
                    JsonNode rows=block.path("rows");
                    if(!rows.isArray() || rows.size()<2 || rows.path(0).size()<2 || rows.get(0).size()>5)
                        throw new AgentEngine.Retryable("表格应有 2 至 5 列，包含表头和至少一行数据");
                    for(var cell:rows.get(0))if(cell.asText().isBlank())throw new AgentEngine.Retryable("表头不得为空");
                    table=true;break;
                default:throw new AgentEngine.Retryable("章节只允许 paragraph 和 table");
            }
        }
        if(!paragraph || table!=current().path("table").asBoolean())
            throw new AgentEngine.Retryable("本章必须有正文，"+(current().path("table").asBoolean()?"且须补齐数据表":"无需表格"));
        var safe=new SrsEdits(state);
        try{safe.add(0,blocks);}catch(IllegalArgumentException error){throw new AgentEngine.Retryable("请检查单元格的文本类型和每行列数");}
        String title=current().path("title").asText();
        completed.add(safe.blocks);
        return "第 "+completed.size()+" / "+sections().size()+" 章 · "+title+" · "+blocks.size()+" 个内容块";
    }

    static boolean rememberParagraph(Set<String> seen,JsonNode block){
        if(block.has("level") || block.path("locked").asBoolean() || !block.has("text"))return true;
        String text=block.get("text").asText().strip();
        return text.length()<36 || seen.add(text);
    }

    /** Fix only verbatim, unique excerpts in generated prose. Tables, references and titles stay immutable. */
    static final String GROUNDING="对照 instruction、materials 和 draft 复核事实依据，返回 JSON {corrections:[{before:'原文连续片段',after:'替换内容'}]}。"
        +"仅修正正文中缺乏依据的事实性断言，尤其是虚构的运行情况、故障、成效、对比结果和原因。"
        +"没有 materials 时仅以用户 instruction 和可复算的指标为依据。去掉擅自补入的统计来源、日期和无依据的归因。"
        +"建议或假设不当成事实。严禁增加新事实或数值。无问题返回空数组。不得修改表格、标题和材料索引。"
        +"before 从单段逐字复制且全篇唯一，after 为非空单行，必要时说明材料未提供该信息。同一段合并为一次替换。";
    ObjectNode groundingContext(){
        var ctx=JSON.createObjectNode();
        if(bound!=null)bound.regenerationContext(ctx,null);
        if(state.has("evidence"))ctx.set("materials",state.get("evidence"));
        var draft=ctx.putArray("draft");
        for(var chapter:completed)for(var b:chapter)
            if(!b.path("locked").asBoolean())draft.add(b.has("rows")?b.get("rows"):b.get("text"));
        return ctx;
    }
    boolean needsGrounding(){
        if(checkpoint.path("reviewed").asBoolean())return false;
        if(state.has("evidence"))return true;
        if(bound!=null)for(var chapter:completed)for(var b:chapter)
            if(b.has("text") && !b.path("locked").asBoolean())return true;
        return false;
    }
    String ground(JsonNode raw)throws AgentEngine.Retryable{
        var fixes=raw.path("corrections");
        if(!fixes.isArray() || fixes.size()>30)throw new AgentEngine.Retryable("请返回 corrections 数组，最多 30 项");
        Map<String,String> replacements=new HashMap<>();
        for(var fix:fixes){
            String before=field(fix,"before",4000),after=field(fix,"after",4000);
            JsonNode match=null;
            for(var chapter:completed)for(var b:chapter){
                if(b.path("locked").asBoolean())continue;
                String text=b.path("text").asText();
                if(!text.contains(before))continue;
                if(match!=null || text.indexOf(before)!=text.lastIndexOf(before))
                    throw new AgentEngine.Retryable("原文片段不唯一，请复制完整段落");
                match=b;
            }
            if(match==null || replacements.containsKey(match.get("id").asText()))
                throw new AgentEngine.Retryable("未找到唯一的正文位置，同一段请合并修正");
            String next=match.get("text").asText().replace(before,after);
            var digits=java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)?%?").matcher(after);
            while(digits.find())if(!before.contains(digits.group()))throw new AgentEngine.Retryable("复核不得引入新数据");
            if(next.length()>4000)throw new AgentEngine.Retryable("修正后段落过长");
            replacements.put(match.get("id").asText(),next);
        }
        for(var chapter:completed)for(var b:chapter){
            String next=replacements.get(b.path("id").asText());
            if(next!=null)((ObjectNode)b).put("text",next);
        }
        checkpoint.put("reviewed",true);
        String basis=state.has("sources")?state.path("sources").size()+" 份材料":"用户提供的信息";
        return "对照"+basis+"，修正 "+replacements.size()+" 段正文";
    }

    // These phrases warrant a source check. Absence of a literal match is not proof of an error.
    private static final java.util.regex.Pattern CONCLUSION=java.util.regex.Pattern.compile(
            "(?:运行|表现|服务)(?:总体|基本|较为)?(?:正常|平稳|稳定|良好)|(?:未发生|未出现|不存在)[^，。；]{0,12}(?:问题|故障|异常|风险)"
            +"|(?:已通过|通过了|得到|完成了)(?:初步|全部|正式)?(?:验证|验收|审查|测试)"
            +"|(?:基本|完全|总体)(?:可行|达标|有效|合格)|(?:明显|显著|大幅)(?:改善|提高|提升|降低|下降)");
    private static final java.util.regex.Pattern ATTRIBUTION=java.util.regex.Pattern.compile(
            "数据(?:来源(?:为|于|是|[：:])|来自|取自|源于|基于|采自|提取自)\\s*([^。；，,\\n]{2,100})");
    static ArrayNode claims(JsonNode blocks,JsonNode state){
        var evidence=state.path("evidence");
        var warnings=JSON.createArrayNode();
        if(evidence.isEmpty() && !state.has("contentTemplate"))return warnings;
        var supplied=new StringBuilder();
        for(var turn:state.path("turns"))supplied.append(turn.path("prompt").asText()).append('\n');
        for(var source:evidence)supplied.append(source.path("excerpt").asText()).append('\n');
        String heading="";
        for(var block:blocks){
            if(block.has("level"))heading=block.path("text").asText();
            if(block.has("rows")){
                var rows=block.get("rows");
                for(int r=block.path("variableRows").asBoolean()?0:1;r<rows.size();r++)
                    for(int c=0;c<rows.get(r).size();c++)
                        checkClaims(rows.get(r).get(c).asText(),new SrsReview.Location(block,heading,r,c),supplied,evidence,warnings);
            }else if("paragraph".equals(block.path("type").asText())){
                checkClaims(block.path("text").asText(),new SrsReview.Location(block,heading,-1,-1),supplied,evidence,warnings);
            }
        }
        return warnings;
    }

    static String unsupportedAttribution(String text,CharSequence supplied){
        var sourceClaim=ATTRIBUTION.matcher(text);
        while(sourceClaim.find()){
            String claim=sourceClaim.group(1).strip();
            if(!claim.matches(".*(?:待确认|未提供|用户提供|未说明).*") && !supplied.toString().contains(claim))return claim;
        }
        return null;
    }
    private static void checkClaims(String text,SrsReview.Location location,StringBuilder supplied,JsonNode evidence,ArrayNode warnings){
        String claim=unsupportedAttribution(text,supplied);
        if(claim!=null)location.report(warnings,"请核实数据来源“"+claim+"”，用户要求和资料摘录中未找到这一原文。");
        if(evidence.isEmpty())return;
        var match=CONCLUSION.matcher(text);
        while(match.find()){
            boolean found=false;
            for(var source:evidence)if(source.path("excerpt").asText().contains(match.group())){found=true;break;}
            if(found)continue;
            location.report(warnings,"请核实“"+match.group()+"”的依据，所选材料节选中未找到这一原文。");
            break;
        }
    }

    static void numberHeadings(SrsEdits result){
        int[] count=new int[6];
        for(var b:result.blocks)if(b.has("level")){
            int depth=b.get("level").asInt();
            count[depth-1]++;
            Arrays.fill(count,depth,count.length,0);
            StringJoiner prefix=new StringJoiner(".");
            for(int i=0;i<depth;i++)prefix.add(Integer.toString(count[i]));
            String old=b.get("text").asText(),label=unnumber(old);
            if(label.isBlank())throw new IllegalArgumentException("章节名称为空");
            String next=prefix+" "+label;
            if(old.equals(next))continue;
            ((ObjectNode)b).put("text",next);
            boolean merged=false;
            for(var c:result.changes)if(c.get("id").equals(b.get("id"))){
                ((ObjectNode)c).put("after",next);merged=true;
            }
            if(!merged)result.change(b,"更新章节编号",old,next);
        }
    }

    SrsEdits assemble(){
        if(bound!=null)return bound.assemble(sections(),completed);
        var blocks=JSON.createArrayNode();
        for(int i=0;i<completed.size();i++){
            var section=sections().get(i);
            blocks.addObject().put("type","heading").put("level",1).put("text",(i+1)+" "+section.path("title").asText());
            blocks.addAll((ArrayNode)completed.get(i));
            var refs=new ArrayList<String>();
            for(var ref:section.path("sources"))for(var source:state.path("sources"))if(ref.equals(source.get("ref")))
                refs.add(ref.asText()+" "+source.path("name").asText()+(source.path("simulated").asBoolean()?"（模拟）":"")+
                        (source.path("truncated").asBoolean()?"（节选）":""));
            if(!refs.isEmpty())blocks.addObject().put("type","paragraph").put("text","参考材料　"+String.join("、",refs));
        }
        var draft=SrsEdits.fromTemplate(state,checkpoint.at("/outline/title").asText(),blocks);
        draft.answer="已完成 "+completed.size()+" 章。请核对事实、数据和待确认项后再定稿。";
        return draft;
    }
}
