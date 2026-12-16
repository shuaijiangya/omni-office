package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDeliveryCheck;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import cn.bugstack.application.template.importer.NativeTemplateDraft;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.atomic.*;
import java.util.zip.*;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static org.junit.jupiter.api.Assertions.*;

class TemplateAuthoringTest {
    @Test void repairCannotCopyAConstantToAnotherRecord()throws Exception{
        var rows=JSON.readTree("[[\"操作\",\"异常\"],[\"提交\",\"FORM_EMPTY\"],[\"归档\",\"FILE_LOCKED\"]]");
        assertTrue(IndependentReview.crossesRecords(rows,1,"归档时 FILE_LOCKED"));
        assertFalse(IndependentReview.crossesRecords(rows,2,"文件已锁定 FILE_LOCKED"));
        assertFalse(IndependentReview.crossesRecords(rows,1,"FORM_EMPTY 与 FILE_LOCKED_EXT"));
        assertFalse(IndependentReview.crossesRecords(rows,1,"说明表单不能为空"));
    }

    @Test void omittedOrModifiedStyleSnapshotPreventsCandidateExport()throws Exception{
        var snapshot=JSON.createObjectNode().put("styleTemplateId","SRS");
        assertThrows(ReportMission.Stopped.class,()->ReportMission.checkStyles(snapshot));
        var body=snapshot.putObject("typography").putObject("body").put("color","#163F8C");
        snapshot.put("styleSha256",SrsAuthoring.digest(JSON.writeValueAsBytes(snapshot.get("typography"))));
        ReportMission.checkStyles(snapshot);
        body.put("color","#2266CC");
        assertThrows(ReportMission.Stopped.class,()->ReportMission.checkStyles(snapshot));
    }

    @Test void replacingAnUnprovidedSourceWithAnotherDoesNotClearTheWarning(){
        String supplied="比较两个月的转化率。";
        assertEquals("运营系统",WordDraft.unsupportedAttribution("数据来源为运营系统。",supplied));
        assertEquals("销售记录",WordDraft.unsupportedAttribution("数据基于销售记录。",supplied));
        assertNull(WordDraft.unsupportedAttribution("数据基于销售记录。","请根据销售记录进行分析。"));
        assertNull(WordDraft.unsupportedAttribution("数据来自用户提供的资料。",supplied));
    }

    @Test void recheckOfCorrectedMaterialDoesNotReintroduceTheRejectedInstruction(){
        var sources=JSON.createArrayNode();
        sources.addObject().put("basisId",1).put("origin","当前要求").put("text","错误的拟议表述");
        sources.addObject().put("basisId",2).put("origin","M1").put("text","有效规则");
        var review=IndependentReview.reviewSources(sources,true);
        assertEquals(1,review.size());
        assertEquals(2,review.get(0).path("basisId").asInt());
        assertEquals(2,IndependentReview.reviewSources(sources,false).size());
    }

    @TempDir Path root;
    final SrsAuthoringTest h=new SrsAuthoringTest();
    FileWordContentTemplates library;
    JsonNode template;
    byte[] original;
    private static void row(DocumentBuilder b,int[] spans,String... values)throws Exception {
        for(int i=0;i<values.length;i++){
            b.insertCell();
            b.getCellFormat().setWidth(68.0*spans[i]);
            b.getCellFormat().getShading().setBackgroundPatternColor(new java.awt.Color(230,240,245));
            b.write(values[i]);
        }
        b.endRow();
    }

    static byte[] example(boolean design)throws Exception {
        Document doc=new Document();
        DocumentBuilder b=new DocumentBuilder(doc);
        b.moveToHeaderFooter(HeaderFooterType.HEADER_PRIMARY);b.write("工程评审稿");b.moveToDocumentStart();
        b.writeln("评估系统");
        b.getParagraphFormat().setStyleName("Heading 1");
        b.writeln(design?"5.1 CSCI 部件设计":"3.2.1 评估数据治理");
        b.getParagraphFormat().setStyleName("Heading 2");
        b.writeln(design?"评估材料上传控制类设计":"数据源管理");
        b.getParagraphFormat().setStyleName("Normal");
        b.getFont().setItalic(true);b.writeln("旧版说明。");b.getFont().setItalic(false);
        b.startTable();
        if(design){
            int[] six={1,1,1,1,1,1};
            row(b,new int[]{1,2,1,2},"类名/标识","Sample","父类/标识","Base");
            row(b,new int[]{1,5},"说明","样例类职责");
            row(b,new int[]{6},"属性");
            row(b,six,"序号","属性名称","属性类型","访问范围","属性说明","属性备注");
            row(b,six,"1","example","String","private","样例字段","-");
            row(b,new int[]{6},"方法");
            row(b,six,"序号","函数名称","函数参数","访问范围","函数返回值","功能说明");
            row(b,six,"1","test","-","public","void","样例方法");
        }else{
            row(b,new int[]{1,1,1,2,1},"序号","用例名称","用例标识","用例描述","备注");
            row(b,new int[]{1,1,1,2,1},"1","原用例","OLD","旧版操作","-");
        }
        b.endTable();
        b.getParagraphFormat().setStyleName("Heading 2");
        b.writeln(design?"输入输出说明":"数据融合");
        b.getParagraphFormat().setStyleName("Normal");b.writeln("仅处理本章。");b.writeln("删除这段。");
        b.getParagraphFormat().setStyleName("Heading 1");b.writeln("验收约束");
        b.getParagraphFormat().setStyleName("Normal");b.write("不在编辑范围。");
        var bytes=new ByteArrayOutputStream();doc.save(bytes,SaveFormat.DOCX);return bytes.toByteArray();
    }
    ObjectNode prepare(boolean design, StructuredAiClient model)throws Exception{
        h.root=root;
        h.open(model==null?null:r->"word_agent_grounding".equals(r.getOperation())?"{\"corrections\":[]}":model.generateJson(r));
        library=new FileWordContentTemplates(root.resolve("word-content-templates"),null, WordWorkspaceStores.open(root,Map.of()));
        original=example(design);
        String id=library.importWord("评估系统.docx",".docx",original).get("templateId").asText();
        template=library.read(id);
        return h.req(null).put("documentType",design?"design":"report").put("templateId",id);
    }
    JsonNode begin(ObjectNode body)throws Exception{
        var v=h.post("",body);h.path+="/"+v.get("id").asText();return h.done(v);
    }
    static String evidence(JsonNode ctx){
        var quote=ctx.path("draft").get(0);
        return "{\"checks\":[{\"item\":1,\"id\":\""+quote.get("id").asText()+"\",\"quote\":\""+
                (quote.has("cells")?quote.at("/cells/0/1/text").asText():quote.get("text").asText())+"\"}]}";
    }
    static final String CLASS="{\"blocks\":[{\"type\":\"table\",\"sourceRows\":[0,1,2,3,4,5,6,7,7],\"rows\":["
        +"[\"类名/标识\",\"MaterialController\",\"父类/标识\",\"-\"],[\"说明\",\"接收评估材料并校验任务标识。\"],[\"属性\"],"
        +"[\"序号\",\"属性名称\",\"属性类型\",\"访问范围\",\"属性说明\",\"属性备注\"],"
        +"[\"1\",\"service\",\"MaterialService\",\"private\",\"办理材料入库\",\"-\"],[\"方法\"],"
        +"[\"序号\",\"函数名称\",\"函数参数\",\"访问范围\",\"函数返回值\",\"功能说明\"],"
        +"[\"1\",\"uploadMaterial\",\"String taskId, MultipartFile file\",\"public\",\"MaterialReceipt\",\"登记并返回材料回执。\"],"
        +"[\"2\",\"getReceipt\",\"String materialId\",\"public\",\"MaterialReceipt\",\"按材料标识查询回执。\"]]}]}";
    static final String IO="{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"输入为任务标识和文件，输出为材料回执。\"},"
        +"{\"type\":\"table\",\"rows\":[[\"接口或方法\",\"输入\",\"输出\",\"异常处理\"],[\"uploadMaterial\",\"任务标识、材料文件\",\"材料回执\",\"拒绝空文件\"]]}]}";
    static final String PROSE="{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"校验失败时返回原因。\"}]}";
    private JsonNode read(String path)throws Exception{
        return AgentRoutes.dispatch(h.service,h.path+path,"GET",null).json;
    }

