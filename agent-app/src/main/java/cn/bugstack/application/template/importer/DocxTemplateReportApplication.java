package cn.bugstack.application.template.importer;

import cn.bugstack.application.ai.report.StructuredReportAiApplication;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;

/**
 * 将逐标题 AI 结果按已审核的物理槽位写回原 DOCX 模板。
 *
 * <p>只修改明确标记的槽位；其它封面、目录、标题、段落和固定表格行保持源文档原样。
 * 表格动态行须在首个数据行放置 {@code {{table:name}}}，该行作为重复样式原型。</p>
 */
public final class DocxTemplateReportApplication {

    private final StructuredReportAiApplication ai;
    private final DocxTemplateBindingReview review = new DocxTemplateBindingReview();

/**
     * 创建逐标题生成与回填服务。
     * @param ai 已配置的逐标题 AI 生成器
     */
    public DocxTemplateReportApplication(StructuredReportAiApplication ai) {
        if (ai == null) throw new IllegalArgumentException("AI application is required");
        this.ai = ai;
    }

    /**
     * 生成后写入新 DOCX；源模板不会被覆盖。
     *
     * @param source 源 DOCX
     * @param reportTemplate 审核后的逐标题模板
     * @param bindings 审核后的物理样式与槽位绑定
     * @param businessData 业务事实 JSON
     * @param output 新 DOCX 路径
     */
    public void generate(Path source, JsonNode reportTemplate, JsonNode bindings,
                         JsonNode businessData, Path output) {
        if (source == null || output == null || source.toAbsolutePath().normalize()
                .equals(output.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("output must differ from source DOCX");
        }
        if (reportTemplate == null || !reportTemplate.isObject() || bindings == null || !bindings.isObject()
                || businessData == null || businessData.isNull() || businessData.isMissingNode()) {
            throw new IllegalArgumentException("生成前必须提供模板、绑定和业务数据");
        }
        // 先检查绑定，避免为无法回填的请求消耗模型调用。
        review.validate(source, reportTemplate, bindings);
        var generated = ai.generate(reportTemplate, businessData);
        if (generated == null) throw new IllegalStateException("模型没有生成可写入的文档");
        new BoundWordRenderer().render(source, reportTemplate, bindings, generated, output);
    }
}
