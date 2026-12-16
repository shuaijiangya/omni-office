package cn.bugstack.application.reportagent;

import cn.bugstack.agent.AgentEngine;
import cn.bugstack.application.word.WordStyleSnapshot;
import cn.bugstack.application.template.importer.NativeTemplateDraft;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.*;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/**
 * 在 Agent 项目内组织计划、写作、独立审查和修复。
 * 模型选择工具和参数，宿主约束工具可见范围和归档条件，文档库只接收排版输入。
 */
final class ReportMission {
    static final class Stopped extends IOException { Stopped(String message){super(message);} }
    interface Renderer { ObjectNode inspect(JsonNode blocks)throws IOException; }
    interface Attempt { String run()throws Exception; }
    private static final String AUTHOR="你是报告主编。自主选择工具与章节顺序。根据 instruction 拟定简短可执行计划。"
            +"章节编号 section 使用任务清单中的整数。按需查询模板、材料和原文。只做 required 中尚未完成的工作。"
            +"撰写工具会调用专用模型，brief 只分配本节任务和约束，禁止补造事实。"
            +"全部完成后调用 apply_style_template，再调用 export_docx 提交候选稿给独立审查。";
    final WordReportAgent writer;
    final ObjectNode state,turn;
    final AgentEngine.Budget budget;
    final WordAgentRuntime runtime=WordAgentRuntime.load();
    final SrsAuthoring.Execution execution;
    private final Renderer renderer;
    private final ArrayNode order;
    private final boolean edit;
    private boolean styled;
    ObjectNode layout;
    private final Map<Integer,Integer> written=new HashMap<>();
    private final Map<String,Integer> failures=new HashMap<>();

    ReportMission(WordReportAgent writer,SrsAuthoring.Execution execution,Renderer renderer){
        if (writer == null || execution == null || renderer == null || writer.state == null
                || !writer.state.path("turns").isArray() || writer.state.path("turns").isEmpty()
                || !writer.state.path("turns").path(writer.state.path("turns").size() - 1).isObject()) {
            throw new IllegalArgumentException("缺少写作任务、执行上下文、渲染器或当前对话");
        }
        this.writer=writer;this.execution=execution;this.renderer=renderer;
        state=writer.state;
        turn=(ObjectNode)state.withArray("turns").get(state.path("turns").size()-1);
        budget=AgentEngine.Budget.forTurn(()->execution.cancelled,Duration.ofMinutes(30));
        var checkpoint=state.with("job").with("checkpoint");
        order=checkpoint.withArray("writeOrder");
        edit=!writer.first && !writer.regenerating;
    }

    /**
     * 将任务保存的模板引用转换成文档库的不可变输入。
     * @param info 任务选择的内容模板及样式信息
     * @return 已核验的排版快照
     * @throws Stopped 样式模板缺失、被替换或含无效规则
     */
    static WordStyleSnapshot checkStyles(JsonNode info) throws Stopped {
        try {
            if (info == null || !info.path("styleTemplateId").isTextual()) {
                throw new IllegalArgumentException("样式模板标识缺失");
            }
            return new WordStyleSnapshot(info.path("styleTemplateId").asText(), info.path("typography"),
                    info.path("styleSha256").asText(""));
        } catch (IllegalArgumentException ex) {
            var error = new Stopped("样式模板缺失或快照不一致，已停止导出。请重新选择两种模板。");
            error.initCause(ex);
            throw error;
        }
    }

