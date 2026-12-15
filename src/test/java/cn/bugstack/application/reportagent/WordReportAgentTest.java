package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.StructuredAiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.aspose.words.Document;
import com.aspose.words.NodeType;
import static org.junit.jupiter.api.Assertions.*;

class WordReportAgentTest {
    @TempDir Path root;
    final SrsAuthoringTest h=new SrsAuthoringTest();
    static final String OUTLINE="{\"title\":\"借阅服务试运行报告\",\"sections\":["
            +"{\"title\":\"概况\",\"goal\":\"概述试运行\",\"table\":false,\"sources\":[]},"
            +"{\"title\":\"统计\",\"goal\":\"列出登记数\",\"table\":true,\"sources\":[]}]}";
    static final String TEXT="{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"试运行登记借阅。\"}]}";
    static final String TABLE="{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"登记了100笔。\"},"
            +"{\"type\":\"table\",\"rows\":[[\"项目\",\"数量\"],[\"登记\",\"100\"]]}]}";

    JsonNode begin(StructuredAiClient client,String kind,boolean source)throws Exception{
        h.root=root;h.open(client);
        var input=h.req(null).put("documentType",kind).put("prompt","撰写借阅服务试运行情况");
        if(source)input.putArray("materialIds").add(h.service.upload("登记.md","试运行登记100笔。".getBytes()).get("id"));
        var v=h.post("",input);
        h.path+="/"+v.get("id").asText();
        return h.done(v);
    }

    @Test void correctsOnlyBadSectionAndBindsSelectedEvidenceToWord()throws Exception{
        var count=new AtomicInteger();
        var request=new AtomicReference<JsonNode>();
        var v=begin(r->{
            if("word_agent_outline".equals(r.getOperation()))return OUTLINE.replace("[]","[\"M1\"]");
            if("word_agent_grounding".equals(r.getOperation()))return "{\"corrections\":[]}";
            request.set(r.getContext());
            return count.incrementAndGet()<3?TEXT:TABLE;
        },"report",true);
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertEquals(3,count.get());
        assertTrue(request.get().has("correction"));
        assertTrue(request.get().path("materials").toString().contains("试运行登记100笔"));
        assertFalse(v.has("evidence"));
        assertTrue(v.at("/turns/0/steps").toString().contains("REJECTED"));
        var word=new Document(new ByteArrayInputStream(h.download("V0.0")));
        assertEquals(1,word.getChildNodes(NodeType.TABLE,true).getCount());
        assertTrue(word.getText().contains("登记.md"));
        assertTrue(word.getText().contains("100"));
        assertTrue(word.getText().contains("TOC"));
        assertTrue(word.getLastSection().getBody().getLastParagraph().getText().contains("登记.md"),
                "a trailing empty paragraph can create a blank last page");
    }

    @Test void retryAcrossRestartReusesAcceptedSectionsOnly()throws Exception{
        var calls=new AtomicInteger();
        var v=begin(r->{
            int n=calls.incrementAndGet();
            if(n==1)return OUTLINE;
            if(n==2)return TEXT;
            throw new IllegalStateException("HTTP 503 private payload");
        },"design",false);
        assertEquals("failed",v.path("status").asText());
        assertTrue(v.path("versions").isEmpty());assertTrue(v.path("blocks").isEmpty());
        assertFalse(v.toString().contains("private payload"));
        h.open(r->{calls.incrementAndGet();return TABLE;});
        var next=h.done(h.post("/actions",h.req(v).put("action","retry")));
        assertEquals("V0.0",next.path("currentVersion").asText(),next.toString());
        assertEquals(4,calls.get());
        assertEquals("1 概况",next.at("/blocks/0/text").asText());
    }

    @Test void semanticRoutingLimitsContextAndOperationsAndRequiresConfirmation()throws Exception{
        var target=new AtomicReference<String>();
        var outside=new AtomicReference<String>();
        var seen=new AtomicReference<JsonNode>();
        var v=begin(r->{
            switch(r.getOperation()){
                case "word_agent_outline":return OUTLINE;
                case "word_agent_section":return r.getContext().path("section").path("table").asBoolean()?TABLE:TEXT;
                case "word_agent_intent":return "{\"action\":\"edit\",\"targetId\":\""+target.get()+"\"}";
                default:
                    seen.set(r.getContext());
                    String id=outside.get()==null?seen.get().at("/blocks/1/id").asText():outside.get();
                    return "{\"answer\":\"调整说明\",\"ops\":[{\"op\":\"replace\",\"id\":\""+id+"\",\"text\":\"登记已复核。\"}]}";
            }
        },"report",false);
        target.set(v.at("/blocks/2/id").asText());
        var p=h.done(h.post("/turns",h.req(v).put("prompt","把统计那块儿说清楚些")));
        assertEquals("pending",p.path("status").asText(),p.toString());
        assertEquals(3,seen.get().path("blocks").size());
        assertEquals(v.path("blocks"),p.path("blocks"));
        var a=h.post("/actions",h.req(p).put("action","apply").put("proposalId",p.at("/pending/id").asText()));
        assertEquals("登记已复核。",a.at("/blocks/3/text").asText());
        outside.set(v.at("/blocks/1/id").asText());
        var bad=h.done(h.post("/turns",h.req(a).put("targetId",target.get()).put("prompt","这节再改一下")));
        assertFalse(bad.has("pending"));
        assertEquals(a.path("blocks"),bad.path("blocks"));
        assertEquals("V0.1",bad.path("currentVersion").asText());
    }

