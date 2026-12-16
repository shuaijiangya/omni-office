package cn.bugstack.agentscope;

import cn.bugstack.application.reportagent.OfficeAgent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.tool.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.util.*;

/** 为每次写作、审查和修复分别创建 AgentScope 实例，角色之间不共享工具和消息。 */
final class OfficeReAct implements Model {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final OfficeAgent session;
    private volatile Exception failure;
    OfficeReAct(OfficeAgent session) {
        if (session == null) throw new IllegalArgumentException("缺少 Agent 会话");
        this.session = session;
    }

    void run() throws Exception {
        var kit=new Toolkit();
        session.tools().forEach((name,def)->kit.registerAgentTool(new Operation(name,def)));
        var agent=ReActAgent.builder().name("Office_"+session.role).model(this).toolkit(kit)
                .sysPrompt("使用授权工具处理当前报告任务").maxIters(session.limit+1).maxRetries(1).build();
        try { agent.call("处理已绑定的报告").block(); }
        catch(RuntimeException e){
            Throwable cause=reactor.core.Exceptions.unwrap(e);
            if(cause instanceof Exception error)throw error;
            throw e;
        }finally { if(failure!=null)throw failure; }
        if(!session.complete())throw new IllegalStateException("AgentScope 未完成报告任务");
    }

    @Override public String getModelName(){return session.modelName().isBlank()?"office-model":session.modelName();}

    @Override public Flux<ChatResponse> stream(List<Msg> messages,List<ToolSchema> tools,GenerateOptions options){
        return Mono.fromCallable(()->{
            if(failure!=null)throw failure;
            if(session.complete())return response(TextBlock.builder().text("完成").build(),"stop");
            if (messages == null || messages.stream().anyMatch(Objects::isNull) || tools == null
                    || tools.stream().anyMatch(t -> t == null || t.getName() == null || t.getParameters() == null)) {
                throw new IllegalArgumentException("缺少有效的消息或工具声明");
            }
            // SDK 注册目录和角色授权取交集，模型只能看到当前可用的工具。
            var catalog=JSON.createArrayNode();
            for(var tool:tools)if(session.tools().containsKey(tool.getName()))
                catalog.addObject().put("name",tool.getName()).put("description",tool.getDescription())
                        .set("parameters",JSON.valueToTree(tool.getParameters()));
            var history=JSON.createArrayNode();
            // 按调用标识配对参数和观察结果，同一工具可能在不同章节被多次调用。
            var calls=new HashMap<String,ToolUseBlock>();
            for(var msg:messages)for(var use:msg.getContentBlocks(ToolUseBlock.class))calls.put(use.getId(),use);
            for(var msg:messages)for(var result:msg.getContentBlocks(ToolResultBlock.class)){
                if (result == null || result.getOutput() == null) throw new IllegalStateException("工具缺少执行结果");
                for(var block:result.getOutput())if(block instanceof TextBlock text){
                    var entry=history.addObject().put("tool",result.getName()).put("result",text.getText());
                    var call=calls.get(result.getId());
                    if(call!=null)entry.set("arguments",JSON.valueToTree(call.getInput()));
                }
            }
            while(history.size()>8)history.remove(0);
            var next=session.decide(catalog,history);
            Map<String,Object> args=JSON.convertValue(next.get("arguments"),new TypeReference<>(){});
            return response(ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(next.get("tool").asText()).input(args).content(next.get("arguments").toString()).build(),"tool_calls");
        }).flux();
    }
    private ChatResponse response(ContentBlock block,String reason){
        return ChatResponse.builder().id(UUID.randomUUID().toString()).content(List.of(block)).finishReason(reason).build();
    }
    private final class Operation implements AgentTool {
        private final String name;
        private final OfficeAgent.Tool def;
        Operation(String name,OfficeAgent.Tool def){this.name=name;this.def=def;}
        @Override public String getName(){return name;}
        @Override public String getDescription(){return def.description;}
        @Override public Map<String,Object> getParameters(){return def.parameters;}
        @Override public Mono<ToolResultBlock> callAsync(ToolCallParam params){
            return Mono.fromCallable(()->{
                if(failure!=null)throw failure;
                try {
                    if (params == null) throw new IllegalArgumentException("缺少工具调用上下文");
                    // 无参工具可省略输入，有必填项的工具仍由 schema 校验并拒绝空参数。
                    var input = params.getInput() == null ? Map.of() : params.getInput();
                    String text=session.invoke(name,JSON.valueToTree(input));
                    return ToolResultBlock.text(text).withState(ToolResultState.SUCCESS);
                } catch(Exception e){failure=e;throw e;}
            });
        }
    }
}