    @Test void regenerateUsesFrozenTemplatesAndOnlyCommitsAReviewedSubtree()throws Exception{
        var sections=new ArrayList<String>();
        var context=new AtomicReference<JsonNode>();
        var input=prepare(true,r->{
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            var title=r.getContext().at("/section/title").asText();
            boolean again=r.getOperation().equals("word_agent_regenerate");
            if(again){sections.add(title);context.set(r.getContext());}
            String body=title.contains("控制类")?CLASS:title.contains("输入输出")?IO:PROSE;
            return again?body.replace("MaterialController","ReceiptController").replace("输出为材料回执","输出为可查询的材料回执"):body;
        });
        var v=begin(input.put("templateMode","generate").put("prompt","按样表填写材料上传设计。"));
        assertEquals("ready",v.path("status").asText(),v.toString());
        var original=h.download("V0.0");
        library.delete(input.get("templateId").asText());
        String target=v.at("/blocks/0/id").asText();
        String ref=template.at("/sections/3/id").asText();
        var request=h.req(v).put("action","regenerate").put("prompt","重新设计材料回执").put("targetId",target);
        assertThrows(IllegalArgumentException.class,()->h.post("/actions",request.deepCopy().put("targetId","missing")));
        assertThrows(IllegalArgumentException.class,()->h.post("/actions",request.deepCopy().put("referenceId",template.at("/sections/1/id").asText())));
        var pending=h.done(h.post("/actions",request.put("referenceId",ref)));
        assertEquals("pending",pending.path("status").asText(),pending.toString());
        assertEquals(List.of("评估材料上传控制类设计","输入输出说明"),sections);
        assertTrue(context.get().path("reference").toString().contains("校验失败时返回原因"));
        assertEquals("按样表填写材料上传设计。",context.get().path("initialRequirements").asText());
        assertEquals(v.get("blocks"),pending.get("blocks"));
        assertEquals(target,pending.at("/pending/targetId").asText());
        assertEquals(pending,h.post("/actions",request));
        assertArrayEquals(original,h.download("V0.0"));
        var applied=h.post("/actions",h.req(pending).put("action","apply").put("proposalId",pending.at("/pending/id").asText()));
        assertEquals("V0.1",applied.get("currentVersion").asText());
        assertTrue(applied.get("blocks").toString().contains("ReceiptController"));
        assertTrue(applied.get("blocks").toString().contains("可查询的材料回执"));
        assertEquals(v.get("blocks").get(v.get("blocks").size()-1),applied.get("blocks").get(applied.get("blocks").size()-1));
        assertArrayEquals(part(original,"word/styles.xml"),part(h.download("V0.1"),"word/styles.xml"));
        assertArrayEquals(original,h.download("V0.0"));
        assertThrows(ConcurrentModificationException.class,()->h.post("/actions",h.req(v).put("action","regenerate").put("targetId",target)));
        var again=h.done(h.post("/actions",h.req(applied).put("action","regenerate").put("targetId",template.at("/sections/2/id").asText())));
        assertEquals("ready",again.get("status").asText());
        assertEquals(applied.path("versions"),again.path("versions"));
    }

    @Test void repeatedProseIsRetriedOnlyForTheAffectedSection()throws Exception{
        var attempts=new AtomicInteger();
        var paragraph=PROSE.replace("校验失败时返回原因。","为便于负责人复核，系统会记录每一次操作的时间、处理结果和来源，并在校验失败时明确返回具体原因。");
        var input=prepare(false,r->{
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            if(r.getContext().at("/section/title").asText().equals("数据源管理"))return "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"登记接口及文件来源。\"},{\"type\":\"table\",\"rows\":["
                    +"[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"1\",\"登记来源\",\"UC-01\",\"分配标识\",\"-\"]]}]}";
            return attempts.incrementAndGet()<3?paragraph:PROSE;
        });
        var v=begin(input.put("templateMode","generate").put("prompt","分章撰写设计说明。"));
        assertEquals("ready",v.get("status").asText());
        assertEquals(3,attempts.get());
        assertTrue(v.at("/turns/0/steps").toString().contains("重复"));
    }

