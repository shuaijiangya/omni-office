package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.SrsTemplateWord;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import cn.bugstack.application.template.WordWorkspaceStore;
import com.aspose.words.Document;
import com.aspose.words.CellVerticalAlignment;
import com.aspose.words.NodeType;
import com.aspose.words.Table;
import com.aspose.words.TableStyle;
import com.aspose.words.StyleType;
import com.aspose.words.HeaderFooter;
import com.aspose.words.HeaderFooterType;
import com.aspose.words.NumberStyle;
import com.aspose.words.ParagraphAlignment;
import com.aspose.words.Section;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class SrsAuthoringTest {
    @TempDir Path root;
    AgentReports service;
    String path="/authoring";
    static final String FIRST="{\"title\":\"图书系统软件需求规格说明\",\"blocks\":["
            +"{\"type\":\"heading\",\"level\":1,\"text\":\"图书借阅\"},"
            +"{\"type\":\"paragraph\",\"text\":\"借阅须登记。\"},"
            +"{\"type\":\"table\",\"rows\":[[\"项目\",\"期限\"],[\"借阅\",\"待确认\"]]},"
            +"{\"type\":\"heading\",\"level\":1,\"text\":\"归还\"},"
            +"{\"type\":\"paragraph\",\"text\":\"登记归还。\"}]}";
    void open(StructuredAiClient model) {
        service=new AgentReports(root.resolve("agent"),WordWorkspaceStores.open(root,Map.of()),
                new FileWordFormatTemplates(root.resolve("styles")),model);
    }
    ObjectNode req(JsonNode state) {
        return JSON.createObjectNode().put("clientTurnId",UUID.randomUUID().toString())
                .put("expectedRevision",state==null?0:state.path("revision").asLong());
    }
    JsonNode post(String action,ObjectNode body)throws Exception {
        return AgentRoutes.dispatch(service,path+action,"POST",body).json;
    }
    JsonNode get()throws Exception {return AgentRoutes.dispatch(service,path,"GET",null).json;}
    JsonNode done(JsonNode v)throws Exception {
        for(int i=0; i<600 && "running".equals(v.path("status").asText());i++) {
            Thread.sleep(50);
            v=get();
        }
        assertNotEquals("running",v.path("status").asText());
        return v;
    }
    JsonNode create()throws Exception {
        ObjectNode r=req(null).put("prompt","生成图书系统软件需求规格说明");
        JsonNode v=post("",r);
        assertEquals(v.path("id"),post("",r).path("id"));
        path+="/"+v.required("id").asText();
        v=done(v);
        assertEquals("V0.0",v.path("currentVersion").asText(),v.toString());
        return v;
    }
    byte[] download(String version)throws Exception{
        return AgentRoutes.dispatch(service,path+"/versions/"+version+"/document.docx","GET",null).file;
    }
    @Test void noAttachmentsAndTargetedFollowupKeepWordHistoryAcrossRestarts()throws Exception {
        var replies=new ArrayDeque<String>(); replies.add(FIRST);
        open(r->replies.remove());
        JsonNode v=create(); byte[] original=download("V0.0");
        assertTrue(WordDocuments.parse(original,"first.docx").toString().contains("借阅须登记"));
        String pid=v.at("/blocks/1/id").asText();
        replies.add("{\"answer\":\"补充办理要求\",\"ops\":[{\"op\":\"replace\",\"id\":\""+pid+"\",\"text\":\"借阅须登记并核验读者证。\"}]}");
        ObjectNode request=req(v).put("prompt","借阅时还要核对读者证");
        JsonNode next=done(post("/turns",request));
        assertEquals("V0.1",next.path("currentVersion").asText(),next.toString());
        assertEquals(2,post("/turns",request).path("versions").size());
        assertThrows(ConcurrentModificationException.class,()->post("/turns",req(v).put("prompt","过期写入")));
        assertTrue(WordDocuments.parse(download("V0.1"),"next.docx").toString().contains("核验读者证"));
        assertEquals(v.at("/blocks/2"),next.at("/blocks/2"));
        replies.add("{\"answer\":\"有借阅和归还两章。\",\"ops\":[]}");
        JsonNode q=done(post("/turns",req(next).put("prompt","有哪些章节？")));
        assertEquals(2,q.path("versions").size());
        assertTrue(q.path("turns").toString().contains("有借阅和归还"));
        open(null);
        assertEquals(2,get().path("versions").size());
        assertArrayEquals(original,download("V0.0"));
        JsonNode pending=post("/actions",req(q).put("action","restore").put("version","V0.0"));
        assertEquals("pending",pending.path("status").asText());
        JsonNode restored=done(post("/actions",req(pending).put("action","apply").put("proposalId",pending.at("/pending/id").asText())));
        assertEquals("V0.2",restored.path("currentVersion").asText());
        assertEquals(v.path("blocks"),restored.path("blocks"));
        JsonNode published=done(post("/actions",req(restored).put("action","publish")));
        assertEquals("V1.0",published.path("currentVersion").asText());
        assertEquals("V1.0",done(post("/actions",req(published).put("action","publish"))).path("currentVersion").asText());
        assertArrayEquals(original,download("V0.0"));
    }
    @Test void unprovidedReferencesAndRedundantTitleNeverEnterTheInitialWord()throws Exception {
        open(r->"{\"title\":\"图书系统软件需求规格说明\",\"blocks\":["
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"图书系统软件需求规格说明\"},"
                +"{\"type\":\"heading\",\"level\":2,\"text\":\"2 引用文件\"},"
                +"{\"type\":\"table\",\"rows\":[[\"文件编号\"],[\"FAKE-001\"]]},"
                +"{\"type\":\"heading\",\"level\":2,\"text\":\"3 需求\"},"
                +"{\"type\":\"paragraph\",\"text\":\"系统可用性达到99.9%。\"}]}");
        var v=create();
        assertEquals("2 引用文件",v.at("/blocks/0/text").asText());
        assertEquals(1,v.at("/blocks/2/level").asInt());
        assertFalse(v.path("blocks").toString().contains("FAKE-001"));
        assertTrue(v.at("/blocks/3/text").asText().contains("待确认"));
        assertFalse(WordDocuments.parse(download("V0.0"),"first.docx").toString().contains("FAKE-001"));
    }
    @Test void srsWordRepeatsHeadersAndKeepsShortRowsTogetherWithRomanContents()throws Exception {
        open(r->FIRST);
        create();
        var doc=new com.aspose.words.Document(new java.io.ByteArrayInputStream(download("V0.0")));
        var table=(com.aspose.words.Table)doc.getChild(com.aspose.words.NodeType.TABLE,0,true);
        assertTrue(table.getFirstRow().getRowFormat().getHeadingFormat());
        assertFalse(table.getLastRow().getRowFormat().getAllowBreakAcrossPages());
        assertEquals(com.aspose.words.NumberStyle.UPPERCASE_ROMAN,doc.getSections().get(1).getPageSetup().getPageNumberStyle());
    }
    @Test void coverHasNoFooterAndHeadersAndRemainingPageNumbersAreCentered()throws Exception {
        open(r->FIRST);create();
        Document doc=new Document(new java.io.ByteArrayInputStream(download("V0.0")));
        assertEquals(3,doc.getSections().getCount());
        for(int i=0;i<3;i++){
            Section section=doc.getSections().get(i);
            HeaderFooter footer=section.getHeadersFooters().getByHeaderFooterType(HeaderFooterType.FOOTER_PRIMARY);
            if(i==0)assertNull(footer,"cover must not contain a footer");
            else {
                assertNotNull(footer);
                assertTrue(footer.getRange().getText().contains("PAGE"));
                assertEquals(ParagraphAlignment.CENTER,footer.getFirstParagraph().getParagraphFormat().getAlignment());
                assertEquals(i==1?NumberStyle.UPPERCASE_ROMAN:NumberStyle.ARABIC,section.getPageSetup().getPageNumberStyle());
                assertEquals(1,section.getPageSetup().getPageStartingNumber());
            }
            HeaderFooter header=section.getHeadersFooters().getByHeaderFooterType(HeaderFooterType.HEADER_PRIMARY);
            if(header==null)header=doc.getFirstSection().getHeadersFooters().getByHeaderFooterType(HeaderFooterType.HEADER_PRIMARY);
            assertTrue(header.getText().contains("图书系统软件需求规格说明"));
            assertEquals(ParagraphAlignment.CENTER,header.getFirstParagraph().getParagraphFormat().getAlignment());
        }
    }
    @Test void currentDraftPreviewAndDownloadIncludeManualChangesWithoutPublishing()throws Exception {
        open(r->FIRST);var v=create();byte[] original=download("V0.0");
        var m=post("/actions",req(v).put("action","manual").put("id",v.at("/blocks/1/id").asText()).put("text","只属于工作稿的登记规则"));
        String draft=path+"/working/"+m.get("revision").asText();
        byte[] bytes=AgentRoutes.dispatch(service,draft+"/document.docx","GET",null).file;
        assertTrue(WordDocuments.parse(bytes,"current.docx").toString().contains("只属于工作稿的登记规则"));
        byte[] pdf=AgentRoutes.dispatch(service,draft+"/preview.pdf","GET",null).file;
        try(var doc=org.apache.pdfbox.Loader.loadPDF(pdf)){
            assertTrue(new org.apache.pdfbox.text.PDFTextStripper().getText(doc).replaceAll("\\s","").contains("只属于工作稿的登记规则"));
        }
        assertEquals(1,get().get("versions").size());
        assertArrayEquals(original,download("V0.0"));
        post("/actions",req(m).put("action","save"));
        assertThrows(ConcurrentModificationException.class,()->AgentRoutes.dispatch(service,draft+"/document.docx","GET",null));
    }
    @Test void layoutRefreshIsExplicitAndDoesNotRewriteOldVersions()throws Exception {
        open(r->FIRST);var v=create();byte[] original=download("V0.0");
        var store=WordWorkspaceStores.open(root,Map.of());
        var state=store.get(WordWorkspaceStore.Kind.REPORT,"srs-authoring",v.get("id").asText());
        state.put("layoutRevision",3); // Last release before the plain, centered SRS tables.
        store.write(WordWorkspaceStore.Change.update(WordWorkspaceStore.Kind.REPORT,"srs-authoring",v.get("id").asText(),state));
        assertTrue(get().path("layoutOutdated").asBoolean());
        var next=post("/actions",req(v).put("action","save"));
        assertEquals("V0.1",next.path("currentVersion").asText());
        assertEquals(v.path("blocks"),next.path("blocks"));
        assertFalse(next.path("layoutOutdated").asBoolean());
        assertEquals(2,post("/actions",req(next).put("action","save")).path("versions").size());
        assertArrayEquals(original,download("V0.0"));
    }
    @Test void distinguishesBrokenTracePairsFromSuggestionsWithoutChangingTheVersion()throws Exception {
        open(r->"{\"title\":\"图书系统软件需求规格说明\",\"blocks\":["
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"3 需求\"},"
                +"{\"type\":\"paragraph\",\"text\":\"需求编号：L-01 登录登记\"},"
                +"{\"type\":\"paragraph\",\"text\":\"需求编号：L-02 查询记录\"},"
                +"{\"type\":\"paragraph\",\"text\":\"响应时间待确认\"},"
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"4 合格性规定\"},"
                +"{\"type\":\"table\",\"rows\":[[\"验证编号\",\"需求编号\",\"验证方法\"],[\"V-01\",\"L-01\",\"测试\"],[\"V-02\",\"L-02\",\"演示\"]]},"
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"5 需求可追踪性\"},"
                +"{\"type\":\"table\",\"rows\":[[\"需求编号\",\"验证编号\"],[\"L-01\",\"V-01\"],[\"L-02\",\"V-01\"]]}]}");
        var v=create();var report=get().path("review");
        assertEquals(2,report.path("requirements").asInt());
        assertEquals(1,report.path("matched").asInt());
        assertEquals(1,report.path("pending").size());
        assertTrue(report.path("issues").toString().contains("L-02"));
        assertTrue(report.path("issues").toString().contains(v.at("/blocks/7/id").asText()));
        var corrected=post("/actions",req(v).put("action","manual").put("id",v.at("/blocks/7/id").asText())
                .put("row",2).put("column",1).put("text","V-02"));
        assertEquals(2,corrected.at("/review/matched").asInt());
        assertTrue(corrected.at("/review/issues").isEmpty());
        assertEquals("V0.0",get().path("currentVersion").asText());
        var saved=AgentRoutes.dispatch(service,path+"/versions/V0.0","GET",null).json;
        assertEquals(1,saved.at("/review/matched").asInt());
    }
    @Test void supportsOneToManyTestIdsAndFindsReferencesWithoutABodyDefinition() throws Exception {
        open(r->"{\"title\":\"图书系统软件需求规格说明\",\"blocks\":["
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"功能需求\"},"
                +"{\"type\":\"table\",\"rows\":[[\"需求编号\",\"功能\"],[\"LIB-1\",\"登记\"]]},"
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"验证方法\"},"
                +"{\"type\":\"table\",\"rows\":[[\"验证编号\",\"需求编号\",\"预期结果\"],[\"T-1\",\"LIB-1\",\"已登记\"],[\"T-2\",\"LIB-1\",\"已提醒\"]]},"
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"需求追踪\"},"
                +"{\"type\":\"table\",\"rows\":[[\"验证编号\",\"需求编号\"],[\"T-1、T-2\",\"LIB-1\"],[\"T-3\",\"LIB-2\"]]}]}");
        var review=create().path("review");
        assertEquals(1,review.path("matched").asInt());
        assertEquals(1,review.path("issues").size());
        assertTrue(review.at("/issues/0/message").asText().contains("LIB-2"));
    }
    @Test void manualBlankAndMixedDeletionRequireExplicitConfirmation()throws Exception {
        var replies=new ArrayDeque<String>(); replies.add(FIRST); open(r->replies.remove());
        JsonNode v=create();
        String tid=v.at("/blocks/2/id").asText(), hid=v.at("/blocks/3/id").asText();
        JsonNode m=post("/actions",req(v).put("action","manual").put("id",tid).put("row",1).put("column",1).put("text",""));
        assertEquals("",m.at("/blocks/2/rows/1/1").asText("missing"));
        replies.add("{\"ops\":[{\"op\":\"cell\",\"id\":\""+tid+"\",\"row\":1,\"column\":1,\"text\":\"14 天\"}]}");
        JsonNode p=done(post("/turns",req(m).put("prompt","补空格")));
        assertEquals("pending",p.path("status").asText());
        assertEquals(m.path("blocks"),p.path("blocks"));
        assertThrows(ConcurrentModificationException.class,()->post("/actions",req(p).put("action","apply").put("proposalId","bad")));
        JsonNode k=post("/actions",req(p).put("action","discard").put("proposalId",p.at("/pending/id").asText()));
        assertEquals(1,k.path("versions").size());
        replies.add("{\"ops\":[{\"op\":\"appendRow\",\"id\":\""+tid+"\",\"values\":[\"续借\",\"7 天\"]},{\"op\":\"delete\",\"id\":\""+hid+"\"}]}");
        JsonNode mixed=done(post("/turns",req(k).put("prompt","增加续借并删除归还章节")));
        assertEquals("pending",mixed.path("status").asText());
        assertEquals(k.path("blocks"),mixed.path("blocks"));
        JsonNode result=done(post("/actions",req(mixed).put("action","apply").put("proposalId",mixed.at("/pending/id").asText())));
        assertEquals("V0.1",result.path("currentVersion").asText());
        assertEquals(3,result.path("blocks").size());
        assertEquals("续借",result.at("/blocks/2/rows/2/0").asText());
    }
    @Test void badOperationsAndModelFailuresCannotPublishPartialRevisions()throws Exception {
        var replies=new ArrayDeque<String>(); replies.add(FIRST); open(r->replies.remove());
        JsonNode v=create();
        replies.add("{\"ops\":[{\"op\":\"delete\",\"id\":\"absent\"}]}");
        JsonNode f=done(post("/turns",req(v).put("prompt","修改表格")));
        assertEquals("failed",f.path("status").asText());
        assertEquals(v.path("blocks"),f.path("blocks"));
        assertEquals(1,f.path("versions").size());
        replies.add("{\"answer\":\"无变化\",\"ops\":[]}");
        JsonNode recovered=done(post("/actions",req(f).put("action","retry")));
        assertEquals("ready",recovered.path("status").asText());
        assertEquals("V0.0",recovered.path("currentVersion").asText());
    }
    @Test void cancelledGenerationCannotWriteWhenLateModelResponseArrives()throws Exception {
        var blocked=new CountDownLatch(1);var release=new CountDownLatch(1);
        open(r->{blocked.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){throw new RuntimeException(e);}return FIRST;});
        var r=post("",req(null).put("prompt","生成图书系统需求规格说明"));
        path+="/"+r.get("id").asText();assertTrue(blocked.await(3,TimeUnit.SECONDS));
        post("/actions",req(r).put("action","cancel"));release.countDown();
        assertEquals(0,get().path("versions").size());
        assertNotEquals("running",get().path("status").asText());
    }
    @Test void queryCannotWriteEvenIfModelReturnsChanges()throws Exception {
        var replies=new ArrayDeque<String>();replies.add(FIRST);open(r->replies.remove());
        var v=create();
        replies.add("{\"answer\":\"没有\",\"ops\":[{\"op\":\"replace\",\"id\":\""+v.at("/blocks/1/id").asText()+"\",\"text\":\"错误修改\"}]}");
        var result=done(post("/turns",req(v).put("prompt","还有哪些接口没有来源？")));
        assertEquals(v.path("blocks"),result.path("blocks"));
        assertEquals("V0.0",result.path("currentVersion").asText());
        assertEquals("ready",result.path("status").asText());
    }
    @Test void conflictingBusinessKeyCannotDuplicateAManuallyEditedRow()throws Exception {
        var replies=new ArrayDeque<String>();replies.add(FIRST.replace("项目","接口编号").replace("[\"借阅\",","[\"IF-01\","));
        open(r->replies.remove());var v=create();
        String table=v.at("/blocks/2/id").asText();
        var m=post("/actions",req(v).put("action","manual").put("id",table).put("row",1).put("column",1).put("text","一周"));
        replies.add("{\"ops\":[{\"op\":\"appendRow\",\"id\":\""+table+"\",\"values\":[\"IF-01\",\"两周\"]}]}");
        var result=done(post("/turns",req(m).put("prompt","补充这个接口")));
        assertEquals(m.path("blocks"),result.path("blocks"));
        assertEquals("V0.0",result.path("currentVersion").asText());
        assertTrue(result.path("turns").toString().contains("IF-01"));
    }
    @Test void auditsAreReadOnlyAndOnlySelectedServerChangesCanBecomeAVersion()throws Exception{
        var replies=new ArrayDeque<String>();replies.add(FIRST);
        open(r->{
            if(!r.getOperation().equals("srs_draft")){
                assertEquals("srs_review",r.getOperation());
                assertTrue(r.getContext().has("review"));
            }
            return replies.remove();
        });
        var v=create();String p=v.at("/blocks/1/id").asText(),table=v.at("/blocks/2/id").asText();
        var m=post("/actions",req(v).put("action","manual").put("id",p).put("text","人工确认借阅。"));
        replies.add("{\"findings\":[{\"id\":\""+p+"\",\"reason\":\"缺少登记结果\",\"ops\":[{\"op\":\"replace\",\"id\":\""+p+"\",\"text\":\"人工确认借阅并登记。\"}]},"
                +"{\"id\":\""+table+"\",\"row\":1,\"column\":0,\"reason\":\"补充类型\",\"ops\":[{\"op\":\"cell\",\"id\":\""+table+"\",\"row\":1,\"column\":0,\"text\":\"普通借阅\"}]},"
                +"{\"id\":\""+table+"\",\"row\":1,\"column\":1,\"reason\":\"期限由谁批准？\",\"ops\":[]}]}");
        var a=done(post("/actions",req(m).put("action","audit")));
        assertEquals("ready",a.path("status").asText());
        assertEquals(3,a.at("/audit/findings").size());
        assertTrue(a.at("/audit/findings/0/risks").toString().contains("手工"));
        assertEquals(1,a.at("/audit/findings/1/changes/0/row").asInt(-1));
        assertFalse(a.at("/audit/findings/1").has("ops"));
        assertEquals(m.path("blocks"),get().path("blocks"));
        assertEquals("V0.0",a.path("currentVersion").asText());
        open(null);
        var request=req(a).put("action","adopt").put("auditId",a.at("/audit/id").asText());
        request.putArray("keys").add(a.at("/audit/findings/2/key").asText());
        assertThrows(IllegalArgumentException.class,()->post("/actions",request));
        request.putArray("keys").add(a.at("/audit/findings/1/key").asText());
        request.put("text","不采纳外部冒充的建议正文");
        var applied=post("/actions",request);
        assertEquals("V0.1",applied.path("currentVersion").asText());
        assertEquals("普通借阅",applied.at("/blocks/2/rows/1/0").asText());
        assertEquals(m.at("/blocks/1"),applied.at("/blocks/1"));
        assertFalse(applied.has("audit"));
        assertEquals(2,post("/actions",request).path("versions").size());
        assertTrue(WordDocuments.parse(download("V0.1"),"new.docx").toString().contains("普通借阅"));
        assertFalse(WordDocuments.parse(download("V0.0"),"old.docx").toString().contains("普通借阅"));
        assertThrows(ConcurrentModificationException.class,()->post("/actions",request.put("clientTurnId",UUID.randomUUID().toString())));
    }
    @Test void retryOfAuditCannotTurnIntoAnEditOrApplyToNewText()throws Exception{
        var messages=new ArrayDeque<String>();messages.add(FIRST);
        open(r->{if(messages.isEmpty())throw new IllegalStateException("offline");
            if(!r.getOperation().equals("srs_draft"))assertEquals("srs_review",r.getOperation());
            return messages.remove();});
        var v=create();String p=v.at("/blocks/1/id").asText();
        var failed=done(post("/actions",req(v).put("action","audit")));
        assertEquals("failed",failed.path("status").asText());
        messages.add("{\"findings\":[{\"id\":\""+p+"\",\"reason\":\"补充条件\",\"ops\":[{\"op\":\"replace\",\"id\":\""+p+"\",\"text\":\"新内容。\"}]}]}");
        var audited=done(post("/actions",req(failed).put("action","retry")));
        assertEquals(1,audited.at("/audit/findings").size());
        var changed=post("/actions",req(audited).put("action","manual").put("id",p).put("text","另一处手改。"));
        assertFalse(changed.has("audit"));
        var request=req(changed).put("action","adopt").put("auditId",audited.at("/audit/id").asText());
        request.putArray("keys").add(audited.at("/audit/findings/0/key").asText());
        assertThrows(ConcurrentModificationException.class,()->post("/actions",request));
        assertEquals("V0.0",get().path("currentVersion").asText());
    }
    @Test void invalidAuditCannotDeleteSectionsOrInventEvidence()throws Exception{
        var messages=new ArrayDeque<String>();messages.add(FIRST);open(r->messages.remove());
        var v=create();String h=v.at("/blocks/3/id").asText();
        messages.add("{\"findings\":[{\"id\":\"ghost\",\"reason\":\"无原文\",\"ops\":[]}]}");
        messages.add("{\"findings\":[{\"id\":\""+h+"\",\"reason\":\"删除\",\"ops\":[{\"op\":\"delete\",\"id\":\""+h+"\"}]}]}");
        var result=done(post("/actions",req(v).put("action","audit")));
        assertEquals("failed",result.path("status").asText());
        assertFalse(result.has("audit"));
        assertEquals(v.path("blocks"),result.path("blocks"));
    }
    @Test void interfaceReferencesAreNotDefinitionsAndVerificationMustBeObservable()throws Exception{
        var blocks=JSON.readTree("[{\"id\":\"def\",\"text\":\"需求编号：IM-001\"},"
                +"{\"id\":\"if\",\"rows\":[[\"接口编号\",\"需求编号\",\"调用方\"],[\"I-1\",\"IM-001\",\"平台\"]]},"
                +"{\"id\":\"h\",\"level\":1,\"text\":\"4 合格性规定\"},"
                +"{\"id\":\"validation\",\"rows\":[[\"需求编号\",\"验证编号\",\"验证方法\",\"预期结果\"],[\"IM-001\",\"T1\",\"计算测试\",\"计算结果正确，异常返回提示\"]]},"
                +"{\"id\":\"trace\",\"level\":1,\"text\":\"5 需求追踪\"},"
                +"{\"id\":\"tr\",\"rows\":[[\"需求编号\",\"验证编号\"],[\"IM-001\",\"T1\"]]}]");
        var r=SrsReview.inspect(blocks);
        assertTrue(r.path("issues").isEmpty());
        assertEquals(1,r.path("matched").asInt());
        assertEquals(1,r.path("business").size());
        assertEquals("validation",r.at("/business/0/id").asText());
        assertEquals(3,r.at("/business/0/column").asInt());
    }
    @Test void secondVerificationForOneRequirementCanBeAppendedToBothTables()throws Exception{
        var messages=new ArrayDeque<String>();
        messages.add("{\"title\":\"核对\",\"blocks\":[{\"type\":\"heading\",\"level\":1,\"text\":\"需求\"},"
                +"{\"type\":\"paragraph\",\"text\":\"需求编号：A-1\"},{\"type\":\"heading\",\"level\":1,\"text\":\"验证\"},"
                +"{\"type\":\"table\",\"rows\":[[\"需求编号\",\"验证编号\",\"预期结果\"],[\"A-1\",\"T1\",\"已登记\"]]},"
                +"{\"type\":\"heading\",\"level\":1,\"text\":\"追踪\"},{\"type\":\"table\",\"rows\":[[\"需求编号\",\"验证编号\"],[\"A-1\",\"T1\"]]}]}");
        open(r->messages.remove());var v=create();
        messages.add("{\"ops\":[{\"op\":\"appendRow\",\"id\":\""+v.at("/blocks/3/id").asText()+"\",\"values\":[\"A-1\",\"T2\",\"拒绝登记\"]},"
                +"{\"op\":\"appendRow\",\"id\":\""+v.at("/blocks/5/id").asText()+"\",\"values\":[\"A-1\",\"T2\"]}]}");
        var next=done(post("/turns",req(v).put("prompt","为 A-1 增加反例 T2 并追踪")));
        assertEquals(3,next.at("/blocks/3/rows").size());
        assertEquals(3,next.at("/blocks/5/rows").size());
        assertTrue(next.at("/review/issues").isEmpty());
    }

    @Test void batchCorrectionsAreAtomicAndPreserveManualProtection()throws Exception{
        open(r->FIRST);var v=create();
        var edit=req(v).put("action","manual");
        var items=edit.putArray("edits");
        items.addObject().put("id",v.at("/blocks/1/id").asText()).put("text","出示借阅证。");
        var cell=items.addObject().put("id",v.at("/blocks/2/id").asText()).put("row",2).put("column",1).put("text","一周");
        assertThrows(IllegalArgumentException.class,()->post("/actions",edit));
        assertEquals(v.path("blocks"),get().path("blocks"));
        cell.put("row",1);
        JsonNode m=post("/actions",edit);
        assertEquals("出示借阅证。",m.at("/blocks/1/text").asText());
        assertTrue(m.at("/blocks/1/manual/text").asBoolean());
        assertTrue(m.at("/blocks/2/manual/1-1").asBoolean());
        assertEquals("一周",m.at("/blocks/2/rows/1/1").asText());
        assertEquals(v.path("revision").asLong()+1,m.path("revision").asLong());
        assertEquals(2,m.at("/turns/1/changes").size());
        assertEquals("V0.0",m.path("currentVersion").asText());
    }

    @Test void chineseParagraphsAndVerificationCellsUseCjkBreakingAndMoreSpaceForEvidence()throws Exception{
        open(r->FIRST.replace("[\"项目\",\"期限\"],[\"借阅\",\"待确认\"]",
                "[\"需求编号\",\"验证编号\",\"验证方法\",\"预期结果\"],[\"R-1\",\"V-1\",\"提交借阅单\",\"正常登记。\"]"));
        create();
        var d=new Document(new java.io.ByteArrayInputStream(download("V0.0")));
        var p=(com.aspose.words.Paragraph)d.getLastSection().getBody().getChildNodes(com.aspose.words.NodeType.PARAGRAPH,true)
                .toArray()[1];
        var table=(com.aspose.words.Table)d.getChild(com.aspose.words.NodeType.TABLE,0,true);
        var cells=table.getLastRow().getCells();
        assertEquals(2052,p.getRuns().get(0).getFont().getLocaleIdFarEast());
        assertTrue(p.getParagraphFormat().getFarEastLineBreakControl());
        assertEquals(2052,cells.get(3).getFirstParagraph().getRuns().get(0).getFont().getLocaleIdFarEast());
        assertTrue(cells.get(2).getCellFormat().getPreferredWidth().getValue()>cells.get(0).getCellFormat().getPreferredWidth().getValue());
    }

    @Test void auditSuppressesCleanChecksAndPreservesExplicitWording()throws Exception{
        var replies=new ArrayDeque<String>();replies.add(FIRST);open(r->replies.remove());
        var v=create();String p=v.at("/blocks/1/id").asText();
        replies.add("{\"ops\":[{\"op\":\"replace\",\"id\":\""+p+"\",\"text\":\"凭证登记。\"}]}");
        var changed=done(post("/turns",req(v).put("prompt","请精确写入以下文字：凭证登记。")));
        replies.add("{\"findings\":[{\"id\":\""+p+"\",\"reason\":\"两者一致，无矛盾。\",\"ops\":[]},"
                +"{\"id\":\""+p+"\",\"reason\":\"换一种表达\",\"ops\":[{\"op\":\"replace\",\"id\":\""+p+"\",\"text\":\"登记。\"}]},"
                +"{\"id\":\""+p+"\",\"reason\":\"借阅凭证由谁签发？\",\"ops\":[]}]}");
        var r=done(post("/actions",req(changed).put("action","audit")));
        assertEquals(1,r.at("/audit/findings").size());
        assertTrue(r.at("/audit/findings/0/reason").asText().contains("签发"));
        assertEquals(changed.path("blocks"),r.path("blocks"));
    }

    @Test void ignoringAndRestoringSuggestionsNeverChangesTheDraftOrCreatesAVersion()throws Exception{
        var messages=new ArrayDeque<String>();messages.add(FIRST);open(r->messages.remove());
        var v=create();String table=v.at("/blocks/2/id").asText();
        messages.add("{\"findings\":[{\"id\":\""+table+"\",\"reason\":\"补类型\",\"ops\":[{\"op\":\"cell\",\"id\":\""+table+"\",\"row\":1,\"column\":0,\"text\":\"普通借阅\"}]}]}");
        var a=done(post("/actions",req(v).put("action","audit")));
        assertEquals(1,a.at("/audit/findings/0/row").asInt(-1));
        String key=a.at("/audit/findings/0/key").asText(),audit=a.at("/audit/id").asText();
        var ignored=post("/actions",req(a).put("action","ignore").put("auditId",audit).put("key",key).put("ignored",true));
        open(null);
        assertTrue(get().at("/audit/findings/0/ignored").asBoolean());
        var attempt=req(ignored).put("action","adopt").put("auditId",audit);
        attempt.putArray("keys").add(key);
        assertThrows(IllegalArgumentException.class,()->post("/actions",attempt));
        var restored=post("/actions",req(ignored).put("action","ignore").put("auditId",audit).put("key",key).put("ignored",false));
        assertFalse(restored.at("/audit/findings/0/ignored").asBoolean());
        assertEquals(v.get("blocks"),restored.get("blocks"));
        assertEquals(v.get("versions"),restored.get("versions"));
    }

    private String importSrs(boolean valid)throws Exception{
        Document doc=new Document();
        var b=new com.aspose.words.DocumentBuilder(doc);
        b.writeln("软件需求规格说明");
        b.getParagraphFormat().setStyleName("Caption");
        b.getParagraphFormat().setSpaceBefore(24);b.writeln("签署记录");
        b.getParagraphFormat().setSpaceBefore(6);b.writeln("表 1　文档修改记录");
        b.getParagraphFormat().clearFormatting();
        for(String label:valid?List.of("范围","引用文档","需求","合格性规定","需求可追踪性","注释"):List.of("其他文档")){
            b.getParagraphFormat().setStyleName("Heading 1");b.writeln(label);
            b.getParagraphFormat().setStyleName("Normal");b.writeln("其他项目的机密示例正文");
            if(label.equals("需求")){
                for(String child:List.of("要求的状态和方式","CSCI 能力需求")){
                    b.getParagraphFormat().setStyleName("Heading 2");b.writeln(child);
                }
                b.getParagraphFormat().setStyleName("Heading 3");b.writeln("［能力名称］");
                b.getParagraphFormat().setStyleName("Normal");
                b.startTable();
                for(String label2:List.of("填写项","唯一编号／名称","来源／适用条件","输入与触发","预期行为与输出","异常与边界","指标与合格性")){
                    b.insertCell();b.write(label2);b.insertCell();b.write(label2.equals("填写项")?"需求内容":"原模板数据");b.endRow();
                }
                b.endTable();
            }
        }
        var stream=new java.io.ByteArrayOutputStream();doc.save(stream,com.aspose.words.SaveFormat.DOCX);
        return new cn.bugstack.application.template.FileWordContentTemplates(root.resolve("word-content-templates"),null,
                WordWorkspaceStores.open(root,Map.of())).importWord("测试规格.docx",".docx",stream.toByteArray()).get("templateId").asText();
    }
    @Test void invalidTemplateNeverFallsBackToUnrelatedDraft()throws Exception{
        open(null);
        var request=req(null).put("templateId",importSrs(false)).put("prompt","生成规格说明");
        assertThrows(IllegalArgumentException.class,()->post("",request));
    }
    @Test void wordTemplateBuildsLinkedTablesAndKeepsStylesAfterLibraryDeletion()throws Exception{
        var calls=new ArrayList<String>();
        open(r->{
            calls.add(r.getOperation());
            assertFalse(r.getContext().toString().contains("其他项目的机密示例正文"));
            var result=JSON.createObjectNode().put("name","借阅平台").put("overview","登记和归还图书。");
            for(String name:List.of("登记借阅","归还图书")){
                var item=result.withArray("requirements").addObject()
                    .put("name",name).put("source",name).put("condition","读者有借阅证").put("input","条码")
                    .put("behavior","记录"+name+"结果").put("exception","无效条码不登记")
                    .put("data","图书条码")
                    .put("internal","操作页向图书登记服务提交条码，返回登记结果");
                item.putArray("checks").addObject().put("test","有效条码").put("expected","记录一次");
                item.withArray("checks").addObject().put("test","无效条码").put("expected","不做登记");
            }
            return result.toString();
        });
        String template=importSrs(true);
        var request=req(null).put("templateId",template).put("prompt","借阅平台支持登记借阅和归还图书");
        var v=post("",request);path+="/"+v.get("id").asText();v=done(v);
        assertEquals("V0.0",v.path("currentVersion").asText(),v.toString());
        assertEquals(List.of("srs_template"),calls);
        assertEquals(template,v.path("templateId").asText());
        assertEquals(2,v.at("/review/matched").asInt());
        assertTrue(v.at("/review/issues").isEmpty());
        assertEquals(2,v.path("blocks").findValuesAsText("binding").stream().filter("capability"::equals).count());
        byte[] original=download("V0.0");
        var doc=new Document(new java.io.ByteArrayInputStream(original));
        assertFalse(doc.getText().contains("其他项目的机密示例正文"));
        assertFalse(doc.getText().contains("原模板数据"));
        assertTrue(doc.getText().contains("SRS-002"));
        var library=new cn.bugstack.application.template.FileWordContentTemplates(root.resolve("word-content-templates"),null,
                WordWorkspaceStores.open(root,Map.of()));
        library.delete(template);
        JsonNode first=null;
        for(JsonNode block:v.path("blocks"))if("capability".equals(block.path("binding").asText())){first=block;break;}
        var edited=post("/actions",req(v).put("action","manual").put("id",first.required("id").asText())
                .put("row",4).put("column",1).put("text","登记后提供借阅凭据。"));
        var next=post("/actions",req(edited).put("action","save"));
        assertEquals("V0.1",next.path("currentVersion").asText());
        assertTrue(new Document(new java.io.ByteArrayInputStream(download("V0.1"))).getText().contains("提供借阅凭据"));
        assertArrayEquals(original,download("V0.0"));
    }

    @Test void templateRenderUsesBlankCoverAndRefreshesToc()throws Exception{
        open(null);
        String id=importSrs(true);
        var source=java.nio.file.Files.readAllBytes(root.resolve("word-content-templates").resolve(id).resolve("source.docx"));
        var bytes=SrsTemplateWord.render(source,JSON.readTree(FIRST),"V0.2");
        var doc=new Document(new java.io.ByteArrayInputStream(bytes));
        assertEquals(3,doc.getSections().getCount());
        assertNull(doc.getFirstSection().getHeadersFooters().getByHeaderFooterType(HeaderFooterType.FOOTER_PRIMARY));
        assertTrue(doc.getText().contains("TOC"));
        assertTrue(doc.getText().contains("V0.2"));
        for(var p:doc.getFirstSection().getBody().getParagraphs())
            if(p.getText().startsWith("签署记录"))assertEquals(24.0,p.getParagraphFormat().getSpaceBefore());
    }

    @Test void plainCenteredCellsApplyToBuiltInSrs()throws Exception{
        open(r->FIRST);
        create();
        assertPlainCenteredTables(new Document(new java.io.ByteArrayInputStream(download("V0.0"))));
    }

    @Test void plainCenteredCellsOverrideTemplateAndConditionalStyleFills()throws Exception{
        open(null);
        String id=importSrs(true);
        Document template=new Document(root.resolve("word-content-templates").resolve(id).resolve("source.docx").toString());
        var sample=(Table)template.getChild(NodeType.TABLE,0,true);
        var striped=(TableStyle)template.getStyles().add(StyleType.TABLE,"自定义底纹");
        striped.getConditionalStyles().getFirstRow().getShading().setBackgroundPatternColor(java.awt.Color.BLUE);
        sample.setStyle(striped);
        var header=sample.getFirstRow().getFirstCell();
        header.getCellFormat().getShading().setBackgroundPatternColor(java.awt.Color.GRAY);
        var p=header.getFirstParagraph();
        p.getParagraphFormat().setAlignment(ParagraphAlignment.RIGHT);
        p.getParagraphFormat().setLeftIndent(12);
        p.getParagraphFormat().getShading().setBackgroundPatternColor(java.awt.Color.RED);
        p.getRuns().get(0).getFont().setColor(java.awt.Color.WHITE);
        var stream=new java.io.ByteArrayOutputStream();
        template.save(stream,com.aspose.words.SaveFormat.DOCX);
        var draft=(ObjectNode)JSON.readTree(FIRST);
        ((ObjectNode)draft.at("/blocks/2")).put("slot","3.2.1").put("binding","capability");
        var bytes=SrsTemplateWord.render(stream.toByteArray(),draft,"V0.3");
        var doc=new Document(new java.io.ByteArrayInputStream(bytes));
        assertEquals(4,doc.getChildNodes(NodeType.TABLE,true).getCount());
        var table=doc.getLastSection().getBody().getTables().get(0);
        assertEquals("自定义底纹",table.getStyleName());
        assertEquals(0,((TableStyle)table.getStyle()).getConditionalStyles().getFirstRow().getShading().getBackgroundPatternColor().getAlpha());
        assertNotEquals(java.awt.Color.WHITE,table.getFirstRow().getFirstCell().getFirstParagraph().getRuns().get(0).getFont().getColor());
        assertPlainCenteredTables(doc);
    }

    private static void assertPlainCenteredTables(Document doc)throws Exception{
        assertTrue(doc.getChildNodes(NodeType.TABLE,true).getCount()>0);
        for(Object node:doc.getChildNodes(NodeType.TABLE,true)){
            for(var row:((Table)node).getRows())for(var cell:row.getCells()){
                var cf=cell.getCellFormat();
                assertEquals(CellVerticalAlignment.CENTER,cf.getVerticalAlignment());
                assertEquals(0,cf.getShading().getBackgroundPatternColor().getAlpha());
                for(var p:cell.getParagraphs()){
                    var pf=p.getParagraphFormat();
                    assertEquals(ParagraphAlignment.CENTER,pf.getAlignment());
                    assertEquals(0,pf.getLeftIndent());
                    assertEquals(0,pf.getRightIndent());
                    assertEquals(0,pf.getFirstLineIndent());
                    assertEquals(0,pf.getShading().getBackgroundPatternColor().getAlpha());
                }
            }
        }
    }

    @Test void projectedWordTableUsesSurvivingCellsFromUploadedTemplate()throws Exception{
        open(null);
        String id=importSrs(true);
        var template=new Document(root.resolve("word-content-templates").resolve(id).resolve("source.docx").toString());
        var sample=(Table)template.getChild(NodeType.TABLE,0,true);
        sample.getRows().get(2).getCells().get(1).getFirstParagraph().getRuns().get(0).getFont().setSize(16);
        var stream=new java.io.ByteArrayOutputStream();
        template.save(stream,com.aspose.words.SaveFormat.DOCX);
        var state=(ObjectNode)JSON.readTree(FIRST);
        var t=((ObjectNode)state.at("/blocks/2")).put("id","tab").put("slot","3.2.1");
        t.withArray("rows").addArray().add("续借").add("14天");
        var d=SrsEdits.generate(state,r->"{\"ops\":[{\"op\":\"deleteColumn\",\"id\":\"tab\",\"column\":0},"
            +"{\"op\":\"deleteRow\",\"id\":\"tab\",\"row\":1}]}","删除第2行、第1列");
        state.set("blocks",d.blocks);
        var doc=new Document(new java.io.ByteArrayInputStream(SrsTemplateWord.render(stream.toByteArray(),state,"V0.1")));
        var table=doc.getLastSection().getBody().getTables().get(0);
        assertEquals(2,table.getRows().getCount());
        assertEquals(1,table.getFirstRow().getCells().getCount());
        var run=table.getLastRow().getFirstCell().getFirstParagraph().getRuns().get(0);
        assertEquals("14天",run.getText());
        assertEquals(16,run.getFont().getSize(),0.01);
        assertPlainCenteredTables(doc);
    }
    @Test void deletingLastDataRowIsPreviewedAndCanBeDiscardedOrVersioned()throws Exception{
        var replies=new ArrayDeque<String>();
        replies.add(FIRST.replace("{\"type\":\"paragraph\",\"text\":\"借阅须登记。\"},",""));
        open(r->replies.remove());
        var v=create();byte[] original=download("V0.0");
        for(String action:List.of("discard","apply")){
            replies.add("{\"ops\":[{\"op\":\"deleteRow\",\"id\":\""+v.at("/blocks/1/id").asText()+"\",\"row\":1}]}");
            var p=done(post("/turns",req(v).put("prompt","删除借阅表第2行")));
            assertEquals("pending",p.path("status").asText());
            assertEquals(2,p.at("/blocks/1/rows").size());
            assertEquals(1,p.at("/pending/blocks/1/rows").size());
            v=done(post("/actions",req(p).put("action",action).put("proposalId",p.at("/pending/id").asText())));
            if(action.equals("discard"))assertEquals(2,v.at("/blocks/1/rows").size());
        }
        assertEquals("V0.1",v.path("currentVersion").asText());
        var doc=new Document(new java.io.ByteArrayInputStream(download("V0.1")));
        var table=(Table)doc.getChild(NodeType.TABLE,0,true);
        assertEquals(1,table.getRows().getCount());
        assertTrue(table.getText().contains("期限"));
        assertArrayEquals(original,download("V0.0"));
    }
    @Test void shortCapabilityTableStaysTogetherWhileLongTablesCanFlow()throws Exception{
        open(null);
        String id=importSrs(true);
        var source=java.nio.file.Files.readAllBytes(root.resolve("word-content-templates").resolve(id).resolve("source.docx"));
        ObjectNode state=JSON.createObjectNode().put("title","图书软件需求规格说明");
        for(int length:List.of(20,1100)){
            var block=state.withArray("blocks").addObject().put("slot","3.2.1").put("binding","capability").put("caption","表 2　借阅");
            var rows=block.putArray("rows");
            rows.addArray().add("字段").add("说明");
            rows.addArray().add("行为").add("借".repeat(length));
            rows.addArray().add("检验").add("归还核对");
        }
        var doc=new Document(new java.io.ByteArrayInputStream(SrsTemplateWord.render(source,state,"V0.1")));
        var tables=doc.getLastSection().getBody().getTables();
        assertTrue(tables.get(0).getRows().get(1).getFirstCell().getFirstParagraph().getParagraphFormat().getKeepWithNext());
        assertFalse(tables.get(0).getLastRow().getFirstCell().getFirstParagraph().getParagraphFormat().getKeepWithNext());
        assertFalse(tables.get(1).getRows().get(1).getFirstCell().getFirstParagraph().getParagraphFormat().getKeepWithNext());
    }

    @Test void generatedChecksAreDistinctAndBrokenReverseLinkIsLocated()throws Exception{
        ObjectNode s=JSON.createObjectNode();s.putArray("blocks");s.putObject("template").putObject("headings");
        SrsEdits draft=SrsTemplateDraft.generate(s,r->{
            var obj=JSON.createObjectNode().put("name","库存软件").put("overview","核对库存");
            var item=obj.putArray("requirements").addObject().put("name","库存核对").put("source","核对库存，无记录返回提示")
                    .put("input","货号").put("condition","库存员").put("behavior","查询").put("data","库存")
                    .put("internal","库存服务提供余量").put("exception","无记录时提示");
            item.putArray("checks").addObject().put("test","查询存在的货号").put("expected","返回余量");
            item.withArray("checks").addObject().put("test","查询不存在的货号").put("expected","提示未找到");
            return obj.toString();
        },"核对库存，无记录返回提示");
        var review=SrsReview.inspect(draft.blocks);
        assertEquals(1,review.path("matched").asInt());
        assertTrue(review.path("issues").isEmpty());
        for(JsonNode block:draft.blocks){
            if(block.path("binding").asText().equals("qualification")){
                assertEquals(3,block.get("rows").size());
                assertNotEquals(block.at("/rows/1/4"),block.at("/rows/2/4"));
            }
            if(block.path("binding").asText().equals("reverse"))
                ((com.fasterxml.jackson.databind.node.ArrayNode)block.at("/rows/1")).set(1,JSON.getNodeFactory().textNode("USR-888"));
        }
        var broken=SrsReview.inspect(draft.blocks);
        assertEquals(0,broken.path("matched").asInt());
        assertEquals(1,broken.at("/issues/0/row").asInt());
    }

    @Test void placeholdersOnlyDoNotMakeADraft()throws Exception {
        open(r->"{\"title\":\"说明\",\"blocks\":[{\"type\":\"heading\",\"level\":1,\"text\":\"需求\"},{\"type\":\"paragraph\",\"text\":\"待确认\"}]}");
        var r=post("",req(null).put("prompt","生成需求规格说明"));
        path+="/"+r.path("id").asText();
        var v=done(r);assertEquals("failed",v.path("status").asText());assertTrue(v.path("versions").isEmpty());
    }
    @Test void cannotPublishRequiredGaps()throws Exception {
        open(r->FIRST.replace("期限","期限（必填）"));
        var v=create();
        assertThrows(IllegalArgumentException.class,()->post("/actions",req(v).put("action","publish")));
        assertEquals("V0.0",get().path("currentVersion").asText());
    }
    @Test void retryAfterManualEditKeepsTheFailedInstruction()throws Exception {
        List<String> prompts=new ArrayList<>();
        open(r->{
            prompts.add(r.getUserInstruction());
            if(prompts.size()==1)return FIRST;
            if(prompts.size()==2)throw new IllegalStateException("offline");
            return "{\"answer\":\"已检查\",\"ops\":[]}";
        });
        var v=create();var f=done(post("/turns",req(v).put("prompt","补充借阅条件")));
        var m=post("/actions",req(f).put("action","manual").put("id",v.at("/blocks/1/id").asText()).put("text","新的登记说明"));
        var result=done(post("/actions",req(m).put("action","retry")));
        assertEquals("补充借阅条件",prompts.get(2));
        assertEquals("新的登记说明",result.at("/blocks/1/text").asText());
    }
    @Test void approvedRewriteCannotLoseManualProtection()throws Exception {
        var replies=new ArrayDeque<String>();replies.add(FIRST);open(r->replies.remove());var v=create();
        var m=post("/actions",req(v).put("action","manual").put("id",v.at("/blocks/1/id").asText()).put("text","手工登记说明"));
        replies.add("{\"ops\":[{\"op\":\"rewrite\",\"blocks\":"+JSON.readTree(FIRST).get("blocks")+"}]}");
        var p=done(post("/turns",req(m).put("prompt","整篇重写")));
        var a=post("/actions",req(p).put("action","apply").put("proposalId",p.at("/pending/id").asText()));
        replies.add("{\"ops\":[{\"op\":\"replace\",\"id\":\""+a.at("/blocks/1/id").asText()+"\",\"text\":\"二次覆盖\"}]}");
        var result=done(post("/turns",req(a).put("prompt","修改借阅条件")));
        assertEquals("pending",result.path("status").asText());
    }
}