    /** 执行当前轮任务。仅在候选文件通过回读和独立审查后记录允许归档的正文摘要。 */
    void run()throws Exception{
        checkStyles(state.required("contentTemplate"));
        if(writer.bounded(budget)==null)throw new Stopped("请先配置生成模型。");
        turn.put("runtime",runtime.name()).put("orchestration","ReAct");
        writer.inspect(budget);
        if(edit){
            retry(()->writer.route(budget));
            if(writer.result!=null)return;
            if(writer.intent.query){writer.edit(budget);writer.check(budget);return;}
        }else{
            if(order.size()!=writer.draft.completed.size())throw new Stopped("章节检查点不一致，请重新生成。");
            for(int i=0;i<order.size();i++)written.put(order.get(i).asInt(),i);
        }
        OfficeAgent author=session("author",AUTHOR+(edit?"这是局部编辑，仅调用一次 edit_section 或 delete_content。该工具自动读取原始指令，无需传入文字或章节参数。":""),this::authorState,edit?12:Math.max(14,writer.draft.sections().size()*4+10));
        registerReaders(author);
        if(edit){
            boolean deleting=writer.prompt.matches("(?s).*(删除|移除|删掉|去掉|清除|只保留).*");
            tool(author,deleting?"delete_content":"edit_section",deleting?"按用户原话在授权范围内执行删改":"执行用户指定的原始修改指令，包括追加段落。范围和文字由服务端读取，请勿添加额外参数",
                    Map.of(),args->{
                if(writer.result!=null)throw new AgentEngine.Retryable("已完成编辑，请提交样式和导出。");
                writer.edit(budget);
                if(writer.result.changes.isEmpty())author.finish();
                return "修改 "+writer.result.changes.size()+" 处";
            });
        }else{
            var args=Map.of("section","integer","brief","string");
            tool(author,"write_section","委派撰写一节。section 为清单序号，brief 为本章要求。适用于正文及混合章节",args,this::write);
            tool(author,"fill_table","按样表填写本节所有表格。section 为清单序号，brief 列出待填信息",args,input->{
                if(section(input).path("sampleTables").asInt()==0)throw new AgentEngine.Retryable("本节没有样表，请调用 write_section");
                return write(input);
            });
        }
        tool(author,"apply_style_template","全部章节完成后应用已绑定的样式并渲染候选稿",Map.of(),input->{
            prepare();
            checkStyles(state.required("contentTemplate"));
            layout=inspectCandidate();
            styled=true;
            return "已应用 "+state.at("/contentTemplate/profile").asText()+"，回读 "+layout.get("pages")+" 页";
        });
        exportTool(author,()->styled);
        runAgent(author);
        if(writer.result==null)throw new Stopped("主编未提交候选稿。");
        if(writer.result.changes.isEmpty())return;
        // 独立审查可能修改正文，溯源与归档摘要必须基于最后一次复核通过的版本。
        new IndependentReview(this).inspectAndRepair();
        writer.check(budget);

        if(state.has("evidence"))retry(()->writer.trace(budget));
        if(!writer.first){
            writer.result.changes.removeAll();
            writer.result.changes.addAll(SrsAuthoring.diff(state.path("blocks"),writer.result.blocks));
        }
        turn.put("verifiedCandidate",SrsAuthoring.digest(JSON.writeValueAsBytes(writer.result.blocks)));
    }

    private ObjectNode inspectCandidate() throws IOException {
        if (writer.result == null || writer.result.blocks == null) throw new Stopped("尚无可校验的候选稿");
        var receipt = renderer.inspect(writer.result.blocks);
        if (receipt == null || receipt.path("pages").asInt() < 1) throw new Stopped("未收到有效的文件回读结果");
        return receipt;
    }