    @Test void sourcePositionsPreservePdfPageAndOriginalSpreadsheetRow()throws Exception{
        var locations=JSON.createArrayNode();
        SourceTrace.locate(locations,JSON.readTree("{\"text\":\"原文\",\"page\":5}"),2,5,2);
        var sheet=JSON.readTree("{\"sheet\":\"登记表\",\"rows\":[[\"名称\"],[\"甲\"]],\"sheetRows\":[3,17]}");
        String raw=sheet.get("rows").toString();
        SourceTrace.locate(locations,sheet,3,8,raw.length());
        assertEquals(5,locations.at("/0/page").asInt());
        var row=locations.get(2);
        assertEquals("登记表",row.get("sheet").asText());
        assertEquals(17,row.get("row").asInt());
        assertEquals("[\"甲\"]",raw.substring(row.get("start").asInt()-8,row.get("end").asInt()-8));
    }
    @Test void tableOnlyRegenerationAndDiscardDoNotChangeUploadedOriginal()throws Exception{
        var input=prepare(false,r->{
            if(r.getOperation().equals("word_agent_coverage"))return evidence(r.getContext());
            if(r.getContext().at("/section/title").asText().equals("数据源管理"))return "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"多余段落。\"},{\"type\":\"table\",\"rows\":["
                    +"[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"1\",\"登记来源\",\"UC-01\",\"分配标识\",\"-\"]]}]}";
            return PROSE;
        });
        String target=template.at("/sections/1/id").asText();
        var pending=begin(input.put("templateMode","edit").put("targetId",template.at("/sections/2/id").asText()).put("prompt","删除段落“删除这段。”"));
        var v=h.post("/actions",h.req(pending).put("action","discard").put("proposalId",pending.at("/pending/id").asText()));
        var p=h.done(h.post("/actions",h.req(v).put("action","regenerate").put("targetId",target).put("tableOnly",true)));
        assertEquals("pending",p.path("status").asText(),p.toString());
        assertFalse(p.at("/pending/blocks").toString().contains("多余段落"));
        assertTrue(p.at("/pending/blocks").toString().contains("UC-01"));
        var discarded=h.post("/actions",h.req(p).put("action","discard").put("proposalId",p.at("/pending/id").asText()));
        assertEquals(v.path("blocks"),discarded.path("blocks"));
        assertArrayEquals(original,h.download("V0.0"));
        assertEquals("V0.0",read("/versions/V0.0/quality").get("version").asText());
        var broken=h.post("/actions",h.req(discarded).put("action","manual").put("id",discarded.at("/blocks/2/id").asText()).put("text","{{未填}}"));
        assertEquals("blocked",read("/working/"+broken.get("revision")+"/quality").get("status").asText());
        assertArrayEquals(original,h.download("V0.0"));
    }

    @Test void materialEvidenceAndQualityBelongToTheDownloadedRevisionEvenAfterLibraryRemoval()throws Exception{
        var input=prepare(false,r->{
            if("word_agent_coverage".equals(r.getOperation())){
                assertTrue(r.getContext().at("/materials/0/excerpt").asText().contains("为每批数据创建唯一标识"));
                return evidence(r.getContext());
            }
            if("word_agent_sources".equals(r.getOperation())){
                assertEquals("为每批数据创建唯一标识。",r.getContext().at("/materials/1/text").asText());
                for(var item:r.getContext().path("draft"))if(item.path("text").asText().equals("生成唯一标识"))
                    return "{\"links\":[{\"target\":"+item.get("target")+",\"source\":2},{\"target\":1,\"source\":345},{\"target\":900,\"source\":1}]}";
                return "{\"links\":[]}";
            }
            if(r.getContext().at("/section/title").asText().equals("数据源管理"))return "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"登记接口及文件来源。\"},{\"type\":\"table\",\"rows\":["
                    +"[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"1\",\"登记来源\",\"UC-01\",\"生成唯一标识\",\"待确认\"]]}]}";
            return PROSE;
        });
        var id=h.service.upload("来源.txt","登记操作规则\n为每批数据创建唯一标识。".getBytes()).get("id").asText();
        input.putArray("materialIds").add(id);
        var v=begin(input.put("templateMode","generate").put("prompt","生成数据治理说明。"));
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertFalse(v.has("evidence"));assertFalse(v.has("sourceLocations"));
        h.service.deleteMaterial(id);
        String base="/versions/V0.0";
        var trace=read(base+"/sources");
        assertEquals(1,trace.path("links").size(),trace.toString());
        var link=trace.at("/links/0");
        assertEquals("生成唯一标识",link.path("text").asText());
        assertEquals("为每批数据创建唯一标识。",link.path("quote").asText());
        assertEquals(1,link.get("row").asInt());assertEquals(3,link.get("column").asInt());
        assertEquals(2,link.at("/location/block").asInt());
        assertEquals("来源.txt",trace.at("/sources/0/name").asText());
        assertTrue(trace.at("/sources/0/excerpt").asText().contains("为每批数据创建唯一标识"));
        var quality=read(base+"/quality");
        assertEquals(v.at("/versions/0/sha256"),quality.path("sha256"));
        assertEquals("review",quality.get("status").asText());
        assertTrue(quality.get("checks").toString().contains("待确认"));
        assertEquals(v.path("revision"),h.get().path("revision"));
        var manual=h.post("/actions",h.req(v).put("action","manual").put("id",link.path("id").asText())
                .put("row",1).put("column",3).put("text","手工改写后的说明"));
        var work="/working/"+manual.path("revision").asLong();
        assertTrue(read(work+"/sources").path("links").isEmpty());
        assertEquals(0,read(work+"/quality").get("linkCount").asInt(-1));
        assertEquals(trace,read(base+"/sources"));
        assertThrows(ConcurrentModificationException.class,()->read("/working/0/quality"));
        assertEquals(manual.required("revision").asLong(),h.get().required("revision").asLong());
    }

    @Test void topicalSimilarityAloneIsNotEvidenceOfInputFieldsOrReturnValues()throws Exception{
        var state=JSON.createObjectNode();
        state.putArray("evidence").addObject().put("ref","M1").put("excerpt","仅预约发起人可取消预约。会议室预约系统支持创建预约与取消预约。");
        var chapters=JSON.createArrayNode();
        var blocks=chapters.addArray();
        blocks.addObject().put("id","p").put("text","成功时返回取消确认信息，会议室编号，预约结束时间，若取消请求发起人非预约发起人。");
        var matcher=new SourceTrace.Matcher(state,chapters);
        var links=matcher.accept(JSON.readTree("{\"links\":[{\"target\":1,\"source\":1},{\"target\":2,\"source\":2},"
                +"{\"target\":3,\"source\":2},{\"target\":4,\"source\":1}]}"));
        assertEquals(1,links.size());
        assertEquals("若取消请求发起人非预约发起人",links.at("/0/fragment").asText());
    }

