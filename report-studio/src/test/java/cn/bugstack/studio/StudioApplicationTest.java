package cn.bugstack.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.Map;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

class StudioApplicationTest {
    @TempDir Path root;
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newHttpClient();
    private String base;
    private String get(String path) throws Exception {
        var r=http.send(HttpRequest.newBuilder(URI.create(base+path)).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,r.statusCode(),r.body());return r.body();
    }
    private HttpResponse<String> browser(String path, String origin, String site, boolean upload) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",origin);
        if(site!=null)request.header("Sec-Fetch-Site",site);
        if(upload)request.header("Content-Type","application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofString("local example"));
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    @Test void acceptsMissingLoopbackPortOnlyWithSameOriginFetchMetadata() throws Exception {
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            String loopback="http://127.0.0.1";
            base=loopback+":"+app.getWebServer().getPort();
            var resources=Map.of("/studio.css","text/css","/webkit/activity-indicator.css","text/css",
                    "/webkit/background-tint.css","text/css","/mark.svg","image/svg+xml","/quill.svg","image/svg+xml",
                    "/studio.js","javascript","/editor.js","javascript","/ui.js","javascript",
                    "/v1/studio","application/json","/v1/report-agent/authoring","application/json");
            for(var entry:resources.entrySet()){
                var response=browser(entry.getKey(),loopback,"same-origin",false);
                assertEquals(200,response.statusCode(),entry.getKey());
                assertTrue(response.headers().firstValue("Content-Type").orElse("").contains(entry.getValue()),entry.getKey());
                assertFalse(response.body().isBlank());
            }
            String upload="/v1/report-agent/materials?filename=test.txt";
            assertEquals(201,browser(upload,loopback,"same-origin",true).statusCode());
            assertEquals(200,browser("/v1/studio",base,null,false).statusCode());
            assertEquals(403,browser("/studio.css",loopback,null,false).statusCode());
            for(String site:new String[]{null,"cross-site","same-site","none"}){
                assertEquals(403,browser(upload,loopback,site,true).statusCode());
            }
            for(String other:new String[]{loopback+":1","http://localhost","https://127.0.0.1","https://foreign.example","null"}){
                assertEquals(403,browser(upload,other,"same-origin",true).statusCode(),other);
            }
            assertEquals(1,json.readTree(get("/v1/report-agent/materials")).path("materials").size());
        }
    }

    private com.fasterxml.jackson.databind.JsonNode change(String path,String method,Object body,int status)throws Exception{
        boolean upload=body instanceof byte[];
        var req=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",base)
            .header("Content-Type",upload?"application/octet-stream":"application/json")
            .method(method,HttpRequest.BodyPublishers.ofByteArray(upload?(byte[])body:json.writeValueAsBytes(body))).build();
        var response=http.send(req,HttpResponse.BodyHandlers.ofString());
        assertEquals(status,response.statusCode(),method+" "+path+" "+response.body());
        return json.readTree(response.body());
    }

    private static final String SETTINGS="/v1/studio/model";
    private ObjectNode options(JsonNode state,String address,String model){
        return json.createObjectNode().put("revision",state.path("revision").asText())
                .put("baseUrl",address).put("model",model).put("temperature",0.25)
                .put("topP",0.85).put("maxTokens",1024).put("timeoutSeconds",30).put("keyMode","none");
    }

