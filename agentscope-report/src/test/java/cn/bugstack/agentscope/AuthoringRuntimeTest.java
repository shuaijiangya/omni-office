package cn.bugstack.agentscope;

import cn.bugstack.application.reportagent.AgentReports;
import cn.bugstack.application.reportagent.AgentRoutes;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import com.aspose.words.Document;
import com.aspose.words.DocumentBuilder;
import com.aspose.words.SaveFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AuthoringRuntimeTest {
    @TempDir Path root;

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="authoring.sample",matches=".+")
    void preservesNativeObjectsInSuppliedSampleWithoutContactingAModel()throws Exception{
        var source=java.nio.file.Files.readAllBytes(Path.of(System.getProperty("authoring.sample")));
        var store=WordWorkspaceStores.open(root,Map.of());
        var library=new FileWordContentTemplates(root.resolve("word-content-templates"),null,store);
        var id=library.importWord("样本.docx",".docx",source).get("templateId").asText();
        var service=new AgentReports(root.resolve("agent"),store,new FileWordFormatTemplates(root.resolve("styles")),null);
        var outline=AgentRoutes.dispatch(service,"/authoring/templates/"+id+"/outline","GET",null).json.path("sections");
        assertFalse(outline.isEmpty(),"未能读取模板章节");
        var json=new ObjectMapper();
        var input=json.createObjectNode().put("documentType","report").put("templateMode","edit").put("templateId",id)
                .put("targetId",outline.get(outline.size()-1).get("id").asText())
                .put("prompt","追加一段“该段仅用于校验导出结果。”").put("clientTurnId","sample-check");
        var job=AgentRoutes.dispatch(service,"/authoring","POST",input).json;
        String path="/authoring/"+job.required("id").asText();
        for(int i=0;i<600 && "running".equals(job.path("status").asText());i++){
            Thread.sleep(50);job=AgentRoutes.dispatch(service,path,"GET",null).json;
        }
        assertEquals("pending",job.path("status").asText(),job.path("error").asText());
        var apply=json.createObjectNode().put("action","apply").put("clientTurnId","apply-sample")
                .put("expectedRevision",job.path("revision").asInt()).put("proposalId",job.at("/pending/id").asText());
        var next=AgentRoutes.dispatch(service,path+"/actions","POST",apply).json;
        var out=AgentRoutes.dispatch(service,path+"/versions/V0.1/document.docx","GET",null).file;
        assertEquals("AgentScope",next.at("/verification/runtime").asText());
        assertTrue(new Document(new ByteArrayInputStream(out)).getText().contains("该段仅用于校验导出结果。"));
        assertArrayEquals(source,AgentRoutes.dispatch(service,path+"/versions/V0.0/document.docx","GET",null).file);
        System.out.println("SAMPLE CHECK "+next.path("verification"));
    }

    @Test void authoringUsesAgentScopeForCorrectableDraftAndCheckedExport() throws Exception {
        var doc=new Document();
        var b=new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleName("Heading 1");b.writeln("服务范围");
        b.getParagraphFormat().setStyleName("Normal");b.write("样例");
        var buf=new ByteArrayOutputStream();doc.save(buf,SaveFormat.DOCX);
        var store=WordWorkspaceStores.open(root,Map.of());
        var library=new FileWordContentTemplates(root.resolve("word-content-templates"),null,store);
        var id=library.importWord("方案.docx",".docx",buf.toByteArray()).get("templateId").asText();
        var calls=new AtomicInteger();
        var service=new AgentReports(root.resolve("agent"),store,new FileWordFormatTemplates(root.resolve("styles")),
                request->"word_agent_coverage".equals(request.getOperation())?
                        "{\"checks\":[{\"item\":1,\"id\":\""+request.getContext().at("/draft/0/id").asText()+"\",\"quote\":\"读者可预约图书。\"}]}":
                        "word_agent_grounding".equals(request.getOperation())?"{\"corrections\":[]}":
                        calls.incrementAndGet()==1?"{\"blocks\":[]}":
                        "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"读者可预约图书。\"}]}");
        var input=new ObjectMapper().createObjectNode().put("documentType","report").put("templateId",id)
                .put("prompt","说明读者预约图书。").put("clientTurnId","runtime-test");
        var job=AgentRoutes.dispatch(service,"/authoring","POST",input).json;
        String path="/authoring/"+job.required("id").asText();
        for(int i=0;i<600 && "running".equals(job.path("status").asText());i++){
            Thread.sleep(50);job=AgentRoutes.dispatch(service,path,"GET",null).json;
        }
        assertEquals("ready",job.path("status").asText(),job.toString());
        assertEquals("AgentScope",job.at("/turns/0/runtime").asText());
        assertEquals("AgentScope",job.at("/verification/runtime").asText());
        assertEquals(2,calls.get());
        var bytes=AgentRoutes.dispatch(service,path+"/versions/V0.0/document.docx","GET",null).file;
        assertTrue(new Document(new ByteArrayInputStream(bytes)).getText().contains("读者可预约图书。"));
    }
}
