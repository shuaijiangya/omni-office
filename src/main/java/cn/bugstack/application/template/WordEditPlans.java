package cn.bugstack.application.template;

import static cn.bugstack.application.template.WordWorkspaceStore.Kind.*;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.template.WordWorkspaceStore.Change;
import cn.bugstack.application.template.importer.ReportPreflight;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A plan is built against a frozen source and draft. Only explicit adoption changes the report. */
public final class WordEditPlans {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final Logger LOG = Logger.getLogger(WordEditPlans.class.getName());
    private static final ExecutorService WORKERS =
            new ThreadPoolExecutor(
                    2,
                    2,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(24),
                    r -> {
                        Thread t = new Thread(r, "word-edit-plan");
                        t.setDaemon(true);
                        return t;
                    });
    private static final Set<Path> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final long LEASE_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final String PROCESS = UUID.randomUUID().toString();
    private final WordReports reports;
    private final FileWordContentTemplates sources;
    private final StructuredAiClient model;
    private final WordWorkspaceStore store;

    WordEditPlans(
            WordReports reports,
            FileWordContentTemplates sources,
            StructuredAiClient model,
            WordWorkspaceStore store) {
        this.reports = reports;
        this.sources = sources;
        this.model = model;
        this.store = store;
    }

    public ObjectNode create(String reportId, JsonNode body) throws IOException {
        ObjectNode report = reports.current(reportId, body);
        String prompt = body.path("prompt").asText("").strip();
        if (!body.path("prompt").isTextual() || prompt.isEmpty() || prompt.length() > 12000)
            throw new IllegalArgumentException("请输入 1 至 12000 字的 Word 编辑要求");
        ObjectNode request = JSON.objectNode().put("prompt", prompt);
        for (String field :
                List.of(
                        "sourceMode",
                        "sourceDocumentId",
                        "sourceSection",
                        "targetSection",
                        "targetTable")) {
            if (!body.hasNonNull(field)) continue;
            JsonNode value = body.get(field);
            if (!value.isTextual() || value.asText().length() > 512)
                throw new IllegalArgumentException("范围参数无效：" + field);
            if (!value.asText().isBlank()) request.set(field, value);
        }
        String mode = request.path("sourceMode").asText("document");
        if (!Set.of("document", "prompt").contains(mode))
            throw new IllegalArgumentException("未知资料来源");
        if (body.has("includeDescendants") && !body.get("includeDescendants").isBoolean())
            throw new IllegalArgumentException("子章节选项无效");
        request.put("includeDescendants", body.path("includeDescendants").asBoolean(true));
        String sourceId = report.required("sourceId").asText();
        String external = request.path("sourceDocumentId").asText(sourceId);
        if ("prompt".equals(mode)
                && (request.has("sourceSection") || request.has("sourceDocumentId")))
            throw new IllegalArgumentException("提示词作为材料时，请清除来源文档与来源章节选择");
        String planId = UUID.randomUUID().toString();
        ObjectNode input = JSON.objectNode();
        input.set("draft", report.required("draft"));
        input.set("request", request);
        var plan =
                JSON.objectNode()
                        .put("id", planId)
                        .put("reportId", reportId)
                        .put("sourceId", sourceId)
                        .put("sourceDocumentId", external)
                        .put("prompt", prompt)
                        .put("createdAt", Instant.now().toString())
                        .put("status", "queued")
                        .put("revision", 0)
                        .put("expectedRevision", report.required("revision").asInt())
                        .put("candidateAvailable", false);
        plan.set("request", request.deepCopy());
        var source = reports.snapshot(report).read(sourceId);
        plan.put("targetSha256", source.at("/source/sha256").asText());
        if (!external.equals(sourceId)) {
            var record = sources.read(external);
            input.set("externalView", WordEditDocument.view(record, JSON.objectNode()));
            plan.put("sourceSha256", record.at("/source/sha256").asText());
        } else if (!"prompt".equals(mode)) plan.set("sourceSha256", plan.required("targetSha256"));
        store.write(
                Change.insert(EDIT_PLAN_INPUT, reportId, planId, input),
                Change.insert(EDIT_PLAN, reportId, planId, plan));
        schedule(plan);
        return visible(plan);
    }

