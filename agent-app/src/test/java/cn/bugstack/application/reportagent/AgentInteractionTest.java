package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.template.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import java.io.*;
import java.util.zip.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class AgentInteractionTest {
    @TempDir Path dir;
    @Test void proposalSurvivesReloadAndOnlyChangesSelectedContentOnAcceptance() throws Exception {
        var service=new AgentReports(dir.resolve("agent"),WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),
                req -> "{\"summary\":\"精简首段\",\"changes\":[{\"kind\":\"paragraph\",\"block\":1,\"lines\":[\"本期已复核。\"]}]}");
        var m=service.upload("周报.md","# 登记\n\n本期已完成材料复核工作。\n\n人工补注保留。".getBytes(UTF_8));
        ObjectNode input=JSON.createObjectNode();input.putArray("materialIds").add(m.get("id"));
        String id=service.create(input).get("id").asText(), url="/reports/"+id;
        var draft=service.generate(id,revision(1).put("mode","source"));
        var confirmed=service.confirm(id,revision(2).put("templateId","SRS"));
        var previous=service.version(id,3);
        var suggestion=AgentRoutes.dispatch(service,url+"/instructions","POST",revision(3).put("instruction","精简首段").put("target","document")).json;
        assertEquals(confirmed.get("blocks"),service.get(id).get("blocks"));
        assertTrue(suggestion.has("pendingInstruction"));
        var result=AgentRoutes.dispatch(service,url+"/instructions/apply","POST",revision(4)).json;
        assertEquals("本期已复核。",result.at("/blocks/1/text").asText());
        assertEquals(draft.at("/blocks/2"),result.at("/blocks/2"));
        assertEquals("draft",result.path("status").asText());
        assertFalse(result.has("pendingInstruction"));
        assertArrayEquals(previous,service.version(id,3));
    }
    @Test void wordWritesValidRelativeWidthsForEveryCellIncludingDirectory() throws Exception {
        ObjectNode draft=JSON.createObjectNode().put("title","复核");
        var bs=draft.putArray("blocks");
        bs.addObject().put("type","table").put("role","toc").putArray("rows").addArray().add("目录");
        bs.addObject().put("type","heading").put("text","检查").put("level",1);
        var rows=bs.addObject().put("type","table").putArray("rows");
        rows.addArray().add("编号").add("登记状态").add("说明");
        rows.addArray().add("DC-01").add("已登记").add("一段较长的核对说明，用于检查列宽和换行。");
        var bytes=WordDocuments.export(draft,new FileWordFormatTemplates(dir),"SRS");
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while((entry=zip.getNextEntry())!=null)if(entry.getName().equals("word/document.xml")) {
                var factory=DocumentBuilderFactory.newInstance();factory.setNamespaceAware(true);
                var doc=factory.newDocumentBuilder().parse(new ByteArrayInputStream(zip.readAllBytes()));
                String w="http://schemas.openxmlformats.org/wordprocessingml/2006/main";
                var tables=doc.getElementsByTagNameNS(w,"tblPr");assertEquals(2,tables.getLength());
                for(int i=0;i<tables.getLength();i++){Element t=(Element)((Element)tables.item(i)).getElementsByTagNameNS(w,"tblW").item(0);assertEquals("pct",t.getAttributeNS(w,"type"));assertEquals("5000",t.getAttributeNS(w,"w"));}
                var cells=doc.getElementsByTagNameNS(w,"tcW");assertTrue(cells.getLength()>=7);
                for(int i=0;i<cells.getLength();i++){Element c=(Element)cells.item(i);assertEquals("pct",c.getAttributeNS(w,"type"));
                    int v=Integer.parseInt(c.getAttributeNS(w,"w"));assertTrue(v>0 && v<=5000,"invalid cell width "+v);}
                return;
            }
            fail("missing document.xml");
        }
    }
    private ObjectNode revision(int i){return JSON.createObjectNode().put("revision",i);}
    @Test void alternativeChartTypesRenderTheSameLabelledInventory()throws Exception{
        var variants=new java.util.HashSet<String>();
        for(String style:java.util.List.of("bar","line","radar","donut")){
            var chart=ReviewFixture.chart(JSON.createObjectNode().put("fixture","QA-A"),1,style);
            assertEquals(style,chart.get("chartStyle").asText());assertTrue(chart.get("caption").asText().contains("固定模拟数据"));
            assertTrue(chart.get("alt").asText().contains("已复核 11"));variants.add(chart.get("data").asText());
        }
        assertEquals(4,variants.size());
    }

    @Test void opensOfficeEvidenceFromItsRealContent() throws Exception {
        var sheet=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(sheet)){
            String ns="http://schemas.openxmlformats.org/spreadsheetml/2006/main";
            String[][] files={{"xl/workbook.xml","<workbook xmlns='"+ns+"' xmlns:r='http://schemas.openxmlformats.org/officeDocument/2006/relationships'><sheets><sheet name='登记簿' r:id='rId2'/></sheets></workbook>"},
                    {"xl/_rels/workbook.xml.rels","<Relationships xmlns='http://schemas.openxmlformats.org/package/2006/relationships'><Relationship Id='rId2' Target='worksheets/sheet2.xml'/></Relationships>"},
                    {"xl/worksheets/sheet2.xml","<worksheet xmlns='"+ns+"'><sheetData><row r='1'><c r='A1' t='inlineStr'><is><t>编号</t></is></c><c r='C1'><v>24</v></c></row></sheetData></worksheet>"}};
            for(String[] f:files){zip.putNextEntry(new ZipEntry(f[0]));zip.write(f[1].getBytes(UTF_8));zip.closeEntry();}
        }
        var parsed=AgentMaterials.parse("核对.xlsx",sheet.toByteArray()).path("blocks");
        assertEquals("登记簿",parsed.at("/0/text").asText());assertEquals("24",parsed.at("/1/rows/0/2").asText());
        assertEquals("",parsed.at("/1/rows/0/1").asText());
        var doc=new com.aspose.words.Document();new com.aspose.words.DocumentBuilder(doc).writeln("Document register DC-12");
        var out=new ByteArrayOutputStream();doc.save(out,com.aspose.words.SaveFormat.PDF);
        assertTrue(AgentMaterials.parse("登记.pdf",out.toByteArray()).get("blocks").toString().contains("DC-12"));
    }

    @Test void checksRequiredSourcesAndCanResumeWithoutRewritingUntouchedSections() throws Exception {
        var formats=new FileWordFormatTemplates(dir.resolve("styles"));
        var store=WordWorkspaceStores.open(dir,Map.of());
        var calls=new java.util.concurrent.ConcurrentLinkedQueue<String>();
        cn.bugstack.application.ai.StructuredAiClient client=req->{
            var reply=JSON.createObjectNode();var items=reply.putArray("items");
            for(var section:req.getContext().get("sections")){
                String id=section.get("id").asText();calls.add(id);
                var item=items.addObject().put("id",id).put("paragraph","本次编校 "+id);
                if(section.path("table").asBoolean()){var rows=item.putArray("rows");rows.addArray().add("类别").add("状态");rows.addArray().add("材料").add("已收录");}
            }
            return reply.toString();
        };
        var service=new AgentReports(dir.resolve("agent"),store,formats,client);
        var m=service.upload("归档.txt","周报已经登记。".getBytes(UTF_8));
        var create=JSON.createObjectNode().put("contentTemplate","review");
        create.putArray("materialIds").add(m.get("id"));
        var plan=service.create(create);String id=plan.get("id").asText();
        var sections=plan.withArray("sections");
        ((ObjectNode)sections.get(1)).putArray("requiredSources").add("未绑定.txt");
        ObjectNode set=revision(1);set.set("sections",sections);service.save(id,set);
        assertThrows(IllegalArgumentException.class,()->service.advance(id,revision(2),"start"));
        ((ObjectNode)sections.get(1)).putArray("requiredSources").add("归档.txt");
        set.put("revision",2);service.save(id,set);
        var job=service.advance(id,revision(3),"start");
        job=service.advance(id,revision(job.get("revision").asInt()),"next");
        assertTrue(job.at("/generation/done").asInt()>0);
        job=service.advance(id,revision(job.get("revision").asInt()),"pause");
        assertThrows(IllegalArgumentException.class,()->service.advance(id,revision(6),"next"));
        var reopened=new AgentReports(dir.resolve("agent"),store,formats,client);
        job=reopened.advance(id,revision(job.get("revision").asInt()),"resume");
        while(job.has("generation"))job=reopened.advance(id,revision(job.get("revision").asInt()),"next");
        assertEquals(44,calls.size());assertEquals(44,new java.util.HashSet<>(calls).size());
        var blocks=job.withArray("blocks");((ObjectNode)blocks.get(2)).put("text","人工补注：仅核对本周材料。");
        set=revision(job.get("revision").asInt());set.set("blocks",blocks);job=reopened.save(id,set);
        ((ObjectNode)sections.get(1)).put("focus","说明登记日期");
        set=revision(job.get("revision").asInt());set.set("sections",sections);job=reopened.save(id,set);
        calls.clear();var updated=reopened.generate(id,revision(job.get("revision").asInt()));
        assertEquals(java.util.List.of("s02"),new java.util.ArrayList<>(calls));
        assertEquals(blocks.get(2),updated.at("/blocks/2"));
    }
}
