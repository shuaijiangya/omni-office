package cn.bugstack.agentscope;

import cn.bugstack.application.reportagent.WordAgentRuntime;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.*;
import io.agentscope.core.tool.*;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

/** 负责把工作流或独立的角色会话交给 AgentScope 运行。 */
public final class AuthoringRuntime implements WordAgentRuntime {
    /** 供 ServiceLoader 装配 AgentScope 执行器。 */
    public AuthoringRuntime() {}

    @Override public void act(cn.bugstack.application.reportagent.OfficeAgent session) throws Exception {
        new OfficeReAct(session).run();
    }

    @Override public String name(){return "AgentScope";}

    @Override public void run(Workflow workflow) throws Exception {
        if (workflow == null) throw new IllegalArgumentException("缺少工作流");
        try {
            new AuthoringAgent(workflow).call("执行当前文档任务").block();
        } catch (RuntimeException error) {
            // Preserve checked exceptions, especially AgentEngine.Retryable and delivery failures.
            if (Exceptions.unwrap(error) instanceof Exception cause) throw cause;
            throw error;
        }
    }

    private static final class AuthoringAgent extends AgentBase {
        private final Workflow workflow;
        private final Toolkit toolkit = new Toolkit();
        private int step;
        AuthoringAgent(Workflow workflow) {
            super("OmniOfficeAuthoring");
            this.workflow=workflow;
        }
        @Override protected Mono<Msg> doCall(List<Msg> messages) {
            return Mono.fromCallable(() -> {
                workflow.execute(this::invoke);
                return Msg.builder().name(getName()).role(MsgRole.ASSISTANT)
                        .textContent("已执行 "+step+" 个步骤").build();
            });
        }
        private String invoke(String label, Callable<String> action) throws Exception {
            if (label == null || label.isBlank() || action == null) throw new IllegalArgumentException("缺少步骤说明或工具");
            String name="word_step_"+(++step);
            toolkit.registerAgentTool(new Step(name,label,action));
            var use=ToolUseBlock.builder().name(name).id(name).input(Map.of()).build();
            var param=ToolCallParam.builder().toolUseBlock(use).input(use.getInput()).agent(this).build();
            try {
                var tool = toolkit.getTool(name);
                if (tool == null) throw new IllegalStateException("未找到已注册的步骤");
                var result=tool.callAsync(param).block();
                if(result==null || result.getOutput()==null || result.getState()!=ToolResultState.SUCCESS)throw new IllegalStateException(label+"失败");
                return result.getOutput().stream().filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                        .map(TextBlock::getText).findFirst().orElse("");
            } catch (RuntimeException error) {
                if (Exceptions.unwrap(error) instanceof Exception cause) throw cause;
                throw error;
            }
        }
        @Override protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... messages) {
            return Mono.error(new CancellationException("已取消文档任务"));
        }
    }

    private record Step(String name,String label,Callable<String> action) implements AgentTool {
        @Override public String getName(){return name;}
        @Override public String getDescription(){return label;}
        @Override public Map<String,Object> getParameters(){return Map.of("type","object","properties",Map.of());}
        @Override public Mono<ToolResultBlock> callAsync(ToolCallParam ignored){
            return Mono.fromCallable(() -> {
                String result = action.call();
                if (result == null) throw new IllegalStateException("步骤未返回执行结果");
                return ToolResultBlock.text(result).withState(ToolResultState.SUCCESS);
            });
        }
    }
}
