package cn.bugstack.office.docx.style;

import com.aspose.words.Document;
import com.aspose.words.Font;
import com.aspose.words.LineSpacingRule;
import com.aspose.words.ParagraphAlignment;
import com.aspose.words.ParagraphFormat;
import com.aspose.words.Style;
import com.aspose.words.StyleType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** The versioned document-format settings displayed under 形式标准配置. */
public final class FormFormatStandard {
    private static final JsonNode CATALOG = load();
    public static final Map<String, Integer> PAGE_NUMBER_STYLES = Map.of(
            "阿拉伯数字", com.aspose.words.NumberStyle.ARABIC,
            "大写罗马数字", com.aspose.words.NumberStyle.UPPERCASE_ROMAN,
            "小写罗马数字", com.aspose.words.NumberStyle.LOWERCASE_ROMAN);
    public static final Map<String, String> PARAGRAPH_STYLES = Map.ofEntries(
            Map.entry("tocTitle", "TOC Heading"), Map.entry("body", "Body Text"),
            Map.entry("figure", "Report Figure"), Map.entry("tableHeader", "Report Table Header"),
            Map.entry("tableBody", "Report Table Body"), Map.entry("tableCaption", "Table Caption"),
            Map.entry("figureCaption", "Caption"));

    private FormFormatStandard() {}

    private static JsonNode load() {
        try (InputStream in = FormFormatStandard.class.getResourceAsStream("/word-styles/1.0/form-format.json")) {
            return new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load document format rules", e);
        }
    }

    public static JsonNode catalog() { return CATALOG.deepCopy(); }