    @Test void tracePositionsAreSelectedByIdAndNeverAssertUnsupportedCodesOrStaleRows()throws Exception{
        var state=JSON.createObjectNode();
        state.putArray("evidence").addObject().put("ref","M1").put("excerpt","仅发起人可取消。");
        var completed=JSON.createArrayNode();
        var blocks=completed.addArray();
        var rows=blocks.addObject().put("id","t").putArray("rows");
        rows.addArray().add("方法").add("异常");
        rows.addArray().add("cancelBooking").add("非发起人取消时返回 NOT_OWNER");
        var matcher=new SourceTrace.Matcher(state,completed);
        assertFalse(matcher.input.toString().contains("NOT_OWNER"));
        assertFalse(matcher.input.toString().contains("cancelBooking"));
        var links=matcher.accept(JSON.readTree("{\"links\":[{\"target\":1,\"source\":1,\"fragment\":\"虚构新片段\"},"
                +"{\"target\":2,\"source\":1},{\"target\":1,\"source\":1}]}"));
        assertEquals(1,links.size());
        assertEquals("非发起人取消时返回",links.at("/0/fragment").asText());
        assertEquals(1,SourceTrace.retained(blocks,links).size());
        ((com.fasterxml.jackson.databind.node.ArrayNode)rows.get(1)).set(0,JSON.getNodeFactory().textNode("otherOperation"));
        assertTrue(SourceTrace.retained(blocks,links).isEmpty());
    }
    @Test void preflightUsesTheActualChapterPlanAndMaterialExcerptsWithoutCreatingAReport()throws Exception{
        var calls=new AtomicInteger();
        var input=prepare(true,r->{calls.incrementAndGet();throw new AssertionError("preflight called the model");});
        input.remove("clientTurnId");
        input.put("templateMode","generate").put("styleTemplateId","SRS").put("prompt","编写控制类。\n补充接口；列出验证条件。");
        var bytes=("材料".repeat(3200)+"不可见尾部").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var ids=input.putArray("materialIds");
        ids.add(h.service.upload("数据说明.txt",bytes).get("id"));
        ids.add(h.service.upload("数据副本.txt",bytes).get("id"));
        var check=h.post("/preflight",input);
        assertTrue(check.path("ready").asBoolean(),check.toString());
        assertEquals(4,check.path("sections").size());
        assertEquals("heading",check.at("/sections/0/role").asText());
        assertEquals("write",check.at("/sections/1/role").asText());
        assertEquals(3,check.path("writeCount").asInt());
        assertEquals(1,check.at("/sections/1/tables").asInt());
        assertEquals(8,check.at("/sections/1/tablePlans/0/rows").asInt());
        assertTrue(check.at("/sections/1/tablePlans/0/grouped").asBoolean());
        assertTrue(check.at("/sections/1/tablePlans/0/headers").isMissingNode());
        assertFalse(check.toString().contains("样例方法"));
        assertEquals(3,check.path("requirements").size());
        assertEquals("列出验证条件。",check.at("/requirements/2").asText());
        assertEquals(0,check.path("styleTemplateRevision").asInt(-1));
        assertEquals(6000,check.at("/sources/0/excerpt").asText().length());
        assertTrue(check.at("/sources/0/truncated").asBoolean());
        assertEquals("M1",check.at("/sources/1/duplicateOf").asText());
        assertFalse(check.toString().contains("不可见尾部"));
        assertFalse(check.has("templateBlocks"));
        assertEquals(0,calls.get());
        assertTrue(h.get().path("documents").isEmpty());
    }

    @Test void preflightDistinguishesReadOnlyChaptersAndChecksTheSameRevisionsAsCreation()throws Exception{
        var input=prepare(false,null).put("templateMode","edit").put("prompt","参照最后一章补充本节")
                .put("targetId",template.at("/sections/0/id").asText()).put("referenceId",template.at("/sections/3/id").asText());
        var check=h.post("/preflight",input);
        assertTrue(check.path("ready").asBoolean());
        assertEquals("target",check.at("/sections/2/role").asText());
        assertEquals("reference",check.at("/sections/3/role").asText());
        assertEquals(1,check.get("targetTables").asInt());
        assertEquals("用例标识",check.at("/sections/1/tablePlans/0/headers/2").asText());
        assertFalse(check.toString().contains("原用例"));
        var limited=h.post("/preflight",input.deepCopy().put("targetId",template.at("/sections/2/id").asText()));
        assertEquals(0,limited.get("targetTables").asInt());
        assertEquals(1,limited.get("tableCount").asInt());
        assertEquals("keep",limited.at("/sections/1/role").asText());
        assertEquals(0,check.path("templateRevision").asInt(-1));
        assertThrows(ConcurrentModificationException.class,()->h.post("/preflight",input.put("templateRevision",1)));
        input.remove("templateRevision");
        assertThrows(IllegalArgumentException.class,()->h.post("/preflight",input.put("referenceId",template.at("/sections/2/id").asText())));
        assertTrue(h.get().path("documents").isEmpty());
    }

