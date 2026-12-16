package cn.bugstack.application.template;

import cn.bugstack.application.word.WordStyleSource;
import cn.bugstack.application.template.importer.ImportedFormatRules;
import cn.bugstack.application.template.importer.ReportWordStyleImporter;
import cn.bugstack.office.docx.style.FormFormatStandard;
import cn.bugstack.office.docx.style.ImportedWordTemplate;
import cn.bugstack.office.docx.style.WordFormatConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ConcurrentModificationException;
import java.util.UUID;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.STYLE;
import cn.bugstack.application.template.WordWorkspaceStore.Change;

/** Tenant-local Word format files and the packaged format presets. */
public final class FileWordFormatTemplates implements WordStyleSource {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode PRESETS = FormFormatStandard.catalog().get("categories");
    private final Path directory;

    private final Path sharedDirectory;
    private final WordWorkspaceStore store, sharedStore;

    public FileWordFormatTemplates(Path directory) { this(directory, directory); }

    public FileWordFormatTemplates(Path directory, Path sharedDirectory) {
        this(directory,sharedDirectory,WordWorkspaceStores.forStyles(directory),
                directory.equals(sharedDirectory)?null:WordWorkspaceStores.forStyles(sharedDirectory));
    }

    public FileWordFormatTemplates(Path directory,Path sharedDirectory,WordWorkspaceStore store,WordWorkspaceStore sharedStore) {
        this.directory=directory;
        this.sharedDirectory=sharedDirectory;
        this.store=store;
        this.sharedStore=sharedStore==null?store:sharedStore;
    }

    public ArrayNode list() throws IOException { return list(false); }

    public synchronized ArrayNode list(boolean includeSamples) throws IOException {
        ArrayNode items = JSON.createArrayNode();
        PRESETS.fieldNames().forEachRemaining(id -> items.add(listItem(id, PRESETS.get(id), true,includeSamples)));
        store.list(STYLE,"").forEach((id,document)->items.add(listItem(id,document,false,includeSamples)));
        return items;
    }

    private static ObjectNode listItem(String id,JsonNode document,boolean builtin,boolean sample){
        var item=summary(id,document,builtin);
        if(sample){
            var fields=FormFormatStandard.activeRules(detail(id,document,builtin).required("rules"));
            var preview=item.putObject("sample");
            for(String role:java.util.List.of("heading1","body","tableHeader","tableBody"))
                if(fields.has(role))preview.set(role,fields.get(role));
        }
        return item;
    }

    public ObjectNode read(String id) throws IOException {
        if (PRESETS.has(id)) return detail(id, PRESETS.get(id), true);
        return detail(id, readFile(id), false);
    }

    public void delete(String id) throws IOException { delete(id,null); }

    public synchronized void delete(String id, Long expectedRevision) throws IOException {
        if (PRESETS.has(id)) throw new IllegalArgumentException("内置模板无法删除");
        // Copies and already-submitted jobs reference the immutable DOCX by its base ID.
        path(id,".docx");
        store.write(expectedRevision==null?Change.delete(STYLE,"",id):Change.delete(STYLE,"",id,expectedRevision));
    }

    private static ObjectNode summary(String id, JsonNode document, boolean builtin) {
        return JSON.createObjectNode().put("id", id).put("name", document.required("name").textValue())
                .put("revision",document.path("revision").asLong())
                .put("builtin", builtin).put("imported", document.has("wordImport"));
    }

    private static ObjectNode detail(String id, JsonNode document, boolean builtin) {
        ObjectNode result = summary(id, document, builtin);
        result.set("rules", document.required("rules"));
        result.set("regions", document.required("regions"));
        if (document.has("wordImport")) {
            JsonNode imported = document.get("wordImport");
            JsonNode styles = imported.required("templateStyles");
            ObjectNode rules = ImportedFormatRules.editable(document.required("rules"), styles);
            // Older imports retained observed TOC entries but did not store the TOC field.
            if (!rules.at("/toc/depth").isObject() && !imported.has("tocDepth")
                    && styles.at("/tocEntry/totalSamples").asInt() > 0) {
                addTocDepth(rules, 3);
            }
            result.set("rules", rules);
            if (!imported.has("regionsImported")) {
                ArrayNode regions = ((ArrayNode) document.required("regions")).deepCopy();
                for (JsonNode region : ImportedFormatRules.regions(styles)) {
                    boolean present = false;
                    for (JsonNode existing : regions) {
                        if (existing.path("area").equals(region.path("area"))) present = true;
                    }
                    if (!present) regions.add(region);
                }
                result.set("regions", regions);
            }
            result.set("wordImport", imported);
        }
        return result;
    }

