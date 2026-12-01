package cn.bugstack.office.docx.style;

import java.io.InputStream;
import java.util.Map;
import java.util.HashMap;
import com.aspose.words.Document;
import com.aspose.words.Style;
import com.aspose.words.StyleType;

/** Versioned, blank Word documents containing the selectable style definitions and themes. */
public enum WordStyleTemplate implements StyleProfile {
    WORD_NATIVE("word.docx"),
    ASSESSMENT_WORD("word.docx", "SRS"),
    SRS("word.docx", "SRS"), SDD("word.docx", "SDD"), STD("word.docx", "STD"), STR("word.docx", "STR"), SUM("word.docx", "SUM"), SDSR("word.docx", "SDSR");

    private final String resource;

    private final String category;
    private byte[] formattedTemplate;

    WordStyleTemplate(String file) { this(file, null); }

    WordStyleTemplate(String file, String category) {
        this.category = category;
        resource = "/word-styles/1.0/" + file;
    }

    public String category() { return category; }

    public synchronized InputStream open() {
        if (category == null) return openBase();
        if (formattedTemplate == null) {
            try (InputStream base = openBase()) {
                cn.bugstack.office.docx.render.AsposeWordsLicenseLoader.applyConfiguredLicense();
                Document document = new Document(base);
                FormFormatStandard.apply(document, category);
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                document.save(bytes, com.aspose.words.SaveFormat.DOCX);
                formattedTemplate = bytes.toByteArray();
            } catch (Exception e) {
                throw new IllegalStateException("Cannot build Word template for " + category, e);
            }
        }
        return new java.io.ByteArrayInputStream(formattedTemplate);
    }

    private InputStream openBase() {
        return java.util.Objects.requireNonNull(WordStyleTemplate.class.getResourceAsStream(resource), resource);
    }

    private Map<String, Integer> styleTypes;

    /** Resolve the exact names offered by the packaged template once for all requests. */
    private synchronized Map<String, Integer> styleTypes() {
        if (styleTypes == null) {
            Map<String, Integer> types = new HashMap<>();
            try (InputStream input = open()) {
                for (Style style : new Document(input).getStyles()) {
                    types.put(style.getName(), style.getType());
                }
            } catch (Exception e) {
                throw new IllegalStateException("cannot read Word template " + resource, e);
            }
            styleTypes = Map.copyOf(types);
        }
        return styleTypes;
    }

    public enum Kind {
        PARAGRAPH(StyleType.PARAGRAPH), CHARACTER(StyleType.CHARACTER), TABLE(StyleType.TABLE);

        final int type;
        Kind(int type) { this.type = type; }
    }

    public boolean hasStyle(String name, Kind kind) {
        int type = kind.type;
        return name != null && Integer.valueOf(type).equals(styleTypes().get(name));
    }

    public java.util.List<String> names(Kind kind) {
        int type = kind.type;
        return styleTypes().entrySet().stream().filter(entry -> entry.getValue() == type)
                .map(Map.Entry::getKey).sorted().collect(java.util.stream.Collectors.toList());
    }

    public StyleProfile withStyles(Map<String, String> selections) {
        Map<String, String> snapshot = Map.copyOf(selections);
        return () -> new StyleRegistry(this, snapshot);
    }

    @Override
    public StyleRegistry createRegistry() {
        return new StyleRegistry(this, Map.of());
    }
}
