package cn.bugstack.application.template;

import com.aspose.words.Document;
import com.aspose.words.DocumentBuilder;
import com.aspose.words.StyleIdentifier;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class WordReportsTest {
    @TempDir Path root;

    @Test void generatesOnlySelectedProseAndClassTablesAndResumesPlan() throws Exception {
        var calls=new AtomicInteger();
        var store=new FileWordContentTemplates(root.resolve("records"), request -> {
            var context=request.getContext();
            assertFalse(context.toString().contains("PRIVATE-OTHER-CHAPTER"));
            calls.incrementAndGet();
            if (context.has("sampleRows")) {
                assertTrue(context.toString().contains("两个模块"));
                var tables=JsonNodeFactory.instance.objectNode().put("note","第三个类没有方法");
                var entities=tables.putArray("tables");
                for(int count:new int[]{2,4,0}) {
                    var rows=entities.addObject().put("title","模块设计 类"+count).putArray("rows");
                    for(int i=0;i<count;i++) rows.addArray().add("方法"+i).add("说明"+i);
                }
                return tables.toString();
            }
            assertEquals(1,context.path("sections").size());
            String anchor=context.required("bindings").fieldNames().next();
            var result=JsonNodeFactory.instance.objectNode().put("note","");
            result.putArray("changes").addObject().put("id",anchor).put("text","根据资料生成的范围");
            return result.toString();
        });
        var doc=new Document(); var builder=new DocumentBuilder(doc);
        for(String title:new String[]{"范围","类设计","未参与"}) {
            builder.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);
            builder.writeln(title); builder.getParagraphFormat().clearFormatting();
            if ("类设计".equals(title)) {
                builder.startTable();
                for(String[] line:new String[][]{{"方法","说明"},{"示例方法","示例说明"}}) {
                    for(String cell:line){builder.insertCell(); builder.write(cell);} builder.endRow();
                }
                builder.endTable();
            } else builder.writeln("范围".equals(title)?"初始范围":"PRIVATE-OTHER-CHAPTER");
        }
        Path file=root.resolve("table.docx"); doc.save(file.toString());
        var rec=store.importWord("项目.docx",".docx",Files.readAllBytes(file));
        var reports=store.reports(); var report=reports.create(rec.path("templateId").asText(),"项目甲");
        String id=report.path("id").asText();
        var draft=report.with("draft").put("prompt","说明范围，列出两个模块三个类的方法");
        String first=rec.at("/sections/0/sourceAnchor").asText();
        String second=rec.at("/sections/1/sourceAnchor").asText();
        draft.with("strategies").putObject(first).put("mode","rewrite");
        draft.with("strategies").putObject(second).put("mode","repeat").put("material","两个模块");
        String sample="";
        for(var block:rec.at("/sections/1/blocks")) if("table".equals(block.path("type").asText())) sample=block.path("sourceAnchor").asText();
        assertFalse(sample.isBlank());
        draft.withArray("tablePlans").addObject().put("tableAnchor",sample).put("mode","tables").put("templateRow",1).putArray("tables");
        var input=JsonNodeFactory.instance.objectNode().put("expectedRevision",0);
        input.set("draft",draft);
        reports.save(id,input);
        var generated=reports.generate(id,input.put("expectedRevision",1));
        assertFalse(generated.path("pendingGeneration").asBoolean());
        assertEquals(2,calls.get());
        var edited=generated.with("draft");
        ((com.fasterxml.jackson.databind.node.ArrayNode)edited.at("/tablePlans/0/tables/1/rows/1")).set(0,"手改第二个类的方法");
        input.set("draft",edited);
        reports.save(id,input.put("expectedRevision",2));
        var restarted=new FileWordContentTemplates(root.resolve("records")).reports();
        var published=restarted.publish(id,input.put("expectedRevision",3));
        assertTrue(published.at("/versions/0/downloadable").asBoolean(),published.at("/versions/0/issues").toString());
        var result=new Document(restarted.artifact(id,1,false).toString());
        assertTrue(result.getText().contains("根据资料生成的范围"));
        assertTrue(result.getText().contains("手改第二个类的方法"));
        assertTrue(result.getText().contains("PRIVATE-OTHER-CHAPTER"));
        var tables=result.getChildNodes(com.aspose.words.NodeType.TABLE,true);
        assertEquals(3,tables.getCount());
        for(int i=0;i<3;i++) assertEquals(new int[]{3,5,1}[i],((com.aspose.words.Table)tables.get(i)).getRows().getCount());
    }

    @Test void frozenVersionSurvivesRestartAndSourceDeletion() throws Exception {
        var modelCalls=new AtomicInteger();
        var store=new FileWordContentTemplates(root.resolve("records"), request -> {
            modelCalls.incrementAndGet();
            return "{\"changes\":[],\"note\":\"资料缺少日期\"}";
        });
        var doc=new Document();
        var b=new DocumentBuilder(doc);
        b.getParagraphFormat().setStyleIdentifier(StyleIdentifier.HEADING_1);
        b.writeln("范围"); b.getParagraphFormat().clearFormatting(); b.write("原文");
        var word=root.resolve("input.docx"); doc.save(word.toString());
        var rec=store.importWord("测试.docx",".docx",Files.readAllBytes(word));
        String source=rec.path("templateId").asText();
        WordReports reports=store.reports();
        var a=reports.create(source,"甲项目"); var bReport=reports.create(source,"乙项目");
        String id=a.path("id").asText();
        store.delete(source);
        var draft=a.with("draft"); draft.put("prompt","改写范围"); draft.with("paragraphEdits").put("s0-b1","项目甲的范围");
        var input=JsonNodeFactory.instance.objectNode().put("expectedRevision",0);
        input.set("draft",draft);
        assertTrue(reports.save(id,input).path("pendingGeneration").asBoolean());
        assertThrows(java.util.ConcurrentModificationException.class,()->reports.save(id,input));
        var version=reports.publish(id,input.put("expectedRevision",1));
        assertEquals(1,version.path("versions").size());
        byte[] original=Files.readAllBytes(reports.artifact(id,1,false));
        assertTrue(new Document(new java.io.ByteArrayInputStream(original)).getText().contains("项目甲的范围"));
        assertEquals("%PDF",new String(Files.readAllBytes(reports.artifact(id,1,true)),0,4,java.nio.charset.StandardCharsets.US_ASCII));
        var restart=new FileWordContentTemplates(root.resolve("records")).reports();
        assertArrayEquals(original,Files.readAllBytes(restart.artifact(id,1,false)));
        assertTrue(restart.read(bReport.path("id").asText()).at("/draft/paragraphEdits").isEmpty());
        assertEquals(2,restart.list().size()); assertEquals(0,modelCalls.get());
    }
}