    private static void addTocDepth(ObjectNode rules, int depth) {
        rules.with("toc").putObject("depth").put("value", depth).put("enabled", true).put("severity", "提示");
    }

    public synchronized ObjectNode save(String existingId, JsonNode input) throws IOException {
        if (input == null || !input.isObject() || !input.path("name").isTextual() || input.path("name").asText().isBlank())
            throw new IllegalArgumentException("请输入模板名称");
        ObjectNode format = JSON.createObjectNode();
        format.set("rules", input.path("rules"));
        format.set("regions", input.has("regions") ? input.get("regions") : JSON.createArrayNode());
        WordFormatConfig.validate(format);
        String id = existingId == null ? UUID.randomUUID().toString() : existingId;
        if (PRESETS.has(id)) throw new IllegalArgumentException("内置模板请另存为新模板");
        ObjectNode document = format.put("name", input.get("name").asText().trim());
        String sourceId = existingId == null ? input.path("sourceTemplateId").textValue() : existingId;
        long revision=0;
        if (sourceId != null) {
            JsonNode original = read(sourceId);
            if (existingId != null) {
                revision=original.path("revision").asLong();
                JsonNode expected=input.get("expectedRevision");
                if(expected!=null && (!expected.isIntegralNumber() || !expected.canConvertToLong() || expected.longValue()!=revision))
                    throw new ConcurrentModificationException("样式模板已更新，请另存副本或重新打开");
                document.put("revision",Math.incrementExact(revision));
            }
            if (original.has("wordImport")) {
                ObjectNode metadata = original.required("wordImport").deepCopy();
                metadata.put("regionsImported", true);
                document.set("wordImport", metadata);
            }
        }
        path(id,".docx");
        store.write(existingId==null?Change.insert(STYLE,"",id,document):Change.compare(STYLE,"",id,revision,document));
        return detail(id, document, false);
    }

    public ObjectNode importWord(String name, Path source) throws IOException {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("请输入模板名称");
        ReportWordStyleImporter.Result parsed = new ReportWordStyleImporter().parse(source);
        String id = UUID.randomUUID().toString();
        ObjectNode document = recognizedFormat(parsed);
        document.put("name", name.strip());
        document.with("wordImport").put("baseId", id);
        publishImport(id, parsed.document, document);
        return detail(id, document, false);
    }

    static ObjectNode recognizedFormat(ReportWordStyleImporter.Result parsed) {
        ObjectNode document = JSON.createObjectNode();
        ObjectNode definitions = ((ObjectNode) parsed.description.required("templateStyles")).deepCopy();
        definitions.setAll((ObjectNode) parsed.description.required("formStyles"));
        ObjectNode rules = ImportedFormatRules.editable(ImportedFormatRules.from(definitions), definitions);
        int tocDepth = parsed.description.path("tocDepth").asInt();
        if (tocDepth > 0 && tocDepth <= 3) addTocDepth(rules, tocDepth);
        parsed.description.path("tocPage").fields().forEachRemaining(entry ->
                rules.with("toc").putObject(entry.getKey()).put("enabled", true).put("severity", "提示").set("value", entry.getValue()));
        document.set("rules", rules);
        document.set("regions", ImportedFormatRules.regions(definitions));
        WordFormatConfig.validate(document);
        ObjectNode metadata = document.putObject("wordImport").put("regionsImported", true);
        metadata.put("tocDepth", tocDepth);
        metadata.set("templateStyles", definitions);
        metadata.set("layout", parsed.description.required("layout"));
        metadata.set("reviewIssues", parsed.description.required("reviewIssues"));
        return document;
    }

    private void publishImport(String id, byte[] bytes, ObjectNode document) throws IOException {
        // 完整写入空白 Word 后再发布样式记录。
        if (!Files.isDirectory(directory)) Files.createDirectories(directory);
        Path blank = path(id, ".docx");
        Path tmp = Files.createTempFile(directory, ".import-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, blank, StandardCopyOption.ATOMIC_MOVE);
            try {
                store.write(Change.insert(STYLE,"",id,document));
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(blank);
                throw e;
            }
        } finally { Files.deleteIfExists(tmp); }
    }

    @Override
    public ImportedWordTemplate openBase(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少样式模板标识");
        try {
            return new ImportedWordTemplate(readForGeneration(id, ".docx"));
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("导入的 Word 样板不存在");
        } catch (IOException e) {
            throw new IllegalStateException("读取 Word 样板失败", e);
        }
    }

