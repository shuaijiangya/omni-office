package cn.bugstack.studio;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.external.http.McpHttpServerMain;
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

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class StudioApplication {
    public static void main(String[] args) {
        SpringApplication.run(StudioApplication.class,args);
    }

    record Workspace(AgentReports reports, FileWordContentTemplates templates, FileWordFormatTemplates styles, StudioModels models, String runtime) {}

    @Bean
    Workspace workspace(@Value("${studio.root}") Path directory, @Value("${studio.offline:false}") boolean offline) throws IOException {
        var root=Files.createDirectories(directory.toAbsolutePath().normalize());
        Map<String,String> env=offline?Map.of():System.getenv();
        StructuredAiClient client=McpHttpServerMain.configuredAiClient(env,root);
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
