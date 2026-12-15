package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

/**
 * Shares the recognition index's style cascade. Only uniform properties describe a whole selection.
 */
final class WordEditStyles {
    private static final String MAIN = "word/document.xml";
    private final WordRecognitionFormats nativeStyles;
    private final Map<String, List<String>> refs = new HashMap<>();
    private final Map<String, ObjectNode> cache = new HashMap<>();
    private final ObjectNode source, draft;

    WordEditStyles(ObjectNode source, ObjectNode draft) {
        this.source = source;
        this.draft = draft;
        nativeStyles = new WordRecognitionFormats(source);
        source.at("/format/bindings")
                .forEach(
                        b -> {
                            String a = b.path("anchor").asText(), ref = b.path("styleRef").asText();
                            var list = refs.computeIfAbsent(a, k -> new ArrayList<>());
                            if (!ref.isBlank()
                                    && (list.isEmpty() || !list.get(list.size() - 1).equals(ref)))
                                list.add(ref);
                        });
    }

    ObjectNode paragraph(String anchor) {
        return cache.computeIfAbsent(anchor, this::resolve).deepCopy();
    }

    ObjectNode originalOverrides(String anchor) {
        var out = WordEditDocument.JSON.objectNode();
        JsonNode s = source.at("/paragraphStyles/byAnchor").get(anchor),
                d = draft.at("/paragraphStyles/byAnchor").get(anchor);
        if (s != null && s.isObject()) out.setAll((ObjectNode) s);
        if (d != null && d.isObject()) out.setAll((ObjectNode) d);
        return out;
    }

    private ObjectNode resolve(String anchor) {
        ObjectNode style = WordEditDocument.JSON.objectNode();
        List<String> positions = refs.getOrDefault(anchor, List.of());
        boolean first = true;
        String paragraph = "";
        for (String ref : positions) {
            var current = WordEditDocument.JSON.objectNode();
            JsonNode nativeStyle = nativeStyles.effective(MAIN, ref);
            for (String[] field :
                    new String[][] {
                        {"font_east_asia", "eastAsia"},
                        {"font_latin", "latin"},
                        {"size_pt", "sizePt"},
                        {"color", "color"}
                    })
                if (nativeStyle.hasNonNull(field[0]))
                    current.set(field[1], nativeStyle.get(field[0]));
            for (String key : List.of("bold", "italic"))
                if (nativeStyle.hasNonNull(key))
                    current.put(key, nativeStyle.get(key).asInt() != 0);
            if (first) style.setAll(current);
            else intersect(style, current);
            first = false;
            int cut = ref.lastIndexOf('/');
            paragraph =
                    (cut >= 0 && ref.substring(cut + 1).startsWith("r"))
                            ? ref.substring(0, cut)
                            : ref;
        }
        if (!paragraph.isEmpty()) {
            JsonNode props = nativeStyles.effective(MAIN, paragraph);
            for (String[] field :
                    new String[][] {
                        {"alignment", "alignment"},
                        {"before_pt", "spaceBeforePt"},
                        {"after_pt", "spaceAfterPt"}
                    }) if (props.hasNonNull(field[0])) style.set(field[1], props.get(field[0]));
        }
        style.setAll(originalOverrides(anchor));
        return style;
    }

    static void intersect(ObjectNode common, ObjectNode sample) {
        var keys = new ArrayList<String>();
        common.fieldNames().forEachRemaining(keys::add);
        boolean same = common.equals(sample);
        for (String key : keys)
            if (!"mixed".equals(key) && !common.get(key).equals(sample.get(key)))
                common.remove(key);
        if (!same) common.put("mixed", true);
    }
}
