package cn.bugstack.protocol.document;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * DocumentSpec 中与输出格式无关的版式配置。
 */
public final class DocumentLayoutSpec {

    private DocumentStyleProfile styleProfile = DocumentStyleProfile.DEFAULT;
    public static final Set<String> WORD_STYLE_ROLES = Set.of("title", "subtitle", "body", "table",
            "figure", "tableHeader", "tableBody", "figureCaption", "tableCaption", "tocTitle", "header", "footer",
            "heading1", "heading2", "heading3", "heading4", "heading5", "heading6", "heading7", "heading8", "heading9");

    private Map<String, String> wordStyles = Collections.emptyMap();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> getWordStyles() { return wordStyles; }
    public void setWordStyles(Map<String, String> values) {
        wordStyles = values == null ? Collections.emptyMap() : new LinkedHashMap<>(values);
    }

    private com.fasterxml.jackson.databind.JsonNode formFormat;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public com.fasterxml.jackson.databind.JsonNode getFormFormat() { return formFormat; }
    public void setFormFormat(com.fasterxml.jackson.databind.JsonNode format) {
        if (format != null) cn.bugstack.office.docx.style.WordFormatConfig.validate(format);
        formFormat = format == null ? null : format.deepCopy();
    }

    private String styleTemplateBaseId;
    public String getStyleTemplateBaseId() { return styleTemplateBaseId; }
    public void setStyleTemplateBaseId(String id) { styleTemplateBaseId = id; }

    private String styleTemplateArtifactId;
    @JsonIgnore
    private cn.bugstack.office.docx.style.ImportedWordTemplate resolvedStyleTemplate;

    public String getStyleTemplateArtifactId() { return styleTemplateArtifactId; }
    public void setStyleTemplateArtifactId(String id) { styleTemplateArtifactId = id; }
    @JsonIgnore
    public cn.bugstack.office.docx.style.ImportedWordTemplate getResolvedStyleTemplate() { return resolvedStyleTemplate; }
    @JsonIgnore
    public void setResolvedStyleTemplate(cn.bugstack.office.docx.style.ImportedWordTemplate template) {
        resolvedStyleTemplate = template;
    }

    private boolean headingNumberingEnabled = true;
    private boolean bodyTitleEnabled;
    @JsonProperty("tableOfContentsDepth")
    private Integer tableOfContentsDepth;
    private String headerText;
    private String footerText;
    private boolean pageNumberFooterEnabled = true;
    private int bodyPageNumberStart = 1;
    private String tableCaptionPosition;
    private Boolean captionChapterNumbering;

    public Boolean getCaptionChapterNumbering() { return captionChapterNumbering; }

    public void setCaptionChapterNumbering(Boolean value) { captionChapterNumbering = value; }

    public String getTableCaptionPosition() { return tableCaptionPosition; }

    public void setTableCaptionPosition(String position) { this.tableCaptionPosition = position; }
    private String paperSize = "A4";
    private String orientation = "PORTRAIT";
    @JsonProperty("topMarginPoints")
    private Double topMarginPoints;
    @JsonProperty("rightMarginPoints")
    private Double rightMarginPoints;
    @JsonProperty("bottomMarginPoints")
    private Double bottomMarginPoints;
    @JsonProperty("leftMarginPoints")
    private Double leftMarginPoints;

    public DocumentStyleProfile getStyleProfile() {
        return styleProfile;
    }

    public void setStyleProfile(DocumentStyleProfile styleProfile) {
        this.styleProfile = styleProfile;
    }

    public boolean isHeadingNumberingEnabled() {
        return headingNumberingEnabled;
    }

    public void setHeadingNumberingEnabled(boolean headingNumberingEnabled) {
        this.headingNumberingEnabled = headingNumberingEnabled;
    }

    public boolean isBodyTitleEnabled() {
        return bodyTitleEnabled;
    }

    /**
     * 设置无目录文档是否在正文前重复输出报告标题。
     *
     * <p>配置目录层级后该选项不生效，目录后直接衔接调用方定义的模块正文。</p>
     *
     * @param bodyTitleEnabled 是否输出正文标题
     */
    public void setBodyTitleEnabled(boolean bodyTitleEnabled) {
        this.bodyTitleEnabled = bodyTitleEnabled;
    }

    @JsonIgnore
    public Integer getTableOfContentsDepth() {
        if (tableOfContentsDepth == null && formFormat != null)
            return cn.bugstack.office.docx.style.FormFormatStandard.configuredTocDepth(formFormat);
        if (tableOfContentsDepth == null && styleProfile != null && styleProfile.usesWordTemplate()) {
            String category = cn.bugstack.office.docx.style.WordStyleTemplate.valueOf(styleProfile.name()).category();
            if (category != null) return cn.bugstack.office.docx.style.FormFormatStandard.tocDepth(category);
        }
        return tableOfContentsDepth;
    }

    public void setTableOfContentsDepth(Integer tableOfContentsDepth) {
        this.tableOfContentsDepth = tableOfContentsDepth;
    }

    public String getHeaderText() {
        return headerText;
    }

    public void setHeaderText(String headerText) {
        this.headerText = headerText;
    }

    public String getFooterText() {
        return footerText;
    }

    public void setFooterText(String footerText) {
        this.footerText = footerText;
    }

    public boolean isPageNumberFooterEnabled() {
        return pageNumberFooterEnabled;
    }

    public void setPageNumberFooterEnabled(boolean pageNumberFooterEnabled) {
        this.pageNumberFooterEnabled = pageNumberFooterEnabled;
    }

    public int getBodyPageNumberStart() {
        return bodyPageNumberStart;
    }

    public void setBodyPageNumberStart(int bodyPageNumberStart) {
        this.bodyPageNumberStart = bodyPageNumberStart;
    }

    public String getPaperSize() { return paperSize; }
    public void setPaperSize(String paperSize) { this.paperSize = paperSize; }
    public String getOrientation() { return orientation; }
    public void setOrientation(String orientation) { this.orientation = orientation; }
    @JsonIgnore
    public double getTopMarginPoints() { return topMarginPoints == null ? 72D : topMarginPoints; }
    public void setTopMarginPoints(double value) { this.topMarginPoints = value; }
    @JsonIgnore
    public double getRightMarginPoints() { return rightMarginPoints == null ? 72D : rightMarginPoints; }
    public void setRightMarginPoints(double value) { this.rightMarginPoints = value; }
    @JsonIgnore
    public double getBottomMarginPoints() { return bottomMarginPoints == null ? 72D : bottomMarginPoints; }
    public void setBottomMarginPoints(double value) { this.bottomMarginPoints = value; }
    @JsonIgnore
    public double getLeftMarginPoints() { return leftMarginPoints == null ? 72D : leftMarginPoints; }
    public void setLeftMarginPoints(double value) { this.leftMarginPoints = value; }
}