    void checkCoverage()throws Exception{
        if(writer.first)retry(()->writer.coverage(budget));
    }
    OfficeAgent session(String role,String system,java.util.function.Supplier<ObjectNode> context,int limit){
        String instruction=writer.prompt;
        if(role.equals("repair"))instruction="以审查意见和资料为准修正当前稿。未标记位置保持原样。";
        if(role.equals("reviewer") && edit && turn.at("/independentReview/repairs").asInt()>0)
            instruction="独立复审授权范围内的当前修改，逐项对照资料与上轮修复建议。";
        return new OfficeAgent(role,system,instruction,writer.bounded(budget),()->{
            var ctx=context.get();
            ctx.set("allowedSections",JSON.valueToTree(sectionNumbers()));
            return ctx;
        },()->execution.cancelled,limit);
    }
    void runAgent(OfficeAgent agent)throws Exception{
        try {runtime.act(agent);}
        finally {
            var item=turn.withArray("agents").addObject().put("role",agent.role).put("completed",agent.complete());
            item.set("plan",agent.plan());
            execution.agents=turn.withArray("agents").deepCopy();
        }
        budget.remaining();
    }
    private void retry(Attempt operation)throws Exception{
        try{operation.run();}
        catch(AgentEngine.Retryable rejected){
            writer.feedback=rejected.getMessage();
            try{operation.run();}
            catch(AgentEngine.Retryable invalid){throw new WordReportAgent.InvalidResponse(invalid.getMessage());}
            finally{writer.feedback="";}
        }
    }
    void tool(OfficeAgent session,String name,String description,Map<String,String> fields,OfficeAgent.Action action){
        var unread=new HashSet<>(sectionNumbers());
        session.tool(name,description,fields,args->{
            budget.remaining();
            long start=System.nanoTime();
            var steps=execution.steps.deepCopy();
            var item=steps.addObject().put("agent",session.role).put("tool",name).put("phase","STARTED");
            if(args.has("section"))item.set("section",args.get("section"));
            execution.steps=steps;
            String answer;
            var record=item.deepCopy();
            try{
                answer=action.invoke(args);
                budget.remaining();
                if(name.startsWith("read_")){
                    unread.remove(args.path("section").asInt());
                    if(unread.isEmpty())session.retire(name);
                }else if(name.equals("write_section") || name.equals("fill_table")){
                    if(written.size()==writer.draft.sections().size()){
                        session.retire("write_section");session.retire("fill_table");
                    }
                }else if(!name.equals("repair_text") && !name.equals("search_material"))session.retire(name);
                record.put("phase","SUCCEEDED").put("summary",answer.startsWith("{") || answer.startsWith("[")?description:answer);
            }catch(AgentEngine.Retryable e){
                answer=e.getMessage();
                record.put("phase","REJECTED").put("summary",answer);
                String key=session.role+"/"+name+"/"+args.path("section").asText();
                if(failures.merge(key,1,Integer::sum)>2)throw new Stopped("工具多次校验失败。"+answer);
            }finally{
                if("STARTED".equals(record.path("phase").asText()))record.put("phase","FAILED");
                record.put("elapsedMillis",(System.nanoTime()-start)/1_000_000L);
                var completed=steps.deepCopy();completed.set(completed.size()-1,record);execution.steps=completed;
            }
            return answer;
        });
    }

