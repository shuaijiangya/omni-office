package cn.bugstack.application.template;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.importer.ReportPreflight;
import cn.bugstack.application.template.importer.WordContentReader;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import cn.bugstack.application.template.WordWorkspaceStore.Change;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.*;

/** 管理单租户独立报告。原件在创建时冻结，审阅版的 Word、PDF 和检查结果在同一次发布中可见。 */
public final class WordReports {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;
    private final WordWorkspaceStore store;
    private final FileWordContentTemplates sources;
    private final StructuredAiClient model;
    private final WordEditPlans editPlans;
    private final Object[] locks = Stream.generate(Object::new).limit(64).toArray();

    WordReports(Path root, FileWordContentTemplates sources, StructuredAiClient model,WordWorkspaceStore store) {
        this.store=store;
        this.root=root;
        this.sources=sources;
        this.model=model;
        this.editPlans=new WordEditPlans(this,sources,model,store);
    }

    public WordEditPlans editPlans() { return editPlans; }

    /** 以当前原件及已保存的样式新建报告。名称仅用于展示。
     * @param sourceId 同租户已识别的文档编号
     * @param name 报告名称，1 至 120 字符
     * @return 含初始草稿、空版本列表和原件快照的报告详情
     * @throws IllegalArgumentException 名称或文档编号无效
     * @throws IOException 原件不存在、快照或持久化失败
     */
    public ObjectNode create(String sourceId,String name) throws IOException {
        if (name==null || name.isBlank() || name.strip().length()>120 || name.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("报告名称须为 1 到 120 个可显示字符");
        String id=UUID.randomUUID().toString();
        Files.createDirectories(root);
        Path stage=Files.createTempDirectory(root,".create-");
        try {
            ObjectNode snapshot=sources.snapshot(sourceId,stage.resolve("records"));
            var state=JSON.createObjectNode().put("id",id).put("sourceId",sourceId).put("name",name.strip()).put("revision",0);
            state.putArray("versions");
            var draft=state.putObject("draft").put("prompt","").put("materials","");
            for (String key:List.of("strategies","paragraphEdits","sectionEdits")) draft.putObject(key);
            draft.putObject("paragraphStyles").putObject("byAnchor");
            draft.putArray("addedChapters");
            draft.putArray("tablePlans");
            Path destination=directory(id);
            Files.move(stage,destination,StandardCopyOption.ATOMIC_MOVE);
            try {
                store.write(Change.insert(SOURCE_SNAPSHOT,id,sourceId,snapshot),Change.insert(REPORT,"",id,state));
            } catch (IOException | RuntimeException failure) {
                try { discardStage(destination); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            return detail(state);
        } finally { discardStage(stage); }
    }

    /** 列出租户的报告，列表页无需载入原 Word 或章节树。
     * @return 各报告的编号、来源、名称、修订号和版本数
     * @throws IOException 持久化目录或索引不可读
     */
    public ArrayNode list() throws IOException {
        var list=JSON.createArrayNode();
        for (ObjectNode state:store.list(REPORT,"").values()) {
            var item=list.addObject().put("versionCount",state.required("versions").size());
            for (String key:List.of("id","sourceId","revision","name")) item.set(key,state.required(key));
        }
        return list;
    }

    /** 读取当前草稿，修改所需的原文章节来自创建报告时的快照。
     * @param id 报告编号
     * @return 报告详情与是否有尚未生成的要求
     * @throws IOException 报告不存在或快照不可读
     */
    public ObjectNode read(String id) throws IOException { return detail(load(directory(id))); }

    /**
     * 核对当前草稿中的事实、空缺字段及其材料来源。核对使用创建报告时的原件快照，
     * 返回的定位符仅可配合本次读取的修订号提交。
     * @param id 当前租户的报告编号
     * @return 含修订号、缺项数和逐字段证据的核对清单
     * @throws IllegalArgumentException 报告编号无效
     * @throws IOException 报告或原件快照不存在或不可读
     */
    public ObjectNode materialReview(String id) throws IOException {
        ObjectNode state=load(directory(id));
        return materialReview(state,sourceRecord(state));
    }

    /**
     * 将人工补充应用到清单中选中的单个缺项，并与补录依据一起原子保存。
     * 同一把报告锁保护行位置和修订号，重排或并发修改后旧窗口须重新核对。
     * @param id 当前租户的报告编号
     * @param request 含 expectedRevision、targetId、value 及可选 evidence 的对象
     * @return 编辑后的报告详情和同一修订的最新清单
     * @throws ConcurrentModificationException 提交的修订号已经过期
     * @throws IllegalArgumentException 定位符、补值或依据格式无效，或目标不再是缺项
     * @throws IOException 原件快照读取失败或无法提交修改
     */
    public ObjectNode supplementMaterial(String id,JsonNode request) throws IOException {
        synchronized(lock(id)) {
            ObjectNode state=current(id,request);
            JsonNode target=request.path("targetId"), value=request.path("value"), evidence=request.path("evidence");
            if (!target.isTextual() || target.textValue().isBlank() || !value.isTextual()
                    || value.textValue().isBlank() || (!evidence.isMissingNode() && !evidence.isTextual()))
                throw new IllegalArgumentException("请选择当前缺项，填写补充内容；补录依据须为文字");
            ObjectNode source=sourceRecord(state);
            ReportMaterialReview.fill(source,state.with("draft"),state.with("materialSupplements"),
                    target.textValue(),value.textValue(),evidence.asText(""));
            // 在写入前建立新的核对结果，避免核对失败时用户只看到一半提交。
            ObjectNode review=materialReview(state,source);
            commit(state);
            review.set("revision",state.required("revision"));
            ObjectNode result=JSON.createObjectNode();
            result.set("report",detail(state,source));
            result.set("review",review);
            return result;
        }
    }

    private static ObjectNode materialReview(ObjectNode state, ObjectNode source) {
        ObjectNode review=ReportMaterialReview.inspect(source,state.with("draft"),state.path("materialSupplements"));
        review.set("revision",state.required("revision"));
        return review;
    }

    /** 保存整份工作草稿，浏览器刷新后可继续编辑。
     * @param id 报告编号
     * @param request 含 expectedRevision 与完整 draft 的对象
     * @return 更新后的报告详情
     * @throws ConcurrentModificationException 编辑基于过期的草稿
     * @throws IllegalArgumentException 草稿结构不合约定
     * @throws IOException 草稿写入或原件快照读取失败
     */
    public ObjectNode save(String id,JsonNode request) throws IOException {
        synchronized(lock(id)) {
            var state=current(id,request);
            var draft=request.path("draft");
            validateDraft(draft);
            var source=sourceRecord(state);
            ReportColumnRequirements.validate(source,draft.path("tablePlans"));
            if (!state.required("draft").equals(draft)) {
                state.set("draft",draft.deepCopy());
                pruneMaterialEvidence(state,source);
                commit(state);
            }
            return detail(state,source);
        }
    }

    /** 按章生成可编辑方案。生成期间用户的后续修改通过乐观锁得到保护。
     * @param id 报告编号
     * @param request 含 expectedRevision 的对象，提示词及策略应先保存
     * @return 生成成功后的待审草稿
     * @throws ConcurrentModificationException 草稿已更新
     * @throws IllegalArgumentException 策略或范围无效
     * @throws IllegalStateException 模型未配置或结果无效
     * @throws IOException 报告快照无法读取或方案无法保存
     */
    public ObjectNode generate(String id,JsonNode request) throws IOException {
        var state=current(id,request);
        var draft=(ObjectNode)state.required("draft");
        var library=snapshot(state);
        var source=library.read(state.required("sourceId").asText());
        ReportChapterGeneration.generate(model,library,source,draft);
        synchronized(lock(id)) {
            current(id,request);
            state.set("generatedInput",generationInput(draft));
            pruneMaterialEvidence(state,source);
            commit(state);
            return detail(state,source);
        }
    }

    /** 清理编辑、删行或重新生成后失去绑定的补录依据，避免旧依据被分配给另一字段。
     * @param state 待提交的报告状态
     * @param source 创建此报告时的原件快照
     */
    private static void pruneMaterialEvidence(ObjectNode state,ObjectNode source) {
        if (state.hasNonNull("materialSupplements") && !state.get("materialSupplements").isEmpty())
            ReportMaterialReview.prune(source,state.with("draft"),state.with("materialSupplements"));
    }

    /** 从已保存草稿生成不可变审阅版。先生成文件和预检，再通过原子状态文件发布。
     * @param id 报告编号
     * @param request 含已审阅的 expectedRevision
     * @return 包含新版本、页数、内容摘要和预检结果的报告详情
     * @throws ConcurrentModificationException 准备版本期间草稿已改变
     * @throws IllegalArgumentException 草稿存在无效的内容或样表位置
     * @throws IOException 原件、Word 生成、预览或磁盘写入失败
     */
    public ObjectNode publish(String id,JsonNode request) throws IOException {
        var state=current(id,request);
        Path dir=directory(id);
        Path stage=Files.createTempDirectory(dir,".version-");
        try {
            var library=snapshot(state);
            String sourceId=state.required("sourceId").asText();
            var record=library.read(sourceId);
            var draft=((ObjectNode)state.required("draft")).deepCopy();
            draft.put("sourceSha256",record.at("/source/sha256").asText());
            Path word=stage.resolve("document.docx");
            Files.write(word,library.export(sourceId,draft));
            var version=JSON.createObjectNode().put("number",state.required("versions").size()+1)
                    .put("sha256",FileWordContentTemplates.sha256(word)).put("createdAt",Instant.now().toString())
                    .put("draftRevision",state.required("revision").asInt());
            try {
                var preview=WordContentReader.renderPreview(word,stage.resolve("preview.pdf"));
                version.set("pageCount",preview.required("pageCount"));
            } catch (Exception e) { throw new IOException("无法从本版 Word 生成预览",e); }
            Path baseline=library.source(sourceId);
            if (baseline.getFileName().toString().endsWith(".doc")) baseline=baseline.resolveSibling("layout.docx");
            var issues=ReportPreflight.inspect(baseline,word,record);
            var columnIssues=ReportMaterialReview.requiredColumnIssues(record,draft);
            version.put("columnDefectCount",columnIssues.size());
            issues.addAll(columnIssues);
            version.set("issues",issues);
            boolean downloadable=true;
            for (JsonNode issue:issues) if ("generated".equals(issue.path("origin").asText()) &&
                    "error".equals(issue.path("severity").asText())) downloadable=false;
            version.put("downloadable",downloadable);
            version.set("changedSections",changedSections(record,draft));
            synchronized(lock(id)) {
                current(id,request);
                String token="version-"+UUID.randomUUID();
                Path target=dir.resolve(token);
                Files.move(stage,target,StandardCopyOption.ATOMIC_MOVE);
                try {
                    state.withArray("versions").add(version.put("storage",token));
                    int revision=state.required("revision").intValue();
                    state.put("revision",Math.incrementExact(revision));
                    String number=version.required("number").asText();
                    var changes=new ArrayList<Change>();
                    changes.add(Change.compare(REPORT,"",id,revision,state));
                    changes.add(Change.insert(VERSION_DRAFT,id,number,draft));
                    if (state.has("materialSupplements")) changes.add(Change.insert(VERSION_MATERIALS,id,number,state.get("materialSupplements")));
                    store.write(changes.toArray(new Change[0]));
                } catch (IOException | RuntimeException e) {
                    try { discardStage(target); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
                    throw e;
                }
            }
            return detail(state);
        } finally { discardStage(stage); }
    }

    /** 读取已发布版本的固定文件，独立于当前提示词和模型可用性。
     * @param id 报告编号
     * @param number 从 1 开始的审阅版本号
     * @param pdf 为真时取版面预览，否则取 Word
     * @return 已发布的本地文件路径
     * @throws NoSuchFileException 报告或版本不存在
     * @throws IllegalArgumentException 版本含本轮新引入的严重错误，不能交付
     * @throws IOException 索引或文件不可读
     */
    public Path artifact(String id,int number,boolean pdf) throws IOException {
        Path dir=directory(id);
        var version=load(dir).required("versions").path(number-1);
        if (number<1 || version.isMissingNode()) throw new NoSuchFileException("报告版本不存在");
        if (!pdf && !version.path("downloadable").asBoolean()) throw new IllegalArgumentException("请先处理本版新增的严重问题");
        return dir.resolve(version.required("storage").asText()).resolve(pdf?"preview.pdf":"document.docx");
    }

    /** 在保存边界校验可继续编辑的草稿。允许尚待补齐的样表，定版时再校验原件锚点和列数。
     * @param draft 浏览器提交的完整草稿
     * @throws IllegalArgumentException 必要的对象、数组、文字或策略缺失
     */
    private static void validateDraft(JsonNode draft) {
        if (!draft.isObject() || !draft.path("prompt").isTextual() || !draft.path("materials").isTextual())
            throw new IllegalArgumentException("需要完整的报告草稿、提示词和资料");
        for (String key:List.of("strategies","paragraphEdits","sectionEdits","paragraphStyles"))
            if (!draft.path(key).isObject()) throw new IllegalArgumentException("无效的草稿字段 "+key);
        if (!draft.at("/paragraphStyles/byAnchor").isObject() || !draft.path("addedChapters").isArray() ||
                !draft.path("tablePlans").isArray() || draft.has("edits"))
            throw new IllegalArgumentException("样式、章节或表格方案格式无效");
        draft.path("strategies").forEach(strategy->{
            if (!Set.of("original","rewrite","fill","repeat").contains(strategy.path("mode").asText()))
                throw new IllegalArgumentException("请选择有效的章节策略");
        });
    }

    /** 提取影响模型输入的设置；生成后的人工校对独立保存。
     * @param draft 已通过格式检查的工作草稿
     * @return 用于判断提示词或资料是否仍待生成的稳定比较对象
     */
    private static ObjectNode generationInput(JsonNode draft) {
        var input=JSON.createObjectNode();
        for (String field:List.of("prompt","materials","strategies")) input.set(field,draft.path(field));
        var seeds=input.putArray("samples");
        for (JsonNode p:draft.path("tablePlans")) {
            var seed=seeds.addObject();
            for (String key:List.of("tableAnchor","templateRow","endRow","mode")) if(p.has(key)) seed.set(key,p.get(key));
        }
        return input;
    }

    /** 将表格和单元格编辑归回原章节，供审阅版定位改动。
     * @param source 建立草稿锚点的原件快照
     * @param draft 该版本实际应用的草稿
     * @return 按文档顺序出现的章节标题锚点；新增章节以插入位置定位
     */
    private static ArrayNode changedSections(JsonNode source,JsonNode draft) {
        Set<String> edits=new HashSet<>();
        for(String key:List.of("paragraphEdits","sectionEdits")) draft.path(key).fieldNames().forEachRemaining(edits::add);
        draft.at("/paragraphStyles/byAnchor").fieldNames().forEachRemaining(edits::add);
        for(JsonNode table:draft.path("tablePlans")) edits.add(table.path("tableAnchor").asText());
        Set<String> blocks=new HashSet<>();
        for(String anchor:edits) blocks.add(anchor.split("-r",2)[0]);
        var headings=new LinkedHashSet<String>();
        for(JsonNode addition:draft.path("addedChapters")) blocks.add(addition.path("afterSection").asText());
        for(JsonNode section:source.path("sections")) {
            String heading=section.path("sourceAnchor").asText();
            boolean edited=blocks.contains(heading);
            for(JsonNode block:section.path("blocks")) if(blocks.contains(block.path("sourceAnchor").asText())) edited=true;
            if(edited) headings.add(heading);
        }
        var chapters=JSON.createArrayNode();
        headings.forEach(chapters::add);
        return chapters;
    }

    private ObjectNode detail(ObjectNode state) throws IOException {
        return detail(state,sourceRecord(state));
    }

    private ObjectNode sourceRecord(ObjectNode state) throws IOException {
        return snapshot(state).read(state.required("sourceId").asText());
    }

    private ObjectNode detail(ObjectNode state,ObjectNode source) {
        var result=state.deepCopy();
        result.remove("materialSupplements");
        for(JsonNode v:result.required("versions")) ((ObjectNode)v).remove("storage");
        var draft=result.required("draft");
        var input=generationInput(draft);
        boolean hasInput=!draft.path("prompt").asText().isBlank() || !draft.path("materials").asText().isBlank()
                || !draft.path("strategies").isEmpty() || !input.path("samples").isEmpty();
        var generatedInput=result.remove("generatedInput");
        result.put("pendingGeneration",hasInput && !input.equals(generatedInput));
        result.set("sourceRecord",source);
        return result;
    }

    FileWordContentTemplates snapshot(ObjectNode state) {
        return new FileWordContentTemplates(directory(state.required("id").asText()).resolve("records"),model,store,state.required("id").asText());
    }

    private Object lock(String id) { return locks[Math.floorMod(id.hashCode(),locks.length)]; }
    Path directory(String id) {
        if (id==null || !UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("报告编号无效");
        return root.resolve(id);
    }
    private ObjectNode load(Path dir) throws IOException {
        return store.get(REPORT,"",dir.getFileName().toString());
    }
    /** 校验调用方开始编辑时的修订号；实际提交时需在报告锁内再次使用该检查。
     * @param id 同租户的报告编号
     * @param request 含 expectedRevision 的请求
     * @return 与预期修订号相同的持久化状态
     * @throws IllegalArgumentException 未提交有效修订号
     * @throws ConcurrentModificationException 已有更新抢先提交
     * @throws IOException 报告不存在或状态文件读取失败
     */
    ObjectNode current(String id,JsonNode request) throws IOException {
        var state=load(directory(id));
        if (request==null || !request.path("expectedRevision").isIntegralNumber())
            throw new IllegalArgumentException("缺少草稿修订号");
        if (!request.get("expectedRevision").equals(state.get("revision")))
            throw new ConcurrentModificationException("草稿已更新，请重新打开后核对修改");
        return state;
    }
    private void commit(ObjectNode state) throws IOException {
        int revision=state.required("revision").intValue();
        state.put("revision",Math.incrementExact(revision));
        store.write(Change.compare(REPORT,"",state.required("id").asText(),revision,state));
    }

    void acceptEditPlan(ObjectNode state,ObjectNode draft,ObjectNode plan,long planRevision) throws IOException {
        validateDraft(draft);
        var source=sourceRecord(state);
        ReportColumnRequirements.validate(source,draft.path("tablePlans"));
        state.set("draft",draft);
        pruneMaterialEvidence(state,source);
        int revision=state.required("revision").intValue();
        state.put("revision",Math.incrementExact(revision));
        String id=state.required("id").asText();
        store.write(Change.compare(REPORT,"",id,revision,state),
                Change.compare(EDIT_PLAN,id,plan.required("id").asText(),planRevision,plan));
    }
    private static void discardStage(Path stage) throws IOException {
        if (!Files.exists(stage)) return;
        Files.walkFileTree(stage,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attrs) throws IOException {
                Files.delete(path); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path path,IOException failure) throws IOException {
                if (failure!=null) throw failure;
                Files.delete(path); return FileVisitResult.CONTINUE;
            }
        });
    }
}
