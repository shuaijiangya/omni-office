package cn.bugstack.office.docx.style;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.Set;

/** Validates the editable format shared by the template library and document requests. */
public final class WordFormatConfig {
    private static final JsonNode CATALOG = FormFormatStandard.catalog();
    private static final JsonNode OPTIONS = CATALOG.get("options");
    private static final JsonNode REGIONS = CATALOG.get("supplementalRegions");

    private WordFormatConfig() {}

    public static void validate(JsonNode format) {
        require(format != null && format.isObject(), "formFormat");
        only(format, Set.of("rules", "regions"));
        JsonNode groups = format.path("rules");
        require(groups.isObject(), "rules");
        groups.fields().forEachRemaining(group -> {
            String role = group.getKey();
            JsonNode fields = CATALOG.path("fields").path(role.matches("heading([1-9]|10)") ? "heading1" : role);
            require(fields.isObject(), role);
            validateFields(group.getValue(), fields, role, false);
        });
        JsonNode regions = format.path("regions");
        if (regions.isMissingNode()) return;
        require(regions.isArray(), "regions");
        Set<String> identities = new HashSet<>();
        Set<String> allowed = new HashSet<>();
        REGIONS.path("fields").forEach(key -> allowed.add(key.asText()));
        for (JsonNode region : regions) {
            only(region, Set.of("area", "scope", "name", "fields"));
            String area = region.path("area").asText();
            String scope = region.path("scope").asText();
            String name = region.path("name").asText("");
            require(contains(REGIONS.get("areas"), area) && contains(REGIONS.get("scope"), scope), "region area/scope");
            require("具名局部规则".equals(scope) ? region.path("name").isTextual() && !name.isBlank() : name.isEmpty(), "region name");
            require(identities.add(area + "/" + scope + "/" + name), "duplicate region " + area + " " + name);
            JsonNode fields = region.path("fields");
            only(fields, allowed);
            fields.fields().forEachRemaining(e -> rule(area, e.getKey(), e.getValue(), true));
        }
    }

    private static void validateFields(JsonNode group, JsonNode fields, String role, boolean region) {
        require(group.isObject(), role);
        group.fields().forEachRemaining(e -> {
            require(fields.has(e.getKey()), role + "." + e.getKey());
            rule(role, e.getKey(), e.getValue(), region);
        });
    }

    private static void rule(String role, String key, JsonNode item, boolean region) {
        String path = role + "." + key;
        only(item, Set.of("enabled", "severity", "value"));
        require(item.path("enabled").isBoolean() && contains(OPTIONS.get("severity"), item.path("severity").asText()), path);
        JsonNode v = item.path("value");
        String s = v.asText();
        switch (key) {
            case "eastAsia": case "latin":
                // Existing templates also contain font names with different casing.
                require(v.isTextual() && !s.isBlank(), path); break;
            case "size":
                require(OPTIONS.get("namedSizesPt").has(s) || positive(v), path); break;
            case "sizePt": require(positive(v), path); break;
            case "bold": case "italic": require(v.isBoolean(), path); break;
            case "color": require(s.matches("#[0-9a-fA-F]{6}"), path); break;
            case "alignment": case "pageNumberAlignment": FormFormatStandard.alignment(s); break;
            case "depth":
                int max = "toc".equals(role) ? 3 : 10;
                String amount = s.replaceFirst("^1-", "").replaceFirst("级$", "");
                require(amount.matches("[1-9]|10") && Integer.parseInt(amount) <= max, path); break;
            case "pageNumberFormat": require(contains(OPTIONS.get("tocPageNumberFormat"), s), path); break;
            case "indent":
                only(v, Set.of("mode", "chars"));
                require(contains(OPTIONS.get("indentMode"), v.path("mode").asText()), path);
                if (!"无".equals(v.path("mode").asText()) || v.has("chars")) require(nonnegative(v.path("chars")), path);
                break;
            case "lineSpacing":
                only(v, Set.of("mode", "multiple", "valuePt"));
                String mode = v.path("mode").asText("");
                if (mode.isEmpty()) { require(positive(v.path("multiple")), path); break; }
                require("最小值".equals(mode) || contains(region ? REGIONS.get("lineSpacingModes") : OPTIONS.get("lineSpacingMode"), mode), path);
                if ("多倍行距".equals(mode)) require(positive(v.path("multiple")), path);
                if ("固定值".equals(mode) || "最小值".equals(mode)) require(positive(v.path("valuePt")), path);
                break;
            default: require(nonnegative(v), path);
        }
    }

    private static boolean contains(JsonNode choices, String value) {
        for (JsonNode choice : choices) if (choice.asText().equals(value)) return true;
        return false;
    }

    private static boolean nonnegative(JsonNode v) {
        return v.isNumber() && Double.isFinite(v.doubleValue()) && v.doubleValue() >= 0;
    }

    private static boolean positive(JsonNode v) { return nonnegative(v) && v.doubleValue() > 0; }

    private static void only(JsonNode node, Set<String> names) {
        require(node.isObject(), "expected an object");
        node.fieldNames().forEachRemaining(k -> require(names.contains(k), k));
    }

    private static void require(boolean valid, String field) {
        if (!valid) throw new IllegalArgumentException("Invalid Word format field: " + field);
    }
}
