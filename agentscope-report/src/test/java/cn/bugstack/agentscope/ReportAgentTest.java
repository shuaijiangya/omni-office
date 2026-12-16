package cn.bugstack.agentscope;

import com.aspose.words.Document;
import com.aspose.words.NodeType;
import com.aspose.words.Table;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReportAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONTENT = "templates/regression.json";
    private static final String STYLE = "templates/brief-style.json";
    private static final String RESULTS = """
            <testsuite name="cn.bugstack.application.reportagent.DraftTest" tests="5" failures="1" errors="1" skipped="1">
              <properties><property name="token" value="private-value"/></properties>
              <testcase name="accepts"/><testcase name="updates"/>
              <testcase name="rejects"><failure message="unexpected">private-value</failure></testcase>
              <testcase name="writes"><error type="IOException"/></testcase>
              <testcase name="live"><skipped message="set -Dollama.live=true"/></testcase>
            </testsuite>
            """;
    @TempDir Path root;

    @Test
    void rejectsMissingExternalObjectsAndOutOfOrderTools() {
        Path template = Path.of(CONTENT);
        Path style = Path.of(STYLE);
        assertThrows(IllegalArgumentException.class, () -> new ReportAgent(null, style, root, List.of(root)));
        assertThrows(IllegalArgumentException.class, () -> new ReportAgent(template, style, root, null));
        assertThrows(IllegalArgumentException.class, () -> ReportAgent.main(null));
        var tools = new ReportTools(template, style, List.of(root));
        assertThrows(IllegalStateException.class, tools::assemble);
        assertThrows(IllegalStateException.class, tools::exportWord);
        assertThrows(IllegalStateException.class, tools::verifyWord);
        assertThrows(IllegalArgumentException.class, () -> new AuthoringRuntime().act(null));
        assertThrows(IllegalArgumentException.class, () -> new AuthoringRuntime().run(null));
    }

    private Path run(String results) throws Exception {
        Files.writeString(root.resolve("TEST-Draft.xml"), results);
        Path output = root.resolve("run");
        ReportAgent.main(new String[]{CONTENT, STYLE, output.toString(), "--surefire", root.toString()});
        return output;
    }

    @Test
    void verifiesActualWordAndTracesFailuresErrorsAndSkipsToSource() throws Exception {
        Path output = run(RESULTS);
        var facts = JSON.readTree(output.resolve("facts.json").toFile());
        assertEquals(2, facts.path("passed").asInt());
        assertEquals(4, facts.path("executed").asInt());
        assertEquals("50.00%", facts.path("passRate").asText());
        assertEquals("80.00%", facts.path("executionRate").asText());
        var doc = new Document(output.resolve("report.docx").toString());
        assertTrue(doc.getText().contains("50.00%"));
        assertTrue(doc.getText().contains("DraftTest"));
        assertFalse(doc.getText().contains("{{"));
        var table = (Table) doc.getChildNodes(NodeType.TABLE, true).get(0);
        assertEquals("2", table.getRows().get(1).getCells().get(2).getText().strip().replace("\u0007", "").strip());
        String evidence = Files.readString(output.resolve("evidence.json"));
        assertFalse(evidence.contains("private-value"));
        assertTrue(evidence.contains("rejects"));
        var manifest = JSON.readTree(output.resolve("manifest.json").toFile());
        assertTrue(manifest.at("/verification/pages").asInt()>0);
        for (String file : List.of("report.docx", "facts.json", "evidence.json")) {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(output.resolve(file))));
            assertEquals(hash, manifest.path("sha256").path(file).asText());
        }
        assertThrows(Exception.class, () -> run(RESULTS));
        assertEquals(evidence, Files.readString(output.resolve("evidence.json")));
    }

    @Test
    void refusesInconsistentCountersDuplicatesAndDoctypeBeforePublishing() throws Exception {
        for (String invalid : List.of(RESULTS.replace("tests=\"5\"", "tests=\"6\""),
                RESULTS.replace("<failure ", "<skipped/><failure "),
                "<!DOCTYPE testsuite>" + RESULTS)) {
            assertThrows(Exception.class, () -> run(invalid));
            assertFalse(Files.exists(root.resolve("run")));
        }
        Files.writeString(root.resolve("TEST-copy.xml"), RESULTS);
        assertThrows(Exception.class, () -> run(RESULTS));
        assertFalse(Files.exists(root.resolve("run")));
    }

    @Test
    void preservesTheMissingFixtureLocatorWithoutPublishingTheMachinePath() throws Exception {
        Path output = run(RESULTS.replace("unexpected",
                "source DOCX does not exist: /private/build/target/adaptive-source-ollama/source.docx ==&gt; expected true"));
        String text = new Document(output.resolve("report.docx").toString()).getText();
        assertTrue(text.contains("target/adaptive-source-ollama/source.docx"));
        assertFalse(text.contains("/private/build"));
        assertFalse(Files.readString(output.resolve("evidence.json")).contains("/private/build"));
    }

    @Test
    void cannotUseEditedSummariesAsEvidenceForTheRegressionTemplate() throws Exception {
        Path output = run(RESULTS);
        var forged = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(output.resolve("facts.json").toFile());
        forged.put("passed", 5).put("passRate", "100.00%");
        var data = Files.writeString(root.resolve("forged.json"), forged.toString());
        var target = root.resolve("unverified");
        var failure = assertThrows(IllegalStateException.class, () -> ReportAgent.main(
                new String[]{CONTENT, STYLE, target.toString(), "--json", data.toString()}));
        assertTrue(failure.getMessage().contains("--surefire"), failure::getMessage);
        assertFalse(Files.exists(target));
    }

    @Test
    void aPassingRunHasNoInventedSkipsOrFailures() throws Exception {
        Path output = run("""
                <testsuite name="Import" tests="1" failures="0" errors="0" skipped="0">
                  <testcase name="read"/>
                </testsuite>
                """);
        var doc = new Document(output.resolve("report.docx").toString());
        assertTrue(doc.getText().contains("均通过"));
        assertEquals(1, doc.getChildNodes(NodeType.TABLE, true).getCount());
        var manifest = JSON.readTree(output.resolve("manifest.json").toFile());
        String hash = manifest.path("sha256").path("evidence.json").asText();
        assertTrue(doc.getText().contains(hash.substring(0, 12)));
    }

    @Test
    void allSkippedNeverReportsSuccessOrDividesByZero() throws Exception {
        var output = run("""
                <testsuite name="Only" tests="1" failures="0" errors="0" skipped="1">
                  <testcase name="live"><skipped/></testcase>
                </testsuite>
                """);
        var facts = JSON.readTree(output.resolve("facts.json").toFile());
        assertEquals("不适用", facts.path("passRate").asText());
        assertTrue(new Document(output.resolve("report.docx").toString()).getText().contains("未执行任何用例"));
    }

    @Test
    void acceptsOtherBusinessDataAndTemplatesAndNeverPublishesInvalidInput() throws Exception {
        Path template = Files.writeString(root.resolve("content.json"), """
                {"schemaVersion":"1.0","templateId":"water","version":"1.0.0","name":"用水记录",
                 "dataSchema":{"$schema":"https://json-schema.org/draft/2020-12/schema",
                    "type":"object","required":["usage"],"properties":{"usage":{"type":"integer","minimum":0}}},
                 "documentTemplate":{"schemaVersion":"1.0","metadata":{"title":"本月用水"},"layout":{},
                    "sections":[{"title":"抄表记录","blocks":[{"type":"paragraph","text":"用量 {{usage}} 吨。"}]}]}}
                """);
        Path data = Files.writeString(root.resolve("data.json"), "{\"usage\":-1}");
        Path output = root.resolve("other");
        String[] args = {template.toString(), STYLE, output.toString(), "--json", data.toString()};
        assertThrows(Exception.class, () -> ReportAgent.main(args));
        assertFalse(Files.exists(output));
        Files.writeString(data, "{\"usage\":27}");
        ReportAgent.main(args);
        assertTrue(new Document(output.resolve("report.docx").toString()).getText().contains("用量 27 吨。"));
    }
}