    public ArrayNode list(String reportId) throws IOException {
        reports.directory(reportId);
        store.require(REPORT, "", reportId);
        var plans = new ArrayList<>(store.list(EDIT_PLAN, reportId).values());
        plans.sort(Comparator.comparing((ObjectNode p) -> p.path("createdAt").asText()).reversed());
        var out = JSON.arrayNode();
        for (var plan : plans) {
            schedule(plan);
            var item = JSON.objectNode();
            for (String key :
                    List.of(
                            "id",
                            "reportId",
                            "createdAt",
                            "status",
                            "expectedRevision",
                            "candidateAvailable",
                            "prompt",
                            "message")) if (plan.has(key)) item.set(key, plan.get(key));
            out.add(item);
        }
        return out;
    }

    public ObjectNode get(String reportId, String planId) throws IOException {
        var plan = record(reportId, planId);
        schedule(plan);
        return visible(plan);
    }

    public ObjectNode scope(String reportId) throws IOException {
        reports.directory(reportId);
        var report = store.get(REPORT, "", reportId);
        var library = reports.snapshot(report);
        var view =
                WordEditDocument.view(
                        library.read(report.required("sourceId").asText()),
                        (ObjectNode) report.required("draft"));
        var result = JSON.objectNode();
        result.set("revision", report.required("revision"));
        var sections = result.putArray("sections");
        for (var section : view.required("sections")) {
            var item = sections.addObject();
            for (String key : List.of("anchor", "title", "path", "level"))
                item.set(key, section.required(key));
            var tables = item.putArray("tables");
            for (var block : section.required("blocks"))
                if ("table".equals(block.path("type").asText())) {
                    var table = tables.addObject();
                    for (String key : List.of("anchor", "title", "sourceAnchor"))
                        if (block.has(key)) table.set(key, block.get(key));
                }
        }
        return result;
    }

    private ObjectNode record(String reportId, String planId) throws IOException {
        reports.directory(reportId);
        if (planId == null || !UUID.fromString(planId).toString().equals(planId))
            throw new IllegalArgumentException("计划编号无效");
        return store.get(EDIT_PLAN, reportId, planId);
    }

    private static ObjectNode visible(ObjectNode plan) {
        var out = plan.deepCopy();
        out.remove(List.of("checkpoint", "file", "owner", "lease", "pid", "revision"));
        return out;
    }

    private boolean eligible(ObjectNode plan) {
        if ("queued".equals(plan.path("status").asText())) return true;
        if (!"running".equals(plan.path("status").asText())) return false;
        return PROCESS.equals(plan.path("owner").asText())
                || plan.path("lease").asLong() < System.currentTimeMillis()
                || (plan.path("pid").asLong() > 0
                        && !ProcessHandle.of(plan.get("pid").asLong()).isPresent());
    }

    private void schedule(ObjectNode plan) throws IOException {
        if (!eligible(plan)) return;
        String id = plan.required("reportId").asText(), planId = plan.required("id").asText();
        Path key = reports.directory(id).resolve(planId).toAbsolutePath().normalize();
        if (!ACTIVE.add(key)) return;
        try {
            WORKERS.execute(
                    () -> {
                        try {
                            run(id, planId);
                        } catch (ConcurrentModificationException lostLease) {
                            LOG.fine("编辑计划已被其他执行者接管");
                        } catch (Exception e) {
                            LOG.log(Level.WARNING, "编辑计划存储失败", e);
                        } finally {
                            ACTIVE.remove(key);
                        }
                    });
        } catch (RejectedExecutionException busy) {
            ACTIVE.remove(key);
            plan.put("status", "failed").put("message", "当前编辑队列已满，请稍后重新生成。");
            update(plan);
        }
    }

