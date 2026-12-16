package cn.bugstack.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 独立运行文档底座测试，防止反向依赖经直接或传递依赖重新进入类路径。 */
class ModuleBoundaryTest {

    private static final Path SOURCES = Path.of("src/main/java/cn/bugstack");

    @Test
    void protocolRemainsAStandaloneContractLayer() throws Exception {
        assertNoImports("protocol", "cn.bugstack.application.", "cn.bugstack.export.",
                "cn.bugstack.office.");
    }

    @Test
    void officeRemainsIndependentFromProtocolExportAndApplications() throws Exception {
        assertNoImports("office", "cn.bugstack.application.", "cn.bugstack.export.",
                "cn.bugstack.protocol.");
    }

    @Test
    void exportDependsOnlyOnOfficeAmongProjectLayers() throws Exception {
        assertNoImports("export", "cn.bugstack.application.", "cn.bugstack.protocol.");
    }

    @Test
    void documentRuntimeCanBeUsedWithoutAnyAgentOrService() {
        ClassLoader loader = getClass().getClassLoader();
        for (String type : List.of("cn.bugstack.agent.AgentEngine", "io.agentscope.core.ReActAgent",
                "cn.bugstack.application.reportagent.ReportMission", "cn.bugstack.application.ai.StructuredAiClient",
                "cn.bugstack.application.template.WordWorkspaceStore", "org.postgresql.Driver", "org.sqlite.JDBC",
                "cn.bugstack.application.external.http.McpHttpServerMain")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(type, false, loader), type);
        }
        for (String resource : List.of("report-agent/index.html", "word-content/index.html", "word-styles/editor/index.html",
                "db/word-recognition.sql", "omni-service/1.0/openapi.json")) {
            assertNull(loader.getResource(resource), resource);
        }
    }

    @Test
    void documentServiceRejectsMissingTemplateDataBeforeReadingFiles() {
        assertThrows(IllegalArgumentException.class, () ->
                cn.bugstack.application.template.importer.NativeTemplateDraft.read(null));
        assertThrows(IllegalArgumentException.class, () ->
                cn.bugstack.application.template.importer.NativeTemplateDraft.validate(null, null));
        assertThrows(IllegalArgumentException.class, () ->
                cn.bugstack.application.template.importer.TemplateTypography.resolve(null));
    }

    private void assertNoImports(String layer, String... forbiddenPrefixes) throws IOException {
        List<String> violations = new ArrayList<>();
        Path root = SOURCES.resolve(layer);
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(path -> path.toString().endsWith(".java")).forEach(path -> {
                try {
                    for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                        String value = line.trim();
                        if (!value.startsWith("import ")) continue;
                        Arrays.stream(forbiddenPrefixes).filter(value::contains).forEach(prefix ->
                                violations.add(path + ": " + value));
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("failed to inspect module boundary", e);
                }
            });
        }
        assertTrue(violations.isEmpty(), () -> "invalid " + layer + " dependencies:\n"
                + String.join("\n", violations));
    }
}
