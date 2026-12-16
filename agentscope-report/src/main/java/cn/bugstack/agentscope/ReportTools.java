package cn.bugstack.agentscope;

import cn.bugstack.application.document.DefaultDynamicDocumentExporter;
import cn.bugstack.application.word.WordDocuments;
import cn.bugstack.application.template.TemplateDocumentAssembler;
import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.protocol.document.DocumentSpec;
import cn.bugstack.protocol.document.block.ParagraphBlockSpec;
import cn.bugstack.protocol.document.block.TableBlockSpec;
import cn.bugstack.protocol.template.DocumentTemplateSpecJsonCodec;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** 一次批量导出所用的工具。文件和原始资料留在本次会话，工具只向 Agent 返回简短回执。 */
public final class ReportTools {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Path content;
    private final Path style;
    private final List<Path> sources;
    private final ObjectNode manifest = JSON.createObjectNode();
    private final ObjectNode hashes = manifest.putObject("sha256");
    private final ObjectNode evidence = JSON.createObjectNode();
    private JsonNode facts;
    private DocumentSpec spec;
    private byte[] word;
    private boolean verified;

    static void validateInputs(Path content, Path style, List<Path> sources) {
        if (content == null || content.toString().isBlank() || style == null || style.toString().isBlank()
                || sources == null || sources.isEmpty() || sources.stream().anyMatch(p -> p == null || p.toString().isBlank())) {
            throw new IllegalArgumentException("请提供内容模板、样式模板和资料路径");
        }
    }

    ReportTools(Path content, Path style, List<Path> sources) {
        validateInputs(content, style, sources);
        this.content = content;
        this.style = style;
        this.sources = List.copyOf(sources);
    }

    /**
     * 逐个核实测试结果并登记证据。
     * @return 测试套件数量
     * @throws Exception 读取失败或套件统计与实际结果不一致
     */
    @Tool(name = "audit_test_results", description = "逐例核对 Surefire XML 和各套件汇总，生成统计与来源索引")
    public ToolResultBlock auditTests() throws Exception {
        facts = new SurefireEvidence().collect(sources, evidence);
        return success(facts.get("suites") + " 个测试套件");
    }

    /**
     * 解析指定的业务 JSON 并记录来源摘要。
     * @return 顶层字段数量
     * @throws IOException 文件读取或解析失败
     */
    @Tool(name = "read_business_data", description = "读取调用方指定的结构化业务事实")
    public ToolResultBlock readBusinessData() throws IOException {
        if (sources.size() != 1) throw new IllegalArgumentException("请指定一个业务 JSON 文件");
        Path source = sources.get(0);
        byte[] bytes = Files.readAllBytes(source);
        facts = JSON.readTree(bytes);
        if (facts == null || !facts.isObject()) throw new IllegalArgumentException("业务数据必须是 JSON 对象");
        evidence.put("kind", "json").put("file", source.getFileName().toString()).put("sha256", sha256(bytes));
        return success(facts.size() + " 个顶层字段");
    }

    /**
     * 绑定两份模板和已读取的资料。
     * @return 一级章节数
     * @throws IOException 模板读取失败
     */
    @Tool(name = "assemble_templates", description = "校验业务事实，展开内容模板并绑定独立的 Word 样式快照")
    public ToolResultBlock assemble() throws IOException {
        if (facts == null || !facts.isObject()) throw new IllegalStateException("请先读取资料");
        byte[] structure = Files.readAllBytes(content);
        byte[] format = Files.readAllBytes(style);
        var template = new DocumentTemplateSpecJsonCodec(JSON).read(new ByteArrayInputStream(structure));
        if ("omni.regression".equals(template.getTemplateId()) && !"surefire".equals(evidence.path("kind").asText())) {
            throw new IllegalArgumentException("回归报告必须通过 --surefire 从原始 XML 逐例核对");
        }
        spec = new TemplateDocumentAssembler().assembleStyled(template, facts, JSON.readTree(format));
        manifest.put("templateId", template.getTemplateId()).put("version", template.getVersion())
                .put("contentFile", content.getFileName().toString()).put("contentSha256", sha256(structure))
                .put("styleFile", style.getFileName().toString()).put("styleSha256", sha256(format));
        return success(spec.getSections().size() + " 个一级章节");
    }