    public static JsonNode editorCatalog() {
        var catalog = (com.fasterxml.jackson.databind.node.ObjectNode) catalog();
        var spacing = catalog.putObject("inheritedSpacing");
        try (InputStream input = WordStyleTemplate.WORD_NATIVE.open()) {
            Document document = new Document(input);
            apply(document, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
            for (var entry : PARAGRAPH_STYLES.entrySet()) {
                describeSpacing(document.getStyles().get(entry.getValue()).getParagraphFormat(),
                        spacing.putObject(entry.getKey()));
            }
            // Word resolves cell paragraphs against the table style as well as the paragraph style.
            var builder = new com.aspose.words.DocumentBuilder(document);
            var table = builder.startTable();
            for (String role : java.util.List.of("tableHeader", "tableBody")) {
                builder.insertCell();
                builder.getParagraphFormat().setStyleName(PARAGRAPH_STYLES.get(role));
                builder.endRow();
            }
            builder.endTable();
            table.setStyleName("Table Grid");
            describeSpacing(table.getFirstRow().getFirstCell().getFirstParagraph().getParagraphFormat(), spacing.with("tableHeader"));
            describeSpacing(table.getLastRow().getFirstCell().getFirstParagraph().getParagraphFormat(), spacing.with("tableBody"));
            for (int i = 1; i <= 10; i++) {
                Style style = document.getStyles().get("Heading " + i);
                if (style == null) style = document.getStyles().get("Normal");
                describeSpacing(style.getParagraphFormat(), spacing.putObject("heading" + i));
            }
            describeSpacing(document.getStyles().get("TOC 1").getParagraphFormat(), spacing.putObject("tocEntry"));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read native Word paragraph spacing", e);
        }
        return catalog;
    }

    public static void describeSpacing(ParagraphFormat p, com.fasterxml.jackson.databind.node.ObjectNode out) {
        out.put("spaceBeforePt", p.getSpaceBefore()).put("spaceAfterPt", p.getSpaceAfter());
        var line = out.putObject("lineSpacing");
        if (p.getLineSpacingRule() == LineSpacingRule.MULTIPLE) {
            line.put("rule", "multiple").put("valueLines", Math.round(p.getLineSpacing() * 20) / 240D);
        } else {
            line.put("rule", p.getLineSpacingRule() == LineSpacingRule.EXACTLY ? "exact" : "atLeast")
                    .put("valuePt", p.getLineSpacing());
        }
    }

    public static JsonNode rules(String category) {
        return activeRules(CATALOG.path("categories").required(category).required("rules"));
    }

    public static JsonNode activeRules(JsonNode groups) {
        var values = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        groups.fields().forEachRemaining(group -> {
            values.set(group.getKey(), enabledFields(group.getValue()));
        });
        return values;
    }

    static JsonNode enabledFields(JsonNode fields) {
        var active = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        fields.fields().forEachRemaining(field -> {
            JsonNode rule = field.getValue();
            if (rule.required("enabled").asBoolean()) active.set(field.getKey(), rule.required("value").deepCopy());
        });
        return active;
    }

    public static String severity(String category, String role, String field) {
        return CATALOG.path("categories").required(category).path("rules").required(role)
                .required(field).required("severity").textValue();
    }

    public static Integer tocDepth(String category) {
        JsonNode rule = CATALOG.path("categories").required(category).at("/rules/toc/depth");
        return enabledDepth(rule);
    }

    public static Integer configuredTocDepth(JsonNode format) {
        JsonNode depth = format.at("/rules/toc/depth");
        if (!depth.isMissingNode()) return enabledDepth(depth);
        // 导入模板可能只有目录文字格式。设置了目录属性时，也需要生成目录域。
        for (String role : java.util.List.of("toc", "tocTitle", "tocEntry")) {
            if (!enabledFields(format.path("rules").path(role)).isEmpty()) return tocDepth("SRS");
        }
        for (JsonNode region : format.path("regions")) {
            String area = region.path("area").asText();
            if (("目录标题".equals(area) || "目录条目".equals(area))
                    && !enabledFields(region.path("fields")).isEmpty()) return tocDepth("SRS");
        }
        return null;
    }

    public static Integer enabledDepth(JsonNode rule) {
        if (!rule.path("enabled").asBoolean()) return null;
        JsonNode depth = rule.required("value");
        return depth.isInt() ? depth.intValue() : Integer.parseInt(depth.asText().replace("1-", "").replace("级", ""));
    }

    static void apply(Document document, String category) throws Exception {
        apply(document, rules(category));
    }

    public static void apply(Document document, JsonNode rules) throws Exception {
        for (Map.Entry<String, String> entry : PARAGRAPH_STYLES.entrySet()) {
            applyStyle(document, entry.getValue(), rules.path(entry.getKey()));
        }
        for (int i = 1; i <= 9; i++) {
            applyStyle(document, "Heading " + i, rules.path("heading" + i));
        }
        if (rules.has("heading10")) applyStyle(document, "Heading 10", rules.get("heading10"));
        applyTocEntryStyles(document, rules.path("tocEntry"));
    }

    static void applyImported(Document document, JsonNode rules, Map<String, String> selections,
                              boolean hasRegions) throws Exception {
        // A Word source can use Normal in the body, header and table cells. A role edit must
        // not change that shared style or styles elsewhere in the document that inherit it.
        Map<String, String> original = Map.copyOf(selections);
        for (Map.Entry<String, String> entry : original.entrySet()) {
            String role = entry.getKey();
            if ("table".equals(role)) continue;
            JsonNode fields = rules.path(role);
            String base = entry.getValue();
            boolean sharedRegion = hasRegions && java.util.Collections.frequency(original.values(), base) > 1;
            if (fields.isEmpty() && !sharedRegion) continue;
            String prefix = "Report format " + role;
            String name = prefix;
            for (int i = 2; document.getStyles().get(name) != null; i++) name = prefix + " " + i;
            Style style = document.getStyles().add(StyleType.PARAGRAPH, name);
            style.setBaseStyleName(base);
            applyFont(style.getFont(), fields);
            applyParagraph(style.getParagraphFormat(), fields);
            selections.put(role, name);
        }
        if (rules.has("heading10")) applyStyle(document, "Heading 10", rules.get("heading10"));
        applyTocEntryStyles(document, rules.path("tocEntry"));
    }

    static void applyTocEntryStyles(Document document, JsonNode fields) throws Exception {
        if (fields == null || fields.isEmpty()) return;
        for (int i = 1; i <= 9; i++) applyStyle(document, "TOC " + i, fields);
    }

    public static void applyToParagraph(com.aspose.words.Paragraph paragraph, JsonNode fields) throws Exception {
        if (fields == null || fields.isEmpty()) return;
        applyParagraph(paragraph.getParagraphFormat(), fields);
        applyFont(paragraph.getParagraphBreakFont(), fields);
        for (com.aspose.words.Run run : paragraph.getRuns()) applyFont(run.getFont(), fields);
    }

    private static void applyStyle(Document document, String name, JsonNode rules) throws Exception {
        Style style = document.getStyles().get(name);
        if (style == null) {
            style = document.getStyles().add(StyleType.PARAGRAPH, name);
            style.setBaseStyleName("Normal");
        }
        if ("TOC Heading".equals(name)) style.setBaseStyleName("Normal");
        applyFont(style.getFont(), rules);
        applyParagraph(style.getParagraphFormat(), rules);
    }

    static void applyFont(Font font, JsonNode rules) throws Exception {
        if (rules.has("sizePt")) font.setSize(rules.get("sizePt").doubleValue());
        if (rules.has("italic")) font.setItalic(rules.get("italic").booleanValue());
        if (rules.has("eastAsia")) font.setNameFarEast(rules.get("eastAsia").asText());
        if (rules.has("latin")) {
            font.setNameAscii(rules.get("latin").asText());
            font.setNameOther(rules.get("latin").asText());
        }
        if (rules.has("size")) {
            JsonNode size = rules.get("size");
            font.setSize(size.isNumber() ? size.asDouble() : CATALOG.at("/options/namedSizesPt").required(size.asText()).doubleValue());
        }
        if (rules.has("color")) font.setColor(Color.decode(rules.get("color").asText()));
        if (rules.has("bold")) font.setBold(rules.get("bold").asBoolean());
    }

    static void applyParagraph(ParagraphFormat p, JsonNode rules) throws Exception {
        if (rules.has("alignment")) p.setAlignment(alignment(rules.get("alignment").asText()));
        if (rules.has("spaceBeforePt")) p.setSpaceBefore(rules.get("spaceBeforePt").asDouble());
        if (rules.has("spaceAfterPt")) p.setSpaceAfter(rules.get("spaceAfterPt").asDouble());
        if (rules.has("indentChars")) p.setCharacterUnitLeftIndent(rules.get("indentChars").asDouble());
        JsonNode indent = rules.path("indent");
        if (indent.has("chars") || "无".equals(indent.path("mode").asText())) {
            double chars = indent.path("chars").asDouble();
            boolean hanging = "悬挂缩进".equals(indent.path("mode").asText());
            p.setFirstLineIndent(0);
            p.setLeftIndent(0);
            p.setCharacterUnitLeftIndent(hanging ? chars : 0);
            p.setCharacterUnitFirstLineIndent(hanging ? -chars : chars);
        }
        JsonNode line = rules.path("lineSpacing");
        if (!line.isMissingNode()) {
            String mode = line.path("mode").asText();
            if ("固定值".equals(mode) || "最小值".equals(mode)) {
                p.setLineSpacingRule("固定值".equals(mode) ? LineSpacingRule.EXACTLY : LineSpacingRule.AT_LEAST);
                p.setLineSpacing(line.required("valuePt").asDouble());
            } else {
                p.setLineSpacingRule(LineSpacingRule.MULTIPLE);
                p.setLineSpacing(12 * line.path("multiple").asDouble("1.5倍行距".equals(mode) ? 1.5 : 1));
            }
        }
    }

    public static int alignment(String name) {
        switch (name) {
            case "居中": case "居中对齐": return ParagraphAlignment.CENTER;
            case "两端对齐": return ParagraphAlignment.JUSTIFY;
            case "左对齐": return ParagraphAlignment.LEFT;
            case "右对齐": return ParagraphAlignment.RIGHT;
            default: throw new IllegalArgumentException("Unknown paragraph alignment " + name);
        }
    }
}