    private ObjectNode authorState(){
        var ctx=JSON.createObjectNode().put("mode",edit?"edit":writer.regenerating?"regenerate":"generate");
        ctx.put("style",state.at("/contentTemplate/profile").asText());
        var required=ctx.putArray("required");
        if(edit){
            ctx.put("scope",writer.intent.description).put("editReady",writer.result!=null);
            if(writer.result==null)required.add(writer.prompt.matches("(?s).*(删除|移除|删掉|去掉|清除|只保留).*")?"delete_content":"edit_section");
        }else{
            var directory=ctx.putArray("sections");
            for(var s:writer.draft.sections()){
                int n=s.get("index").asInt()+1;
                directory.addObject().put("section",n).put("title",s.get("title").asText()).put("completed",written.containsKey(n));
                if(!written.containsKey(n))required.addObject().put("section",n).put("title",s.get("goal").asText())
                        .put("sampleTables",s.get("sampleTables").asInt());
            }
        }
        ctx.put("styleApplied",styled);
        if(required.isEmpty())required.add(styled?"export_docx":"apply_style_template");
        ctx.set("materials",state.path("sources"));
        return ctx;
    }
    private JsonNode section(JsonNode args)throws AgentEngine.Retryable{
        int n=args.path("section").asInt();
        for(var section:writer.draft.sections())if(section.get("index").asInt()+1==n)return section;
        throw new AgentEngine.Retryable("超出授权范围，请使用 sections 中的 section。允许的序号为 "+sectionNumbers());
    }
    private List<Integer> sectionNumbers(){
        List<Integer> ids=new ArrayList<>();
        if(edit)ids.add(1);
        else for(var section:writer.draft.sections())ids.add(section.get("index").asInt()+1);
        return ids;
    }
    private String write(JsonNode args)throws Exception{
        int n=args.get("section").asInt();
        var draft=writer.draft;
        draft.selectedSection=section(args);
        if(written.containsKey(n))throw new AgentEngine.Retryable("本节已生成，请选择未完成任务");
        String brief=args.path("brief").asText();
        if(brief.isBlank() || brief.length()>1200)throw new AgentEngine.Retryable("请提供简短的章节任务说明");
        draft.brief=brief;
        order.add(n);
        try{
            retry(()->writer.section(budget));
            written.put(n,order.size()-1);
            return "已写入第 "+n+" 节 "+draft.selectedSection.get("title").asText();
        }catch(Exception failure){order.remove(order.size()-1);throw failure;}
    }
    private void prepare()throws Exception{
        if(writer.result!=null)return;
        if(edit || written.size()!=writer.draft.sections().size())
            throw new AgentEngine.Retryable("尚有未完成的章节或编辑任务");
        var sorted=JSON.createArrayNode();
        for(int id:sectionNumbers())sorted.add(writer.draft.completed.get(written.get(id)));
        writer.result=writer.draft.bound.assemble(writer.draft.sections(),sorted);
    }
    void exportTool(OfficeAgent agent,java.util.function.BooleanSupplier ready){
        tool(agent,"export_docx","提交双模板 Word 候选稿，回读正文、表格和分页。不会覆盖原稿",Map.of(),args->{
            if(!ready.getAsBoolean())throw new AgentEngine.Retryable(styled?"仍有未修复的位置":"请完成全部内容并应用样式模板");
            validate();
            if(layout==null)layout=inspectCandidate();
            agent.finish();
            return "已回读 "+layout.path("pages").asInt()+" 页，"+layout.path("tables").asInt()+" 张表";
        });
    }
    private String validate()throws Exception{
        prepare();
        NativeTemplateDraft.validate(state.required("templateBlocks"),writer.result.blocks);
        if(edit)writer.intent.verify(writer.result);
        return writer.check(budget);
    }
    void registerReaders(OfficeAgent agent){
        tool(agent,"inspect_template","读取已绑定模板与可用样式",Map.of(),args->{
            var out=JSON.createObjectNode().put("content",state.path("title").asText());
            out.set("styles",state.at("/contentTemplate/typography"));return out.toString();
        });
        tool(agent,"search_material","按原文片段查找已冻结的参考资料",Map.of("query","string"),args->{
            var found=JSON.createArrayNode();
            for(var m:state.path("evidence")){
                String text=m.path("excerpt").asText();
                int i=text.indexOf(args.get("query").asText());
                if(i>=0)found.addObject().put("source",m.path("ref").asText()).put("excerpt",text.substring(Math.max(0,i-120),Math.min(text.length(),i+460)));
            }
            return found.toString();
        });
        tool(agent,"read_section","读取当前任务的一节内容或原样例",Map.of("section","integer"),args->read(args,false));
        tool(agent,"read_table","读取一节内的原表、列名和样例行",Map.of("section","integer"),args->read(args,true));
        tool(agent,"compare_versions","对照原稿查看变更数量",Map.of(),args->{
            prepare();return "与原稿相比变化 "+SrsAuthoring.diff(state.path("blocks"),writer.result.blocks).size()+" 处";
        });
        tool(agent,"validate_document","检查模板结构、内容位置和修改范围",Map.of(),args->validate());
        tool(agent,"render_preview","在内存中渲染分页预览并返回分页风险",Map.of(),args->{
            validate();
            return inspectCandidate().toString();
        });
    }
    private String read(JsonNode args,boolean table)throws Exception{
        int n=args.path("section").asInt();
        var list=JSON.createArrayNode();
        if(edit){
            if(n!=1)throw new AgentEngine.Retryable("编辑模式的授权范围为 section 1");
            var scoped=writer.intent.scoped;
            if(scoped==null)throw new AgentEngine.Retryable("编辑范围未确定");
            for(var b:scoped.path("scopeBlocks"))if(!table || b.has("rows"))list.add(b);
        }else{
            var ctx=JSON.createObjectNode();
            writer.draft.bound.examples(ctx,section(args));
            var blocks=written.containsKey(n)?writer.draft.completed.get(written.get(n)):ctx.path("examples");
            for(var b:blocks)if(!table || b.has("rows"))list.add(b);
        }
        if(list.toString().length()>30000)throw new AgentEngine.Retryable("本节过长，请直接使用章节工具处理");
        return list.toString();
    }
}
