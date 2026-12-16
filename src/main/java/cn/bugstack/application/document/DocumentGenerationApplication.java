package cn.bugstack.application.document;

import cn.bugstack.application.artifact.DiagramArtifactReference;
import cn.bugstack.application.artifact.DiagramArtifactStore;
import cn.bugstack.application.artifact.LocalDiagramArtifactStore;
import cn.bugstack.application.diagram.DefaultDiagramGenerationService;
import cn.bugstack.application.diagram.DiagramGenerationService;
import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.export.core.ReportDocumentValidator;
import cn.bugstack.export.docx.DocxReportCompiler;
import cn.bugstack.protocol.diagram.DiagramSpec;
import cn.bugstack.protocol.document.DocumentSpec;

import java.nio.file.Path;

/**
 * 共享图工件库的文件生成入口，支持单独生成 Visio 图和导出包含图工件的结构化文档。
 */
public final class DocumentGenerationApplication implements DynamicDocumentExporter {

    private final DiagramGenerationService diagramService;
    private final DefaultDynamicDocumentExporter documentExporter;
    private final DocumentSpecValidator documentValidator;

    /**
     * 以本地目录保存图工件。
     * @param artifactRoot 工件根目录
     * @throws IllegalArgumentException 未提供根目录
     */
    public DocumentGenerationApplication(Path artifactRoot) {
        this(new LocalDiagramArtifactStore(artifactRoot));
    }

    /**
     * 让图生成与文档渲染共用同一个工件存储。
     * @param store 负责保存和查找 VSDX 与 PNG 的存储实现
     * @throws IllegalArgumentException 未提供存储
     */
    public DocumentGenerationApplication(DiagramArtifactStore store) {
        if (store == null) {
            throw new IllegalArgumentException("diagram artifact store must not be null");
        }
        this.diagramService = new DefaultDiagramGenerationService(store);
        DiagramBlockResolver resolver = new DefaultDiagramBlockResolver(diagramService, store);
        this.documentValidator = new DocumentSpecValidator(DocumentSpecLimits.defaults(), true);
        this.documentExporter = new DefaultDynamicDocumentExporter(
                documentValidator,
                new DefaultDocumentSpecCompiler(resolver),
                new DocumentSpecBlueprintFactory(),
                new ReportDocumentValidator(),
                new DocxReportCompiler());
    }

    /**
     * 生成可编辑的 Visio 图和同源预览图。
     * @param spec 图类型、节点和连线
     * @return 已存储的图工件引用
     * @throws IllegalArgumentException 图描述缺失或无效
     * @throws IllegalStateException 渲染或存储失败
     */
    public DiagramArtifactReference generateDiagram(DiagramSpec spec) {
        return diagramService.generate(spec);
    }

    /**
     * 仅检查协议和语义约束，校验过程不会生成图工件。
     * @param spec 待验证的文档结构
     * @throws IllegalArgumentException 文档描述缺失或未通过检查
     */
    public void validate(DocumentSpec spec) {
        documentValidator.validate(spec).throwIfInvalid();
    }

    @Override
    public byte[] exportToBytes(DocumentSpec spec, ReportOutputFormat format) {
        return documentExporter.exportToBytes(spec, format);
    }

    @Override
    public void export(DocumentSpec spec, ReportOutputFormat format, Path outputPath) {
        documentExporter.export(spec, format, outputPath);
    }
}
