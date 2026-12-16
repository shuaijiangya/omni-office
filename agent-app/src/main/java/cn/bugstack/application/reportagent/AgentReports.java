package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.FileWordContentTemplates;
import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStore;
import cn.bugstack.application.template.WordWorkspaceStore.Change;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/**
 * 报告工作区的应用入口。负责资料管理、任务状态、审查和版本发布。
 * 报告写操作先校验调用方持有的修订号，过期请求不能覆盖其他会话的更改。
 */
public final class AgentReports {
    private final Path root;
    private final WordWorkspaceStore store;
    private final FileWordFormatTemplates styles;
    private final FileWordContentTemplates contents;
    private final StructuredAiClient model;
    private final ReportDocumentLibrary library;
    final SrsAuthoring authoring;

    private static void requireText(String text, String label) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException(label + "不能为空");
    }

    private static void requireObject(JsonNode input) {
        if (input == null || !input.isObject()) throw new IllegalArgumentException("请提供有效的请求对象");
    }

    // 在存储边界处理异常实现。记录不存在仍由存储抛出 NoSuchFileException，以保留 404 语义。
    private ObjectNode readRecord(WordWorkspaceStore.Kind kind, String id) throws IOException {
        requireText(id, "记录标识");
        var record = store.get(kind, "", id);
        if (record == null) throw new IOException("工作区未返回记录");
        return record;
    }

    private Collection<ObjectNode> records(WordWorkspaceStore.Kind kind) throws IOException {
        var result = store.list(kind, "");
        if (result == null || result.values().stream().anyMatch(Objects::isNull)) {
            throw new IOException("工作区未返回有效的记录列表");
        }
        return result.values();
    }

    private static Path templateRoot(Path root) {
        if (root == null) throw new IllegalArgumentException("缺少工作区目录");
        return root.resolveSibling("word-content-templates");
    }

    /**
     * 创建报告工作区服务。
     * @param root 工作区根目录
     * @param store 工作区持久化实现
     * @param styles 样式模板库
     * @param model 可选的模型客户端，未设置时仍支持本地文档操作
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     */
    public AgentReports(Path root,WordWorkspaceStore store,FileWordFormatTemplates styles,StructuredAiClient model) {
        this(root, store, styles, model, null);
    }

    /**
     * 创建报告工作区服务。
     * @param root 工作区根目录
     * @param store 工作区持久化实现
     * @param styles 样式模板库
     * @param model 可选的模型客户端，未设置时仍支持本地文档操作
     * @param documentLibraryUrl 可选的外部资料库地址
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     */
    public AgentReports(Path root, WordWorkspaceStore store, FileWordFormatTemplates styles, StructuredAiClient model,
                        String documentLibraryUrl) {
        this(root, store, styles, new FileWordContentTemplates(templateRoot(root),model,store),
                model, documentLibraryUrl);
    }

    /**
     * 创建报告工作区服务。
     * @param root 工作区根目录
     * @param store 工作区持久化实现
     * @param styles 样式模板库
     * @param contents 内容模板库
     * @param model 可选的模型客户端，未设置时仍支持本地文档操作
     * @param documentLibraryUrl 可选的外部资料库地址
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     */
    public AgentReports(Path root, WordWorkspaceStore store, FileWordFormatTemplates styles, FileWordContentTemplates contents,
                        StructuredAiClient model, String documentLibraryUrl) {
        this(root,store,styles,contents,model,documentLibraryUrl,false);
    }

    /**
     * 创建报告工作区服务。
     * @param root 工作区根目录
     * @param store 工作区持久化实现
     * @param styles 样式模板库
     * @param contents 内容模板库
     * @param model 可选的模型客户端，未设置时仍支持本地文档操作
     * @param documentLibraryUrl 可选的外部资料库地址
     * @param agentScopeStudio 是否启用工作台的双模板约束和自主审查
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     */
    public AgentReports(Path root, WordWorkspaceStore store, FileWordFormatTemplates styles, FileWordContentTemplates contents,
                        StructuredAiClient model,String documentLibraryUrl,boolean agentScopeStudio) {
        if(root==null || store==null || styles==null || contents==null)
            throw new IllegalArgumentException("缺少根目录、工作区、样式模板或内容模板仓库");
        this.root=root;this.store=store;this.styles=styles;this.contents=contents;this.model=model;
        this.library=new ReportDocumentLibrary(documentLibraryUrl);
        this.authoring=new SrsAuthoring(root.resolve("authoring"),store,styles,model,contents,agentScopeStudio);
    }

    /**
     * 解析并保存资料原件和内容索引。
     * @param name 含扩展名的资料文件名
     * @param bytes 资料原件字节
     * @return 已保存的资料摘要
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode upload(String name,byte[] bytes) throws IOException {
        requireText(name, "文件名");
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("上传文件不能为空");
        return storeMaterial(name, bytes, UUID.randomUUID().toString(), null, sha(bytes));
    }

    ObjectNode documentCatalog() throws IOException { return library.catalog(); }

    ObjectNode importDocument(JsonNode selection) throws IOException {
        return importDocument(library, selection);
    }

    ObjectNode reviewMaterials() throws IOException {
        var bundled = new ReportDocumentLibrary(null);
        var response = JSON.createObjectNode();
        var examples = response.putArray("materials");
        for (JsonNode item : bundled.catalog().required("documents")) examples.add(importDocument(bundled,item));
        return response;
    }

    synchronized ObjectNode exerciseMaterials() throws IOException {
        var result=JSON.createObjectNode();var entries=result.putArray("materials");
        for(int i=0;i<ReaderExercise.KEYS.length;i++){
            var source=JSON.createObjectNode().put("library","城市图书馆读者服务演练").put("simulated",true).put("exerciseBatch",ReaderExercise.KEYS[i]);
            entries.add(exerciseSource(ReaderExercise.name(i),ReaderExercise.fixture(i),source));
        }
        result.set("supplement",comparisonRegister());
        return result;
    }
    private ObjectNode comparisonRegister()throws IOException{
        var meta=JSON.createObjectNode().put("library","城市图书馆演练核对台账").put("simulated",true)
                .put("definition","desk-v1");
        meta.putArray("batches").add("desk25").add("desk26");
        return exerciseSource("2025至2026读者咨询台跨年度核对记录（模拟）.txt",ReaderExercise.EXAMPLE.getBytes(StandardCharsets.UTF_8),meta);
    }
    private synchronized ObjectNode exerciseSource(String name,byte[] bytes,ObjectNode source)throws IOException{
        String digest=sha(bytes);
        String id=UUID.nameUUIDFromBytes(("reader-library/"+name+"/"+digest).getBytes(StandardCharsets.UTF_8)).toString();
        try{return readRecord(AGENT_MATERIAL_SUMMARY, id);}
        catch(NoSuchFileException missing){return storeMaterial(name,bytes,id,source,digest);}
    }
    private void exercisePlan(ObjectNode record,String choice,boolean reset)throws IOException{
        var batches=JSON.createArrayNode();var supplements=new ArrayList<ObjectNode>();
        for(JsonNode id:record.path("materialIds")){
            var m=material(id.asText());var batch=ReaderExercise.inspect(m);batches.add(batch);
            if("补充材料".equals(batch.path("scope").asText()))supplements.add(m);
        }
        ReaderExercise.plan(record,batches,choice,reset);
        var x=record.with("exercise");
        for(ObjectNode m:supplements){
            if(ReaderExercise.isEvidence(x,m.get("id").asText()))continue;
            String text=evidenceText(m);
            if(text.length()<=32000 && ReaderExercise.validates(x,text))
                x.withArray("evidence").addObject().put("mode","selected").put("text",text).put("id",m.get("id").asText())
                        .put("sha256",m.get("sha256").asText()).put("name",m.get("name").asText()).put("addedAt",Instant.now().toString());
        }
        ReaderExercise.assess(record);
    }
    private static String evidenceText(JsonNode m){
        var body=new StringBuilder();
        for(JsonNode b:m.path("blocks")){
            if(b.has("text"))body.append(b.get("text").asText()).append('\n');
            body.append(ReaderExercise.comparisonRows(b.path("rows")));
            for(JsonNode row:b.path("rows")){for(JsonNode c:row)body.append(c.asText()).append(' ');body.append('\n');}
            if(body.length()>32000)break;
        }
        return body.toString();
    }
    ObjectNode evidence(String id,JsonNode input)throws IOException{
        var r=checked(id,input);if(!r.has("exercise") || r.has("pendingInstruction") || r.has("generation"))
            throw new IllegalArgumentException("请在可编辑的演练报告方案中补充材料");
        var x=r.with("exercise");String mode=input.path("mode").asText(),text;
        ObjectNode m;
        if(mode.equals("file") || mode.equals("auto")){
            if(mode.equals("auto")){
                m=comparisonRegister();
                Set<String> matching=new HashSet<>();
                for(JsonNode b:x.path("batches"))if(ReaderExercise.comparable(b) && b.has("rate") && b.path("definition").equals(m.at("/source/definition")))matching.add(b.path("key").asText());
                for(JsonNode batch:m.at("/source/batches"))if(!matching.contains(batch.asText()))
                    throw new IllegalArgumentException("资料库没有符合本次场次和口径的跨年度核对记录");
                m=material(m.get("id").asText());
            }else m=material(input.path("materialId").asText());
            text=bounded(evidenceText(m),32000,"核对材料文字");
        }else{
            if(!mode.equals("text"))throw new IllegalArgumentException("未知补充方式");
            text=bounded(input.path("text").asText().strip(),12000,"说明");
            if(text.isBlank())throw new IllegalArgumentException("请补充文字说明");
            var meta=JSON.createObjectNode().put("library","本次会话补充说明").put("simulated",false);
            m=exerciseSource("章节材料说明-"+id+".txt",text.getBytes(StandardCharsets.UTF_8),meta);
        }
        String mid=m.get("id").asText();var ids=r.withArray("materialIds");
        boolean bound=false;for(JsonNode item:ids)if(item.asText().equals(mid))bound=true;
        boolean recorded=ReaderExercise.isEvidence(x,mid);
        boolean newlyAssigned=false;
        for(JsonNode section:r.path("sections")){
            if(section.path("materialIds").isEmpty())continue;
            boolean needed=ReaderExercise.HISTORY.equals(section.path("id").asText()) && ReaderExercise.validates(x,text);
            for(JsonNode name:section.path("requiredSources"))if(name.equals(m.get("name")))needed=true;
            for(JsonNode selected:section.path("materialIds"))if(selected.asText().equals(mid))needed=false;
            if(needed){((ObjectNode)section).withArray("materialIds").add(mid);newlyAssigned=true;}
        }
        if(recorded && bound && !newlyAssigned)return visible(r);
        if(!bound){if(ids.size()>=25)throw new IllegalArgumentException("本报告材料已达 25 份");ids.add(mid);}
        if(!recorded)x.withArray("evidence").addObject().put("id",mid).put("name",m.get("name").asText()).put("mode",mode)
                .put("sha256",m.get("sha256").asText()).put("text",text).put("addedAt",Instant.now().toString());
        exercisePlan(r,x.path("choice").asText(),false);
        if(!r.path("blocks").isEmpty())r.put("status","draft").put("needsGeneration",true);
        return update(r);
    }
    byte[] artifact(String id,String name)throws IOException{
        var r=get(id);
        if(!r.has("exercise"))throw new NoSuchFileException("本报告没有演练过程文件");
        return ExerciseArtifacts.create(r,name,styles);
    }

    private ObjectNode importDocument(ReportDocumentLibrary library, JsonNode selection) throws IOException {
        String key = selection.path("id").asText(""), digest = selection.path("sha256").asText("");
        if (!selection.path("id").isTextual() || !ReportDocumentLibrary.ID.matcher(key).matches()
                || !ReportDocumentLibrary.SHA256.matcher(digest).matches())
            throw new IllegalArgumentException("请选择清单中的文档和版本");
        ObjectNode catalog = library.catalog();
        for (JsonNode item : catalog.required("documents")) {
            if (!key.equals(item.get("id").asText())) continue;
            if (!digest.equals(item.get("sha256").asText()))
                throw new ReportDocumentLibrary.Failure(409, "外部文档已更新，请刷新清单后重新选择", null);
            String name = item.get("name").asText();
            String identity = JSON.createArrayNode().add(library.identity()).add(key).add(name).add(digest).toString();
            String id = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
            try { return readRecord(AGENT_MATERIAL_SUMMARY, id); }
            catch (NoSuchFileException newVersion) { /* import an immutable snapshot */ }
            byte[] bytes = library.file(key);
            if (!digest.equals(sha(bytes)))
                throw ReportDocumentLibrary.unavailable("外部文件与清单校验值不一致，请刷新资料库后重试", null);
            ObjectNode source = JSON.createObjectNode().put("library", catalog.get("name").asText())
                    .put("documentId", key).put("simulated", catalog.get("simulated").asBoolean());
            try { return storeMaterial(name, bytes, id, source, digest); }
            catch (IOException failure) {
                // Another importer may have committed the same snapshot and both index records.
                try { return readRecord(AGENT_MATERIAL_SUMMARY, id); }
                catch (NoSuchFileException missing) { throw failure; }
            }
        }
        throw new NoSuchFileException(key);
    }

    private ObjectNode storeMaterial(String name, byte[] bytes, String id, ObjectNode source, String digest) throws IOException {
        ObjectNode parsed=AgentMaterials.parse(name,bytes);
        validateBlocks(parsed.path("blocks"));
        parsed.put("id",id).put("name",name).put("sizeBytes",bytes.length).put("blockCount",parsed.required("blocks").size())
                .put("createdAt",Instant.now().toString()).put("sha256",digest);
        if (source != null) parsed.set("source", source);
        int tables=0,images=0;
        for(JsonNode block:parsed.path("blocks")){
            if("table".equals(block.path("type").asText()))tables++;
            if("image".equals(block.path("type").asText()))images++;
        }
        parsed.put("summary",parsed.path("blockCount").asInt()+" 个内容块 · "+tables+" 张表 · "+images+" 幅图");
        var summary=parsed.deepCopy(); summary.remove("blocks");
        Path files=Files.createDirectories(root.resolve("materials")), original=Files.createTempFile(files,id+"-",".source");
        try {
            Files.write(original,bytes);parsed.put("file",original.getFileName().toString());
            store.write(Change.insert(AGENT_MATERIAL,"",id,parsed),Change.insert(AGENT_MATERIAL_SUMMARY,"",id,summary));
        }catch(IOException|RuntimeException failure){Files.deleteIfExists(original);throw failure;}
        return summary;
    }

    /**
     * 读取资料正文，去掉内部文件位置。
     * @param id 资料标识
     * @return 可供引用的资料内容
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode material(String id)throws IOException{
        var record=readRecord(AGENT_MATERIAL, id);record.remove("file");return record;
    }

    /**
     * 读取资料预览及其来源信息。
     * @param id 资料标识
     * @return 原文摘录、名称和摘要
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode materialPreview(String id)throws IOException{
        var data=material(id);
        return WordDraft.excerpt(data).put("name",data.get("name").asText()).put("sha256",data.get("sha256").asText());
    }

    /**
     * 同步更新资料记录和列表名称，保留原始文件类型。
     * @param id 资料标识
     * @param name 含扩展名的资料文件名
     * @return 更新后的资料摘要
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public synchronized ObjectNode renameMaterial(String id,String name)throws IOException{
        requireText(name, "资料名称");
        var data=readRecord(AGENT_MATERIAL, id);
        String old=data.get("name").asText();
        if(name==null || name.isBlank() || name.length()>180 || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl) || name.lastIndexOf('.')<=0
                || old.lastIndexOf('.')<0 || !name.substring(name.lastIndexOf('.')).equalsIgnoreCase(old.substring(old.lastIndexOf('.'))))
            throw new IllegalArgumentException("请输入有效的资料名称并保留原扩展名");
        var summary=readRecord(AGENT_MATERIAL_SUMMARY, id);
        for(ObjectNode item:List.of(data,summary)){
            item.put("name",name.strip());
            if(old.equals(item.path("title").asText()))item.put("title",name.strip());
        }
        store.write(Change.update(AGENT_MATERIAL,"",id,data),Change.update(AGENT_MATERIAL_SUMMARY,"",id,summary));
        return summary;
    }

    private Path materialPath(ObjectNode data)throws IOException{
        String file=data.path("file").asText();
        if(!file.startsWith(data.get("id").asText()+"-") || !file.endsWith(".source") || file.contains("/") || file.contains("\\"))
            throw new NoSuchFileException("资料原件不存在");
        Path original=root.resolve("materials").resolve(file);
        if(Files.isSymbolicLink(original))throw new IOException("资料原件无效");
        return original;
    }

    /**
     * 取得下载时使用的资料名称。
     * @param id 资料标识
     * @return 文件名
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public String materialName(String id)throws IOException{
        return readRecord(AGENT_MATERIAL_SUMMARY, id).get("name").asText();
    }

    /**
     * 校验资料摘要并读取原件。
     * @param id 资料标识
     * @return 与入库摘要一致的原文件字节
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public byte[] materialSource(String id)throws IOException{
        var data=readRecord(AGENT_MATERIAL, id);
        byte[] bytes=Files.readAllBytes(materialPath(data));
        if(!data.get("sha256").asText().equals(sha(bytes)))throw new IOException("资料原件校验失败");
        return bytes;
    }

    /**
     * 检查报告引用并删除未使用的资料。
     * @param id 资料标识
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public synchronized void deleteMaterial(String id)throws IOException{
        requireText(id, "资料标识");
        // Authoring sessions keep their own excerpts. Legacy reports still read the library on each revision.
        for(var report:records(AGENT_REPORT))
            for(var entry:report.path("materialIds"))
                if(id.equals(entry.asText()))throw new IllegalArgumentException("已有报告仍引用这份原件，暂时无法删除");
        var original=materialPath(readRecord(AGENT_MATERIAL, id));
        store.write(Change.delete(AGENT_MATERIAL,"",id),Change.delete(AGENT_MATERIAL_SUMMARY,"",id));
        Files.deleteIfExists(original);
    }

    /**
     * 按更新时间倒序查询资料。
     * @return 资料摘要数组
     * @throws IOException 文档或工作区读写失败
     */
    public ArrayNode materials()throws IOException{return summaries(AGENT_MATERIAL_SUMMARY);}

    /**
     * 按更新时间倒序查询报告。
     * @return 报告摘要数组
     * @throws IOException 文档或工作区读写失败
     */
    public ArrayNode reports()throws IOException{return summaries(AGENT_REPORT_SUMMARY);}
    private ArrayNode summaries(WordWorkspaceStore.Kind kind)throws IOException{
        var result=JSON.createArrayNode();
        records(kind).stream().sorted(Comparator.comparing((ObjectNode n)->n.path("updatedAt").asText(n.path("createdAt").asText())).reversed()).forEach(result::add);
        return result;
    }

    /**
     * 从所选资料建立报告工作稿。
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @return 新报告的状态和修订号
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode create(JsonNode request)throws IOException{
        requireObject(request);
        JsonNode ids=request.path("materialIds");
        if(!ids.isArray() || ids.isEmpty() || ids.size()>25)throw new IllegalArgumentException("请选择 1 至 25 份材料");
        var unique=new LinkedHashSet<String>();var headings=new LinkedHashSet<String>();
        String firstTitle="";
        for(JsonNode id:ids){
            if(!id.isTextual() || !unique.add(id.textValue()))throw new IllegalArgumentException("材料编号无效或重复");
            var material=material(id.asText());
            if(firstTitle.isEmpty())firstTitle=material.path("title").asText();
            for(JsonNode b:material.path("blocks"))
                if("heading".equals(b.path("type").asText()) && b.path("level").asInt()==1 && headings.size()<200)
                    headings.add(b.path("text").asText());
        }
        String title=request.path("title").asText("").strip();if(title.isEmpty())title=firstTitle;
        var record=JSON.createObjectNode().put("id",UUID.randomUUID().toString()).put("status","plan").put("revision",1)
                .put("title",bounded(title,260,"报告标题")).put("prompt",bounded(request.path("prompt").asText(""),12000,"提示词"))
                .put("createdAt",Instant.now().toString());
        record.set("materialIds",ids.deepCopy());record.putArray("blocks");var plan=record.putArray("plan");
        if(headings.isEmpty())plan.add("材料综述");else headings.forEach(plan::add);
        if (request.hasNonNull("templateId")) selectStyle(record, request);
        if (request.hasNonNull("contentTemplateId") || request.hasNonNull("contentTemplate")) {
            boolean imported = request.hasNonNull("contentTemplateId");
            boolean exercise = !imported && "exercise".equals(request.path("contentTemplate").asText());
            if (imported) {
                bindContentTemplate(record, request);
            } else {
                String preset = request.get("contentTemplate").asText();
                boolean prototype = "prototype-outline".equals(preset);
                if (!exercise && !prototype && !"review".equals(preset)) throw new IllegalArgumentException("未知内容模板");
                record.put("contentTemplate","review").put("generationPreference","review");
                if(prototype)record.put("outlinePreset","prototype-outline");
                if(exercise)exercisePlan(record,"auto",true);
                else ReviewTemplate.configure(record, ReviewTemplate.sections(record));
            }
            if (!record.has("templateId")) record.put("templateId", ReviewTemplate.style(styles));
            if (imported && request.has("sections")) ReviewTemplate.configure(record,request.get("sections"));
            if(request.path("planFromPrompt").asBoolean() && !record.path("prompt").asText().isBlank()){
                var command=JSON.createObjectNode().put("target","plan").put("initial",true).set("instruction",record.get("prompt"));
                try{
                    var proposal=ReportInstruction.propose(record,command,model,sourceDescriptions(record));
                    if(!proposal.path("changes").isEmpty())ReportInstruction.apply(record,proposal);
                    if(exercise){ReaderExercise.noteChanges(record,proposal);ReaderExercise.assess(record);}
                    record.set("planningNote",proposal.get("summary"));
                }catch(IllegalArgumentException | IllegalStateException unavailable){
                    record.put("planningNote","已载入模板章节。自动策划暂未完成，可在方案中继续发送调整指令。");
                }
            }
        }
        record.put("updatedAt",record.path("createdAt").asText());
        store.write(Change.insert(AGENT_REPORT,"",record.get("id").asText(),record),
                Change.insert(AGENT_REPORT_SUMMARY,"",record.get("id").asText(),summary(record)));
        return visible(record);
    }

    /**
     * 读取指定报告的公开状态。
     * @param id 报告标识
     * @return 工作稿、生成状态和版本信息
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode get(String id)throws IOException{return visible(readRecord(AGENT_REPORT, id));}

    /**
     * 按当前修订号更新会话标题。
     * @param id 报告标识
     * @param input 带当前修订号的操作参数
     * @return 更新后的会话摘要
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode renameConversation(String id,JsonNode input) throws IOException {
        var record=checked(id,input);
        if(!input.path("name").isTextual()) throw new IllegalArgumentException("请输入对话名称");
        String name=bounded(input.get("name").textValue().strip(),260,"对话名称");
        if(name.isEmpty()) throw new IllegalArgumentException("请输入对话名称");
        if(name.equals(record.path("conversationName").asText(record.path("title").asText()))) return summary(record);
        record.put("conversationName",name);
        return summary(update(record));
    }

    /**
     * 按当前修订号删除会话及其归档文件。
     * @param id 报告标识
     * @param input 带当前修订号的操作参数
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public void deleteConversation(String id,JsonNode input) throws IOException {
        requireText(id, "报告标识");
        long revision=requestedRevision(input);
        Path exports=root.resolve("exports").resolve(UUID.fromString(id).toString());
        try {
            store.require(AGENT_REPORT,"",id);
        } catch (NoSuchFileException missing) {
            removeExports(exports);
            return;
        }
        store.write(Change.delete(AGENT_REPORT,"",id,revision), Change.delete(AGENT_REPORT_SUMMARY,"",id));
        removeExports(exports);
    }

    private static void removeExports(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> files=Files.newDirectoryStream(directory,"confirmed-*.docx")) {
            for (Path file:files) Files.deleteIfExists(file);
        } catch (NoSuchFileException alreadyRemoved) { return; }
        Files.deleteIfExists(directory);
    }

    private static long requestedRevision(JsonNode request) {
        requireObject(request);
        JsonNode revision=request.path("revision");
        if(!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue()<1)
            throw new IllegalArgumentException("需要当前报告修订号");
        return revision.longValue();
    }
    private ObjectNode checked(String id,JsonNode request)throws IOException{
        long expected = requestedRevision(request);
        var record=readRecord(AGENT_REPORT, id);
        if(expected!=record.required("revision").asLong())throw new ConcurrentModificationException("报告已更新，请重新打开后再操作");
        return record;
    }

    /**
     * 校验并保存人工修改，更新工作稿修订号。
     * @param id 报告标识
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @return 保存后的报告状态
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode save(String id,JsonNode request)throws IOException {
        var record=checked(id,request);
        var old=record.deepCopy();
        boolean templateChanged = request.hasNonNull("contentTemplateId") && !request.get("contentTemplateId").equals(record.get("contentTemplateId"));
        boolean styleChanged = request.hasNonNull("templateId") && !request.get("templateId").equals(record.get("templateId"));
        if ((templateChanged || styleChanged) && (record.has("generation") || record.has("pendingInstruction")))
            throw new IllegalArgumentException("请先结束生成任务或处理待确认指令，再切换模板");
        if (templateChanged) {
            bindContentTemplate(record, request);
            record.remove(List.of("outlinePreset", "exercise", "generatedInputs", "generatedBrief", "planningNote"));
        }
        if(request.has("title")) {
            String title=bounded(request.path("title").asText("").strip(),260,"报告标题");
            if(title.isEmpty())throw new IllegalArgumentException("请输入报告标题");record.put("title",title);
        }
        if(request.has("prompt"))record.put("prompt",bounded(request.path("prompt").asText(""),12000,"提示词"));
        boolean review = "review".equals(record.path("contentTemplate").asText());
        if (request.has("materialIds") || request.has("sections")) {
            if (!review && request.has("sections")) throw new IllegalArgumentException("此报告没有章节材料配置");
            if (request.has("materialIds")) {
                JsonNode ids = request.get("materialIds");
                if (!ids.isArray() || ids.isEmpty() || ids.size()>25) throw new IllegalArgumentException("请选择 1 至 25 份材料");
                Set<String> unique = new HashSet<>();
                for (JsonNode value : ids) {
                    if (!value.isTextual() || !unique.add(value.asText())) throw new IllegalArgumentException("材料编号无效或重复");
                    material(value.asText());
                }
                record.set("materialIds",ids.deepCopy());
            }
            if(review)ReviewTemplate.configure(record,request.has("sections")?request.get("sections"):record.get("sections"));
        }
        if(request.has("plan")){
            if (review) throw new IllegalArgumentException("请在章节设置中调整复盘报告");
            JsonNode plan=request.get("plan");
            if(!plan.isArray() || plan.isEmpty() || plan.size()>200)throw new IllegalArgumentException("报告方案需要 1 至 200 个章节");
            for(JsonNode h:plan)if(!h.isTextual() || h.asText().isBlank() || h.asText().length()>512)throw new IllegalArgumentException("章节名称无效");
            record.set("plan",plan.deepCopy());
        }
        if(request.has("blocks")) {
            if("plan".equals(record.path("status").asText()))throw new IllegalArgumentException("请先根据方案生成草稿");
            validateBlocks(request.get("blocks"));record.set("blocks",request.get("blocks").deepCopy());
        }
        if(request.has("templateId")) selectStyle(record,request);
        if(record.has("exercise") && (request.has("exerciseChoice") || request.has("materialIds") || request.has("prompt") || request.has("sections")))
            exercisePlan(record,request.path("exerciseChoice").asText(record.at("/exercise/choice").asText()),false);
        if (!record.path("blocks").isEmpty() && (templateChanged || !old.path("plan").equals(record.path("plan")) || !old.path("sections").equals(record.path("sections"))
                || !old.path("materialIds").equals(record.path("materialIds")) || !old.path("prompt").equals(record.path("prompt"))))
            record.put("needsGeneration",true);
        if (!old.equals(record) && "confirmed".equals(record.path("status").asText())) record.put("status", "draft");
        if (request.has("generationPreference")) {
            String preference = request.path("generationPreference").asText();
            if (review ? !"review".equals(preference) : !"prompt".equals(preference) && !"source".equals(preference))
                throw new IllegalArgumentException("未知起草方式");
            record.put("generationPreference", preference);
        }
        if(old.equals(record))return visible(record);
        record.remove("generation");
        return update(record);
    }

    private void selectStyle(ObjectNode record, JsonNode request) throws IOException {
        String id = template(record, request);
        styles.read(id);
        record.put("templateId", id);
    }

    private void bindContentTemplate(ObjectNode record, JsonNode request) throws IOException {
        JsonNode id = request.get("contentTemplateId");
        if (!id.isTextual() || id.textValue().isBlank()) throw new IllegalArgumentException("请选择有效的内容模板");
        ReviewTemplate.bindImported(record, contents.read(id.textValue()));
    }

    /**
     * 根据提示词和资料生成一份待确认的工作稿。
     * @param id 报告标识
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @return 生成后的工作稿
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode generate(String id,JsonNode request)throws IOException {
        var record=checked(id,request);
        var materials=JSON.createArrayNode();
        for(JsonNode source:record.required("materialIds"))materials.add(material(source.asText()));
        String defaultMode = record.path("generationPreference").asText(record.path("prompt").asText().isBlank() ? "source" : "prompt");
        String mode = request.path("mode").asText(defaultMode);
        ArrayNode blocks;
        if ("review".equals(record.path("contentTemplate").asText())) {
            ReaderExercise.requireReady(record);
            ReviewTemplate.checkSources(record,materials);
            if (!"review".equals(mode)) throw new IllegalArgumentException("复盘模板须按章节重新起草");
            blocks=ReviewDraft.compose(model,record,record.has("exercise")?ReaderExercise.writingSources(record,materials):materials);
        } else if("source".equals(mode)) {
            blocks=JSON.createArrayNode();
            for(JsonNode material:materials){
                int index=0;
                for(JsonNode block:material.required("blocks")) {
                    var copy=((ObjectNode)block).deepCopy();
                    copy.put("sourceId",material.required("id").asText()).put("sourceBlock",index++);
                    blocks.add(copy);
                }
            }
        } else if("prompt".equals(mode)) {
            blocks=AgentEditorial.compose(model,record.path("prompt").asText(),record.required("plan"),materials);
        } else throw new IllegalArgumentException("未知起草方式");
        validateBlocks(blocks);record.set("blocks",blocks);record.put("mode",mode).put("status","draft");
        record.remove("needsGeneration");
        record.remove("generation");
        return update(record);
    }

    /**
     * 推进逐章生成任务并保存本次进度。
     * @param id 报告标识
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @param action 启动、继续、暂停或取消等操作名
     * @return 最新章节进度和工作稿
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode advance(String id,JsonNode request,String action)throws IOException {
        requireText(action, "生成操作");
        var record=checked(id,request);
        if(!"review".equals(record.path("contentTemplate").asText()))throw new IllegalArgumentException("请选择逐章生成的复盘模板");
        if(record.has("pendingInstruction"))throw new IllegalArgumentException("请先处理待确认的指令");
        if(action.equals("start")){
            ReaderExercise.requireReady(record);
            if(record.has("generation"))return visible(record);
            ReviewTemplate.checkSources(record,sourceDescriptions(record));
            var job=record.putObject("generation").put("state","running").put("done",0);
            int total=0;for(JsonNode section:record.required("sections"))if(!section.has("fixture"))total++;
            job.put("total",total).putObject("drafts");return update(record);
        }
        if(!record.has("generation"))throw new IllegalArgumentException("生成任务已结束");
        if(action.equals("cancel")){record.remove("generation");return update(record);}
        ObjectNode job=(ObjectNode)record.get("generation");
        if(action.equals("pause") || action.equals("resume")){
            job.put("state",action.equals("pause")?"paused":"running");return update(record);
        }
        if(!action.equals("next") || !job.path("state").asText().equals("running"))throw new IllegalArgumentException("请先继续执行生成任务");
        var materials=JSON.createArrayNode();
        for(JsonNode source:record.required("materialIds"))materials.add(material(source.asText()));
        var done=job.with("drafts");
        var blocks=ReviewDraft.compose(model,record,record.has("exercise")?ReaderExercise.writingSources(record,materials):materials,done,2);
        if(blocks==null){
            int count=0;for(JsonNode s:record.required("sections"))if(!s.has("fixture") && done.has(s.get("id").asText()))count++;
            job.put("done",count);
        }
        else {
            validateBlocks(blocks);record.set("blocks",blocks);record.put("mode","review").put("status","draft");
            record.remove(List.of("needsGeneration","generation"));
        }
        return update(record);
    }

    /**
     * 生成待确认的修改建议，保留原稿。
     * @param id 报告标识
     * @param input 带当前修订号的操作参数
     * @return 包含建议及变更范围的报告状态
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode instruct(String id,JsonNode input)throws IOException {
        var record=checked(id,input);
        if(record.has("generation"))throw new IllegalArgumentException("请先完成生成任务，或修改方案后重新开始");
        if(record.has("pendingInstruction"))throw new IllegalArgumentException("请先采用或放弃上一条调整建议");
        ObjectNode proposal=ReportInstruction.propose(record,input,model,sourceDescriptions(record));
        if(proposal.path("changes").isEmpty())archiveInstruction(record,proposal,"answered");
        else {
            proposal.put("revision",record.get("revision").asLong()+1);
            record.set("pendingInstruction",proposal);
        }
        return update(record);
    }
    private ArrayNode sourceDescriptions(JsonNode record)throws IOException {
        var sources=JSON.createArrayNode();
        for(JsonNode selected:record.path("materialIds")){
            var m=readRecord(AGENT_MATERIAL_SUMMARY, selected.asText());
            sources.addObject().put("id",selected.asText()).put("name",m.path("name").asText()).put("summary",m.path("summary").asText());
        }
        return sources;
    }

    /**
     * 采用或放弃尚未处理的修改建议。
     * @param id 报告标识
     * @param input 带当前修订号的操作参数
     * @param adopt 是否接受建议
     * @return 处理后的工作稿
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode resolveInstruction(String id,JsonNode input,boolean adopt)throws IOException {
        var record=checked(id,input);
        if(!record.has("pendingInstruction"))throw new IllegalArgumentException("没有待确认的指令");
        var proposal=(ObjectNode)record.get("pendingInstruction");
        if(adopt){
            if(proposal.get("revision").asLong()!=record.get("revision").asLong())
                throw new ConcurrentModificationException("建议生成后报告已更新，请放弃旧建议并重新发送");
            ReportInstruction.apply(record,proposal);
            if(record.has("exercise") && "plan".equals(proposal.path("target").asText())){
                ReaderExercise.noteChanges(record,proposal);exercisePlan(record,record.at("/exercise/choice").asText(),false);
            }
        }
        archiveInstruction(record,proposal,adopt?"applied":"discarded");
        record.remove("pendingInstruction");return update(record);
    }
    private static void archiveInstruction(ObjectNode record,ObjectNode proposal,String status){
        var event=proposal.deepCopy();event.remove(List.of("sections","plan","prompt"));
        event.put("status",status);record.withArray("conversation").add(event);
    }

    /**
     * 冻结已确认的内容和样式并记录版本。
     * @param id 报告标识
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @return 已确认的报告状态
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public ObjectNode confirm(String id,JsonNode request)throws IOException {
        var record=checked(id,request);String template=template(record,request);
        if(record.has("generation") || record.has("pendingInstruction"))throw new IllegalArgumentException("请先完成生成或处理待确认指令");
        if (record.path("needsGeneration").asBoolean()) throw new IllegalArgumentException("章节、材料或要求已变更，请重新生成草稿后确认");
        if("confirmed".equals(record.path("status").asText()) && template.equals(record.path("templateId").asText())){
            JsonNode versions=record.path("versions");
            if(!request.path("refreshLayout").asBoolean() || versions.path(versions.size()-1).path("relativeCellWidths").asBoolean())return visible(record);
        }
        if("plan".equals(record.path("status").asText()))throw new IllegalArgumentException("请先生成并审阅草稿");
        styles.read(template);
        byte[] word=WordDocuments.export(record,styles,template);
        Path dir=Files.createDirectories(root.resolve("exports").resolve(UUID.fromString(id).toString()));
        Path file=Files.createTempFile(dir,"confirmed-",".docx");
        try {
            Files.write(file,word);long revision=record.get("revision").asLong()+1;
            var version=record.withArray("versions").addObject().put("revision",revision).put("templateId",template).put("relativeCellWidths",true)
                    .put("file",file.getFileName().toString()).put("sha256",sha(word)).put("createdAt",Instant.now().toString())
                    .put("title",record.path("title").asText());
            record.put("templateId",template).put("status","confirmed").put("confirmedRevision",revision);
            return update(record);
        }catch(IOException|RuntimeException ex){Files.deleteIfExists(file);throw ex;}
    }

    /**
     * 核对修订号和模板选择后读取已确认版本。
     * @param id 报告标识
     * @param request 报告请求，更新已有记录时需包含当前修订号
     * @return 可下载的 DOCX 文件
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public byte[] export(String id,JsonNode request)throws IOException {
        var record=checked(id,request);
        if(!"confirmed".equals(record.path("status").asText()) || !template(record,request).equals(record.path("templateId").asText()))
            throw new IllegalArgumentException("请先用所选模板确认当前版本");
        return versionFile(id,record,record.required("confirmedRevision").asLong());
    }

    /**
     * 读取指定历史修订的归档文件。
     * @param id 报告标识
     * @param revision 目标修订号
     * @return 归档时的 DOCX 字节
     * @throws IllegalArgumentException 必填参数缺失或格式无效
     * @throws IOException 文档或工作区读写失败
     */
    public byte[] version(String id,long revision)throws IOException{return versionFile(id,readRecord(AGENT_REPORT, id),revision);}
    byte[] preview(String id)throws IOException{
        var record=readRecord(AGENT_REPORT, id);
        if(record.path("blocks").isEmpty())throw new IllegalArgumentException("请先生成报告草稿");
        if (record.has("contentTemplateId") && record.path("needsGeneration").asBoolean())
            throw new IllegalArgumentException("请先按当前章节与选材重新生成草稿");
        byte[] bytes="confirmed".equals(record.path("status").asText())?versionFile(id,record,record.required("confirmedRevision").asLong())
                :WordDocuments.export(record,styles,template(record,record));
        return WordDocuments.pdf(bytes);
    }
    private byte[] versionFile(String id,JsonNode record,long revision)throws IOException {
        for(JsonNode v:record.path("versions"))if(v.path("revision").asLong()==revision){
            byte[] bytes=Files.readAllBytes(root.resolve("exports").resolve(UUID.fromString(id).toString()).resolve(v.required("file").asText()));
            if(!sha(bytes).equals(v.required("sha256").asText()))throw new IOException("报告文件校验失败");return bytes;
        }
        throw new NoSuchFileException("没有该定稿版本");
    }
    private static String template(JsonNode record,JsonNode request){
        String id=request.path("templateId").asText(record.path("templateId").asText(""));
        if(id.isBlank() || !id.matches("[a-zA-Z0-9-]{1,100}"))throw new IllegalArgumentException("请选择有效的 Word 样式模板");
        return id;
    }
    private ObjectNode update(ObjectNode record)throws IOException{
        String id=record.required("id").asText();long old=record.get("revision").asLong();
        record.put("revision",old+1).put("updatedAt",Instant.now().toString());
        store.write(Change.compare(AGENT_REPORT,"",id,old,record),Change.update(AGENT_REPORT_SUMMARY,"",id,summary(record)));
        return visible(record);
    }
    private static ObjectNode summary(ObjectNode n){
        var out=JSON.createObjectNode();
        for(String key:List.of("id","title","conversationName","status","revision","createdAt","updatedAt","templateId",
                "contentTemplateId","contentTemplateName","confirmedRevision"))
            if(n.has(key))out.set(key,n.get(key));
        return out;
    }
    private static ObjectNode visible(ObjectNode n){
        ObjectNode copy=n.deepCopy();for(JsonNode v:copy.path("versions"))((ObjectNode)v).remove("file");
        if ("review".equals(copy.path("contentTemplate").asText())) {
            if (!copy.has("contentTemplateId")) copy.set("documentStandard",ReviewTemplate.documentStandard());
            for (JsonNode section : copy.path("sections"))
                if (!section.has("origin")) ((ObjectNode)section).put("origin",ReviewTemplate.sectionOrigin(section.path("id").asText()));
        }
        copy.remove(List.of("generatedInputs","generatedBrief"));
        if(copy.has("generation"))((ObjectNode)copy.get("generation")).remove("drafts");
        return copy;
    }

    static void validateBlocks(JsonNode blocks){
        if(!blocks.isArray() || blocks.isEmpty() || blocks.size()>12000)throw new IllegalArgumentException("正文需要 1 至 12000 个内容块");
        long chars=0;long cells=0;
        for(JsonNode b:blocks){
            switch(b.path("type").asText()){
                case "heading":
                    if(!b.path("level").isIntegralNumber() || b.path("level").asInt()<1 || b.path("level").asInt()>9)
                        throw new IllegalArgumentException("标题层级无效");
                    // falls through
                case "paragraph":
                    if(!b.path("text").isTextual())throw new IllegalArgumentException("缺少段落文字");
                    chars+=b.get("text").textValue().length();break;
                case "table":
                    JsonNode rows=b.path("rows");
                    if(!rows.isArray() || rows.isEmpty() || rows.size()>10000)throw new IllegalArgumentException("表格行无效");
                    for(JsonNode row:rows) {
                        if(!row.isArray() || row.isEmpty() || row.size()>256)throw new IllegalArgumentException("表格列无效");
                        cells+=row.size();
                        for(JsonNode cell:row) {if(!cell.isTextual())throw new IllegalArgumentException("单元格应为文字");chars+=cell.asText().length();}
                    } break;
                case "image":
                    if (b.has("caption") && !b.get("caption").isTextual())
                        throw new IllegalArgumentException("图注需要文字");
                    chars += b.path("caption").asText("").length();
                    if(!Set.of("image/png","image/jpeg").contains(b.path("mime").asText()) || !b.path("data").isTextual() || b.path("data").asText().isBlank())
                        throw new IllegalArgumentException("请提供 PNG 或 JPEG 图片");
                    chars+=b.get("data").textValue().length();break;
                default:throw new IllegalArgumentException("不支持的正文内容类型");
            }
            if(chars>42000000 || cells>150000)throw new IllegalArgumentException("正文内容超过处理上限");
        }
    }
    private static String bounded(String value,int max,String label){
        if(value.length()>max)throw new IllegalArgumentException(label+"过长");return value;
    }
    static String sha(byte[] bytes){
        if (bytes == null) throw new IllegalArgumentException("缺少资料内容");
        try {return cn.bugstack.application.reportagent.AgentReports.hex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static String hex(byte[] digest){
        StringBuilder hex=new StringBuilder(64);for(byte b:digest)hex.append(String.format(Locale.ROOT,"%02x",b&255));return hex.toString();
    }
}
