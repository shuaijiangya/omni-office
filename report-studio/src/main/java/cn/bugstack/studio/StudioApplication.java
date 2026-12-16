package cn.bugstack.studio;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.AgentModelFactory;
import cn.bugstack.application.reportagent.AgentReports;
import cn.bugstack.application.reportagent.WordAgentRuntime;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** 报告工作台入口，负责装配模板库、模型配置、会话存储与 AgentScope 运行时。 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class StudioApplication {
    /**
     * 启动工作台。
     * @param args Spring Boot 参数，无参数时可传空数组
     */
    public static void main(String[] args) {
        if (args == null) throw new IllegalArgumentException("启动参数数组不能为 null");
        SpringApplication.run(StudioApplication.class,args);
    }

    record Workspace(AgentReports reports, FileWordContentTemplates templates, FileWordFormatTemplates styles, StudioModels models, String runtime) {}

    @Bean
    Workspace workspace(@Value("${studio.root}") Path directory, @Value("${studio.offline:false}") boolean offline) throws IOException {
        if (directory == null || directory.toString().isBlank()) throw new IllegalArgumentException("缺少工作区路径");
        var root=Files.createDirectories(directory.toAbsolutePath().normalize());
        Map<String,String> env=offline?Map.of():System.getenv();
        StructuredAiClient client=AgentModelFactory.configuredAiClient(env,root);
        var models=new StudioModels(root,env,client);
        var store=WordWorkspaceStores.open(root,env);
        var templates=new FileWordContentTemplates(root.resolve("word-content-templates"),client,store);
        var styleRoot=root.resolve("word-style-templates");
        var styles=new FileWordFormatTemplates(styleRoot,styleRoot,store,store);
        var reports=new AgentReports(root.resolve("agent"),store,styles,templates,models,null,true);
        String runtime=WordAgentRuntime.load().name();
        if(!"AgentScope".equals(runtime))throw new IllegalStateException("工作台需要 AgentScope 执行器");
        return new Workspace(reports,templates,styles,models,runtime);
    }
}
