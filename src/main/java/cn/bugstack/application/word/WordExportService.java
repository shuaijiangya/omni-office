package cn.bugstack.application.word;

import cn.bugstack.application.template.importer.NativeTemplateDraft;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** 按内容模板回填正文、应用样式模板并回读最终文件的无状态服务。 */
public final class WordExportService {
    private WordExportService() {}

    /**
     * 将冻结的双模板和已准备好的正文渲染为经过校验的 Word 文件。
     *
     * @param request 完整的导出请求
     * @return 文件、摘要和回读回执，失败时不返回部分结果
     * @throws IllegalArgumentException 请求缺失或内容不符合模板约束
     * @throws WordDeliveryCheck.Rejected 交付内容与工作稿不符或仍有待填项
     * @throws IOException 模板不能读取、渲染或回读
     */
    public static WordExportResult export(WordExportRequest request) throws IOException {
        if (request == null) {
            throw new IllegalArgumentException("Word 导出请求不能为空");
        }
        var style = request.style();
        var original = request.original();
        var blocks = request.blocks();
        // ZipFile 需要随机访问。仅用已核验的字节创建私有副本，避免校验后再打开可变的原文件。
        Path source = Files.createTempFile("omni-word-", ".docx");
        try {
            Files.write(source, request.template());
            byte[] bytes = NativeTemplateDraft.render(source, original, blocks, style.typography(), request.editedOnly());
            // 回读实际交付字节。格式检查不接收模型判断或外部传入的通过标记。
            var check = WordDeliveryCheck.inspect(bytes, blocks, original);
            check.put("styleTemplateId", style.templateId()).put("styleSha256", style.sha256());
            return new WordExportResult(bytes, check);
        } finally {
            Files.deleteIfExists(source);
        }
    }

    /**
     * 计算模板或成品的内容摘要。
     * @param bytes 文件或已序列化的数据
     * @return Base64 编码的 SHA-256 摘要
     * @throws IllegalArgumentException 字节数组为 null
     */
    public static String sha256(byte[] bytes) {
        if (bytes == null) {
            throw new IllegalArgumentException("待校验的字节数组不能为空");
        }
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", ex);
        }
    }
}
