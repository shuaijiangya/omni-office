package cn.bugstack.application.word;

import cn.bugstack.application.template.importer.NativeTemplateDraft;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 双模板 Word 导出输入。仅接收文件内容和结构化排版数据，不持有会话或存储路径。
 * 构造时复制可变参数，后续修改工作稿不会改变本次导出的输入。
 */
public final class WordExportRequest {
    private final byte[] template;
    private final JsonNode original;
    private final JsonNode blocks;
    private final WordStyleSnapshot style;
    private final boolean editedOnly;

    /**
     * 锁定内容模板和样式快照，并检查正文块与模板锚点的对应关系。
     *
     * @param template 已选择的 DOCX 模板字节
     * @param templateSha256 选择时记录的内容模板 SHA-256 摘要，采用 Base64 编码
     * @param original 由 {@link NativeTemplateDraft#read(JsonNode)} 解析的原始有序块
     * @param blocks 已完成编辑的有序块，含正文、标题及表格
     * @param style 已验证的样式快照
     * @param editedOnly 为真时只对发生修改的块应用样式，未修改部分保留原排版
     * @throws IllegalArgumentException 参数缺失、模板被替换或内容破坏模板结构
     */
    public WordExportRequest(byte[] template, String templateSha256, JsonNode original,
                             JsonNode blocks, WordStyleSnapshot style, boolean editedOnly) {
        if (template == null || template.length == 0 || templateSha256 == null || templateSha256.isBlank()
                || original == null || !original.isArray() || blocks == null || !blocks.isArray() || style == null) {
            throw new IllegalArgumentException("请提供内容模板、摘要、原始块、正文块及样式模板");
        }
        this.template = template.clone();
        if (!WordExportService.sha256(this.template).equals(templateSha256)) {
            throw new IllegalArgumentException("冻结模板校验失败");
        }
        this.original = original.deepCopy();
        this.blocks = blocks.deepCopy();
        NativeTemplateDraft.validate(this.original, this.blocks);
        this.style = style;
        this.editedOnly = editedOnly;
    }

    byte[] template() { return template.clone(); }
    JsonNode original() { return original.deepCopy(); }
    JsonNode blocks() { return blocks.deepCopy(); }
    WordStyleSnapshot style() { return style; }
    boolean editedOnly() { return editedOnly; }
}