    @Test void appliesAndFreezesLibraryTypographyWithoutChangingTheSource()throws Exception{
        var input=prepare(true,r->{
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            String title=r.getContext().at("/section/title").asText();
            if(title.contains("控制类"))return CLASS;
            return title.contains("输入输出")?IO:PROSE;
        });
        var styles=new cn.bugstack.application.template.FileWordFormatTemplates(root.resolve("styles"));
        var style=styles.read("SRS").deepCopy().put("name","蓝色标题");
        ((ObjectNode)style.at("/rules/heading1/color")).put("value","#153C87");
        var h1=(ObjectNode)style.at("/rules/heading1");
        h1.putObject("spaceBeforePt").put("enabled",true).put("severity","提示").put("value",9);
        h1.putObject("lineSpacing").put("enabled",true).put("severity","提示").putObject("value").put("mode","固定值").put("valuePt",26);
        String id=styles.save(null,style).get("id").asText();
        input.put("templateMode","edit").put("styleTemplateId",id).put("prompt","按任务上传评估材料并支持查询回执，空文件应拒绝。");
        assertThrows(IllegalArgumentException.class,()->h.post("/preflight",input));
        assertThrows(IllegalArgumentException.class,()->h.post("",input));
        input.put("templateMode","generate").put("styleTemplateRevision",1);
        assertThrows(ConcurrentModificationException.class,()->h.post("/preflight",input));
        assertThrows(java.util.ConcurrentModificationException.class,()->h.post("",input));
        var inspected=h.post("/preflight",input.put("styleTemplateRevision",0));
        var v=begin(input.put("templateRevision",inspected.get("templateRevision").asLong()));
        assertEquals(inspected.get("profile"),v.at("/contentTemplate/profile"));
        assertEquals(inspected.required("styleTemplateRevision").longValue(),v.at("/contentTemplate/styleTemplateRevision").asLong(-1));
        assertEquals(0,v.at("/contentTemplate/styleTemplateRevision").asLong(-1));
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertEquals("蓝色标题",v.at("/contentTemplate/profile").asText());
        assertEquals(id,v.at("/contentTemplate/styleTemplateId").asText());
        assertEquals("#153C87",v.at("/contentTemplate/typography/heading1/color").asText());
        assertEquals("firstLine",v.at("/contentTemplate/typography/body/specialIndent/mode").asText());
        assertEquals(1.5,v.at("/contentTemplate/typography/body/lineSpacing/value").asDouble());
        assertTrue(v.at("/contentTemplate/typography/body/spaceBeforePt").isMissingNode());
        assertEquals(v.at("/contentTemplate/typography"),AgentRoutes.dispatch(h.service,h.path+"/versions/V0.0","GET",null)
                .json.at("/contentTemplate/typography"));
        styles.delete(id);
        library.delete(template.get("templateId").asText());
        var bytes=h.download("V0.0");
        var word=new Document(new ByteArrayInputStream(bytes));
        var heading=word.getFirstSection().getBody().getParagraphs().get(1).getParagraphFormat();
        assertEquals(9.0,heading.getSpaceBefore());
        assertEquals(26.0,heading.getLineSpacing());
        assertEquals(LineSpacingRule.EXACTLY,heading.getLineSpacingRule());
        assertEquals(new java.awt.Color(0x153C87),word.getFirstSection().getBody().getParagraphs().get(1).getRuns().get(0).getFont().getColor());
        for(int i=0;i<2;i++){
            var table=(Table)word.getChild(NodeType.TABLE,i,true);
            var header=table.getFirstRow().getFirstCell().getFirstParagraph().getRuns().get(0).getFont();
            assertEquals("黑体",header.getNameFarEast());
            assertEquals(10.5,header.getSize());
            assertEquals("宋体",table.getLastRow().getFirstCell().getFirstParagraph().getRuns().get(0).getFont().getNameFarEast());
        }
        assertArrayEquals(part(original,"word/header1.xml"),part(bytes,"word/header1.xml"));
        assertArrayEquals(part(original,"word/styles.xml"),part(bytes,"word/styles.xml"));
        var live=AgentRoutes.dispatch(h.service,h.path+"/working/"+v.get("revision").asText()+"/document.docx","GET",null).file;
        assertArrayEquals(part(bytes,"word/document.xml"),part(live,"word/document.xml"));
    }
    @Test void rendersClassBandsAndIoWithoutInventingAnOutline()throws Exception{
        var calls=new AtomicInteger();
        var operations=new ArrayList<String>();
        var input=prepare(true,r->{
            operations.add(r.getOperation());
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            var section=r.getContext().path("section");
            if(section.path("title").asText().contains("控制类"))
                return calls.getAndIncrement()==0?CLASS.replace("6,7,7","6,7,17"):CLASS;
            if(section.path("title").asText().contains("输入输出"))return IO;
            return PROSE;
        });
        var v=begin(input.put("templateMode","generate").put("prompt","按任务上传评估材料并支持查询回执，空文件应拒绝。"));
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertEquals(2,calls.get());
        assertTrue(v.at("/verification/pages").asInt()>0);
        assertEquals(2,v.at("/verification/tables").asInt());
        assertEquals("MaterialController",v.at("/verification/coverage/0/quote").asText());
        assertTrue(v.at("/verification/nativeStyles").asBoolean());
        assertFalse(operations.contains("word_agent_outline"));
        assertEquals("heading",v.at("/blocks/1/type").asText(),"功能分组下直接列类设计，不生成总述");
        assertEquals("table",v.at("/blocks/2/type").asText());
        var bytes=h.download("V0.0");
        var word=new Document(new ByteArrayInputStream(bytes));
        assertEquals(2,word.getChildNodes(NodeType.TABLE,true).getCount());
        var table=(Table)word.getChild(NodeType.TABLE,0,true);
        assertEquals(9,table.getRows().getCount());
        assertEquals(4,table.getFirstRow().getCells().getCount());
        assertEquals("-",table.getFirstRow().getCells().get(3).getFirstParagraph().getText().replace("\u0007","").strip());
        assertTrue(table.getText().contains("getReceipt"));
        assertTrue(table.getText().contains("MultipartFile file"));
        assertTrue(table.getText().contains("MaterialReceipt"));
        assertFalse(word.getText().matches("(?s).*(旧版|样例|删除这段).*"));
        assertTrue(word.getText().contains("拒绝空文件"));
        assertArrayEquals(part(original,"word/styles.xml"),part(bytes,"word/styles.xml"));
        assertArrayEquals(part(original,"word/header1.xml"),part(bytes,"word/header1.xml"));
    }
    @Test void useCaseHeaderIsFixedAndSampleRowsGrowFromTheOriginalStyle()throws Exception{
        var calls=new AtomicInteger();
        var input=prepare(false,r->{
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            if(!r.getContext().at("/section/title").asText().equals("数据源管理"))return PROSE;
            String good="{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"登记接口及文件来源。\"},{\"type\":\"table\",\"rows\":["
                    +"[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"1\",\"登记来源\",\"UC-01\",\"分配标识\",\"-\"],"
                    +"[\"2\",\"验证配置\",\"UC-02\",\"检查配置\",\"-\"]]}]}";
            return calls.getAndIncrement()==0?good.replace("用例标识","标识"):good;
        });
        var v=begin(input.put("prompt","补充数据源登记和配置验证。"));
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertEquals(2,calls.get());
        var word=new Document(new ByteArrayInputStream(h.download("V0.0")));
        var table=(Table)word.getChild(NodeType.TABLE,0,true);
        assertEquals(3,table.getRows().getCount());
        assertTrue(table.getText().contains("UC-02"));
        assertFalse(table.getText().contains("OLD"));
        assertEquals(table.getRows().get(1).getFirstCell().getCellFormat().getShading().getBackgroundPatternColor(),
                table.getLastRow().getFirstCell().getCellFormat().getShading().getBackgroundPatternColor());
    }
    @Test void editsOnlySelectedChapterAgainstFrozenSourceAndRequiresConfirmation()throws Exception{
        var seen=new AtomicReference<JsonNode>();
        var input=prepare(false,r->{
            var blocks=r.getContext().path("blocks");seen.set(blocks);
            return "{\"ops\":[{\"op\":\"delete\",\"id\":\""+blocks.at("/2/id").asText()+"\"},"
                +"{\"op\":\"insert\",\"id\":\""+blocks.at("/1/id").asText()+"\",\"blocks\":[{\"type\":\"paragraph\",\"text\":\"单次融合任务支持接入不少于 3 个数据源。\"}]}]}";
        });
        var v=begin(input.put("templateMode","edit").put("targetId",template.at("/sections/2/id").asText())
                .put("prompt","删除末段，补充单次融合任务支持接入不少于3个数据源。"));
        assertEquals("pending",v.path("status").asText(),v.toString());
        assertEquals(3,seen.get().size());assertFalse(seen.get().toString().contains("不在编辑范围"));
        assertArrayEquals(original,h.download("V0.0"));
        library.delete(input.path("templateId").asText());
        var next=h.post("/actions",h.req(v).put("action","apply").put("proposalId",v.at("/pending/id").asText()));
        assertEquals("V0.1",next.path("currentVersion").asText());
        var bytes=h.download("V0.1");
        var word=new Document(new ByteArrayInputStream(bytes));
        assertTrue(word.getText().contains("不少于 3 个数据源"));
        assertTrue(word.getText().contains("不在编辑范围。"));
        assertTrue(word.getText().contains("旧版说明。"));assertFalse(word.getText().contains("删除这段。"));
        assertArrayEquals(part(original,"word/styles.xml"),part(bytes,"word/styles.xml"));
        assertArrayEquals(part(original,"word/header1.xml"),part(bytes,"word/header1.xml"));
        assertArrayEquals(original,h.download("V0.0"));
    }
    @Test void ambiguousOrOutOfScopeWritesLeaveTheOriginalDownloadable()throws Exception{
        var foreign=new AtomicReference<String>();
        var input=prepare(false,r->r.getOperation().equals("word_agent_intent")?"{\"action\":\"document\"}":
                "{\"ops\":[{\"op\":\"delete\",\"id\":\""+foreign.get()+"\"}]}");
        foreign.set(template.at("/sections/3/blocks/0/id").asText());
        var v=begin(input.put("templateMode","edit").put("prompt","删除相关内容"));
        assertFalse(v.has("pending"));assertEquals("ready",v.path("status").asText(),v.toString());
        assertTrue(v.at("/turns/0/answer").asText().contains("选择"));
        var bad=h.done(h.post("/turns",h.req(v).put("targetId",template.at("/sections/2/id").asText()).put("prompt","删除末段")));
        assertFalse(bad.has("pending"));assertEquals("failed",bad.path("status").asText());
        assertArrayEquals(original,h.download("V0.0"));
    }
    @Test void deliveryRejectsMissingOutputAndPlaceholderBeforePublication()throws Exception{
        var input=prepare(false,r->PROSE);
        var blocks=cn.bugstack.application.template.importer.NativeTemplateDraft.read(template);
        var different=blocks.deepCopy();
        ((ObjectNode)different.get(2)).put("text","预期新增的段落");
        assertThrows(WordDeliveryCheck.Rejected.class,()->WordDeliveryCheck.inspect(original,different,blocks));
        ((ObjectNode)different.get(2)).put("text","{{待替换}}");
        assertThrows(WordDeliveryCheck.Rejected.class,()->WordDeliveryCheck.inspect(original,different,blocks));
        assertThrows(WordDeliveryCheck.Rejected.class,()->WordDeliveryCheck.inspect(new byte[]{1,2},blocks,blocks));
        var v=begin(input.put("prompt","改写所有章节。"));
        assertEquals("failed",v.path("status").asText());
        assertTrue(v.path("versions").isEmpty(),"样表缺失不能发布初稿");
    }

