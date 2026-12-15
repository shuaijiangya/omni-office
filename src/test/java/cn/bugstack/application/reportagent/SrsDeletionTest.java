package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.*;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class SrsDeletionTest {
    private final ObjectNode state=JSON.createObjectNode().put("title","验证规格");
    private final ArrayNode blocks=state.putArray("blocks");
    private ObjectNode item(String kind,String name){
        String id="b"+blocks.size();
        return blocks.addObject().put("id",id).put("type",kind).put("text",name);
    }
    private void heading(String title){item("heading",title).put("level",1);}
    private ObjectNode table(String binding,String... rows){
        String id="b"+blocks.size();
        ObjectNode t=blocks.addObject().put("id",id).put("type","table");
        if(!binding.isEmpty())t.put("binding",binding);
        for(String r:rows)t.withArray("rows").add(JSON.valueToTree(r.split("/",-1)));
        return t;
    }
    private SrsEdits edit(String ops)throws Exception{
        return SrsEdits.generate(state,r->"{\"ops\":["+ops.replace('\'','"')+"]}","按指令处理选定位置");
    }
    private static JsonNode bound(JsonNode blocks,String kind){
        for(var b:blocks)if(kind.equals(b.path("binding").asText()))return b;
        throw new AssertionError(kind);
    }

    @Test void batchPositionsReferToOriginalRowsAndRemapManualCells()throws Exception{
        heading("数据");var t=table("","编号/备注/操作","甲/甲注/保留","乙/乙注/备份","丙/丙注/删除","丁/丁注/手改");
        t.putObject("manual").put("4-2",true).put("1-2",true);
        var draft=edit("{'op':'deleteRow','id':'b1','row':1},{'op':'deleteColumn','id':'b1','column':1},{'op':'deleteRow','id':'b1','row':3}");
        assertEquals(JSON.readTree("[[\"编号\",\"操作\"],[\"乙\",\"备份\"],[\"丁\",\"手改\"]]"),draft.blocks.at("/1/rows"));
        assertEquals(JSON.readTree("{\"2-1\":true}"),draft.blocks.at("/1/manual"));
        assertTrue(draft.risks.stream().anyMatch(s->s.contains("手工")));
        assertEquals(3,draft.changes.size());assertEquals(5,t.get("rows").size());
    }
    @Test void invalidCoordinatesAndDeletingAllColumnsDoNotPartiallyApply(){
        heading("清单");table("","名称/说明","一/甲","二/乙");
        for(String op:List.of("{'op':'deleteRow','id':'b1','row':0}","{'op':'deleteColumn','id':'b1','column':-1}",
            "{'op':'deleteRow','id':'b1','row':3}","{'op':'deleteColumn','id':'b1','column':'1'}",
            "{'op':'deleteColumn','id':'b1','column':0},{'op':'deleteColumn','id':'b1','column':1}")){
            assertThrows(IllegalArgumentException.class,()->edit("{'op':'deleteRow','id':'b1','row':1},"+op));
            assertEquals(3,blocks.at("/1/rows").size());
        }
    }
    @Test void removesDefinitionAndFieldsWithExactIdAndPreservesSharedChecks()throws Exception{
        heading("3 需求");item("paragraph","需求编号：A-1");item("paragraph","条件：已登录");
        item("paragraph","输出：原记录");item("paragraph","需求编号：A-10。保留本条");
        item("paragraph","其他手工备注提到了 A-1，需保留。");
        heading("4 合格性规定");
        table("","验证编号/需求编号/验证方法/预期结果","V-1/A-1/核对/1条","V-2/A-1、A-10/手改/两条记录");
        heading("5 需求追踪");table("","需求编号/验证编号","A-1/V-1、V-2","A-10/V-2");
        var draft=edit("{'op':'deleteRequirement','requirementId':'A-1'}");
        assertEquals("需求编号：A-10。保留本条",draft.blocks.at("/1/text").asText());
        assertTrue(draft.blocks.at("/2/text").asText().contains("手工备注"));
        assertEquals("A-10",draft.blocks.at("/4/rows/1/1").asText());
        assertEquals("手改",draft.blocks.at("/4/rows/1/2").asText());
        assertEquals(2,draft.blocks.at("/6/rows").size());
        assertEquals(1,SrsReview.inspect(draft.blocks).path("matched").asInt());
        assertFalse(draft.risks.isEmpty());
    }
    @Test void removingDefinitionRowCleansReferencesAndKeepsOtherRows()throws Exception{
        heading("需求");table("","需求编号/功能","A/登录","B/退出");
        heading("验证");table("","用例编号/需求编号/预期结果","C1/A/登录成功","C2/B/退出成功");
        heading("追踪");table("","需求编号/用例编号","A/C1","B/C2");
        var d=edit("{'op':'deleteRow','id':'b1','row':1}");
        assertEquals(1,SrsReview.inspect(d.blocks).path("matched").asInt());
        assertEquals(2,d.blocks.at("/3/rows").size());
        assertEquals("B",d.blocks.at("/5/rows/1/0").asText());
        assertFalse(d.blocks.toString().contains("C1"));
    }
    @Test void exactCommandsResolveWithoutAModelAndRejectAmbiguousNames()throws Exception{
        heading("清单");
        var t=table("","名称/备注/状态","甲/甲注/正常","乙/乙注/库存").put("caption","表 12　清单");
        var d=SrsEdits.generate(state,null,"删除表 12 的第 2 行，并删除表 12 的「备注」列。");
        assertEquals(JSON.readTree("[[\"名称\",\"状态\"],[\"乙\",\"库存\"]]"),d.blocks.at("/1/rows"));
        assertEquals("row",d.changes.at("/0/axis").asText());
        assertEquals("column",d.changes.at("/1/axis").asText());
        assertEquals("甲",SrsEdits.generate(state,null,"删除表12的第2条数据").blocks.at("/1/rows/1/0").asText());
        ((ArrayNode)t.at("/rows/0")).set(2,JSON.getNodeFactory().textNode("备注"));
        assertThrows(SrsDeletions.Refused.class,()->SrsEdits.generate(state,null,"删除表12的「备注」列"));
        assertTrue(SrsEdits.generate(state,r->"{\"ops\":[]}","不要删除表12的第2行").changes.isEmpty());
    }
    @Test void lastRequirementKeepsSectionAndEmptyVerificationTableWithPreview()throws Exception{
        heading("3 需求");item("paragraph","需求编号：R-01");item("paragraph","输入：单号");
        heading("4 检验");table("","检验编号/需求编号/预期结果","V-1/R-01/显示单号");
        heading("5 追踪");table("","需求编号/检验编号","R-01/V-1");
        var d=SrsEdits.generate(state,null,"删除需求 R-01，并同步清理关联的检验和追踪记录。");
        assertTrue(d.blocks.at("/1/text").asText().contains("待确认"));
        assertTrue(d.changes.toString().contains("待确认"));
        assertEquals(1,d.blocks.at("/3/rows").size());
        assertEquals(1,d.blocks.at("/5/rows").size());
        assertEquals(0,SrsReview.inspect(d.blocks).path("requirements").asInt());
    }
    @Test void uncaptionedTablesUseBodyOrderAndAssociatedRequirementColumn()throws Exception{
        heading("需求");table("","需求编号/说明","REQ-1/借阅","REQ-2/归还");
        heading("合格性检验");table("","检验编号/关联需求编号/通过判据","T1/REQ-1/记账","T2/REQ-2/结清");
        heading("追踪");table("","需求编号/检验编号","REQ-1/T1","REQ-2/T2");
        var d=SrsEdits.generate(state,null,"删除表1的第2行");
        assertEquals(2,d.blocks.at("/3/rows").size());
        assertEquals(1,SrsReview.inspect(d.blocks).path("matched").asInt());
        assertFalse(d.blocks.toString().contains("T1"));
    }
    @Test void sharedChecksWithSlashKeepSurvivingIdAndAmbiguousTextStopsDeletion()throws Exception{
        heading("需求");table("","需求编号/说明","A-1/登录","A-10/维护");
        heading("检验");var t=table("","检验编号/关联需求/通过判据","V1/A-1、A-10/验证原内容");
        ((ArrayNode)t.at("/rows/1")).set(1,JSON.getNodeFactory().textNode("A-1 / A-10"));
        heading("追踪");table("","需求编号/检验编号","A-1/V1","A-10/V1");
        var d=SrsEdits.generate(state,null,"删除需求 A-1");
        assertEquals("A-10",d.blocks.at("/3/rows/1/1").asText());
        assertEquals(1,SrsReview.inspect(d.blocks).path("matched").asInt());
        ((ArrayNode)t.at("/rows/1")).set(1,JSON.getNodeFactory().textNode("A-1（与 A-10 共用）"));
        assertThrows(SrsDeletions.Refused.class,()->SrsEdits.generate(state,null,"删除需求 A-1"));
        assertEquals(3,blocks.at("/1/rows").size());
    }
    @Test void duplicateAndUnknownIdsDoNotDeleteAnything(){
        heading("需求");table("","需求编号/内容","X-1/甲","X-1/乙");
        for(String code:List.of("X-1","X-2","X"))
            assertThrows(IllegalArgumentException.class,()->edit("{'op':'deleteRequirement','requirementId':'"+code+"'}"));
        assertEquals(3,blocks.at("/1/rows").size());
    }
    @Test void templateCleansBothDirectionsAndKeepsStableIdsAfterColumnDeletion()throws Exception{
        heading("3 需求");item("heading","能力需求").put("level",2).put("slot","3.2");
        for(int i=1;i<=3;i++){
            String slot="3.2."+i;
            item("heading","能力"+i).put("level",3).put("slot",slot).put("number",slot);
            table("capability","项目/内容","唯一编号/SRS-00"+i+"　能力"+i,"来源/USR-00"+i+"　角色",
                      "输入/数据","输出/正常","异常/无数据","检验/V-00"+i)
                    .put("slot",slot).put("caption","表 "+(i+1)+"　能力"+i);
        }
        heading("4 合格性规定");
        table("qualification","需求编号/方法/检验条件/通过判据/证据","SRS-001/测试/甲/1/V-001","SRS-002/测试/乙/2/V-002","SRS-003/测试/丙/3/V-003");
        heading("5 追踪");
        table("forward","来源/内容/位置","USR-001/甲/SRS-001，第 3.2.1 条","USR-002/乙/SRS-002，第 3.2.2 条","USR-003/丙/SRS-003，第 3.2.3 条");
        table("reverse","位置/来源/依据","SRS-001，第 3.2.1 条/USR-001/甲","SRS-002，第 3.2.2 条/USR-002/乙","SRS-003，第 3.2.3 条/USR-003/丙");
        var first=edit("{'op':'deleteColumn','id':'b9','column':1},{'op':'deleteRow','id':'b3','row':3}");
        assertEquals(3,SrsReview.inspect(first.blocks).path("matched").asInt());
        state.set("blocks",first.blocks);
        for(String op:List.of("{'op':'deleteRequirement','requirementId':'SRS-002'}","{'op':'delete','id':'b4'}")){
            var d=edit(op);
            for(String s:List.of("SRS-002","V-002","USR-002","3.2.3","能力2"))assertFalse(d.blocks.toString().contains(s),s);
            assertEquals("3.2.2",d.blocks.at("/4/number").asText());
            assertEquals("SRS-003，第 3.2.2 条",bound(d.blocks,"forward").at("/rows/2/2").asText());
            assertEquals(3,bound(d.blocks,"qualification").path("rows").size());
            assertEquals(2,SrsReview.inspect(d.blocks).path("matched").asInt());
            assertTrue(SrsReview.inspect(d.blocks).path("issues").isEmpty());
            assertTrue(d.risks.stream().anyMatch(s->s.contains("概述")));
        }
    }
}
