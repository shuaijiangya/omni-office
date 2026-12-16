package cn.bugstack.application.document;

import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.protocol.document.DocumentSpec;

import java.nio.file.Path;

/**
 * 无业务模板的 DocumentSpec 导出入口。
 */
public interface DynamicDocumentExporter {

    /**
     * 将结构化文档编译并渲染到内存。
     * @param spec 文档结构和内容
     * @param format 导出格式
     * @return 非空文件字节
     * @throws IllegalArgumentException 参数缺失或文档未通过校验
     * @throws IllegalStateException 编译器或渲染器未返回有效结果
     */
    byte[] exportToBytes(DocumentSpec spec, ReportOutputFormat format);

    /**
     * 将结构化文档编译并写入指定位置。
     * @param spec 文档结构和内容
     * @param format 导出格式
     * @param outputPath 输出路径
     * @throws IllegalArgumentException 缺少参数或文档未通过校验
     * @throws IllegalStateException 编译器未返回文档
     */
    void export(DocumentSpec spec, ReportOutputFormat format, Path outputPath);
}
