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

/** Each writer, reviewer and repair turn owns a fresh ReAct agent, model adapter and isolated toolkit. */
final class OfficeReAct implements Model {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final OfficeAgent session;
    private volatile Exception failure;
    OfficeReAct(OfficeAgent session){this.session=session;}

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
            var catalog=JSON.createArrayNode();
            for(var tool:tools)if(session.tools().containsKey(tool.getName()))
                catalog.addObject().put("name",tool.getName()).put("description",tool.getDescription())
                        .set("parameters",JSON.valueToTree(tool.getParameters()));
            var history=JSON.createArrayNode();
            var calls=new HashMap<String,ToolUseBlock>();
            for(var msg:messages)for(var use:msg.getContentBlocks(ToolUseBlock.class))calls.put(use.getId(),use);
            for(var msg:messages)for(var result:msg.getContentBlocks(ToolResultBlock.class)){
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
                    String text=session.invoke(name,JSON.valueToTree(params.getInput()));
                    return ToolResultBlock.text(text).withState(ToolResultState.SUCCESS);
                } catch(Exception e){failure=e;throw e;}
            });
        }
    }
}
