package cn.bugstack.application.word;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** 同一次渲染得到的 Word 文件、文件摘要及回读结果。 */
public final class WordExportResult {
    private final byte[] docx;
    private final String sha256;
    private final ObjectNode verification;

    WordExportResult(byte[] docx, ObjectNode verification) {
        if (docx == null || docx.length == 0 || verification == null || verification.path("pages").asInt() < 1) {
            throw new IllegalStateException("Word 导出结果缺少文件或有效的分页回执");
        }
        this.docx = docx.clone();
        this.sha256 = WordExportService.sha256(this.docx);
        this.verification = verification.deepCopy();
    }

/**
     * 读取成品内容。
     * @return 已通过回读的 DOCX 文件副本
     */
    public byte[] getDocx() { return docx.clone(); }

/**
     * 读取本次导出的文件指纹。
     * @return 文件的 Base64 编码 SHA-256 摘要
     */
    public String getSha256() { return sha256; }

/**
     * 读取最终文件的回读报告。
     * @return 回读统计与警告的副本，包含页数、章节、表格和变更数量
     */
    public ObjectNode getVerification() { return verification.deepCopy(); }
}