    private void update(ObjectNode plan) throws IOException {
        long previous = plan.required("revision").asLong();
        var next =
                plan.deepCopy()
                        .put("revision", previous + 1)
                        .put("lease", System.currentTimeMillis() + LEASE_MILLIS);
        store.write(
                Change.compare(
                        EDIT_PLAN,
                        plan.required("reportId").asText(),
                        plan.required("id").asText(),
                        previous,
                        next));
        plan.set("revision", next.required("revision"));
        plan.set("lease", next.required("lease"));
    }

    private void run(String id, String planId) throws IOException {
        var plan = record(id, planId);
        if (!eligible(plan)) return;
        plan.put("status", "running")
                .put("owner", PROCESS)
                .put("pid", ProcessHandle.current().pid());
        update(plan);
        Path generated = null;
        try {
            if (model == null) throw new IllegalStateException("当前服务尚未配置 Word 编辑模型");
            var input = store.get(EDIT_PLAN_INPUT, id, planId);
            var library = reports.snapshot(JSON.objectNode().put("id", id));
            var source = library.read(plan.required("sourceId").asText());
            var draft = (ObjectNode) input.required("draft");
            var targetView = WordEditDocument.view(source, draft);
            var sourceView =
                    input.has("externalView") ? (ObjectNode) input.get("externalView") : targetView;
            ObjectNode result =
                    WordEditPlanner.plan(
                            model,
                            sourceView,
                            targetView,
                            (ObjectNode) input.required("request"),
                            plan.with("checkpoint"),
                            checkpoint -> {
                                plan.set("checkpoint", checkpoint.deepCopy());
                                var progress = plan.putObject("progress");
                                for (String k : List.of("stage", "done", "total", "message"))
                                    if (checkpoint.has(k)) progress.set(k, checkpoint.get(k));
                                try {
                                    update(plan);
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });
            for (String k :
                    List.of(
                            "status",
                            "scope",
                            "coverage",
                            "operations",
                            "message",
                            "choices",
                            "progress")) if (result.has(k)) plan.set(k, result.get(k));
            if ("ready".equals(plan.path("status").asText())) {
                var candidate = WordEditDocument.apply(source, draft, plan.required("operations"));
                generated = render(id, library, source, candidate);
                plan.put("file", generated.getFileName().toString())
                        .put("candidateAvailable", true)
                        .put("sha256", FileWordContentTemplates.sha256(generated));
            } else if (!"needsInput".equals(plan.path("status").asText()))
                throw new IllegalArgumentException("编辑计划状态无效");
            plan.remove("checkpoint");
            update(plan);
            generated = null;
        } catch (ConcurrentModificationException conflict) {
            throw conflict;
        } catch (Exception ex) {
            String message = ex.getMessage();
            if (!(ex instanceof IllegalArgumentException || ex instanceof IllegalStateException))
                message = "读取 Word 或生成候选文件失败，请重试";
            plan.put("status", "failed")
                    .put("candidateAvailable", false)
                    .put("message", message == null ? "编辑计划生成失败" : message);
            plan.remove("file");
            update(plan);
            LOG.log(Level.FINE, "编辑计划生成失败", ex);
        } finally {
            if (generated != null) Files.deleteIfExists(generated);
        }
    }

    /**
     * Render against the same immutable original used by publication and reject newly broken
     * references.
     */
    private Path render(
            String id, FileWordContentTemplates library, ObjectNode source, ObjectNode draft)
            throws IOException {
        String sourceId = source.required("templateId").asText();
        draft.put("sourceSha256", source.at("/source/sha256").asText());
        byte[] bytes = library.export(sourceId, draft);
        var dir = Files.createDirectories(reports.directory(id).resolve("edit-candidates"));
        var file = Files.createTempFile(dir, "candidate-", ".docx");
        try {
            Files.write(file, bytes);
            Path original = library.source(sourceId);
            if (original.getFileName().toString().endsWith(".doc"))
                original = original.resolveSibling("layout.docx");
            for (JsonNode issue : ReportPreflight.inspect(original, file, source))
                if ("generated".equals(issue.path("origin").asText())
                        && "error".equals(issue.path("severity").asText()))
                    throw new IllegalArgumentException(
                            "候选 Word 未通过预检："
                                    + issue.path("message").asText(issue.path("code").asText()));
            return file;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    public Path artifact(String reportId, String planId, boolean pdf) throws IOException {
        var plan = record(reportId, planId);
        if (!plan.path("candidateAvailable").asBoolean())
            throw new IllegalArgumentException("此计划尚无可下载的候选 Word");
        Path file =
                reports.directory(reportId)
                        .resolve("edit-candidates")
                        .resolve(plan.required("file").asText());
        if (!FileWordContentTemplates.sha256(file).equals(plan.required("sha256").asText()))
            throw new IOException("候选 Word 摘要不符");
        if (!pdf) return file;
        Path preview = file.resolveSibling(file.getFileName() + ".pdf");
        if (!Files.exists(preview)) {
            Path temp = Files.createTempFile(file.getParent(), "preview-", ".pdf");
            try {
                cn.bugstack.application.template.importer.WordContentReader.renderPreview(
                        file, temp);
                Files.move(temp, preview, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                throw new IOException("无法生成本版候选预览", e);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return preview;
    }

    public ObjectNode apply(String reportId, String planId, JsonNode body) throws IOException {
        var plan = record(reportId, planId);
        JsonNode ids = body.path("operationIds");
        if (!ids.isArray() || ids.isEmpty()) throw new IllegalArgumentException("请选择要采纳的修改");
        var selected = new LinkedHashSet<String>();
        for (JsonNode id : ids)
            if (!id.isTextual() || !selected.add(id.asText()))
                throw new IllegalArgumentException("修改编号无效或重复");
        if ("applied".equals(plan.path("status").asText())) {
            if (alreadyApplied(plan, selected)) return reports.read(reportId);
            throw new ConcurrentModificationException("此计划已采纳，请按当前草稿重新核对");
        }
        if (!"ready".equals(plan.path("status").asText()))
            throw new IllegalArgumentException("计划尚不可采纳");
        try {
            return applyReady(reportId, body, plan, selected);
        } catch (ConcurrentModificationException race) {
            if (alreadyApplied(record(reportId, planId), selected)) return reports.read(reportId);
            throw race;
        }
    }

    private static boolean alreadyApplied(ObjectNode plan, Set<String> selected) {
        if (!"applied".equals(plan.path("status").asText())) return false;
        Set<String> previous = new HashSet<>();
        plan.path("appliedIds").forEach(n -> previous.add(n.asText()));
        return previous.equals(selected);
    }

    private ObjectNode applyReady(
            String reportId, JsonNode body, ObjectNode plan, Set<String> selected)
            throws IOException {
        var report = reports.current(reportId, body);
        if (!plan.required("expectedRevision").equals(report.required("revision")))
            throw new ConcurrentModificationException("计划产生后草稿已有修改，请重新核对");
        var operations = JSON.arrayNode();
        for (JsonNode op : plan.required("operations"))
            if (selected.contains(op.required("id").asText())) operations.add(op);
        if (operations.size() != selected.size()) throw new IllegalArgumentException("所选修改不属于本计划");
        var lib = reports.snapshot(report);
        var source = lib.read(report.required("sourceId").asText());
        if (!source.at("/source/sha256").equals(plan.required("targetSha256")))
            throw new ConcurrentModificationException("计划所用的原件已变更");
        var draft =
                WordEditDocument.apply(source, (ObjectNode) report.required("draft"), operations);
        if (operations.size() != plan.required("operations").size())
            Files.deleteIfExists(render(reportId, lib, source, draft.deepCopy()));
        long revision = plan.required("revision").asLong();
        plan.put("status", "applied").put("revision", revision + 1);
        plan.set("appliedIds", body.required("operationIds").deepCopy());
        reports.acceptEditPlan(report, draft, plan, revision);
        return reports.read(reportId);
    }
}
