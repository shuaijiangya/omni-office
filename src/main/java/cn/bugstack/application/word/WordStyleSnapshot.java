package cn.bugstack.application.word;

import cn.bugstack.application.template.importer.WordParagraphStyle;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 单次导出的样式快照。规则来自已解析的样式模板，校验后不再读取可变模板库。
 * 摘要使用紧凑 JSON 的 UTF-8 字节，保留字段顺序以兼容已保存的工作稿。
 */
public final class WordStyleSnapshot {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String templateId;
    private final JsonNode typography;
    private final String sha256;

    /**
     * 校验并冻结本次导出的样式。
     *
     * @param templateId 样式模板标识
     * @param typography 标题、正文、表头、表体等已解析样式
     * @param expectedSha256 选择模板时保存的 Base64 编码 SHA-256 摘要
     * @throws IllegalArgumentException 参数缺失、样式不合法或摘要不匹配
     */
    public WordStyleSnapshot(String templateId, JsonNode typography, String expectedSha256) {
        if (templateId == null || templateId.isBlank() || typography == null || !typography.isObject()
                || typography.isEmpty() || expectedSha256 == null || expectedSha256.isBlank()) {
            throw new IllegalArgumentException("缺少样式模板标识、排版规则或摘要");
        }
        this.templateId = templateId;
        this.typography = typography.deepCopy();
        this.sha256 = digest(this.typography);
        if (!sha256.equals(expectedSha256)) {
            throw new IllegalArgumentException("样式模板摘要与所选版本不一致");
        }
        this.typography.fields().forEachRemaining(entry -> {
            if (!entry.getKey().matches("heading([1-9]|10)|body|tableHeader|tableBody")
                    || entry.getValue().isEmpty()) {
                throw new IllegalArgumentException("样式模板包含无效的排版规则");
            }
            WordParagraphStyle.validate(entry.getValue());
        });
    }

    /**
     * 计算所选模板的排版规则摘要。
     * @param typography 已解析的排版规则
     * @return Base64 编码的 SHA-256 摘要
     * @throws IllegalArgumentException 规则缺失或不能序列化
     */
    public static String digest(JsonNode typography) {
        if (typography == null || !typography.isObject() || typography.isEmpty()) {
            throw new IllegalArgumentException("排版规则必须为非空对象");
        }
        try {
            return WordExportService.sha256(JSON.writeValueAsBytes(typography));
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("无法序列化样式规则", ex);
        }
    }

    String templateId() { return templateId; }
    String sha256() { return sha256; }
    JsonNode typography() { return typography.deepCopy(); }
}
