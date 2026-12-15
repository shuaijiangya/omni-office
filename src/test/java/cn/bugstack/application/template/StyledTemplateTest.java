package cn.bugstack.application.template;

import cn.bugstack.application.document.DefaultDynamicDocumentExporter;
import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.protocol.template.DocumentTemplateSpec;
import cn.bugstack.protocol.template.DocumentTemplateSpecJsonCodec;
import com.aspose.words.Document;
import com.aspose.words.StyleIdentifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;

class StyledTemplateTest {
    private final ObjectMapper json = new ObjectMapper();
    private final TemplateDocumentAssembler assembler = new TemplateDocumentAssembler();

    private DocumentTemplateSpec content() throws Exception {
        try (var input = getClass().getResourceAsStream("/document-template/1.0/example-assessment-template.json")) {
            var spec = new DocumentTemplateSpecJsonCodec().read(input);
            var body = (ObjectNode) spec.getDocumentTemplate();
            body.putObject("layout");
            body.putArray("sections").addObject().put("title", "复核范围")
                    .putArray("blocks").addObject().put("type", "paragraph").put("text", "{{summary}}");
            return spec;
        }
    }

    private ObjectNode facts() throws Exception {
        try (var input = getClass().getResourceAsStream("/document-template/1.0/example-assessment-data.json")) {
            return (ObjectNode) json.readTree(input);
        }
    }

    private ObjectNode format(String color) {
        var style = json.createObjectNode();
        style.putObject("rules").putObject("heading1").putObject("color")
                .put("enabled", true).put("value", color).put("severity", "警告");
        return style;
    }

    @Test
    void twoStyleSnapshotsChangeWordHeadingsWithoutChangingTheContentTemplate() throws Exception {
        var template = content();
        var data = facts();
        for (String color : new String[]{"#195481", "#8A3542"}) {
            var style = format(color);
            var spec = assembler.assembleStyled(template, data, style);
            style.removeAll();
            byte[] docx = new DefaultDynamicDocumentExporter().exportToBytes(spec, ReportOutputFormat.DOCX);
            var word = new Document(new ByteArrayInputStream(docx));
            assertEquals(Color.decode(color), word.getStyles().getByStyleIdentifier(StyleIdentifier.HEADING_1)
                    .getFont().getColor());
            assertTrue(word.getText().contains("复核范围"));
            assertTrue(word.getText().contains(data.get("summary").asText()));
            assertTrue(template.getDocumentTemplate().get("layout").isEmpty());
        }
    }

    @Test
    void missingDisabledOrConflictingStylesAndInvalidFactsFailClosed() throws Exception {
        var template = content();
        var data = facts();
        var disabled = format("#195481");
        ((ObjectNode) disabled.at("/rules/heading1/color")).put("enabled", false);
        assertThrows(IllegalArgumentException.class, () -> assembler.assembleStyled(template, data, null));
        assertThrows(IllegalArgumentException.class, () -> assembler.assembleStyled(template, data, disabled));
        assertThrows(IllegalArgumentException.class, () -> assembler.assembleStyled(template, data, format("bad")));
        var style = format("#195481");
        assertThrows(DocumentTemplateValidationException.class,
                () -> assembler.assembleStyled(template, json.createObjectNode(), style));
        ((ObjectNode) template.getDocumentTemplate().get("layout")).put("styleProfile", "SRS");
        assertThrows(IllegalArgumentException.class, () -> assembler.assembleStyled(template, data, style));
        ((ObjectNode) template.getDocumentTemplate()).putObject("layout");
        ((ObjectNode) template.getDocumentTemplate().at("/sections/0/blocks/0")).put("fontColor", "#000000");
        assertThrows(IllegalArgumentException.class, () -> assembler.assembleStyled(template, data, style));
    }
}
