package cn.bugstack.application.word;

import cn.bugstack.application.template.importer.NativeTemplateDraft;
import cn.bugstack.application.template.importer.WordContentReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WordExportServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsMissingOrReplacedInputsBeforeRendering() throws Exception {
        var empty = JSON.createArrayNode();
        assertThrows(IllegalArgumentException.class, () -> WordContentReader.read(null, null));
        assertThrows(IllegalArgumentException.class, () -> WordContentReader.renderPreview(null, null));
        assertThrows(IllegalArgumentException.class, () -> WordExportService.export(null));
        assertThrows(IllegalArgumentException.class, () -> NativeTemplateDraft.verifyOutput(null, empty));
        assertThrows(IllegalArgumentException.class, () -> NativeTemplateDraft.render(null, empty, empty));
        assertThrows(IllegalArgumentException.class, () -> new WordStyleSnapshot("s", null, "x"));
        var rules = rules();
        assertThrows(IllegalArgumentException.class, () -> new WordStyleSnapshot("s", rules, "changed"));
        var style = new WordStyleSnapshot("s", rules, WordStyleSnapshot.digest(rules));
        var blocks = JSON.readTree("[{\"id\":\"s0-b0\",\"type\":\"heading\",\"text\":\"示例\",\"level\":1}]");
        assertThrows(IllegalArgumentException.class, () ->
                new WordExportRequest(new byte[]{1}, "changed", blocks, blocks, style, false));
        assertThrows(IllegalArgumentException.class, () ->
                new WordExportRequest(new byte[]{1}, WordExportService.sha256(new byte[]{1}), blocks, blocks, null, false));
        assertThrows(IllegalArgumentException.class, () -> NativeTemplateDraft.validate(blocks, JSON.readTree("[null]")));
    }

    @Test
    void templateAndResultAreIndependentOfMutableCallerObjects() throws Exception {
        var source = Path.of("src/test/resources/word-content/login-requirements.docx");
        byte[] bytes = Files.readAllBytes(source);
        var record = JSON.createObjectNode();
        WordContentReader.read(source, record);
        var original = NativeTemplateDraft.read(record);
        var draft = original.deepCopy();
        var rules = rules();
        var style = new WordStyleSnapshot("blue", rules, WordStyleSnapshot.digest(rules));
        var input = new WordExportRequest(bytes, WordExportService.sha256(bytes), original, draft, style, false);

        bytes[0] = 0;
        rules.removeAll();
        original.removeAll();
        draft.removeAll();
        var result = WordExportService.export(input);
        result.getDocx()[0] = 0;
        result.getVerification().removeAll();
        assertEquals('P', result.getDocx()[0]);
        assertTrue(result.getVerification().path("pages").asInt() > 0);
        assertEquals("blue", result.getVerification().path("styleTemplateId").asText());
        assertEquals(WordExportService.sha256(result.getDocx()), result.getSha256());
    }

    private ObjectNode rules() {
        var rules = JSON.createObjectNode();
        rules.putObject("heading1").put("color", "#163F8C");
        return rules;
    }
}