    @Test void checksFactChangesAgainstExactExcerptsAndRejectsUnknownCitations()throws Exception{
        var calls=new AtomicInteger();
        var v=begin(r->{
            switch(r.getOperation()){
                case "word_agent_outline":return OUTLINE.replace("[]",calls.incrementAndGet()==1?"[\"M999\"]":"[\"M1\"]");
                case "word_agent_section":return r.getContext().at("/section/table").asBoolean()?TABLE:TEXT.replace("试运行登记借阅。","未发生故障。");
                case "word_agent_grounding":
                    return "{\"corrections\":[{\"before\":\"未发生故障。\",\"after\":\"故障情况未提供。\"}]}";
                default:throw new IllegalArgumentException();
            }
        },"report",true);
        assertEquals(2,calls.get());
        assertEquals("故障情况未提供。",v.at("/blocks/1/text").asText(),v.toString());
        assertFalse(v.path("blocks").toString().contains("M999"));
        assertFalse(v.path("blocks").toString().contains("未发生故障"));
    }

    @Test void queryAndAmbiguousTargetCannotTriggerWrites()throws Exception{
        var v=begin(r->{
            switch(r.getOperation()){
                case "word_agent_outline":return OUTLINE;
                case "word_agent_section":return r.getContext().at("/section/table").asBoolean()?TABLE:TEXT;
                case "word_agent_intent":return "{\"action\":\"edit\",\"targetId\":\"unknown\"}";
                default:return "{\"ops\":[{\"op\":\"delete\",\"id\":\"x\"}]}";
            }
        },"report",false);
        var p=h.done(h.post("/turns",h.req(v).put("prompt","把那个地方再处理一下")));
        assertEquals("answer",p.at("/turns/1/outcome").asText());
        assertTrue(p.at("/turns/1/answer").asText().contains("章节"));
        var q=h.done(h.post("/turns",h.req(p).put("prompt","查看当前文档")));
        assertEquals("answer",q.at("/turns/2/outcome").asText());
        assertFalse(q.has("pending"));
        assertEquals(v.path("blocks"),q.path("blocks"));
        assertEquals(v.path("versions"),q.path("versions"));
    }

    @Test void scopedSubheadingGetsItsParentNumberInPreviewAndWord()throws Exception{
        var v=begin(r->{
            switch(r.getOperation()){
                case "word_agent_outline":return OUTLINE;
                case "word_agent_section":return r.getContext().at("/section/table").asBoolean()?TABLE:TEXT;
                default:return "{\"ops\":[{\"op\":\"insert\",\"id\":\""+r.getContext().at("/blocks/1/id").asText()
                        +"\",\"blocks\":[{\"type\":\"heading\",\"level\":2,\"text\":\"登记流程\"},{\"type\":\"paragraph\",\"text\":\"登记借阅。\"}]}]}";
            }
        },"report",false);
        var p=h.done(h.post("/turns",h.req(v).put("targetId",v.at("/blocks/0/id").asText()).put("prompt","追加登记流程子节")));
        assertEquals("1.1 登记流程",p.at("/pending/blocks/2/text").asText(),p.toString());
        var x=h.post("/actions",h.req(p).put("action","apply").put("proposalId",p.at("/pending/id").asText()));
        assertEquals(v.at("/blocks/2"),x.at("/blocks/4"));
        assertTrue(new Document(new ByteArrayInputStream(h.download("V0.1"))).getText().contains("1.1 登记流程"));
    }

    @Test void reviewLinksUnverifiedConclusionEvenWhenModelFoundNoIssue()throws Exception{
        var v=begin(r->{
            switch(r.getOperation()){
                case "word_agent_outline":return OUTLINE.replace("[]","[\"M1\"]");
                case "word_agent_section":return r.getContext().at("/section/table").asBoolean()?TABLE:TEXT.replace("试运行登记借阅。","服务总体运行平稳。");
                case "word_agent_grounding":return "{\"corrections\":[]}";
                default:throw new IllegalArgumentException();
            }
        },"report",true);
        assertEquals("ready",v.path("status").asText());
        assertEquals(v.at("/blocks/1/id"),v.at("/review/claims/0/id"));
        assertFalse(v.has("evidence"));
    }
}
