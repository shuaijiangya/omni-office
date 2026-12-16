# 文档底座与报告 Agent 的调用边界

## 从哪一层接入

| 需要做什么 | 模块与入口 | 由谁决定 |
| --- | --- | --- |
| 将准备好的正文写入 Word | [office-app](../office-app/pom.xml) 的 [WordExportService](../src/main/java/cn/bugstack/application/word/WordExportService.java) | 调用方选择模板、确定要写入的内容，底座验证锚点、渲染并回读 |
| 生成 Visio 图并取得预览 | [DiagramGenerationService](../src/main/java/cn/bugstack/application/diagram/DiagramGenerationService.java) | 调用方给定节点和连线，底座检查引用并生成文件 |
| 从结构化数据生成文档 | [DynamicDocumentExporter](../src/main/java/cn/bugstack/application/document/DynamicDocumentExporter.java) | 调用方提供文档结构和格式，底座编译与导出 |
| 从提示词生成、审查或修改报告 | [agent-app](../agent-app) 的 [ReportMission](../agent-app/src/main/java/cn/bugstack/application/reportagent/ReportMission.java) | Agent 决定撰写计划、工具选择、证据范围和修复，应用服务负责归档 |
| 运行 AgentScope 或接入界面 | [agentscope-report](../agentscope-report)、[report-studio](../report-studio) | SDK 管理角色和工具调度，Spring Boot 负责请求、配置和工作台页面 |

依赖箭头指向被使用的模块。根工程的 `src` 由 `office-app/pom.xml` 编译，产物仍名为 `cn.bugstack:omni_office`。

```text
report-studio ──▶ agentscope-report ──▶ agent-app ──▶ office-app (omni_office)
                                           │
service-app ───────────────────────────────┘
agent-app ──▶ agent-framework
```

