package cn.bugstack.application.reportagent;

import cn.bugstack.agent.AgentEngine;

import java.util.ServiceLoader;

/** Optional agent host. The Java 11 application keeps the same planner and all write guards. */
public interface WordAgentRuntime {
    @FunctionalInterface interface Workflow {
        void execute(AgentEngine.Dispatcher tools) throws Exception;
    }

    String name();
    void run(Workflow workflow) throws Exception;
    default void act(OfficeAgent session) throws Exception {
        throw new IllegalStateException("缺少 AgentScope 自主执行器");
    }

    WordAgentRuntime LOCAL=new WordAgentRuntime() {
        public String name(){return "Omni Office";}
        public void run(Workflow workflow)throws Exception{workflow.execute((name,action)->action.call());}
    };
    static WordAgentRuntime load(){
        return ServiceLoader.load(WordAgentRuntime.class).findFirst().orElse(LOCAL);
    }
}
