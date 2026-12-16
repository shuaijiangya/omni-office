package cn.bugstack.application.document;

import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.export.core.ReportDocumentRenderer;
import cn.bugstack.export.core.ReportDocumentValidator;
import cn.bugstack.export.definition.ReportBlueprint;
import cn.bugstack.export.docx.DocxReportCompiler;
import cn.bugstack.export.document.ReportDocument;
import cn.bugstack.protocol.document.DocumentSpec;

import java.nio.file.Path;
import java.util.List;

/**
 * DocumentSpec 校验、语义编译和 DOCX/PDF/HTML 渲染的默认应用服务。
 */
public final class DefaultDynamicDocumentExporter implements DynamicDocumentExporter {

    private final DocumentSpecValidator specValidator;
    private final DocumentSpecCompiler specCompiler;
    private final DocumentSpecBlueprintFactory blueprintFactory;
    private final ReportDocumentValidator documentValidator;
    private final ReportDocumentRenderer renderer;

    /** 使用内置文档校验器、编译器和渲染器。 */
    public DefaultDynamicDocumentExporter() {
        this(new DocumentSpecValidator(), new DefaultDocumentSpecCompiler(),
                new DocumentSpecBlueprintFactory(), new ReportDocumentValidator(), new DocxReportCompiler());
    }

    /**
     * 使用指定组件构建文档导出服务。
     * @param specValidator 输入协议校验器
     * @param specCompiler 协议到语义文档的编译器
     * @param blueprintFactory 文档布局工厂
     * @param documentValidator 语义文档校验器
     * @param renderer 文件渲染器
     * @throws IllegalArgumentException 任一依赖为空
     */
    public DefaultDynamicDocumentExporter(DocumentSpecValidator specValidator,
                                          DocumentSpecCompiler specCompiler,
                                          DocumentSpecBlueprintFactory blueprintFactory,
                                          ReportDocumentValidator documentValidator,
                                          ReportDocumentRenderer renderer) {
        if (specValidator == null || specCompiler == null || blueprintFactory == null
                || documentValidator == null || renderer == null) {
            throw new IllegalArgumentException("dynamic document exporter dependencies must not be null");
        }
        this.specValidator = specValidator;
        this.specCompiler = specCompiler;
        this.blueprintFactory = blueprintFactory;
        this.documentValidator = documentValidator;
        this.renderer = renderer;
    }

    @Override
    public byte[] exportToBytes(DocumentSpec spec, ReportOutputFormat format) {
        if (format == null) {
            throw new IllegalArgumentException("document output format must not be null");
        }
        PreparedDynamicDocument prepared = prepare(spec);
        byte[] bytes = renderer.renderToBytes(prepared.document, prepared.blueprint, format);
        if (bytes == null || bytes.length == 0) {
            throw new IllegalStateException("文档渲染器未返回文件");
        }
        return bytes;
    }

    @Override
    public void export(DocumentSpec spec, ReportOutputFormat format, Path outputPath) {
        if (format == null || outputPath == null) {
            throw new IllegalArgumentException("document output format and output path must not be null");
        }
        PreparedDynamicDocument prepared = prepare(spec);
        renderer.render(prepared.document, prepared.blueprint, format, outputPath);
    }

    private PreparedDynamicDocument prepare(DocumentSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("文档描述不能为空");
        }
        specValidator.validate(spec).throwIfInvalid();
        ReportDocument document = specCompiler.compile(spec);
        if (document == null) {
            throw new IllegalStateException("文档编译器未返回文档");
        }
        List<String> semanticErrors = documentValidator.validate(document);
        if (!semanticErrors.isEmpty()) {
            throw new IllegalArgumentException("compiled report document is invalid: "
                    + String.join("; ", semanticErrors));
        }
        return new PreparedDynamicDocument(document, blueprintFactory.create(spec));
    }

    private static final class PreparedDynamicDocument {

        private final ReportDocument document;
        private final ReportBlueprint blueprint;

        private PreparedDynamicDocument(ReportDocument document, ReportBlueprint blueprint) {
            this.document = document;
            this.blueprint = blueprint;
        }
    }
}
