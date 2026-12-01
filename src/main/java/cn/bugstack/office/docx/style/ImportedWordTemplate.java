package cn.bugstack.office.docx.style;

import com.aspose.words.Document;
import com.aspose.words.Style;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** A request-scoped snapshot of a blank style artifact resolved by the owning principal. */
public final class ImportedWordTemplate {
    private final byte[] document;
    private final Map<String, Integer> types = new HashMap<>();

    public ImportedWordTemplate(byte[] document) {
        this.document = document.clone();
        try (InputStream stream = open()) {
            for (Style style : new Document(stream).getStyles()) {
                types.put(style.getName(), style.getType());
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot load imported Word template", e);
        }
    }

    public InputStream open() { return new ByteArrayInputStream(document); }

    public boolean hasStyle(String name, WordStyleTemplate.Kind kind) {
        return Integer.valueOf(kind.type).equals(types.get(name));
    }
}