    @Test void explicitChaptersOnlyExposeSelectedSubtreesAndProtectTheGaps()throws Exception{
        var v=JSON.createObjectNode();
        v.putObject("contentTemplate");
        v.putObject("job").put("prompt","同时修改第 1 章和第 3 章，完整保留第 2 章。");
        v.set("blocks",JSON.readTree("[{\"id\":\"a\",\"text\":\"1  范围\",\"level\":1},{\"id\":\"p\",\"text\":\"第一段\"},"
                +"{\"id\":\"b\",\"text\":\"2  表格\",\"level\":1},{\"id\":\"hidden\",\"text\":\"只读内容\"},"
                +"{\"id\":\"c\",\"text\":\"3  建议\",\"level\":1},{\"id\":\"q\",\"text\":\"第三段\"}]"));
        var intent=new WordIntent(v);
        assertFalse(intent.needsModel());
        intent.resolve(null);
        var scope=intent.scoped.get("scopeBlocks");
        assertEquals(4,scope.size());
        assertFalse(scope.toString().contains("只读内容"));
        assertThrows(IllegalArgumentException.class,()->WordIntent.checkOperation(scope,JSON.readTree("{\"op\":\"delete\",\"id\":\"hidden\"}")));
        var draft=new SrsEdits(v);
        ((ObjectNode)draft.blocks.get(5)).put("text","更新第三段");
        draft.blocks.remove(1);
        intent.verify(draft);
        ((ObjectNode)draft.blocks.get(2)).put("text","越权");
        assertThrows(IllegalArgumentException.class,()->intent.verify(draft));
        v.with("job").put("targetId","a");
        var chosen=new WordIntent(v);
        chosen.resolve(null);
        assertEquals(2,chosen.scoped.get("scopeBlocks").size());
    }

