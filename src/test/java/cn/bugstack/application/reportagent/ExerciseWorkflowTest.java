package cn.bugstack.application.reportagent;

import cn.bugstack.application.template.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class ExerciseWorkflowTest {
    @TempDir Path dir;
    @Test void prototypeOutlineCanBeEditedAndReopenedIndependentlyOfTheLongReview() throws Exception {
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),null);
        var input=JSON.createObjectNode().put("contentTemplate","prototype-outline");
        input.putArray("materialIds").add(service.reviewMaterials().at("/materials/0/id"));
        var sample=service.create(input);
        assertEquals(11,sample.path("sections").size());
        assertEquals("任务背景与演练环境",sample.at("/sections/0/title").asText());
        assertEquals("综合结论",sample.at("/sections/10/title").asText());
        assertEquals("agent",sample.at("/sections/4/origin").asText());
        assertEquals("agent",sample.at("/sections/5/origin").asText());
        assertEquals("template",sample.at("/sections/6/origin").asText());
        var sections=sample.withArray("sections");var change=(ObjectNode)sections.remove(4);
        change.put("title","跨年度归档依据");sections.add(change);
        String id=sample.path("id").asText();
        service.save(id,rev(1).set("sections",sections));
        assertEquals(change,service.get(id).at("/sections/10"));
        assertEquals(60,service.create(input.put("contentTemplate","review")).path("sections").size());
    }
    @Test void formalStandardFollowsTheContentTemplateWhenAPlanIsReopened() throws Exception {
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),null);
        var input=JSON.createObjectNode().put("contentTemplate","exercise");
        input.putArray("materialIds").add(service.exerciseMaterials().at("/materials/0/id"));
        var plan=service.create(input);
        var standard=plan.path("documentStandard");
        assertEquals("V3.2",standard.path("version").asText());
        var labels=new java.util.ArrayList<String>();
        standard.path("items").forEach(item->labels.add(item.path("label").asText()));
        assertEquals(java.util.List.of("页面","主标题","一级标题","二级标题","三级标题","正文","段落","图表","目录","引用"),labels);
        assertEquals("固定值 28 磅；首行缩进 2 字符；段前段后 0 磅；两端对齐",standard.at("/items/6/value").asText());
        assertEquals(standard,service.get(plan.path("id").asText()).get("documentStandard"));
        assertEquals("template",plan.at("/sections/0/origin").asText());
        assertEquals("agent",plan.at("/sections/9/origin").asText());
        input.remove("contentTemplate");
        assertFalse(service.create(input).has("documentStandard"));
    }
    @Test void analysisPlanningEvidenceAndAdoptionUseThisReportsData() throws Exception {
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),null);
        var input=JSON.createObjectNode().put("contentTemplate","exercise").put("prompt","对比跨年度读者服务");
        var sources=input.putArray("materialIds");
        for(JsonNode m:AgentRoutes.dispatch(service,"/exercise/materials","POST",JSON.createObjectNode()).json.path("materials"))sources.add(m.get("id"));
        var r=service.create(input);
        assertEquals(712,r.at("/exercise/total").asInt());
        assertEquals(10,r.at("/exercise/covered").asInt());
        assertEquals(11,r.get("plan").size());
        String id=r.get("id").asText(), base="/reports/"+id;
        assertThrows(IllegalArgumentException.class,()->service.advance(id,rev(1),"start"));
        assertThrows(IllegalArgumentException.class,()->service.generate(id,rev(1)));
        var incomplete=AgentRoutes.dispatch(service,base+"/evidence","POST",rev(1).put("mode","text").put("text","2025年和2026年都有进步")).json;
        assertEquals(10,incomplete.at("/exercise/covered").asInt());
        var ready=AgentRoutes.dispatch(service,base+"/evidence","POST",rev(2).put("mode","auto")).json;
        assertEquals(11,ready.at("/exercise/covered").asInt());
        assertEquals(ready.path("exercise"),service.get(id).path("exercise"));
        assertEquals("running",service.advance(id,rev(3),"start").at("/generation/state").asText());
        sources.removeAll().add(r.at("/materialIds/0"));
        var single=service.create(input.put("prompt","只写本场"));
        assertEquals(320,single.at("/exercise/total").asInt());
        assertEquals(single.get("plan").size(),single.at("/exercise/covered").asInt());
        assertTrue(single.get("plan").size()<11);
        for(String name:new String[]{"analysis.docx","quality.pdf","results.xlsx","fit.docx","outline.docx","mapping.xlsx"}){
            byte[] bytes=AgentRoutes.dispatch(service,base+"/artifacts/"+name,"GET",null).file;
            assertTrue(bytes.length>400,name);
            if(name.endsWith(".xlsx")){var b=JSON.createArrayNode();WorkbookMaterial.read(bytes,b);assertTrue(b.toString().contains("读者"));}
        }
    }
    private ObjectNode rev(int n){return JSON.createObjectNode().put("revision",n);}

    @Test void anUnclassifiedSupplementIsUsedOnlyWhenAssigned() throws Exception {
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),null);
        var input=JSON.createObjectNode().put("contentTemplate","exercise");
        var extra=service.upload("阅读室开放说明.txt","阅读室每周一开放。".getBytes(java.nio.charset.StandardCharsets.UTF_8)).get("id");
        var primary=service.exerciseMaterials().at("/materials/0/id");
        input.putArray("materialIds").add(primary).add(extra);
        var r=service.create(input);
        assertFalse(r.at("/exercise/mapping").toString().contains(extra.asText()));
        var sections=r.withArray("sections");
        ((ObjectNode)sections.get(1)).putArray("materialIds").add(primary).add(extra);
        var edited=service.save(r.get("id").asText(),rev(1).set("sections",sections));
        int used=0;for(JsonNode m:edited.at("/exercise/mapping"))if(m.path("sources").toString().contains(extra.asText()))used++;
        assertEquals(1,used);
    }

    @Test void draftingReceivesVerifiedPlanCoverageEvenForSectionsUsingOnlyCurrentSources() throws Exception {
        var checked=new java.util.concurrent.atomic.AtomicBoolean();
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),request->{
            var context=request.getContext();var out=JSON.createObjectNode();var items=out.putArray("items");
            for(JsonNode s:context.path("sections")){
                if("custom-reader-7".equals(s.path("id").asText())){
                    assertEquals(11,context.at("/planEvidence/covered").asInt());
                    assertEquals(11,context.at("/planEvidence/sections").asInt());
                    assertTrue(context.at("/planEvidence/verifiedComparison").asBoolean());
                    assertTrue(context.at("/planEvidence/gaps").isEmpty());
                    assertEquals(1,context.path("materials").size());
                    assertTrue(context.path("materials").toString().contains("结构异常 0 条"));
                    checked.set(true);
                }
                var item=items.addObject().put("id",s.get("id").asText()).put("paragraph",
                        request.getAttempt()==1?"依 planEvidence.gaps 核对。":"依本节登记材料核对。");
                if(s.path("table").asBoolean()){var rows=item.putArray("rows");rows.addArray().add("范围").add("结果");rows.addArray().add("本场").add("完成");}
            }
            return out.toString();
        });
        var input=JSON.createObjectNode().put("contentTemplate","exercise");
        var ids=input.putArray("materialIds");service.exerciseMaterials().path("materials").forEach(m->ids.add(m.get("id")));
        var r=service.create(input);String id=r.get("id").asText();
        service.evidence(id,rev(1).put("mode","auto"));var draft=service.generate(id,rev(2));assertTrue(checked.get());
        assertFalse(draft.get("blocks").toString().contains("planEvidence"));
    }

    @Test void quotedReferencesDoNotAddressAnotherSectionAndAdjacentDirectivesStaySeparate(){
        var outline=JSON.createArrayNode();outline.addObject().put("id","a").put("title","评估摘要");outline.addObject().put("id","b").put("title","复盘小结");
        var perSection=ChapterWritingRequests.forOutline("全文使用短句，评估摘要首句写“另见复盘小结。”，复盘小结末句写“核对完毕”。",outline);
        assertTrue(perSection.get("a").contains("另见复盘小结"));assertFalse(perSection.get("b").contains("另见复盘小结"));
        assertTrue(perSection.get("b").contains("核对完毕"));assertFalse(perSection.get("a").contains("核对完毕"));
        assertTrue(perSection.values().stream().allMatch(s->s.contains("全文使用短句")));
    }

    @Test void uploadedBatchSnapshotsAndCrossYearEvidenceDependOnContent() throws Exception {
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),null);
        var lib=service.exerciseMaterials().path("materials");
        var renamed=service.upload("改名的咨询台记录.csv",ReaderExercise.fixture(0));
        var req=JSON.createObjectNode().put("contentTemplate","exercise");
        var ids=req.putArray("materialIds").add(renamed.get("id")).add(lib.get(1).get("id")).add(lib.get(2).get("id"));
        var r=service.create(req);
        assertEquals(680,r.at("/exercise/total").asInt());
        assertEquals(85,r.at("/exercise/batches/0/rate").asInt());
        assertEquals("visits24-1",r.at("/exercise/batches/2/issues/0/recordId").asText());
        ids.add(lib.get(0).get("id"));
        assertThrows(IllegalArgumentException.class,()->service.create(req));
        ids.remove(ids.size()-1);
        var csv="指标,2025年,2026年,变化,统计口径\n首次解决率,80%,85%,提高5个百分点,desk-v1\n";
        var proof=service.upload("变动核对表.csv",csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var verified=service.evidence(r.get("id").asText(),rev(1).put("mode","file").set("materialId",proof.get("id")));
        assertEquals(11,verified.at("/exercise/covered").asInt());
        var wrong=service.upload("另一份核对.csv",csv.replace("85%","83%").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ids.add(wrong.get("id"));assertEquals(10,service.create(req).at("/exercise/covered").asInt());
        String records=new String(ReaderExercise.fixture(0),java.nio.charset.StandardCharsets.UTF_8);
        var partial=service.upload("咨询台节选.csv",records.substring(0,records.indexOf("desk26-6,")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ids.removeAll().add(partial.get("id"));
        var subset=service.create(req);
        assertEquals(5,subset.at("/exercise/total").asInt());assertFalse(subset.at("/exercise/batches/0").has("rate"));
        assertTrue(subset.at("/exercise/covered").asInt()<subset.get("plan").size());
    }

    @Test void onlyAddressedSectionsReceiveScopedBriefsIncludingAfterRegeneration() throws Exception {
        var calls=new java.util.concurrent.ConcurrentHashMap<String,String>();
        var service=new AgentReports(dir,WordWorkspaceStores.open(dir,Map.of()),new FileWordFormatTemplates(dir.resolve("styles")),request->{
            var result=JSON.createObjectNode();var items=result.putArray("items");
            for(JsonNode s:request.getContext().path("sections")){
                String id=s.path("id").asText(),prompt=request.getContext().path("writingRequest").asText();
                calls.put(id,prompt);assertEquals(prompt,request.getUserInstruction());
                var item=items.addObject().put("id",id).put("paragraph","本章登记。"+prompt);
                if(s.path("table").asBoolean()){var rows=item.putArray("rows");rows.addArray().add("项目").add("结果");rows.addArray().add("复核").add("已登记");}
            }
            return result.toString();
        });
        String global="全文明确标注模拟数据。", sentence="评估摘要的第一句话请写“仅供图书馆复核，请核对。”。";
        var req=JSON.createObjectNode().put("prompt",global+sentence).put("contentTemplate","exercise");
        req.putArray("materialIds").add(service.exerciseMaterials().at("/materials/0/id"));
        var r=service.create(req);String id=r.get("id").asText();
        var draft=service.generate(id,rev(1));
        assertEquals(10,calls.size());
        calls.forEach((section,brief)->{
            assertTrue(brief.contains(global));assertEquals(section.equals("custom-reader-0"),brief.contains("仅供图书馆复核"));
        });
        assertTrue(calls.get("custom-reader-0").contains("请核对。"));
        calls.clear();
        service.save(id,rev(draft.get("revision").asInt()).put("prompt",global+sentence.replace("图书馆复核","资料员复核")));
        service.generate(id,rev(3));
        assertEquals(java.util.Set.of("custom-reader-0"),calls.keySet());
    }
}
