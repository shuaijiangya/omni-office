package cn.bugstack.office.docx.style;

import com.aspose.words.Document;
import com.aspose.words.HeaderFooter;
import com.aspose.words.NodeType;
import com.aspose.words.Paragraph;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.Map;

/** Apply area defaults first, then exact paragraph names within the same area. */
public final class WordRegionFormatting {
    private WordRegionFormatting() {}

    public static void apply(Document document, StyleRegistry styles, JsonNode regions) throws Exception {
        if (regions.isEmpty()) return;
        Map<String, String> areas = new HashMap<>();
        areas.put(styles.selectedStyle("body", "Body Text"), "正文");
        areas.put(styles.selectedStyle("title", "Title"), "封面");
        areas.put(styles.selectedStyle("subtitle", "Subtitle"), "封面");
        areas.put(styles.selectedStyle("tocTitle", "TOC Heading"), "目录标题");
        areas.put(styles.selectedStyle("tableHeader", "Report Table Header"), "表头文字");
        areas.put(styles.selectedStyle("tableBody", "Report Table Body"), "表格内文字");
        areas.put(styles.selectedStyle("tableCaption", "Table Caption"), "表注");
        areas.put(styles.selectedStyle("figureCaption", "Caption"), "图注");
        for (int i = 1; i <= 10; i++) {
            areas.put(styles.selectedStyle("heading" + i, "Heading " + i), "各级标题");
            if (i <= 9) areas.put("TOC " + i, "目录条目");
        }
        Map<String, JsonNode> defaults = new HashMap<>();
        Map<String, Map<String, JsonNode>> named = new HashMap<>();
        for (JsonNode region : regions) {
            String area = region.required("area").asText();
            JsonNode fields = FormFormatStandard.enabledFields(region.required("fields"));
            if ("整个区域".equals(region.required("scope").asText())) defaults.put(area, fields);
            else named.computeIfAbsent(area, key -> new HashMap<>()).put(region.required("name").asText(), fields);
        }
        FormFormatStandard.applyTocEntryStyles(document, defaults.get("目录条目"));
        for (Object node : document.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph paragraph = (Paragraph) node;
            HeaderFooter header = (HeaderFooter) paragraph.getAncestor(NodeType.HEADER_FOOTER);
            String area = header == null ? areas.get(paragraph.getParagraphFormat().getStyleName())
                    : (header.isHeader() ? "页眉" : "页脚");
            if (area == null) continue;
            FormFormatStandard.applyToParagraph(paragraph, defaults.get(area));
            Map<String, JsonNode> byName = named.get(area);
            if (byName != null) {
                JsonNode rule = byName.get(paragraph.toString(com.aspose.words.SaveFormat.TEXT).strip());
                if (rule == null && paragraph.getListFormat().isListItem()) {
                    // 文本导出会加上自动编号，用户也可以直接用标题文字指定局部规则。
                    rule = byName.get(paragraph.getText().strip());
                }
                FormFormatStandard.applyToParagraph(paragraph, rule);
            }
        }
    }

}