    @Test void cellChecksReturnExactCoordinatesAndIgnoreOrdinaryTableHeaders()throws Exception{
        var state=JSON.createObjectNode();
        state.putObject("contentTemplate");
        state.putArray("evidence").addObject().put("excerpt","数据来源于登记清单。");
        var blocks=JSON.readTree("[{\"level\":1,\"text\":\"检查清单\"},"
                +"{\"id\":\"a\",\"rows\":[[\"已通过验证\",\"来源\"],[\"已通过测试\",\"数据来源于登记清单。\"],[\"待确认\",\"数据来源于未知系统。\"]]},"
                +"{\"id\":\"b\",\"variableRows\":true,\"rows\":[[\"处理状态\",\"待补充\"],[\"说明\"]]}]");
        var claims=WordDraft.claims(blocks,state);
        assertEquals(2,claims.size(),claims.toString());
        assertEquals("a",claims.at("/1/id").asText());
        assertEquals(2,claims.at("/1/row").asInt());
        assertEquals(1,claims.at("/1/column").asInt());
        var pending=SrsReview.inspect(blocks).path("pending");
        assertEquals(2,pending.size());
        assertEquals("b",pending.at("/1/id").asText());
        assertEquals(0,pending.at("/1/row").asInt(-1));
    }

    @Test void carriedReviewRequestAsksForEditsWhileAPlainCheckRemainsReadOnly(){
        assertTrue(SrsEdits.readOnly("请核对「结果」中的数据来源与结论依据。"));
        assertFalse(SrsEdits.readOnly("请核对并修订「结果 · 第 1 段」中的数据来源与结论依据。"));
        assertFalse(SrsEdits.readOnly("请核对并修订与原要求「接口」相关的内容。原引文已变化。"));
    }

    @Test void promptAloneIsTheSourceWhenNoMaterialWasSelected()throws Exception{
        var v=JSON.createObjectNode();
        v.putObject("contentTemplate");
        v.putObject("job").put("prompt","分析4月和5月的变化。");
        v.set("templateBlocks",JSON.readTree("[{\"id\":\"a\",\"text\":\"1 概述\",\"level\":1}]"));
        var draft=new WordDraft(v);
        assertThrows(cn.bugstack.agent.AgentEngine.Retryable.class,()->draft.accept(JSON.readTree(
                "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"2024年4月访问量增加。\"}]}")));
        draft.accept(JSON.readTree("{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"数据来源于后台访问记录。\"}]}"));
        assertTrue(draft.needsGrounding());
        var claims=WordDraft.claims(draft.completed.get(0),v);
        assertEquals(1,claims.size());
        assertTrue(claims.get(0).path("message").asText().contains("来源"));
        draft.ground(JSON.readTree("{\"corrections\":[{\"before\":\"数据来源于后台访问记录。\",\"after\":\"数据来源待确认。\"}]}"));
        assertFalse(draft.needsGrounding());
        assertEquals("数据来源待确认。",draft.completed.at("/0/0/text").asText());
    }

    @Test void preflightExplainsTheAutomaticReviewLimitWithoutDisablingGeneration()throws Exception{
        var input=prepare(true,null).put("templateMode","generate").put("prompt","核对内容。".repeat(81));
        var check=h.post("/preflight",input);
        assertTrue(check.path("ready").asBoolean());
        assertTrue(check.path("issues").toString().contains("超过 80 项"));
        var blocks=JSON.createArrayNode();
        blocks.addObject().put("id","p").put("text","正文");
        assertTrue(new TemplateCoverage(input.get("prompt").asText(),blocks).unavailableReason().contains("超过 80 项"));
        assertEquals("",new TemplateCoverage("核对内容。".repeat(80),blocks).unavailableReason());
        assertTrue(new TemplateCoverage("核对内容。",JSON.createArrayNode()).unavailableReason().contains("没有可引用"));
        assertTrue(h.get().path("documents").isEmpty());
    }

    @Test void evidenceIsResolvedFromNumberedCellsAndCannotBeFabricated()throws Exception{
        var review=new TemplateCoverage("核对项目和数量。",JSON.readTree(
                "[{\"id\":\"t\",\"rows\":[[\"项目\",\"数量\"],[\"设备\",\"2\"]]},{\"id\":\"x\",\"text\":\"保密\",\"locked\":true}]"));
        var links=review.accept(JSON.readTree("{\"checks\":[{\"item\":1,\"refs\":[1,2]}]}"));
        assertEquals("设备",links.at("/0/quote").asText());
        assertEquals(1,links.at("/0/row").asInt());
        assertEquals("2",links.at("/0/evidence/1/quote").asText());
        var praise=JSON.readTree("{\"checks\":[{\"item\":1,\"gap\":\"已填写样表，符合要求。\"}]}");
        assertThrows(cn.bugstack.agent.AgentEngine.Retryable.class,()->review.accept(praise));
        assertTrue(review.accept(praise,true).at("/0/gap").asText().contains("人工核对"));
        var missing=JSON.readTree("{\"checks\":[{\"item\":1,\"gap\":\"填写的数量不符合要求。\"}]}");
        assertTrue(review.accept(missing).get(0).has("gap"));
        for(String invalid:java.util.List.of("0","3","1,1","-1","1.2")){
            var reply=JSON.readTree("{\"checks\":[{\"item\":1,\"refs\":["+invalid+"]}]}");
            assertThrows(cn.bugstack.agent.AgentEngine.Retryable.class,()->review.accept(reply));
        }
    }

    @Test void coverageRejectsUnsupportedQuotesAndReportsGapsSeparately()throws Exception{
        var checks=new AtomicInteger();
        var input=prepare(false,r->{
            if("word_agent_coverage".equals(r.getOperation())){
                var ctx=r.getContext();
                if(checks.getAndIncrement()==0)return evidence(ctx).replace("登记接口及文件来源。","不存在的依据");
                return evidence(ctx).replace("}]}","},{\"item\":2,\"gap\":\"未说明失败后的处理方式\"}]}");
            }
            if(r.getContext().at("/section/title").asText().equals("数据源管理"))
                return "{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"登记接口及文件来源。\"},{\"type\":\"table\",\"rows\":["
                        +"[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"1\",\"登记来源\",\"UC-01\",\"分配标识\",\"-\"]]}]}";
            return PROSE;
        });
        var v=begin(input.put("prompt","登记来源。说明失败后的处理方式。"));
        assertEquals("ready",v.path("status").asText(),v.toString());
        assertEquals(2,checks.get());
        assertEquals("登记接口及文件来源。",v.at("/verification/coverage/0/quote").asText());
        assertEquals("未说明失败后的处理方式",v.at("/verification/coverage/1/gap").asText());
    }