`service-app` 承载独立 HTTP、MCP、任务队列与审计服务。启动 Spring Boot 工作台只需要构建 `report-studio` 及其 Maven 上游依赖。工作台地址为 [127.0.0.1:18149](http://127.0.0.1:18149/)。

## 文件输入输出

| 接口 | 必填输入 | 成功结果 | 失败处理 |
| --- | --- | --- | --- |
| `WordExportService.export` | [WordExportRequest](../src/main/java/cn/bugstack/application/word/WordExportRequest.java) 携带 DOCX 字节、内容摘要、原始块、待写入块、[样式快照](../src/main/java/cn/bugstack/application/word/WordStyleSnapshot.java) 和排版范围 | [WordExportResult](../src/main/java/cn/bugstack/application/word/WordExportResult.java) 给出 DOCX 副本、文件摘要、页数、章节及表格数量、变更与警告 | 必填项或摘要错误抛出 `IllegalArgumentException`。文件错误抛出 `IOException`，交付内容不符可捕获其子类 `WordDeliveryCheck.Rejected` |
| `DiagramGenerationService.generate` | [DiagramSpec](../src/main/resources/diagram-spec/1.0/example-flow.json) 描述图形类型、节点和连线 | `DiagramArtifactReference` 给出工件标识和 VSDX、PNG 元数据。使用同一工件库的 `resolve` 获得文件 | 缺失或无效描述抛出 `IllegalArgumentException`，渲染器或存储未给出完整结果时抛出 `IllegalStateException` |
| `DynamicDocumentExporter.exportToBytes` | [DocumentSpec](../src/main/resources/document-spec/1.0/example-simple.json) 与 `ReportOutputFormat` | 对应格式的文件字节。指定目标路径时使用 `export` | 结构或格式缺失时拒绝导出，编译器或渲染器返回空结果时报告执行错误 |

Word 正文块沿用 [NativeTemplateDraft](../src/main/java/cn/bugstack/application/template/importer/NativeTemplateDraft.java) 的结构。每个块有唯一的 `id` 和 `type`，标题含 `level` 和 `text`，段落含 `text`，表格的 `rows` 为按行排列的单元格文字数组。原始标题、锁定块和已有块相对顺序受保护。章节修改时，Agent 限定可改范围，`editedOnly=true` 仅给已变更块应用新样式。

工作台在选择双模板时冻结 DOCX 和解析后的排版规则，分别按原始字节与保留字段顺序的紧凑 JSON 计算 SHA-256，再用 Base64 编码。导出时传入原先记录的两份摘要，避免模板被替换后误用新内容。普通模板库规则需先通过 `TemplateTypography.resolve` 解析。样式模板标识和规则都必须存在。

## 不调用模型的独立示例

在项目根目录准备好 JDK 21 和 `lib` 下的 Aspose 依赖。将下面的程序保存为 `OfficeOnly.java`，传入输出目录。示例同时完成模板选择和导出，业务系统可以把两个步骤分开。

```java
import cn.bugstack.application.artifact.LocalDiagramArtifactStore;
import cn.bugstack.application.diagram.DefaultDiagramGenerationService;
import cn.bugstack.application.template.importer.NativeTemplateDraft;
import cn.bugstack.application.template.importer.WordContentReader;
import cn.bugstack.application.word.WordExportRequest;
import cn.bugstack.application.word.WordExportService;
import cn.bugstack.application.word.WordStyleSnapshot;
import cn.bugstack.protocol.diagram.DiagramSpecJsonCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;

public class OfficeOnly {
    public static void main(String[] args) throws Exception {
        var source = Path.of("src/test/resources/word-content/login-requirements.docx");
        var out = Files.createDirectories(Path.of(args[0]));
        var json = new ObjectMapper();
        var record = json.createObjectNode();
        WordContentReader.read(source, record);
        var original = NativeTemplateDraft.read(record);
        var blocks = original.deepCopy();

        // 示例只调整一级标题颜色。应用实际接入时应复用选择模板时保存的两份摘要。
        var rules = json.createObjectNode();
        rules.putObject("heading1").put("color", "#163F8C");
        var style = new WordStyleSnapshot("blue", rules, WordStyleSnapshot.digest(rules));
        var template = Files.readAllBytes(source);
        var request = new WordExportRequest(template, WordExportService.sha256(template),
                original, blocks, style, false);
        var result = WordExportService.export(request);
        Files.write(out.resolve("report.docx"), result.getDocx());
        System.out.println(result.getVerification().get("pages") + " 页");

        // VSDX 和 PNG 共享一个工件标识，调用方按标识获取双方对应的文件。
        var store = new LocalDiagramArtifactStore(out.resolve("diagrams"));
        var diagrams = new DefaultDiagramGenerationService(store);
        var spec = Files.readString(Path.of("src/main/resources/diagram-spec/1.0/example-flow.json"));
        var reference = diagrams.generate(new DiagramSpecJsonCodec().read(spec));
        var files = store.resolve(reference.getDiagramArtifactId());
        System.out.println(files.getVsdxPath());
        System.out.println(files.getPreviewPath());
    }
}
```

```bash
mvn -pl office-app -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/runtime-classpath.txt
java -Djava.awt.headless=true -cp "target/omni_office-1.0-SNAPSHOT.jar:$(cat office-app/target/runtime-classpath.txt)" OfficeOnly.java target/office-only
```

## 生成、审查和归档

1. [SrsAuthoring](../agent-app/src/main/java/cn/bugstack/application/reportagent/SrsAuthoring.java) 读取用户输入，冻结模板与资料，并对任务去重。
2. [OfficeReAct](../agentscope-report/src/main/java/cn/bugstack/agentscope/OfficeReAct.java) 为写作、独立审查和修复分别创建角色。[OfficeAgent](../agent-app/src/main/java/cn/bugstack/application/reportagent/OfficeAgent.java) 核对每次调用的工具名、参数、预算与取消状态。
3. Agent 将已准备好的有序正文交给 `WordExportService`。文档库返回文件与客观的回读结果。业务事实、资料支持程度以及是否接受修订由 [IndependentReview](../agent-app/src/main/java/cn/bugstack/application/reportagent/IndependentReview.java) 复核。修复后重新渲染和审查。
4. 应用服务核对通过审查的正文摘要，按相同的双模板合同再次导出后归档。失败时不会把本次候选文件标为通过。独立的显式格式转换和历史原生模板读取保留各自的输入约定。

## 改动如何归属

增加文件格式、OOXML 锚点处理、表格回填或成品回读能力时，先在 `office-app` 实现并单测。增加提示词、资料检索、角色授权、章节重写或审查规则时，在 `agent-app` 实现。SDK 升级和工具调用协议转换放在 `agentscope-report`。

[底座隔离测试](../src/test/java/cn/bugstack/architecture/ModuleBoundaryTest.java) 检查运行类路径里没有 Agent、模型客户端、服务或工作区数据库驱动。[Word 输入输出测试](../src/test/java/cn/bugstack/application/word/WordExportServiceTest.java) 检查双模板与结果快照的隔离。[Agent 边界测试](../agent-app/src/test/java/cn/bugstack/application/reportagent/AgentBoundaryTest.java) 检查未授权调用、异常工具回执与服务依赖。