    /**
     * 调用文档库导出已组装的文档。
     * @return 文件字节数
     * @throws IllegalStateException 尚未完成模板组装
     */
    @Tool(name = "export_word", description = "使用 Omni Office 的 DocumentSpec 导出 DOCX")
    public ToolResultBlock exportWord() {
        if (spec == null) throw new IllegalStateException("请先完成模板组装");
        // 重新渲染后必须再做一次成品回读，不能重复使用上一份文件的通过标记。
        verified = false;
        word = new DefaultDynamicDocumentExporter().exportToBytes(spec, ReportOutputFormat.DOCX);
        return success(word.length + " 字节");
    }

    /**
     * 按原始章节顺序逐项检查成品。
     * @return 通过检查的回执
     * @throws IOException 成品无法读取
     */
    @Tool(name = "verify_word", description = "按顺序回读一级标题、正文和普通表格，拒绝残留占位符")
    public ToolResultBlock verifyWord() throws IOException {
        if (word == null || word.length == 0 || spec == null) throw new IllegalStateException("请先导出 Word");
        JsonNode blocks = WordDocuments.parse(word, "report.docx").required("blocks");
        if (blocks.toString().contains("{{")) throw new IllegalStateException("文档仍含模板占位符");
        Iterator<JsonNode> actual = blocks.iterator();
        for (var section : spec.getSections()) {
            match(actual, "heading", JSON.getNodeFactory().textNode(section.getTitle()));
            for (var block : section.getBlocks()) {
                if (block instanceof ParagraphBlockSpec paragraph) {
                    match(actual, "paragraph", JSON.getNodeFactory().textNode(paragraph.getText().strip()));
                } else if (block instanceof TableBlockSpec table && table.getMerges().isEmpty()) {
                    var rows = JSON.createArrayNode();
                    if (!table.getHeaders().isEmpty()) rows.add(JSON.valueToTree(table.getHeaders()));
                    table.getRows().forEach(row -> rows.add(JSON.valueToTree(row)));
                    match(actual, "table", rows);
                }
            }
        }
        manifest.set("verification", cn.bugstack.application.word.WordDeliveryCheck.paginate(word));
        verified = true;
        return success(blocks.size() + " 个文档块");
    }

    private static ToolResultBlock success(String message) {
        return ToolResultBlock.text(message).withState(ToolResultState.SUCCESS);
    }

    private static void match(Iterator<JsonNode> actual, String type, JsonNode expected) {
        String field = type.equals("table") ? "rows" : "text";
        while (actual.hasNext()) {
            JsonNode next = actual.next();
            if (type.equals(next.path("type").asText()) && expected.equals(next.get(field))) return;
        }
        throw new IllegalStateException("Word 回读与模板内容不符，缺少匹配的 " + type);
    }

    void publish(Path output, List<Map<String, String>> trace) throws IOException {
        if (output == null || output.getParent() == null || trace == null) throw new IllegalArgumentException("缺少输出目录或工具记录");
        if (!verified) throw new IllegalStateException("Word 尚未通过回读校验");
        if (Files.exists(output)) throw new java.nio.file.FileAlreadyExistsException(output.toString());
        Files.createDirectories(output.getParent());
        Path staging = Files.createTempDirectory(output.getParent(), ".report-");
        try {
            var writer = JSON.writerWithDefaultPrettyPrinter();
            write(staging, "report.docx", word);
            write(staging, "facts.json", writer.writeValueAsBytes(facts));
            write(staging, "evidence.json", writer.writeValueAsBytes(evidence));
            manifest.put("generatedAt", OffsetDateTime.now().toString()).set("steps", JSON.valueToTree(trace));
            writer.writeValue(staging.resolve("manifest.json").toFile(), manifest);
            Files.move(staging, output);
        } finally {
            if (Files.exists(staging)) {
                try (var files = Files.list(staging)) {
                    for (Path file : files.toList()) Files.delete(file);
                }
                Files.delete(staging);
            }
        }
    }

    private void write(Path dir, String name, byte[] bytes) throws IOException {
        Files.write(dir.resolve(name), bytes);
        hashes.put(name, sha256(bytes));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