    @Test void modelSettingsSwitchTestAndResetWithoutChangingExistingReports()throws Exception{
        var captured=new AtomicReference<JsonNode>();
        var auth=new AtomicReference<String>();
        var provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String endpoint="http://127.0.0.1:"+provider.getAddress().getPort();
        provider.createContext("/v1/chat/completions",exchange->{
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            var input=json.readTree(exchange.getRequestBody());
            captured.set(input);
            boolean denied=input.path("model").asText().equals("denied");
            byte[] reply=(denied?"private provider message":
                    "{\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"}}]}").getBytes();
            exchange.sendResponseHeaders(denied?401:200,reply.length);
            exchange.getResponseBody().write(reply);exchange.close();
        });
        provider.start();
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            var initial=json.readTree(get(SETTINGS));
            assertFalse(initial.get("custom").asBoolean());
            assertTrue(get("/").contains("modelSettings"));
            assertTrue(get("/model-settings.js").contains(SETTINGS));
            var settings=options(initial,endpoint,"local-a").put("keyMode","replace").put("apiKey","private-test-key");
            var ping=change(SETTINGS+"/test","POST",settings,200);
            assertTrue(ping.path("ok").asBoolean());
            assertEquals(initial,json.readTree(get(SETTINGS)),"testing must not apply settings");
            assertEquals("Bearer private-test-key",auth.get());
            var body=captured.get();
            assertEquals("local-a",body.get("model").asText());
            assertEquals(0.25,body.get("temperature").asDouble());
            assertEquals(0.85,body.get("top_p").asDouble());
            assertEquals(1024,body.get("max_tokens").asInt());
            assertEquals("json_object",body.at("/response_format/type").asText());
            var active=change(SETTINGS,"PUT",settings,200);
            assertEquals("local-a",json.readTree(get("/v1/studio")).path("model").asText());
            assertEquals("session",active.path("keySource").asText());
            assertFalse(active.toString().contains("private-test-key"));
            assertFalse(get(SETTINGS).contains("private-test-key"));
            assertFalse(Files.readString(root.resolve("ai/model-settings.json")).contains("private-test-key"));
            assertFalse(Files.readString(root.resolve("ai/traces.jsonl")).contains("private-test-key"));
            change(SETTINGS,"PUT",settings,409);
            var update=options(active,endpoint+"/v1/","denied").put("keyMode","keep");
            var failure=change(SETTINGS+"/test","POST",update,422);
            assertTrue(failure.path("detail").asText().contains("401"));
            assertFalse(failure.toString().contains("private"));
            assertEquals(active,json.readTree(get(SETTINGS)));
            change(SETTINGS+"/test","POST",update.deepCopy().put("baseUrl",endpoint+"/other/v1"),422);
            update.put("model","local-b").put("baseUrl",endpoint+"/v1/chat/completions")
                    .put("keyMode","none").putNull("temperature").putNull("maxTokens").putNull("topP");
            change(SETTINGS+"/test","POST",update,200);
            assertNull(auth.get());
            assertFalse(captured.get().has("max_tokens"));
            assertFalse(captured.get().has("temperature"));
            assertFalse(captured.get().has("top_p"));
            var saved=change(SETTINGS,"PUT",update,200);
            assertEquals("local-b",json.readTree(get("/v1/studio")).path("model").asText());
            var reset=change(SETTINGS,"PUT",Map.of("reset",true,"revision",saved.path("revision").asText()),200);
            assertFalse(reset.path("custom").asBoolean(true));
            assertEquals("",json.readTree(get("/v1/studio")).path("model").asText());
            assertFalse(Files.exists(root.resolve("ai/model-settings.json")));
            assertTrue(json.readTree(get("/v1/report-agent/authoring")).path("documents").isEmpty());
        }finally{provider.stop(0);}
    }

    @Test void modelSettingsRejectInvalidInputBeforeChangingAnything()throws Exception{
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            var original=json.readTree(get(SETTINGS));
            var config=options(original,"http://localhost:11434/v1","local");
            for(String bad:new String[]{"","file:///tmp/test","https://user:pass@example.net/v1","https://localhost:98765",
                    "http://localhost/v1?key=private","https://endpoint/#private","not a url"}){
                var error=change(SETTINGS,"PUT",config.deepCopy().put("baseUrl",bad),422);
                assertFalse(error.toString().contains("private"));
            }
            for(ObjectNode bad:java.util.List.of(config.deepCopy().put("temperature",2.1),config.deepCopy().put("model"," "),
                    config.deepCopy().put("topP",-1),config.deepCopy().put("maxTokens",1.5),config.deepCopy().put("maxTokens",0),
                    config.deepCopy().put("timeoutSeconds",0),config.deepCopy().put("keyMode","replace").put("apiKey","a\nb"),
                    config.deepCopy().put("baseUrl","https://api.openai.com/v1")))
                change(SETTINGS,"PUT",bad,422);
            assertEquals(original,json.readTree(get(SETTINGS)));
            var oldTab=HttpRequest.newBuilder(URI.create(base+"/v1/report-agent/authoring"))
                    .header("Content-Type","application/json").header("X-Studio-Model-Revision","stale")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertEquals(412,http.send(oldTab,HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test void modelSettingsRestoreParametersButNeverMoveTheStartupKeyOrPersistCustomKeys()throws Exception{
        var file=Files.writeString(root.resolve("test-key"),"official-test-only");
        var env=Map.of("OMNI_OFFICE_SRS_OPENAI_KEY_FILE",file.toString());
        var original=cn.bugstack.application.external.http.McpHttpServerMain.configuredAiClient(env,root);
        var models=new StudioModels(root,env,original);
        var startup=models.settings();
        assertEquals("startup",startup.path("keySource").asText());
        var local=options(startup,"http://127.0.0.1:11434/v1","small").put("keyMode","keep");
        assertThrows(IllegalArgumentException.class,()->models.save(local));
        var active=models.save(local.put("keyMode","none"));
        String stored=Files.readString(root.resolve("ai/model-settings.json"));
        assertFalse(stored.contains("official-test-only"));
        var restored=new StudioModels(root,env,original);
        assertEquals("small",restored.modelName());
        assertEquals(0.85,restored.settings().path("topP").asDouble());
        assertEquals(30,restored.settings().path("timeoutSeconds").asInt());
        models.save(options(active,"http://127.0.0.1:11434/v1","other").put("keyMode","replace").put("apiKey","session-only"));
        restored=new StudioModels(root,env,original);
        assertTrue(restored.settings().path("needsKey").asBoolean());
        assertEquals("",restored.modelName());
        assertNull(restored.snapshot());
        var reset=restored.save(json.createObjectNode().put("revision",restored.settings().get("revision").asText()).put("reset",true));
        assertEquals("gpt-4.1-mini",reset.get("model").asText());
        assertFalse(reset.toString().contains("official-test-only"));
    }

    @Test void modelSettingsArePinnedAcrossAnAgentScopeTurnAndChangeOnRegeneration()throws Exception{
        var reviewTools=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var repairTools=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var first=new java.util.concurrent.CountDownLatch(1);
        var resume=new java.util.concurrent.CountDownLatch(1);
        var calls=new java.util.concurrent.CopyOnWriteArrayList<String>();
        var provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String url="http://127.0.0.1:"+provider.getAddress().getPort();
        provider.createContext("/",exchange->{
            var input=json.readTree(exchange.getRequestBody());
            String model=input.get("model").asText();
            calls.add(exchange.getRequestURI().getPath()+" "+model);
            first.countDown();
            try{resume.await(10,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
            var context=json.readTree(input.at("/messages/1/content").asText());
            String result;
            if("author".equals(context.path("role").asText())){
                var tasks=context.path("required");
                var task=tasks.get(tasks.size()-1);
                if(task.isTextual())result=json.writeValueAsString(Map.of("tool",task.asText(),"arguments",Map.of()));
                else result=json.writeValueAsString(Map.of("tool",task.path("sampleTables").asInt()>0?"fill_table":"write_section","plan",java.util.List.of("分章编写","双模板交付"),
                        "arguments",Map.of("section",task.get("section").asInt(),"brief","依照原始要求填写本章")));
            }else if("reviewer".equals(context.path("role").asText())){
                for(var tool:input.path("tools"))reviewTools.add(tool.at("/function/name").asText());
                var issues=json.createArrayNode();
                for(var field:context.path("fields"))
                    if(field.path("text").asText().equals("处理用户提交的任务，采用模型 one。"))
                        issues.addObject().put("ref",field.path("ref").asInt()).put("basisId",1).put("problem","遗漏校验").put("fix","说明校验步骤");
                result=json.writeValueAsString(Map.of("tool","submit_review","arguments",Map.of("issues",issues)));
            }else if("repair".equals(context.path("role").asText())){
                for(var tool:input.path("tools"))repairTools.add(tool.at("/function/name").asText());
                result=context.path("allFixed").asBoolean()
                        ?json.writeValueAsString(Map.of("tool","export_docx","arguments",Map.of()))
                        :json.writeValueAsString(Map.of("tool","repair_text","arguments",Map.of(
                        "ref",context.at("/issues/0/ref").asInt(),"value","先校验再处理用户提交的任务，采用模型 one。")));
            }else if(context.has("columns")){
                var data=context.at("/columns/0").size()==3?java.util.List.of("TestService","run","处理任务"):java.util.List.of("run","名称","结果","报告失败");
                result=json.writeValueAsString(Map.of("tables",java.util.List.of(Map.of("dataRows",java.util.List.of(data)))));
            }else if(context.has("items"))result="{\"checks\":[{\"item\":1,\"refs\":[1]}]}";
            else if(context.has("draft"))result="{\"corrections\":[]}";
            else result=switch(context.at("/section/index").asInt()){
                case 1->"{\"blocks\":[{\"type\":\"table\",\"rows\":[[\"类名\",\"核心方法\",\"职责\"],[\"TestService\",\"run\",\"处理任务\"]]}]}";
                case 2->"{\"blocks\":[{\"type\":\"table\",\"rows\":[[\"接口或方法\",\"输入\",\"输出\",\"异常处理\"],[\"run\",\"名称\",\"结果\",\"报告失败\"]]}]}";
                default->"{\"blocks\":[{\"type\":\"paragraph\",\"text\":\"处理用户提交的任务，采用模型 "+model+"。\"}]}";
            };
            byte[] response=json.writeValueAsBytes(Map.of("choices",java.util.List.of(Map.of("message",Map.of("content",result)))));
            exchange.sendResponseHeaders(200,response.length);
            exchange.getResponseBody().write(response);exchange.close();
        });
        provider.start();
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            var original=change(SETTINGS,"PUT",options(json.readTree(get(SETTINGS)),url+"/provider-a/v1","one"),200);
            var template=json.readTree(get("/v1/studio")).at("/templates/0/templateId").asText();
            String path="/v1/report-agent/authoring";
            var started=change(path,"POST",Map.of("templateId",template,"templateMode","generate","styleTemplateId","SRS","prompt","编写任务设计。",
                    "documentType","design","clientTurnId","model-switch-test"),202);
            path+="/"+started.get("id").asText();
            assertTrue(first.await(10,java.util.concurrent.TimeUnit.SECONDS));
            change(SETTINGS,"PUT",options(original,url+"/provider-b/v1","two"),200);
            resume.countDown();
            var v=waitForTurn(path);
            assertEquals("ready",v.path("status").asText(),v.path("error").asText());
            assertEquals("one",v.at("/turns/0/model").asText());
            assertEquals("ReAct",v.at("/turns/0/orchestration").asText());
            assertTrue(v.at("/turns/0/independentReview/approved").asBoolean());
            assertEquals("reviewer",v.at("/turns/0/agents/1/role").asText());
            assertEquals(3,v.at("/turns/0/steps/0/section").asInt());
            assertEquals("fill_table",v.at("/turns/0/steps/0/tool").asText());
            assertEquals("repair",v.at("/turns/0/agents/2/role").asText());
            assertEquals("reviewer",v.at("/turns/0/agents/3/role").asText());
            assertTrue(reviewTools.contains("submit_review"));
            assertTrue(java.util.Collections.disjoint(reviewTools,java.util.List.of("repair_text","edit_section","write_section","fill_table","export_docx")));
            assertEquals(java.util.Set.of("repair_text","export_docx"),java.util.Set.copyOf(repairTools));
            assertEquals(1,v.at("/verification/independentReview/repairs").asInt());
            assertEquals(0,v.at("/verification/independentReview/rounds/1/issues").asInt(-1));
            assertEquals("先校验再处理用户提交的任务，采用模型 one。",v.at("/blocks/1/text").asText());
            assertTrue(calls.size()>=5);
            assertTrue(calls.stream().allMatch("/provider-a/v1/chat/completions one"::equals),calls.toString());
            calls.clear();
            change(path+"/actions","POST",Map.of("action","regenerate","clientTurnId","model-switch-next",
                    "targetId",v.at("/blocks/0/id").asText(),"expectedRevision",v.get("revision")),202);
            var proposal=waitForTurn(path);
            assertEquals("pending",proposal.get("status").asText(),proposal.path("error").asText());
            assertEquals("two",proposal.at("/turns/1/model").asText());
            assertTrue(proposal.at("/pending/blocks/1/text").asText().contains("two"));
            assertTrue(calls.size()>=2);
            assertTrue(calls.stream().allMatch("/provider-b/v1/chat/completions two"::equals),calls.toString());
        }finally{resume.countDown();provider.stop(0);}
    }

    private JsonNode waitForTurn(String path)throws Exception{
        for(int attempt=0;attempt<200;attempt++){
            var state=json.readTree(get(path));
            if(!"running".equals(state.path("status").asText()))return state;
            Thread.sleep(75);
        }
        throw new AssertionError("Timed out waiting for authoring task");
    }

    @Test void visualEditorsRoundTripWordAndPreserveOriginal()throws Exception{
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            assertTrue(get("/").contains("visual.css"));
            assertTrue(get("/").contains("review.css"));
            assertTrue(get("/review.css").contains(".inputCheck"));
            assertTrue(get("/library.js").contains("openTemplateEditor"));
            for(String path:new String[]{"/word-content-templates","/word-style-templates"})
                assertEquals(404,browser(path,base,"same-origin",false).statusCode());
            for(String asset:new String[]{"pdfjs/pdf.min.mjs","pdfjs/pdf.worker.min.mjs","template-editor.js",
                    "content-editor.js","format-editor.js","preflight.js","review.js","delivery.js"}){
                var r=browser("/"+asset,base,"same-origin",false);
                assertEquals(200,r.statusCode());
                assertTrue(r.headers().firstValue("content-type").orElse("").contains("javascript"));
                if(asset.endsWith(".js")){
                    assertFalse(r.body().contains("iframe"));
                    assertFalse(r.body().contains("templateNavigation"));
                }
            }
            assertTrue(json.readTree(get("/v1/document-specs/word-styles")).has("formFormat"));
            String library="/v1/word-content-templates/";
            String source=library+json.readTree(get("/v1/studio")).at("/templates/0/templateId").asText();
            change(source+"/paragraph-style","PUT",Map.of(),422);
            change(source+"/paragraph-text","PUT",Map.of(),422);
            var copy=change(source+"/copy","POST",Map.of("name","可视化副本"),201);
            String path=library+copy.get("templateId").asText();
            var data=json.readTree(get(path));
            String hash=data.at("/source/sha256").asText();
            String anchor=data.at("/sections/0/sourceAnchor").asText();
            assertFalse(anchor.isBlank());
            get(path+"/recognized-styles?anchor="+anchor);
            var style=Map.of("anchor",anchor,"revision",0,"patch",Map.of("bold",true,"sizePt",18));
            change(path+"/paragraph-style","PUT",style,200);
            var edit=Map.of("revision",1,"sourceSha256",hash,"paragraphEdits",Map.of(anchor,"第一章 范围修订"),
                    "anchor",anchor,"patch",Map.of("color","#1F4E79","lineSpacing",Map.of("rule","auto","value",307.0/240)));
            var updated=change(path+"/paragraph-text","PUT",edit,200);
            change(path+"/paragraph-text","PUT",edit,409);
            change(path+"/paragraph-style","PUT",style,409);
            assertEquals(hash,updated.at("/source/sha256").asText());
            assertEquals(2,updated.at("/paragraphStyles/revision").asInt());
            assertEquals(18,updated.at("/paragraphStyles/byAnchor/"+anchor+"/sizePt").asInt());
            assertEquals("#1F4E79",updated.at("/paragraphStyles/byAnchor/"+anchor+"/color").asText());
            assertEquals(307.0/240,updated.at("/paragraphStyles/byAnchor/"+anchor+"/lineSpacing/value").asDouble());
            assertTrue(get(path).contains("范围修订"));
            assertFalse(get(source).contains("范围修订"));
            assertTrue(get(path+"/recognized-styles?anchor="+anchor).contains("范围修订"));
            assertEquals(2,json.readTree(get(path+"/preview")).get("revision").asInt());
            assertTrue(get(path+"/preview.pdf?revision=2").startsWith("%PDF"));
            change(path+"/export","POST",Map.of("sourceSha256",hash,"expectedRevision",1,"edits",Map.of()),409);
            var word=render(path+"/export",Map.of("sourceSha256",hash,"expectedRevision",2,"edits",Map.of()));
            try(var stream=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(word))){
                java.util.zip.ZipEntry entry;
                do{entry=stream.getNextEntry();assertNotNull(entry);}while(!entry.getName().equals("word/document.xml"));
                String xml=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(xml.contains("范围修订"));
                assertTrue(xml.contains("w:val=\"1F4E79\""));
            }
            assertEquals("PK",new String(render("/v1/word-style-templates/SRS/export",Map.of()),0,2));
            assertEquals("%PDF",new String(render("/v1/word-style-templates/SRS/preview.pdf",Map.of()),0,4));
        }
    }

    private byte[] render(String path,Object body)throws Exception{
        var req=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",base).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var r=http.send(req,HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200,r.statusCode(),()->new String(r.body()));
        return r.body();
    }

    @Test void managesContentStylesAndSourcesAndProtectsBuiltins()throws Exception{
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            String content="/v1/word-content-templates",styles="/v1/word-style-templates",materials="/v1/report-agent/materials";
            var builtin=json.readTree(get("/v1/studio")).at("/templates/0/templateId").asText();
            var rename=Map.of("name","修订稿");
            change(content+"/"+builtin,"DELETE",null,422);
            change(content+"/"+builtin,"PUT",rename,422);
            byte[] doc=getClass().getResourceAsStream("/templates/design.docx").readAllBytes();
            String copied=content+"/"+change(content+"/import?fileName=sample.docx","POST",doc,201).get("templateId").asText();
            change(copied,"PUT",rename,200);
            assertTrue(get(content).contains("修订稿"));
            change(copied,"DELETE",null,200);
            assertFalse(get(content).contains("修订稿"));
            assertTrue(json.readTree(get(styles)).path("templates").size()>=1);
            var preset=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(get(styles+"/SRS"));
            change(styles+"/SRS","DELETE",null,422);
            change(styles+"/SRS","PUT",preset,422);
            preset.put("name","我的样式").put("sourceTemplateId","SRS");
            ((com.fasterxml.jackson.databind.node.ObjectNode)preset.at("/rules/body/color")).put("value","#C00000");
            change(styles,"POST",Map.of("name","空模板","rules",Map.of()),422);
            var custom=styles+"/"+change(styles,"POST",preset,201).get("id").asText();
            var previous=json.readTree(get(custom+"/editor"));
            assertEquals(0,previous.path("revision").asLong(-1));
            preset.put("expectedRevision",0);
            var updated=change(custom,"PUT",preset.put("name","项目样式"),200);
            assertEquals(1,updated.path("revision").asLong());
            change(custom,"PUT",preset.put("name","其他窗口过期的改动"),409);
            change(custom+"?revision=0","DELETE",null,409);
            assertEquals("#C00000",json.readTree(get(custom+"/editor")).at("/rules/body/color/value").asText());
            assertTrue(get(custom).contains("项目样式"));
            change(custom,"PUT",preset.put("expectedRevision",1).put("name","更新后的项目样式"),200);
            assertEquals(2,json.readTree(get(custom)).path("revision").asLong());
            change(custom+"?revision=2","DELETE",null,200);
            assertFalse(get(styles).contains("项目样式"));
            var imported=change(styles+"/import?fileName=sample.docx","POST",doc,201);
            assertTrue(imported.get("imported").asBoolean());
            assertFalse(imported.has("wordImport"));
            assertFalse(imported.path("rules").isEmpty());
            String importedPath=styles+"/"+imported.get("id").asText();
            var config=json.readTree(get(importedPath+"/editor"));
            assertTrue(config.at("/wordImport/templateStyles").isObject());
            assertFalse(config.at("/wordImport/layout").has("wordStyles"));
            assertEquals("%PDF",new String(render(importedPath+"/preview.pdf",
                    Map.of("rules",config.get("rules"),"regions",config.get("regions"))),0,4));
            change(importedPath,"DELETE",null,200);

            String text="读者最多借阅 5 本书。";
            String m=materials+"/"+change(materials+"?filename=test.txt","POST",text.getBytes(java.nio.charset.StandardCharsets.UTF_8),201).get("id").asText();
            assertEquals(text,get(m+"/source"));
            var longText="最".repeat(5999)+"😀结束";
            String more=materials+"/"+change(materials+"?filename=long.txt","POST",
                    longText.getBytes(java.nio.charset.StandardCharsets.UTF_8),201).get("id").asText();
            var preview=json.readTree(get(more));
            assertTrue(preview.get("truncated").asBoolean());
            assertEquals("最".repeat(5999),preview.get("excerpt").asText());
            change(more,"DELETE",null,200);
            assertEquals(text,json.readTree(get(m)).get("excerpt").asText().strip());
            assertFalse(json.readTree(get(m)).has("file"));
            change(m,"PUT",Map.of("name","../a.txt"),422);
            change(m,"PUT",Map.of("name","借阅规则.txt"),200);
            assertTrue(get(materials).contains("借阅规则.txt"));
            change(m,"DELETE",null,200);
            assertTrue(json.readTree(get(materials)).get("materials").isEmpty());
            assertEquals(404,http.send(HttpRequest.newBuilder(URI.create(base+m+"/source")).build(),HttpResponse.BodyHandlers.discarding()).statusCode());
            try(var paths=java.nio.file.Files.list(root.resolve("agent/materials"))){assertEquals(0,paths.count());}
        }
    }

    @Test void exposesRealTemplatesAndRefusesCrossOriginWrites() throws Exception {
        try(var app=(ServletWebServerApplicationContext)SpringApplication.run(StudioApplication.class,
                "--server.port=0","--studio.root="+root,"--studio.offline=true")){
            base="http://127.0.0.1:"+app.getWebServer().getPort();
            assertTrue(get("/").contains("Omni Office"));
            for(String resource:java.util.List.of("/library.js","/library.css","/style-editor.js"))
                assertEquals(200,browser(resource,"http://127.0.0.1","same-origin",false).statusCode(),resource);
            var data=json.readTree(get("/v1/studio"));
            assertEquals("AgentScope",data.path("runtime").asText());
            assertTrue(data.path("templates").size()>=3);
            String template=data.at("/templates/0/templateId").asText();
            var outline=json.readTree(get("/v1/report-agent/authoring/templates/"+template+"/outline"));
            assertTrue(outline.path("sections").size()>=3);
            assertEquals(0,outline.path("revision").asLong(-1));
            String inspect="/v1/report-agent/authoring/preflight";
            change(inspect,"POST",Map.of("templateId",template,"templateMode","generate","prompt","缺样式"),422);
            change("/v1/report-agent/authoring","POST",Map.of("templateMode","generate","styleTemplateId","SRS","prompt","缺内容模板","clientTurnId","no-template-001"),422);
            change("/v1/report-agent/authoring","POST",Map.of("templateId",template,"templateMode","generate","prompt","缺样式","clientTurnId","no-style-001"),422);
            var before=change(inspect,"POST",Map.of("templateId",template,"templateMode","generate","styleTemplateId","SRS","prompt","填写设计说明。"),200);
            assertTrue(before.get("ready").asBoolean());
            assertEquals(2,before.path("tableCount").asInt());
            assertEquals(3,before.path("writeCount").asInt());
            assertEquals(1,before.get("requirements").size());
            var missing=change(inspect,"POST",Map.of("templateId",template,"templateMode","generate","styleTemplateId","SRS","prompt","请根据我选择的参考资料填写。"),200);
            assertTrue(missing.get("ready").asBoolean());
            assertTrue(missing.get("issues").toString().contains("尚未选择资料"));
            assertFalse(before.get("issues").toString().contains("尚未选择资料"));
            var incomplete=change(inspect,"POST",Map.of("templateId",template,"templateMode","generate","styleTemplateId","SRS","prompt"," "),200);
            assertFalse(incomplete.path("ready").asBoolean(true));
            assertFalse(incomplete.path("issues").isEmpty());
            change(inspect,"POST",Map.of("templateId",template,"templateMode","generate","styleTemplateId","SRS","templateRevision",7),409);
            change("/v1/report-agent/authoring","POST",Map.of("templateId",template,"templateMode","edit",
                    "clientTurnId","test-stale-outline","templateRevision",1,"prompt","改写第一章"),409);
            var upload=HttpRequest.newBuilder(URI.create(base+"/v1/report-agent/materials?filename=sample.txt"))
                    .header("Content-Type","application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofString("sample content")).build();
            var material=http.send(upload,HttpResponse.BodyHandlers.ofString());
            assertEquals(201,material.statusCode(),material.body());
            assertEquals(json.readTree(material.body()).get("id"),json.readTree(get("/v1/report-agent/materials")).at("/materials/0/id"));
            var req=HttpRequest.newBuilder(URI.create(base+"/v1/report-agent/authoring"))
                    .header("Content-Type","application/json").header("Origin","https://foreign.example")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertEquals(403,http.send(req,HttpResponse.BodyHandlers.discarding()).statusCode());
            assertTrue(json.readTree(get("/v1/report-agent/authoring")).path("documents").isEmpty());
        }
    }
}
