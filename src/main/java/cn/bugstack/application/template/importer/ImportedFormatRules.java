package cn.bugstack.application.template.importer;

import cn.bugstack.office.docx.style.FormFormatStandard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Map;

/** The portion of native Word formatting that the form editor can represent exactly. */
public final class ImportedFormatRules {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final JsonNode CATALOG = FormFormatStandard.catalog();
    private static final Map<String, String> ALIGNMENT = Map.of(
            "left", "左对齐", "right", "右对齐", "center", "居中对齐", "justify", "两端对齐");

    private ImportedFormatRules() {}

    /** Adjust the editable view of older imports without changing their Word base or user overrides. */
    public static ObjectNode editable(JsonNode stored, JsonNode definitions) {
        ObjectNode rules = stored.deepCopy();
        ObjectNode baseline = from(definitions);
        rules.forEach(group -> {
            JsonNode spacing = group.at("/lineSpacing/value");
            if (spacing.path("multiple").isNumber()) {
                double value = spacing.get("multiple").asDouble();
                double ticks = Math.round(value * 240) / 240D;
                if (Math.abs(ticks - value) < 1e-12) ((ObjectNode) spacing).put("multiple", ticks);
            }
        });
        for (int i = 1; i <= 10; i++) {
            String role = "heading" + i;
            JsonNode source = definitions.path(role);
            if (source.path("totalSamples").asInt(-1) == 0 && rules.has(role)
                    && sameValue(rules.get(role), baseline.path(role))) rules.remove(role);
        }
        return rules;
    }

    public static ObjectNode from(JsonNode definitions) {
        ObjectNode rules = JSON.objectNode();
        definitions.fields().forEachRemaining(entry -> {
            String role = entry.getKey();
            JsonNode definition = entry.getValue();
            if ("assessmentDefault".equals(definition.path("origin").asText())) return;
            JsonNode fields = CATALOG.path("fields").path(role.matches("heading([1-9]|10)") ? "heading1" : role);
            ObjectNode values = JSON.objectNode();
            fields.fieldNames().forEachRemaining(field -> {
                JsonNode value = value(field, definition.path("font"), definition.path("paragraph"));
                if (value != null && !value.isNull() && !value.isMissingNode()) {
                    values.putObject(field).put("enabled", true).put("severity", "提示").set("value", value);
                }
            });
            if (!values.isEmpty()) rules.set(role, values);
        });
        return rules;
    }

    public static ArrayNode regions(JsonNode definitions) {
        ArrayNode regions = JSON.arrayNode();
        for (String role : java.util.List.of("header", "footer")) {
            JsonNode definition = definitions.path(role);
            if (definition.path("sampleCount").asInt() == 0) continue;
            ObjectNode fields = regions.addObject().put("area", role.equals("header") ? "页眉" : "页脚")
                    .put("scope", "整个区域").putObject("fields");
            for (JsonNode property : CATALOG.at("/supplementalRegions/fields")) {
                String key = property.asText();
                JsonNode v = value(key, definition.path("font"), definition.path("paragraph"));
                if (v == null || v.isNull() || v.isMissingNode()) continue;
                if (key.equals("lineSpacing") && definition.at("/paragraph/lineSpacing/valueLines").isNumber())
                    v = JSON.objectNode().put("mode", "多倍行距").set("multiple", definition.at("/paragraph/lineSpacing/valueLines"));
                fields.putObject(key).put("enabled", true).put("severity", "提示").set("value", v);
            }
        }
        return regions;
    }

    private static JsonNode value(String key, JsonNode font, JsonNode paragraph) {
        switch (key) {
            case "eastAsia": case "latin":
                return font.path(key).asText("").isBlank() ? null : font.get(key);
            case "color": case "bold": case "italic": return font.get(key);
            case "sizePt": return font.path(key).asDouble() > 0 ? font.get(key) : null;
            case "size":
                JsonNode size = font.path("sizePt");
                if (size.asDouble() <= 0) return null;
                var names = CATALOG.at("/options/namedSizesPt").fields();
                while (names.hasNext()) {
                    var named = names.next();
                    if (named.getValue().asDouble() == size.asDouble()) return JSON.textNode(named.getKey());
                }
                return size;
            case "alignment": return JSON.textNode(ALIGNMENT.get(paragraph.path(key).asText()));
            case "spaceBeforePt": case "spaceAfterPt":
                return paragraph.path(key).asDouble(-1) >= 0 ? paragraph.get(key) : null;
            case "indentChars":
                return paragraph.path("leftIndentPt").asDouble() == 0 && paragraph.path("leftIndentChars").asDouble() >= 0
                        ? paragraph.get("leftIndentChars") : null;
            case "indent":
                // Point indents and mixed left/first-line indents stay in the native template.
                if (paragraph.path("leftIndentPt").asDouble() != 0 || paragraph.path("firstLineIndentPt").asDouble() != 0) return null;
                double first = paragraph.path("firstLineIndentChars").asDouble();
                double left = paragraph.path("leftIndentChars").asDouble();
                if (left == 0 && first == 0) return JSON.objectNode().put("mode", "无");
                if (left == 0 && first > 0) return JSON.objectNode().put("mode", "首行缩进").put("chars", first);
                if (first < 0 && left == -first) return JSON.objectNode().put("mode", "悬挂缩进").put("chars", left);
                return null;
            case "lineSpacing":
                JsonNode spacing = paragraph.path(key);
                double lines = Math.round(spacing.path("valueLines").asDouble() * 240) / 240D;
                if (lines == 1 || lines == 1.5) return JSON.objectNode().put("mode", lines == 1 ? "单倍行距" : "1.5倍行距");
                if (lines > 0) return JSON.objectNode().put("mode", "多倍行距").put("multiple", lines);
                if (spacing.path("valuePt").asDouble() > 0) {
                    String mode = "exact".equals(spacing.path("rule").asText()) ? "固定值" : "最小值";
                    return JSON.objectNode().put("mode", mode).set("valuePt", spacing.get("valuePt"));
                }
                return null;
            default: return null;
        }
    }

    /** Keep the Word definition (including theme bindings) until the user actually overrides a value. */
    public static ObjectNode overrides(JsonNode rules, JsonNode original) {
        ObjectNode result = JSON.objectNode();
        rules.fields().forEachRemaining(group -> {
            if ("toc".equals(group.getKey())) {
                result.set("toc", group.getValue());
                return;
            }
            ObjectNode fields = JSON.objectNode();
            group.getValue().fields().forEachRemaining(entry -> {
                JsonNode field = entry.getValue();
                JsonNode baseline = original.path(group.getKey()).path(entry.getKey()).path("value");
                if (field.path("enabled").asBoolean() && !sameValue(field.path("value"), baseline)) fields.set(entry.getKey(), field);
            });
            if (!fields.isEmpty() || "heading10".equals(group.getKey())) result.set(group.getKey(), fields);
        });
        return result;
    }

    private static boolean sameValue(JsonNode value, JsonNode baseline) {
        // Browser JSON serializes 27.0 as 27, including numbers inside compound fields.
        return value.equals((a, b) -> a.isNumber() && b.isNumber()
                ? a.decimalValue().compareTo(b.decimalValue()) : (a.equals(b) ? 0 : 1), baseline);
    }
}