    private JsonNode readFile(String id) throws IOException {
        path(id,".docx");
        return store.get(STYLE,"",id);
    }

    private JsonNode styleForGeneration(String id) throws IOException {
        try { return readFile(id); }
        catch (NoSuchFileException e) {
            if (store==sharedStore) throw e;
            return sharedStore.get(STYLE,"",id);
        }
    }

    private Path path(String id, String extension) {
        if (id == null || !id.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"))
            throw new IllegalArgumentException("Invalid style template id");
        return directory.resolve(id + extension);
    }

    private byte[] readForGeneration(String id, String extension) throws IOException {
        Path local = path(id, extension);
        try {
            return Files.readAllBytes(local);
        } catch (NoSuchFileException e) {
            if (directory.equals(sharedDirectory)) throw e;
            return Files.readAllBytes(sharedDirectory.resolve(local.getFileName()));
        }
    }

    /** Resolve once so that retries and queued jobs keep the selected styles. */
    public void bind(ObjectNode layout) {
        if (!layout.has("styleTemplateId")) return;
        if (layout.has("formFormat") || layout.has("styleTemplateArtifactId") || layout.has("styleTemplateBaseId"))
            throw new IllegalArgumentException("Select a single Word style template");
        String id = layout.path("styleTemplateId").asText();
        try {
            ObjectNode definition = PRESETS.has(id) ? detail(id, PRESETS.get(id), true)
                    : detail(id, styleForGeneration(id), false);
            layout.remove("styleTemplateId");
            applyDefinition(layout, definition, null);
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("Word style template not found: " + id);
        } catch (IOException e) { throw new IllegalStateException("Cannot read Word style template", e); }
    }

    @Override
    public ObjectNode reportLayout(String id, JsonNode draft) throws IOException {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少样式模板标识");
        ObjectNode definition = read(id);
        ObjectNode layout = JSON.createObjectNode();
        if (draft == null || !draft.isObject()) throw new IllegalArgumentException("格式配置应为 JSON 对象");
        if (draft.isEmpty()) {
            applyDefinition(layout, definition, null);
        } else {
            WordFormatConfig.validate(draft);
            applyDefinition(layout, definition, draft);
        }
        return layout;
    }

    private static void applyDefinition(ObjectNode layout, ObjectNode definition, JsonNode draft) {
        if (definition.path("builtin").asBoolean() && draft == null) {
            layout.put("styleProfile", definition.required("id").asText());
            return;
        }
        JsonNode formatValues = draft == null ? definition : draft;
        JsonNode rules = formatValues.required("rules");
        if (definition.has("wordImport")) {
            JsonNode imported = definition.get("wordImport");
            JsonNode defaults = imported.required("layout");
            ObjectNode styles = ((ObjectNode) defaults.required("wordStyles")).deepCopy();
            if (layout.has("wordStyles")) {
                if (!layout.get("wordStyles").isObject()) throw new IllegalArgumentException("expected wordStyles object");
                styles.setAll((ObjectNode) layout.get("wordStyles"));
            }
            defaults.fields().forEachRemaining(field -> {
                if ("tableOfContentsDepth".equals(field.getKey()) && formatValues.at("/rules/toc/depth").isObject()) return;
                if (!layout.has(field.getKey())) layout.set(field.getKey(), field.getValue());
            });
            layout.set("wordStyles", styles);
            layout.put("styleProfile", defaults.required("styleProfile").textValue());
            layout.put("styleTemplateBaseId", imported.required("baseId").textValue());
            rules = ImportedFormatRules.overrides(rules, ImportedFormatRules.from(imported.required("templateStyles")));
            if (!rules.path("headings").has("depth")) {
                int observed = 0;
                for (int i = 1; i <= 10; i++) {
                    if (imported.at("/templateStyles/heading" + i + "/sampleCount").asInt() > 0) observed = i;
                }
                if (observed > 0) ((ObjectNode) rules).with("headings").putObject("depth")
                        .put("enabled", true).put("value", observed).put("severity", "提示");
            }
        } else {
            layout.put("styleProfile", definition.path("builtin").asBoolean() ? definition.required("id").asText() : "WORD_NATIVE");
        }
        ObjectNode format = layout.putObject("formFormat");
        format.set("rules", rules);
        format.set("regions", formatValues.path("regions").isMissingNode() ? JSON.createArrayNode() : formatValues.get("regions"));
    }
}
