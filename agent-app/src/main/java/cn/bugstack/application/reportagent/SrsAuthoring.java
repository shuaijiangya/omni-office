package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDeliveryCheck;
import cn.bugstack.application.word.WordExportRequest;
import cn.bugstack.application.word.WordExportResult;
import cn.bugstack.application.word.WordExportService;
import cn.bugstack.application.word.WordStyleSnapshot;

import cn.bugstack.application.word.SrsTemplateWord;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.agent.AgentEngine;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.importer.NativeTemplateDraft;
import cn.bugstack.application.template.importer.TemplateTypography;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.WordWorkspaceStore;
import cn.bugstack.application.template.WordWorkspaceStore.Change;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.REPORT;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.VERSION_DRAFT;

/** One authoritative draft per conversation, isolated from imported Word reports by owner. */
final class SrsAuthoring {
    private static final String OWNER="srs-authoring";
    private static int layoutRevision(JsonNode v){
        // Uploaded specifications use their own native renderer. Keep legacy version history stable.
        return v.path("documentType").asText("srs").equals("srs")?4:5;
    }
    private static final Pattern WORKING=Pattern.compile("/authoring/([a-f0-9-]{36})/working/(\\d{1,18})/(document\\.docx|preview\\.pdf|sources|quality)");
    private static final Pattern ROUTE=Pattern.compile("/authoring/([a-f0-9-]{36})(?:/(turns|actions|versions/(V\\d+\\.\\d+)(?:/(document\\.docx|preview\\.pdf|sources|quality))?))?");
    private static final ExecutorService POOL=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(24),r->{Thread t=new Thread(r,"srs-authoring");t.setDaemon(true);return t;});
    private static final Map<Path,Execution> ACTIVE=new ConcurrentHashMap<>();
    static final class Execution {
        volatile boolean cancelled;
        volatile ObjectNode review;
        volatile ArrayNode agents;
        volatile ArrayNode steps=JSON.createArrayNode();
        void update(AgentEngine.Event event){
            var copy=steps.deepCopy();
            var item=JSON.createObjectNode().put("tool",event.tool()).put("phase",event.phase().name())
                    .put("summary",event.summary()).put("elapsedMillis",event.elapsedMillis());
            if(event.phase()==AgentEngine.Phase.STARTED)copy.add(item);
            else copy.set(copy.size()-1,item);
            steps=copy;
        }
    }
    private final Path root;
    private final WordWorkspaceStore store;
    private final FileWordFormatTemplates styles;
    private final StructuredAiClient client;

    private final boolean studio;
    private final FileWordContentTemplates contents;
    SrsAuthoring(Path root,WordWorkspaceStore store,FileWordFormatTemplates styles,StructuredAiClient client,FileWordContentTemplates contents,boolean studio){
        this.studio=studio;
        this.contents=contents;
        this.root=root;this.store=store;this.styles=styles;this.client=client;
    }
    AgentRoutes.Result dispatch(String path,String method,JsonNode input)throws IOException{
        boolean get=method.equals("GET"),post=method.equals("POST");
        if(post && path.equals("/authoring/preflight"))return new AgentRoutes.Result(200,preflight(input),null);
        if(path.equals("/authoring")){
            if(get){
                var list=JSON.createArrayNode();
                for(var v:store.list(REPORT,OWNER).values()){
                    var entry=list.addObject();
                    for(String key:List.of("id","title","updatedAt","status","currentVersion"))entry.set(key,v.path(key));
                }
                return json(200,JSON.createObjectNode().set("documents",list));
            }
            if(post)return json(202,create(input));
        }
        if(get && path.matches("/authoring/templates/[a-f0-9-]{36}/outline")){
            var record=contents.read(path.split("/")[3]);
            var out=JSON.createObjectNode().put("revision",record.at("/paragraphStyles/revision").asLong());
            var sections=out.putArray("sections");
            for(var item:record.path("sections")){
                var s=sections.addObject().put("number",item.path("numberLabel").asText());
                for(String key:List.of("id","level","title"))s.set(key,item.get(key));
            }
            return json(200,out);
        }
        var working=WORKING.matcher(path);
        if(get && working.matches()){
            var v=load(UUID.fromString(working.group(1)).toString());
            if(v.path("revision").asLong()!=Long.parseLong(working.group(2)))throw stale();
            if(v.path("blocks").isEmpty())throw new IllegalArgumentException("请先完成初稿");
            if(path.endsWith("/sources"))return new AgentRoutes.Result(200,SourceTrace.inspect(v,v),null);
            String label=v.path("currentVersion").asText()+" 工作稿";
            byte[] bytes;
            try{bytes=checkedExport(v,label);}
            catch(WordDeliveryCheck.Rejected failed){
                if(path.endsWith("/quality"))return ExportQuality.blocked(label,failed.getMessage());
                throw failed;
            }
            if(path.endsWith("/quality"))return quality(v,v,bytes,label,true);
            return new AgentRoutes.Result(200,null,path.endsWith(".pdf")?WordDocuments.pdf(bytes):bytes);
        }
        var match=ROUTE.matcher(path);
        if(!match.matches())throw new NoSuchFileException("没有此文档");
        String id=UUID.fromString(match.group(1)).toString(),action=match.group(2);
        if(get && action==null){
            var state=load(id);
            if("running".equals(status(state)))schedule(state);
            return json(200,state);
        }
        if(get && match.group(3)!=null){
            var snapshot=store.get(VERSION_DRAFT,OWNER+"/"+id,match.group(3));
            if(match.group(4)==null)return json(200,snapshot);
            if(path.endsWith("/sources"))return new AgentRoutes.Result(200,SourceTrace.inspect(load(id),snapshot),null);
            byte[] data=Files.readAllBytes(root.resolve(id).resolve(snapshot.required("file").asText()));
            if(!digest(data).equals(snapshot.required("sha256").asText())){
                if(path.endsWith("/quality"))return ExportQuality.blocked(match.group(3),"版本文件摘要不一致，请改用完整的历史版本。");
                throw new IOException("版本文件校验失败");
            }
            if(path.endsWith("/quality"))return quality(load(id),snapshot,data,match.group(3),false);
            return new AgentRoutes.Result(200,null,path.endsWith(".pdf")?WordDocuments.pdf(data):data);
        }
        if(post && ("turns".equals(action)||"actions".equals(action))){
            var v=submit(id,input,action.equals("turns")?"chat":input.path("action").asText());
            return json("running".equals(status(v))?202:200,v);
        }
        throw new IllegalArgumentException("操作不支持");
    }
    private AgentRoutes.Result quality(ObjectNode state,ObjectNode doc,byte[] bytes,String label,boolean working)throws IOException{
        JsonNode baseline=doc;
        if("generate".equals(doc.at("/contentTemplate/mode").asText()) && !state.path("versions").isEmpty()
                && (working || !label.equals(state.at("/versions/0/version").asText())))
            baseline=store.get(VERSION_DRAFT,OWNER+"/"+state.required("id").asText(),state.at("/versions/0/version").asText());
        return ExportQuality.inspect(state,doc,baseline,bytes,label,working);
    }
    private AgentRoutes.Result json(int status,ObjectNode value){
        var out=value.deepCopy();out.remove(List.of("requests","file","job","evidence","templateBlocks","retryCheckpoint","retryTarget","retryReference"));
        out.remove(List.of("sourceLocations","materialLinks","initialRequirements"));
        if(out.has("pending"))((ObjectNode)out.get("pending")).remove("materialLinks");
        if(value.has("job")){
            out.set("task",value.at("/job/type"));
            String job=value.at("/job/id").asText();
            out.put("jobId",job);
            if(value.at("/job/checkpoint/outline").isObject()){
                out.set("outline",value.at("/job/checkpoint/outline"));
                out.put("completedChapters",value.at("/job/checkpoint/completed").size());
            }
            Execution active=ACTIVE.get(root.resolve(job));
            if(active!=null)out.set("activeSteps",active.steps.deepCopy());
        }
        for(JsonNode item:out.at("/audit/findings"))((ObjectNode)item).remove("ops");
        if(value.has("currentVersion"))out.put("layoutOutdated",layoutOutdated(value));
        if(value.has("blocks")){
            var review=SrsReview.inspect(value.get("blocks"));
            if(value.has("turns"))review.set("claims",WordDraft.claims(value.get("blocks"),value));
            else if(value.has("claims"))review.set("claims",value.get("claims"));
            out.set("review",review);
        }
        return new AgentRoutes.Result(status,out,null);
    }
    private static boolean layoutOutdated(JsonNode v){
        return !v.path("currentVersion").asText().isEmpty() && v.path("layoutRevision").asInt()<layoutRevision(v);
    }
    static String digest(byte[] bytes){
        return WordExportService.sha256(bytes);
    }
    private ObjectNode load(String id)throws IOException{return store.get(REPORT,OWNER,id);}
    private static String status(JsonNode v){return v.path("status").asText();}
    private static String now(){return Instant.now().toString();}
    private static String requestId(JsonNode body){
        String value=body.path("clientTurnId").asText("");
        if(!value.matches("[A-Za-z0-9_-]{8,100}"))throw new IllegalArgumentException("缺少有效的请求编号");
        return value;
    }
    private static String prompt(JsonNode input){
        String p=input.path("prompt").asText("").strip();
        if(p.isEmpty() || p.length()>6000)throw new IllegalArgumentException("请输入 1 至 6000 字要求");
        return p;
    }
    private static ConcurrentModificationException stale(){
        return new ConcurrentModificationException("文档或提案已变化，请刷新后再操作");
    }
    private static boolean replay(ObjectNode v,JsonNode input,String action){
        String key=requestId(input);
        String hash=digest((action+input).getBytes(StandardCharsets.UTF_8));
        var requests=v.with("requests");
        if(!requests.has(key)){requests.put(key,hash);return false;}
        if(!requests.path(key).asText().equals(hash))throw stale();
        return true;
    }
    private static String templateMode(JsonNode input){
        return input.path("templateMode").asText(input.path("documentType").asText("srs").equals("srs")?"appendix-j":"generate");
    }
    private ObjectNode preflight(JsonNode input)throws IOException{
        String mode=templateMode(input);
        String template=input.path("templateId").asText();
        if(!Set.of("generate","edit").contains(mode))throw new IllegalArgumentException("请选择生成报告或修改章节模式");
        if(!template.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException("请先选择 Word 内容模板");
        var state=JSON.createObjectNode();
        WordDraft.configure(state,input,store);
        state.putObject("job").put("prompt",input.path("prompt").asText("").strip());
        var record=readTemplate(template,input);
        bindTemplate(state,input,record,mode);
        return ReportPreflight.inspect(state,record);
    }

    private ObjectNode readTemplate(String id,JsonNode input)throws IOException{
        if(!contents.source(id).getFileName().toString().endsWith(".docx"))
            throw new IllegalArgumentException("请使用 DOCX 格式的模板");
        var record=contents.read(id);
        if(input.has("templateRevision") && input.path("templateRevision").asLong(-1)!=record.at("/paragraphStyles/revision").asLong())
            throw stale();
        return record;
    }

    /** Share the editable blocks, effective style rules and chapter boundaries with the read-only preview. */
    private ObjectNode bindTemplate(ObjectNode state,JsonNode input,JsonNode record,String mode)throws IOException{
        var blocks=NativeTemplateDraft.read(record);
        NativeTemplateDraft.validate(blocks,blocks);
        state.set("templateBlocks",blocks);
        state.put("title",record.path("name").asText()).put("agentMode",true);
        var info=state.putObject("contentTemplate").put("profile","原生 Word 样式").put("mode",mode)
                .put("fileName",record.at("/source/fileName").asText())
                .put("styleRevision",record.at("/paragraphStyles/revision").asInt());
        String styleId=input.path("styleTemplateId").asText("");
        if(studio && styleId.isEmpty())throw new IllegalArgumentException("请先选择样式模板");
        if(!styleId.isEmpty()){
            if(!studio && !mode.equals("generate"))throw new IllegalArgumentException("修改章节保留原稿排版。");
            var style=styles.read(styleId);
            long revision=style.path("revision").asLong();
            if(input.has("styleTemplateRevision") && input.path("styleTemplateRevision").asLong(-1)!=revision)throw stale();
            info.put("styleTemplateRevision",revision);
            info.set("typography",TemplateTypography.resolve(style.required("rules")));
            info.put("styleTemplateId",styleId).put("profile",style.required("name").asText());
            if(studio){
                info.put("strictTemplates",true).put("styleSha256",WordStyleSnapshot.digest(info.get("typography")));
            }
        }
        if(mode.equals("edit")){
            String target=input.path("targetId").asText();
            if(!target.isBlank()){
                if(WordIntent.index(blocks,target)<0)throw new IllegalArgumentException("请选择模板内的章节");
                state.with("job").put("targetId",target);
            }
            state.set("blocks",blocks.deepCopy());
            reference(state,input);
        }
        return info;
    }

    private synchronized ObjectNode create(JsonNode input)throws IOException{
        String id=UUID.nameUUIDFromBytes(("srs:"+requestId(input)).getBytes(StandardCharsets.UTF_8)).toString();
        try{
            var current=load(id);
            if(replay(current,input,"create"))return current;
            throw stale();
        }catch(NoSuchFileException absent){/* New conversation */}
        String prompt=prompt(input);
        var state=JSON.createObjectNode().put("id",id).put("title","软件需求规格说明")
                .put("revision",1).put("updatedAt",now()).put("currentVersion","").put("templateId","SRS");
        WordDraft.configure(state,input,store);
        state.put("agentMode",input.has("documentType"));
        state.putArray("blocks");state.putArray("versions");state.putArray("turns");
        replay(state,input,"create");
        start(state,prompt,"chat");
        String template=input.path("templateId").asText("");
        String styleId=input.path("styleTemplateId").asText("");
        String mode=templateMode(input);
        if(studio && (!Set.of("generate","edit").contains(mode) || !template.matches("[a-f0-9-]{36}")))
            throw new IllegalArgumentException("请选择内容模板和样式模板进行生成或编辑");
        if(!studio && !styleId.isEmpty() && (template.isEmpty() || template.equals("SRS") || !"generate".equals(mode)))
            throw new IllegalArgumentException("生成报告时可搭配样式模板，修改章节保留原稿排版。");
        Path frozen=root.resolve(id).resolve("template.docx");
        var batch=new ArrayList<Change>();
        if(!template.isEmpty() && !"SRS".equals(template)){
            var record=readTemplate(template,input);
            state.put("templateId",template);
            byte[] bytes;
            if(mode.equals("appendix-j")){
                bytes=Files.readAllBytes(contents.source(template));
                var info=SrsTemplateWord.inspect(bytes);
                info.put("fileName",record.at("/source/fileName").asText()).put("sha256",digest(bytes));
                state.set("template",info);
            }else{
                var info=bindTemplate(state,input,record,mode);
                // Apply the library's layout revision and paragraph-style overrides before freezing it.
                var request=JSON.createObjectNode().put("sourceSha256",record.at("/source/sha256").asText());
                request.set("expectedRevision",record.at("/paragraphStyles/revision"));
                request.putObject("edits");
                bytes=contents.export(template,request);
                info.put("sha256",digest(bytes));
                if(mode.equals("edit")){
                    // Store the original in the same transaction as the conversation, before any tool runs.
                    state.put("currentVersion","V0.0").put("major",0).put("minor",0).put("layoutRevision",layoutRevision(state));
                    var initial=state.withArray("versions").addObject().put("version","V0.0").put("at",now())
                            .put("summary","模板原稿").put("parent","").put("published",false)
                            .put("layoutRevision",layoutRevision(state)).put("sha256",digest(bytes));
                    var snapshot=initial.deepCopy().put("title",state.get("title").asText()).put("file","template.docx")
                            .put("templateId",template).put("documentType",state.get("documentType").asText());
                    snapshot.set("blocks",state.get("templateBlocks"));snapshot.set("contentTemplate",info);
                    if(state.has("sources"))snapshot.set("sources",state.get("sources"));
                    batch.add(Change.insert(VERSION_DRAFT,OWNER+"/"+id,"V0.0",snapshot));
                }
            }
            Files.createDirectories(frozen.getParent());
            Files.write(frozen,bytes,StandardOpenOption.CREATE_NEW);
        }
        batch.add(0,Change.insert(REPORT,OWNER,id,state));
        try{store.write(batch.toArray(new Change[0]));}
        catch(IOException|RuntimeException failure){
            if(state.has("template") || state.has("contentTemplate"))Files.deleteIfExists(frozen);
            throw failure;
        }
        schedule(state);
        return state;
    }
    private static void reference(ObjectNode state,JsonNode input){
        String ref=input.path("referenceId").asText();
        if(ref.isBlank())return;
        JsonNode blocks=state.path("blocks");
        int reference=WordIntent.index(blocks,ref);
        if(!state.has("contentTemplate") || reference<0)
            throw new IllegalArgumentException("请选择当前文档的参考章节");
        int target=WordIntent.index(blocks,input.path("targetId").asText());
        if(target>=0 && Math.max(target,reference)<SrsChapterEdits.end(blocks,Math.min(target,reference)))
            throw new IllegalArgumentException("参考章节和修改范围重叠，请选择两个独立的章节。");
        state.with("job").put("referenceId",ref);
    }
    private static ObjectNode last(ObjectNode state){
        var turns=state.withArray("turns");return (ObjectNode)turns.get(turns.size()-1);
    }
    private static ObjectNode turn(ObjectNode state,String prompt){
        return state.withArray("turns").addObject().put("prompt",prompt).put("at",now());
    }
    private static void start(ObjectNode v,String prompt,String type){
        turn(v,prompt).put("outcome","running").put("task",type);
        v.put("status","running").remove(List.of("error","retryPrompt","retryType"));
        v.putObject("job").put("type",type).put("id",UUID.randomUUID().toString()).put("prompt",prompt);
    }
    private void commit(ObjectNode v,Change... more)throws IOException{
        long rev=v.path("revision").asLong();
        v.put("revision",rev+1).put("updatedAt",now());
        var batch=new ArrayList<Change>();
        batch.add(Change.compare(REPORT,OWNER,v.get("id").asText(),rev,v));
        Collections.addAll(batch,more);
        store.write(batch.toArray(new Change[0]));
    }
    private synchronized ObjectNode submit(String id,JsonNode input,String action)throws IOException{
        var v=load(id);
        if(replay(v,input,action))return v;
        boolean sameJob=action.equals("cancel") && input.hasNonNull("jobId") && input.get("jobId").equals(v.at("/job/id"));
        if(action.equals("cancel") && input.has("jobId") && !sameJob)throw stale();
        if(!sameJob && input.path("expectedRevision").asLong(-1)!=v.path("revision").asLong())throw stale();
        boolean running="running".equals(status(v)),pending="pending".equals(status(v));
        if(running!=action.equals("cancel") || pending!=("apply".equals(action)||"discard".equals(action)))throw stale();
        if(pending && !v.at("/pending/id").asText().equals(input.path("proposalId").asText()))throw stale();
        if(v.path("blocks").isEmpty() && !Set.of("retry","cancel","chat").contains(action))
            throw new IllegalArgumentException("请先完成初稿");
        switch(action){
            case "cancel":{
                Execution active=ACTIVE.get(root.resolve(v.at("/job/id").asText()));
                if(active!=null)last(v).set("steps",active.steps);
                keepProgress(v);
                v.put("status","cancelled");
                last(v).put("outcome","cancelled").put("answer","已取消，本轮未写入。");
                commit(v);
                if(active!=null)active.cancelled=true;
                return v;
            }
            case "regenerate":
            case "chat":{
                boolean regenerate=action.equals("regenerate");
                String target=input.path("targetId").asText("");
                if(regenerate && (!v.has("templateBlocks") || WordIntent.index(v.path("templateBlocks"),target)<0))
                    throw new IllegalArgumentException("请选择要重新生成的模板章节。");
                boolean tableOnly=regenerate && input.path("tableOnly").asBoolean();
                if(tableOnly){
                    var blocks=v.path("blocks");
                    int start=WordIntent.index(blocks,target);
                    if(start<0)throw new IllegalArgumentException("当前版本中找不到目标章节");
                    boolean table=false;
                    int end=SrsChapterEdits.end(blocks,start);
                    for(int i=start+1;i<end;i++){
                        if(blocks.get(i).has("level"))throw new IllegalArgumentException("只生成表格时请选定一个末级章节。");
                        if(blocks.get(i).has("rows") && !blocks.get(i).path("locked").asBoolean())table=true;
                    }
                    if(!table)throw new IllegalArgumentException("所选章节没有可填写的表格。");
                }
                if(input.path("agentMode").asBoolean())v.put("agentMode",true);
                start(v,regenerate && input.path("prompt").asText("").isBlank()?"根据原有要求和资料重新生成所选章节。":prompt(input),action);
                if(tableOnly)v.with("job").with("checkpoint").put("tableOnly",true);
                v.remove(List.of("retryCheckpoint","retryTarget","retryReference"));
                reference(v,input);
                if(!target.isBlank()){
                    if(WordIntent.index(v.path("blocks"),target)<0)throw new IllegalArgumentException("请选择当前文档中的章节");
                    v.with("job").put("targetId",target);
                    if(regenerate)last(v).put("targetId",target);
                }
                break;
            }
            case "audit":start(v,SrsAudit.PROMPT,action);break;
            case "ignore":SrsAudit.ignore(v,input);break;
            case "adopt":{
                var edits=SrsAudit.select(v,input);
                var t=turn(v,"采纳 "+input.path("keys").size()+" 项业务核对建议");
                t.set("changes",edits.changes);
                ArrayNode reasons=t.putArray("reasons");
                for(JsonNode finding:v.at("/audit/findings"))
                    for(JsonNode key:input.path("keys"))if(key.equals(finding.path("key")))reasons.add(finding.get("reason"));
                v.set("blocks",edits.blocks);
                return archive(v,false,"");
            }
            case "retry":
                if(!Set.of("failed","cancelled").contains(status(v)))throw stale();
                start(v,v.path("retryPrompt").asText(last(v).path("prompt").asText()),v.path("retryType").asText("chat"));
                if(v.has("retryCheckpoint"))v.with("job").set("checkpoint",v.remove("retryCheckpoint"));
                if(v.has("retryReference"))v.with("job").set("referenceId",v.remove("retryReference"));
                if(v.has("retryTarget"))v.with("job").set("targetId",v.remove("retryTarget"));
                break;
            case "manual":{
                var result=SrsEdits.manual(v,input);
                if(!result.changes.isEmpty()){
                    v.remove("audit");
                    v.set("blocks",result.blocks);v.put("dirty",true);
                    turn(v,"手工修改").put("outcome","manual").put("answer","已保存到工作稿。").set("changes",result.changes);
                }
                break;
            }
            case "restore":{
                String label=input.path("version").asText();
                ObjectNode target=store.get(VERSION_DRAFT,OWNER+"/"+id,label);
                if(v.path("blocks").equals(target.path("blocks")))throw new IllegalArgumentException("工作稿与目标版本一致");
                var t=turn(v,"恢复到 "+label);
                t.put("outcome","pending").put("answer","确认后将生成新版本，保留全部历史记录。");
                var candidate=v.putObject("pending").put("id",UUID.randomUUID().toString()).put("restoredFrom",label);
                candidate.set("blocks",target.path("blocks"));candidate.putArray("risks").add("恢复 "+label+"，将替换当前工作稿");
                candidate.set("materialLinks",target.path("materialLinks").isArray()?target.get("materialLinks"):JSON.createArrayNode());
                candidate.set("changes",diff(v.path("blocks"),target.path("blocks")));
                v.put("status","pending");break;
            }
            case "discard":
                v.remove("pending");v.put("status","ready");
                last(v).put("outcome","discarded").put("answer","已放弃修改，工作稿保持原样。");break;
            case "apply":{
                ObjectNode proposal=(ObjectNode)v.remove("pending");
                last(v).set("changes",proposal.path("changes"));
                v.set("blocks",proposal.path("blocks"));
                if(proposal.has("materialLinks"))v.set("materialLinks",proposal.get("materialLinks"));
                v.put("lastTargetId",proposal.path("targetId").asText());
                return archive(v,false,proposal.path("restoredFrom").asText(""));
            }
            case "save":case "publish":{
                boolean publish=action.equals("publish");
                if(publish)SrsEdits.checkPublication(v.path("blocks"));
                boolean reformat=!v.path("dirty").asBoolean() && layoutOutdated(v);
                if(!v.path("dirty").asBoolean() && !reformat && (!publish || v.path("currentVersion").asText().matches("V[1-9]\\d*\\.0")))return v;
                turn(v,publish?"发布定稿":reformat?"更新文档排版，保留原文与历史版本":
                        input.has("prompt")?prompt(input):"保存工作稿为版本");
                return archive(v,publish,"");
            }
            default:throw new IllegalArgumentException("不支持此操作");
        }
        commit(v);
        if("running".equals(status(v)))schedule(v);
        return v;
    }
    static ArrayNode diff(JsonNode old,JsonNode next){
        var changes=JSON.createArrayNode();Map<String,JsonNode> before=new LinkedHashMap<>();
        for(var item:old)before.put(item.get("id").asText(),item);
        for(var item:next){
            var prev=before.remove(item.get("id").asText());
            if(!item.equals(prev))entry(changes,prev,item);
        }
        for(var item:before.values())entry(changes,item,null);
        return changes;
    }
    private static void entry(ArrayNode list,JsonNode before,JsonNode after){
        list.addObject().put("kind",before==null?"新增":after==null?"删除":"修改")
                .put("id",(before==null?after:before).path("id").asText())
                .put("before",contents(before)).put("after",contents(after));
    }
    private static String contents(JsonNode item){
        return item==null?"":item.has("rows")?item.get("rows").toString():item.get("text").asText();
    }

    private void schedule(ObjectNode state){
        String job=state.at("/job/id").asText();
        Path key=root.resolve(job);
        var execution=new Execution();
        if(ACTIVE.putIfAbsent(key,execution)!=null)return;
        var frozen=state.deepCopy();
        var selected=client==null?null:client.snapshot();
        if(selected!=null && !selected.modelName().isBlank())last(frozen).put("model",selected.modelName());
        try{
            POOL.execute(()->{
                try{generate(frozen,execution,selected);}
                catch(Exception e){fail(state,e);}
                finally{ACTIVE.remove(key);}
            });
        }catch(RejectedExecutionException e){ACTIVE.remove(key);fail(state,e);}
    }
    // Retry only the remote inference, never a tool mutation or publication transaction.
    private StructuredAiClient transientRetry(StructuredAiClient selected,Execution execution){
        return request->{
            try{return selected.generateJson(request);}
            catch(IllegalStateException failure){
                if(execution.cancelled || Thread.currentThread().isInterrupted()
                        || !(failure.getCause() instanceof IOException
                        || String.valueOf(failure.getMessage()).matches(".*HTTP (429|5[0-9]{2})$")))throw failure;
                try{Thread.sleep(700);}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new CancellationException();}
                if(execution.cancelled)throw new CancellationException();
                return selected.generateJson(request);
            }
        };
    }
    private void generate(ObjectNode v,Execution execution,StructuredAiClient selected)throws Exception{
        var agent=new WordReportAgent(v,studio && selected!=null?transientRetry(selected,execution):selected,()->saveCheckpoint(v));
        if(studio && v.has("contentTemplate") && !agent.auditing){
            // 候选稿和最终归档走同一份双模板合同，审查阶段不写历史版本。
            new ReportMission(agent, execution, blocks -> exportTemplate(v, blocks).getVerification()).run();
        }else agent.execute(()->execution.cancelled,execution::update);
        last(v).set("steps",execution.steps);
        if(agent.audit!=null){
            ObjectNode report=agent.audit;
            v.remove("job");
            v.set("audit",report);
            int size=report.path("findings").size();
            last(v).put("outcome","reviewed").put("answer",size==0?"本轮未发现新的业务问题，工作稿未改动。":
                    "发现 "+size+" 项建议或问题，工作稿未改动。可在「内容核对」查看。");
            v.put("status","ready");commit(v);return;
        }
        var result=agent.result;
        if(agent.coverage!=null)last(v).set("coverage",agent.coverage);
        if(v.path("blocks").isEmpty())v.put("initialRequirements",v.at("/job/prompt").asText());
        var links=SourceTrace.retained(result.blocks,v.path("materialLinks"),v.at("/job/checkpoint/materialLinks"));
        String resolved=v.at("/job/resolvedTarget").asText();
        v.remove("job");
        var current=load(v.path("id").asText());
        if(current.path("revision").asLong()!=v.path("revision").asLong())return;
        var turn=last(v);
        turn.put("answer",result.answer);
        if(result.changes.isEmpty()){
            turn.put("outcome","answer");
            if(result.answer.isEmpty())turn.put("answer","未发现需要更新的内容。");
            v.put("status","ready");commit(v);return;
        }
        if(!result.risks.isEmpty()){
            var pending=v.putObject("pending").put("id",UUID.randomUUID().toString());
            pending.put("targetId",resolved);
            pending.set("materialLinks",links);
            pending.set("risks",JSON.valueToTree(result.risks));pending.set("blocks",result.blocks);
            pending.set("changes",result.changes);
            turn.put("outcome","pending").put("answer","请先核对改动，当前工作稿尚未改变。");
            v.put("status","pending");commit(v);return;
        }
        if(!v.path("blocks").isEmpty())turn.set("changes",result.changes);
        v.set("blocks",result.blocks);v.put("title",result.title);
        v.set("materialLinks",links);
        archive(v,false,"");
    }
    private synchronized void saveCheckpoint(ObjectNode v)throws IOException{
        commit(v);
    }
    private static void keepProgress(ObjectNode v){
        v.put("retryType",v.at("/job/type").asText("chat"));
        v.put("retryPrompt",v.at("/job/prompt").asText());
        if(v.has("job") && v.get("job").has("checkpoint"))v.set("retryCheckpoint",v.at("/job/checkpoint"));
        if(v.get("job").has("referenceId"))v.set("retryReference",v.at("/job/referenceId"));
        if(v.get("job").has("targetId"))v.set("retryTarget",v.at("/job/targetId"));
        v.remove("job");
    }
    private void fail(ObjectNode state,Exception failure){
        try{
            var v=load(state.get("id").asText());
            if(!state.at("/job/id").equals(v.at("/job/id")))return;
            String reason="生成或排版未完成，请重试。";
            if(failure instanceof IllegalArgumentException)reason="生成内容或编辑范围未通过检查，请重试或缩小范围。";
            if(failure instanceof SrsDeletions.Refused)reason=failure.getMessage();
            if(failure.getCause() instanceof SrsEdits.InvalidOperation ||
                    failure.getCause() instanceof com.fasterxml.jackson.core.JsonProcessingException)reason=failure.getMessage();
            if(failure instanceof RejectedExecutionException)reason="任务队列繁忙，请稍后重试。";
            if(failure instanceof IllegalStateException){
                reason="模型未配置或暂时不可用，请检查模型服务后重试。";
                var m=Pattern.compile("HTTP [0-9]{3}").matcher(String.valueOf(failure.getMessage()));
                if(m.find())reason="模型服务返回 "+m.group()+"，请检查模型配置和额度。";
            }
            if(failure instanceof ReportMission.Stopped)reason=failure.getMessage();
            if(failure instanceof WordDeliveryCheck.Rejected)reason=failure.getMessage();
            if(failure instanceof WordReportAgent.InvalidResponse)reason=failure.getMessage();
            if(failure instanceof AgentEngine.LimitReached)reason="本轮超过执行上限，请重试，已完成的章节会保留。";
            var execution=ACTIVE.get(root.resolve(v.at("/job/id").asText()));
            if(execution!=null){
                last(v).set("steps",execution.steps);
                if(execution.agents!=null)last(v).set("agents",execution.agents);
                if(execution.review!=null)last(v).set("independentReview",execution.review);
            }
            keepProgress(v);
            if("audit".equals(v.path("retryType").asText()) && failure instanceof IllegalArgumentException)
                reason="核对结果缺少有效的原文位置或建议内容，请重新核对。未更改工作稿。";
            v.put("status","failed").put("error",reason);
            last(v).put("outcome","failed").put("answer",reason);commit(v);
        }catch(ConcurrentModificationException ignored){/* A newer state already won. */}
        catch(IOException io){java.util.logging.Logger.getLogger(getClass().getName()).warning("Unable to record SRS task failure");}
    }
    /**
     * 将会话数据收窄为导出参数。模型、提示词、资料和对话状态都留在 Agent 侧。
     * @param state 当前工作稿
     * @param blocks 候选正文或经审查的最终正文
     * @return 同一次渲染的文件和回读回执
     * @throws IOException 缺少冻结模板、样式失效或文件不符合交付要求
     */
    private WordExportResult exportTemplate(ObjectNode state, JsonNode blocks) throws IOException {
        var info = state.path("contentTemplate");
        var style = ReportMission.checkStyles(info);
        Path source = root.resolve(state.required("id").asText()).resolve("template.docx");
        var request = new WordExportRequest(Files.readAllBytes(source), info.path("sha256").asText(""),
                state.path("templateBlocks"), blocks, style, "edit".equals(info.path("mode").asText()));
        return WordExportService.export(request);
    }

    // 老版本存档和无内容模板的规格说明仍使用各自的源文件格式。
    private byte[] renderOriginal(ObjectNode v, String version) throws IOException {
        if(v.has("template")){
            byte[] bytes=Files.readAllBytes(root.resolve(v.get("id").asText()).resolve("template.docx"));
            if(!digest(bytes).equals(v.at("/template/sha256").asText()))throw new IOException("原始模板校验失败");
            return SrsTemplateWord.render(bytes,v,version);
        }
        ObjectNode draft=JSON.createObjectNode().put("title",v.required("title").asText()).put("srsAuthoring",true);
        draft.set("blocks",v.required("blocks"));
        return WordDocuments.export(draft,styles,"SRS");
    }
    private byte[] checkedExport(ObjectNode state, String version) throws IOException {
        if (!state.has("contentTemplate")) return renderOriginal(state, version);
        var info = state.path("contentTemplate");
        var turn = last(state);
        ObjectNode check;
        byte[] bytes;

        // 工作台始终要求双模板，不能通过删除工作稿中的 strictTemplates 标记绕过校验。
        if (studio || info.path("strictTemplates").asBoolean()) {
            WordExportResult result = exportTemplate(state, state.get("blocks"));
            bytes = result.getDocx();
            check = result.getVerification();
            // 审查回执只属于通过审查的正文，手动编辑后不能沿用上一次的批准标记。
            if (turn.at("/independentReview/approved").asBoolean()
                    && turn.path("verifiedCandidate").asText().equals(digest(JSON.writeValueAsBytes(state.path("blocks"))))) {
                check.set("independentReview", turn.path("independentReview").deepCopy());
            }
        } else {
            // 仅兼容无样式快照的原生 Word 历史任务，保留原模板布局。
            Path source = root.resolve(state.required("id").asText()).resolve("template.docx");
            if (!digest(Files.readAllBytes(source)).equals(info.path("sha256").asText())) {
                throw new IOException("冻结模板校验失败");
            }
            var rules = info.has("typography") ? info.get("typography") : JSON.createObjectNode();
            bytes = NativeTemplateDraft.render(source, state.required("templateBlocks"), state.required("blocks"), rules);
            check = WordDeliveryCheck.inspect(bytes, state.path("blocks"), state.path("templateBlocks"));
        }
        if (turn.has("coverage")) check.set("coverage", turn.remove("coverage"));
        state.set("verification", check.put("runtime", WordAgentRuntime.load().name()).put("version", version));
        return bytes;
    }

    private ObjectNode archive(ObjectNode v,boolean publish,String restored)throws IOException{
        int major=v.path("major").asInt(),minor=v.path("minor").asInt(-1);
        if(publish){major++;minor=0;}else minor++;
        String version="V"+major+"."+minor,id=v.get("id").asText();
        var currentTurn=last(v);
        if("ReAct".equals(currentTurn.path("orchestration").asText()) && restored.isEmpty()){
            String approved=currentTurn.path("verifiedCandidate").asText();
            if(!currentTurn.at("/independentReview/approved").asBoolean()
                    || !approved.equals(digest(JSON.writeValueAsBytes(v.required("blocks")))))
                throw new ReportMission.Stopped("审查通过的内容与待归档版本不一致，未写入文档。");
        }
        byte[] bytes=checkedExport(v,version);
        Path file=Files.createTempFile(Files.createDirectories(root.resolve(id)),"version-",".docx");
        try{
            Files.write(file,bytes);
            var info=v.withArray("versions").addObject().put("version",version).put("at",now()).put("layoutRevision",layoutRevision(v))
                    .put("parent",v.get("currentVersion").asText()).put("summary",last(v).path("prompt").asText())
                    .put("published",publish).put("sha256",digest(bytes));
            if(!restored.isEmpty())info.put("restoredFrom",restored);
            var snapshot=info.deepCopy().put("title",v.get("title").asText()).put("file",file.getFileName().toString())
                    .put("templateId",v.path("templateId").asText("SRS"));
            snapshot.put("documentType",v.path("documentType").asText("srs"));
            if(v.has("sources"))snapshot.set("sources",v.path("sources"));
            if(v.has("materialLinks")){
                v.set("materialLinks",SourceTrace.retained(v.path("blocks"),v.get("materialLinks")));
                snapshot.set("materialLinks",v.get("materialLinks"));
            }
            snapshot.set("claims",WordDraft.claims(v.path("blocks"),v));
            if(v.has("template"))snapshot.set("template",v.get("template"));
            if(v.has("contentTemplate")){
                snapshot.set("contentTemplate",v.get("contentTemplate"));
                snapshot.set("verification",v.get("verification"));
            }
            snapshot.set("blocks",v.get("blocks"));
            v.put("currentVersion",version).put("major",major).put("minor",minor).put("layoutRevision",layoutRevision(v))
                    .put("status","ready").put("dirty",false);
            v.remove(List.of("error","audit","retryPrompt","retryType","retryCheckpoint","retryTarget"));
            var turn=last(v);
            if(!turn.hasNonNull("answer") || turn.path("answer").asText().isBlank() || "pending".equals(turn.path("outcome").asText()))
                turn.put("answer",publish?"已发布定稿。":"已保存修改。");
            turn.put("outcome",restored.isEmpty()?"applied":"restored").put("version",version);
            commit(v,Change.insert(VERSION_DRAFT,OWNER+"/"+id,version,snapshot));
            return v;
        }catch(IOException|RuntimeException e){Files.deleteIfExists(file);throw e;}
    }
}
