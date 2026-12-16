package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class SrsChapterTest {
    private ObjectNode requirement(String name){
        var item=JSON.createObjectNode().put("name",name).put("source",name).put("condition","业务员已登录")
            .put("input","输入编号").put("behavior","展示"+name+"记录").put("exception","无权限时拒绝")
            .put("data","记录编号").put("internal","向业务服务提交编号，返回记录");
        item.putArray("checks").addObject().put("test","查询已有编号").put("expected","展示一条记录");
        item.withArray("checks").addObject().put("test","使用无权限账户").put("expected","拒绝访问");
        return item;
    }
    static ObjectNode bound(JsonNode blocks,String binding){
        for(JsonNode b:blocks)if(binding.equals(b.path("binding").asText()))return (ObjectNode)b;
        throw new AssertionError(binding);
    }
    static int pos(JsonNode blocks,String name){
        for(int i=0;i<blocks.size();i++)if(name.equals(blocks.get(i).path("text").asText()))return i;
        throw new AssertionError(name);
    }
    private ObjectNode sample()throws Exception{
        var state=JSON.createObjectNode();state.putArray("blocks");state.putObject("template").putObject("headings");
        var raw=JSON.createObjectNode().put("name","资料平台").put("overview","管理资料");
        for(String name:List.of("用户管理","数据采集","指标管理"))raw.withArray("requirements").add(requirement(name));
        var made=SrsTemplateDraft.generate(state,r->raw.toString(),"用户管理、数据采集、指标管理");
        state.put("title",made.title).set("blocks",made.blocks);
        var q=bound(made.blocks,"qualification");
        SrsTableLayout.project(q,java.util.Set.of(),java.util.Set.of(1));
        state.set("blocks",SrsEdits.generate(state,null,"删除需求 SRS-002").blocks);
        return state;
    }
    @Test void allReportedPromptsResolveSameParentAndUseProjectedChecks()throws Exception{
        for(String p:List.of("增加数据管理需求","请在能力需求下增加新章节 数据管理需求",
                "请在3.2能力需求下章节下增加 数据管理章节以及内容","在 3.2 下新增一个「数据管理」子章节")){
            var v=sample();var d=SrsEdits.generate(v,r->{
                assertFalse(r.getContext().toString().contains("数据采集"));
                assertTrue(r.getContext().toString().contains("数据管理"));
                return requirement("数据管理").toString();
            },p);
            int i=pos(d.blocks,"数据管理");
            assertEquals(pos(d.blocks,"指标管理")+2,i);
            assertEquals("3.2.3",d.blocks.get(i).path("number").asText());
            assertEquals(3,d.blocks.get(i).path("level").asInt());
            var t=d.blocks.get(i+1);
            assertEquals("3.2.3",t.path("slot").asText());
            assertEquals("capability",t.path("binding").asText());
            assertEquals("表 6　数据管理需求",t.path("caption").asText());
            assertEquals("表 7　外部交互约定",bound(d.blocks,"external").path("caption").asText());
            assertEquals(7,t.get("rows").size());
            assertTrue(t.at("/rows/1/1").asText().startsWith("SRS-004"));
            assertTrue(t.at("/rows/4/1").asText().contains("展示数据管理记录"));
            assertFalse(t.toString().contains("CSV"));
            assertTrue(t.at("/rows/6/1").asText().contains("V-007"));
            assertFalse(d.risks.isEmpty());
            var q=bound(d.blocks,"qualification");
            assertEquals(7,q.path("rows").size());
            for(var row:q.path("rows"))assertEquals(4,row.size());
            var review=SrsReview.inspect(d.blocks);
            assertEquals(3,review.path("matched").asInt(),review.path("issues").toString());
            assertTrue(review.path("issues").isEmpty());
            assertEquals(2,SrsReview.inspect(v.get("blocks")).path("matched").asInt());
            v.set("blocks",d.blocks);
            assertTrue(SrsEdits.generate(v,null,"增加数据管理需求").changes.isEmpty());
            assertEquals(2,SrsReview.inspect(SrsEdits.generate(v,null,"删除需求 SRS-004").blocks).path("matched").asInt());
        }
    }

    @Test void repairsUnboundExistingSectionAndKeepsUserCells()throws Exception{
        var v=sample();ArrayNode blocks=v.withArray("blocks");int i=pos(blocks,"指标管理");
        ObjectNode h=(ObjectNode)blocks.get(i),t=(ObjectNode)blocks.get(i+1);
        h.put("text","数据管理").remove(List.of("number","slot"));
        t.remove(List.of("caption","binding","slot"));
        ((ArrayNode)t.at("/rows/6")).set(1,JSON.getNodeFactory().textNode("按第4章V-005、V-006的规定检验。"));
        var d=SrsEdits.generate(v,null,"数据管理没有章节编号");
        assertFalse(d.changes.isEmpty());assertEquals(blocks.size(),d.blocks.size());
        assertEquals("3.2.2",d.blocks.get(i).path("number").asText());
        assertEquals("表 5　数据管理需求",d.blocks.get(i+1).path("caption").asText());
        assertEquals("capability",d.blocks.get(i+1).path("binding").asText());
        assertEquals(t.get("rows"),d.blocks.get(i+1).get("rows"));
        assertEquals(2,SrsReview.inspect(d.blocks).path("matched").asInt());
        assertFalse(t.has("slot"));
    }

    @Test void explicitOtherParentAndOrdinaryProseDoNotCreateCapabilities()throws Exception{
        var v=sample();var blocks=v.path("blocks");
        var wrong=blocks.get(pos(blocks,"指标管理")).get("id").asText();
        var d=SrsEdits.generate(v,r->"{\"ops\":[{\"op\":\"insert\",\"id\":\""+wrong+"\",\"blocks\":[{\"type\":\"paragraph\",\"text\":\"保存操作日志。\"}]}]}",
                "请在系统概述下添加一段关于操作日志的说明");
        assertEquals("保存操作日志。",d.blocks.get(pos(d.blocks,"文档概述")-1).path("text").asText());
        assertEquals("1.2",d.blocks.get(pos(d.blocks,"文档概述")-1).path("slot").asText());
        var other=SrsEdits.generate(v,r->"{\"ops\":[{\"op\":\"insert\",\"id\":\""+wrong+"\",\"blocks\":[{\"type\":\"heading\",\"text\":\"3.2.9 备份要求\",\"level\":2},{\"type\":\"paragraph\",\"text\":\"保留备份。\"}]}]}",
                "请在计算机资源需求下增加子章节 备份要求");
        int i=pos(other.blocks,"备份要求");
        assertEquals("3.11.5",other.blocks.get(i).path("number").asText());
        assertEquals("3.11.5",other.blocks.get(i+1).path("slot").asText());
        assertEquals(pos(other.blocks,"设计和实现约束")-2,i);
    }

    @Test void repeatingRequirementWithDifferentVerificationIdIsAllowed()throws Exception{
        var v=sample();var t=bound(v.path("blocks"),"qualification");
        var d=SrsEdits.generate(v,r->"{\"ops\":[{\"op\":\"appendRow\",\"id\":\""+t.path("id").asText()+
            "\",\"values\":[\"SRS-003\",\"空值\",\"拒绝\",\"V-007　检验记录\"]}]}","给指标增加一条检验");
        assertEquals(6,bound(d.blocks,"qualification").path("rows").size());
    }
    @Test void unavailableParentNeverFallsBackToAnotherSection()throws Exception{
        var v=sample();
        for(String p:List.of("在不存在的章节下新增数据管理需求","在3.3能力需求下增加数据管理章节")){
            var d=SrsEdits.generate(v,null,p);assertTrue(d.changes.isEmpty());
            assertFalse(d.answer.isBlank());assertEquals(v.get("blocks"),d.blocks);
        }
    }
    @Test void sectionContextIsSmallAndDoesNotLeakOutOfScopeOrClaimFalseWrites()throws Exception{
        var v=sample();
        var d=SrsEdits.generate(v,r->{
            assertTrue(r.getContext().path("targetSection").asText().contains("系统概述"));
            assertFalse(r.getContext().has("history"));
            return "{\"answer\":\"已补充说明\",\"ops\":[]}";
        },"在系统概述下补充使用场景");
        assertTrue(d.changes.isEmpty());
        assertFalse(d.answer.contains("已补充"));
        var empty=SrsEdits.generate(v,r->"{\"answer\":\"已为正文添加编号\",\"ops\":[]}","调整原有内容");
        assertFalse(empty.answer.contains("已为正文添加"));
    }
    @Test void modelUnavailableIsExplicitAndPreservesInputForReview()throws Exception{
        var v=sample();
        var d=SrsEdits.generate(v,r->{throw new IllegalStateException("unavailable");},"在能力需求下增加数据管理，支持按日期检索");
        assertTrue(d.risks.stream().anyMatch(s->s.contains("模型未返回")));
        assertTrue(d.blocks.get(pos(d.blocks,"数据管理")+1).at("/rows/4/1").asText().contains("按日期检索"));
        assertFalse(v.path("blocks").toString().contains("按日期检索"));
    }

    @Test void informalModuleRequestUsesAgentToBindSampleAndRecheckTraces()throws Exception{
        var v=sample().put("agentMode",true).put("documentType","srs");
        v.putObject("job").put("prompt","还有一块数据管理没写呢，也安排进去吧。");
        var agent=new WordReportAgent(v,r->{
            if(!r.getOperation().equals("word_agent_intent"))return requirement("数据管理").toString();
            for(var heading:r.getContext().path("outline"))if(heading.path("slot").asText().equals("3.2"))
                return JSON.createObjectNode().put("action","capability").put("topic","数据管理")
                        .put("targetId",heading.get("id").asText()).toString();
            throw new AssertionError("missing parent");
        },()->fail("editing does not checkpoint a partial proposal"));
        agent.execute(()->false,event->{});
        var draft=agent.result;
        int i=pos(draft.blocks,"数据管理");
        assertEquals("3.2.3",draft.blocks.get(i).path("number").asText());
        assertEquals("capability",draft.blocks.get(i+1).path("binding").asText());
        assertEquals(3,SrsReview.inspect(draft.blocks).path("matched").asInt());
        assertFalse(draft.risks.isEmpty());
    }
}
