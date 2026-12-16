package cn.bugstack.application.reportagent;

import cn.bugstack.agent.AgentEngine;

import java.util.ServiceLoader;

/** Agent 运行时扩展点。SDK 适配器由宿主装配，文档库不负责选择模型或调度工具。 */
public interface WordAgentRuntime {
    /** 通过运行时分派工具的固定工作流。 */
    @FunctionalInterface interface Workflow {
        /**
         * 执行预先定义的步骤。
         * @param tools 当前任务授权的工具分派器
         * @throws Exception 任一步骤失败
         */
        void execute(AgentEngine.Dispatcher tools) throws Exception;
    }

/**
     * 标识本次执行使用的运行时。
     * @return 用于执行回执的运行时名称
     */
    String name();
    /**
     * 运行固定步骤的工作流。
     * @param workflow 本轮工作流
     * @throws Exception 工作流调用失败
     */
    void run(Workflow workflow) throws Exception;
    /**
     * 允许模型在当前角色授权的工具范围内自主选择后续动作。
     * @param session 本轮隔离的工具和决策上下文
     * @throws Exception 运行时没有自主执行能力或模型调用失败
     */
    default void act(OfficeAgent session) throws Exception {
        if (session == null) throw new IllegalArgumentException("缺少 Agent 会话");
        throw new IllegalStateException("缺少 AgentScope 自主执行器");
    }

    /** 固定工作流的本地执行器，不提供模型自主决策。 */
    WordAgentRuntime LOCAL=new WordAgentRuntime() {
        public String name(){return "Omni Office";}
        public void run(Workflow workflow) throws Exception {
            if (workflow == null) throw new IllegalArgumentException("缺少工作流");
            workflow.execute((name, action) -> {
                if (name == null || name.isBlank() || action == null) throw new IllegalArgumentException("缺少工具名或操作");
                String result = action.call();
                if (result == null) throw new IllegalStateException("工具未返回执行结果");
                return result;
            });
        }
    };
/**
     * 按服务提供者配置选择运行时。
     * @return 应用提供的运行时，未安装适配器时返回本地执行器
     */
    static WordAgentRuntime load(){
        return ServiceLoader.load(WordAgentRuntime.class).findFirst().orElse(LOCAL);
    }
}