    @Test void literalEditingWorksWithoutModelAndDiscardDoesNotPublish()throws Exception{
        var input=prepare(false,null);
        String id=template.at("/sections/2/id").asText();
        var v=begin(input.put("templateMode","edit").put("targetId",id).put("prompt","删除段落“删除这段。”"));
        assertEquals("pending",v.path("status").asText(),v.toString());
        var kept=h.post("/actions",h.req(v).put("action","discard").put("proposalId",v.at("/pending/id").asText()));
        assertEquals("V0.0",kept.path("currentVersion").asText());
        assertArrayEquals(original,h.download("V0.0"));
        var next=h.done(h.post("/turns",h.req(kept).put("targetId",id).put("prompt","将段落“仅处理本章。”改为“原文替换。”")));
        assertEquals("原文替换。",next.at("/pending/changes/0/after").asText());
    }

    @Test void rejectsOverlappingReadOnlyChaptersBeforeCreatingAReport()throws Exception{
        var input=prepare(false,null).put("templateMode","edit").put("prompt","根据参考章节改写本章");
        String parent=template.at("/sections/0/id").asText(),child=template.at("/sections/1/id").asText();
        for(String[] pair:new String[][]{{parent,child},{child,parent},{child,child}}){
            var error=assertThrows(IllegalArgumentException.class,
                    ()->h.post("",input.put("targetId",pair[0]).put("referenceId",pair[1])));
            assertTrue(error.getMessage().contains("重叠"));
        }
    }

    @Test void carriesReadOnlyReferenceWithoutGrantingWriteAccess()throws Exception{
        var seen=new AtomicReference<JsonNode>();
        var input=prepare(false,r->{
            seen.set(r.getContext());
            return "{\"ops\":[{\"op\":\"replace\",\"id\":\""+r.getContext().at("/blocks/1/id").asText()+"\",\"text\":\"依据数据源登记结果融合。\"}]}";
        });
        var v=begin(input.put("templateMode","edit").put("targetId",template.at("/sections/2/id").asText())
                .put("referenceId",template.at("/sections/1/id").asText()).put("prompt","参照前节数据源管理调整处理描述"));
        assertEquals("pending",v.path("status").asText());
        assertTrue(seen.get().path("referenceBlocks").toString().contains("数据源管理"));
        assertFalse(seen.get().path("referenceBlocks").toString().contains("\"id\""));
        assertFalse(seen.get().toString().contains("不在编辑范围"));
        assertEquals(v.at("/blocks/3"),v.at("/pending/blocks/3"));
    }

    @Test void coverageKeepsChapterNamesWithoutIssuingHeadingReferences()throws Exception{
        prepare(false,null);
        var coverage=new TemplateCoverage("表格位于数据源管理一节。",NativeTemplateDraft.read(template));
        assertTrue(coverage.input.at("/draft/0/section").asText().contains("数据源管理"));
        assertTrue(coverage.input.at("/draft/1/section").asText().contains("数据源管理"));
        assertTrue(coverage.input.at("/draft/2/section").asText().contains("数据融合"));
        assertEquals("旧版说明。",coverage.position(1).path("quote").asText());
    }

    @Test void renderReservesOnlyOnePointForTheImplicitParagraphAfterAFinalTable()throws Exception{
        prepare(false,null);
        var base=NativeTemplateDraft.read(template);
        var draft=base.deepCopy();
        draft.addObject().put("type","table").put("id","added").putArray("rows").addArray().add("末行");
        Path path=java.nio.file.Files.write(root.resolve("tail.docx"),original);
        var bytes=NativeTemplateDraft.render(path,base,draft);
        NativeTemplateDraft.verifyOutput(bytes,draft);
        var doc=new Document(new ByteArrayInputStream(bytes));
        var tail=doc.getLastSection().getBody().getLastParagraph();
        assertTrue(tail.getPreviousSibling() instanceof Table);
        assertEquals(LineSpacingRule.EXACTLY,tail.getParagraphFormat().getLineSpacingRule());
        assertEquals(1.0,tail.getParagraphFormat().getLineSpacing());
        tail.getParagraphFormat().setPageBreakBefore(true);
        var out=new ByteArrayOutputStream();doc.save(out,SaveFormat.DOCX);
        assertTrue(WordDeliveryCheck.paginate(out.toByteArray()).get("warnings").toString().contains("空白尾页"));
    }

    @Test void renderedTemplateCannotDropOrDuplicateOriginalBodyNodes()throws Exception{
        prepare(false,null);
        var blocks=cn.bugstack.application.template.importer.NativeTemplateDraft.read(template);
        var shorter=blocks.deepCopy();shorter.remove(2);
        assertThrows(WordDeliveryCheck.Rejected.class,()->WordDeliveryCheck.inspect(original,shorter,blocks));
    }

    @Test void measuresTableAcrossRenderedPagesAndRejectsEmptySampleData()throws Exception{
        Document doc=new Document();
        DocumentBuilder b=new DocumentBuilder(doc);
        b.startTable();
        for(int i=0;i<100;i++){
            b.insertCell();b.write("第 "+i+" 个项目");b.endRow();
        }
        b.endTable();
        var bytes=new ByteArrayOutputStream();doc.save(bytes,SaveFormat.DOCX);
        var check=WordDeliveryCheck.paginate(bytes.toByteArray());
        assertTrue(check.path("pages").asInt()>1);
        assertEquals(1,check.path("splitTables").asInt());
        var input=prepare(false,r->{
            if("word_agent_coverage".equals(r.getOperation()))return evidence(r.getContext());
            if(!r.getContext().at("/section/title").asText().equals("数据源管理"))return PROSE;
            return "{\"blocks\":[{\"type\":\"table\",\"rows\":[[\"序号\",\"用例名称\",\"用例标识\",\"用例描述\",\"备注\"],[\"\",\"\",\"\",\"\",\"\"]]}]}";
        });
        var bad=begin(input.put("prompt","填写样表"));
        assertEquals("failed",bad.path("status").asText());
        assertTrue(bad.path("versions").isEmpty());
    }

    static byte[] part(byte[] data,String entry)throws Exception{
        try(var z=new ZipInputStream(new ByteArrayInputStream(data))){
            for(ZipEntry item;(item=z.getNextEntry())!=null;)if(entry.equals(item.getName()))return z.readAllBytes();
        }
        throw new AssertionError(entry);
    }
}
