package cn.bugstack.office.docx.style;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文档样式注册表。
 *
 * <p>注册时保存样式副本，读取时也返回副本，避免调用方修改某个节点样式时污染全局默认样式。</p>
 */
public class StyleRegistry {

    private final Map<String, ParagraphStyle> paragraphStyles = new LinkedHashMap<>();
    private final Map<String, TableStyle> tableStyles = new LinkedHashMap<>();
    private final Map<String, ImageStyle> imageStyles = new LinkedHashMap<>();

    /**
     * 创建空的样式注册表。
     */
    public StyleRegistry() {
        this(null, java.util.Collections.emptyMap());
    }

    private final WordStyleTemplate wordTemplate;
    private final Map<String, String> selectedStyles;
    private final ImportedWordTemplate importedTemplate;
    private Boolean captionChapterNumbering;

    public void setCaptionChapterNumbering(Boolean value) { captionChapterNumbering = value; }

    public boolean usesChapterCaptionNumbers() {
        return captionChapterNumbering == null ? wordTemplate == WordStyleTemplate.ASSESSMENT_WORD : captionChapterNumbering;
    }

    StyleRegistry(WordStyleTemplate wordTemplate, Map<String, String> selectedStyles) {
        this(wordTemplate, selectedStyles, (ImportedWordTemplate) null);
    }

    public StyleRegistry(WordStyleTemplate wordTemplate, Map<String, String> selectedStyles,
                         ImportedWordTemplate importedTemplate) {
        this(wordTemplate, selectedStyles, importedTemplate, null);
    }

    public StyleRegistry(WordStyleTemplate wordTemplate, Map<String, String> selectedStyles,
                         ImportedWordTemplate importedTemplate, com.fasterxml.jackson.databind.JsonNode format) {
        this.importedTemplate = importedTemplate;
        this.wordTemplate = wordTemplate;
        this.selectedStyles = new LinkedHashMap<>(selectedStyles);
        if (format != null) {
            configuredRules = FormFormatStandard.activeRules(format.required("rules"));
            configuredRegions = format.path("regions");
        }
    }

    private com.fasterxml.jackson.databind.JsonNode configuredRules;
    private com.fasterxml.jackson.databind.JsonNode configuredRegions;

    public StyleRegistry(WordStyleTemplate base, Map<String, String> selected, com.fasterxml.jackson.databind.JsonNode format) {
        this(base, selected, null, format);
    }

    private com.fasterxml.jackson.databind.JsonNode builtinRules;

    public com.fasterxml.jackson.databind.JsonNode formRules() {
        if (configuredRules != null) return configuredRules;
        if (builtinRules == null && formCategory() != null) builtinRules = FormFormatStandard.rules(formCategory());
        return builtinRules;
    }

    public void applyConfiguredStyles(com.aspose.words.Document document) throws Exception {
        if (configuredRules == null) return;
        if (importedTemplate == null) FormFormatStandard.apply(document, configuredRules);
        else FormFormatStandard.applyImported(document, configuredRules, selectedStyles, !configuredRegions.isEmpty());
    }

    public void applyConfiguredRegions(com.aspose.words.Document document) throws Exception {
        if (configuredRegions != null) WordRegionFormatting.apply(document, this, configuredRegions);
    }

    public WordStyleTemplate getWordTemplate() { return wordTemplate; }

    public String formCategory() {
        return importedTemplate == null && wordTemplate != null ? wordTemplate.category() : null;
    }

    public java.io.InputStream openWordTemplate() {
        if (importedTemplate != null) return importedTemplate.open();
        return configuredRules == null ? wordTemplate.open() : WordStyleTemplate.WORD_NATIVE.open();
    }

    public String selectedStyle(String role, String defaultName) {
        return selectedStyles.getOrDefault(role, defaultName);
    }

    /**
     * 注册段落样式。
     *
     * @param style 段落样式
     */
    public void registerParagraphStyle(ParagraphStyle style) {
        paragraphStyles.put(style.getName(), style.copy());
    }

    /**
     * 注册表格样式。
     *
     * @param style 表格样式
     */
    public void registerTableStyle(TableStyle style) {
        tableStyles.put(style.getName(), style.copy());
    }

    /**
     * 注册图片样式。
     *
     * @param style 图片样式
     */
    public void registerImageStyle(ImageStyle style) {
        imageStyles.put(style.getName(), style.copy());
    }

    /**
     * 判断任意类型的样式是否存在。
     *
     * @param name 样式名称
     * @return 样式存在返回 {@code true}
     */
    public boolean contains(String name) {
        return paragraphStyles.containsKey(name)
                || tableStyles.containsKey(name)
                || imageStyles.containsKey(name);
    }

    /**
     * 获取段落样式副本。
     *
     * @param name 样式名称
     * @return 段落样式副本，不存在时返回 {@code null}
     */
    public ParagraphStyle getParagraphStyle(String name) {
        ParagraphStyle style = paragraphStyles.get(name);
        return style == null ? null : style.copy();
    }

    /**
     * 获取表格样式副本。
     *
     * @param name 样式名称
     * @return 表格样式副本，不存在时返回 {@code null}
     */
    public TableStyle getTableStyle(String name) {
        TableStyle style = tableStyles.get(name);
        return style == null ? null : style.copy();
    }

    /**
     * 获取图片样式副本。
     *
     * @param name 样式名称
     * @return 图片样式副本，不存在时返回 {@code null}
     */
    public ImageStyle getImageStyle(String name) {
        ImageStyle style = imageStyles.get(name);
        return style == null ? null : style.copy();
    }
}
