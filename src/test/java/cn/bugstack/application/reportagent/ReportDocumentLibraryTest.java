package cn.bugstack.application.reportagent;

import cn.bugstack.application.template.FileWordFormatTemplates;
import cn.bugstack.application.template.WordWorkspaceStores;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class ReportDocumentLibraryTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();

    AgentReports service(String url) {
        var store = WordWorkspaceStores.open(root, Map.of());
        var styles = new FileWordFormatTemplates(root.resolve("styles"));
        return new AgentReports(root.resolve("agent"), store, styles, null, url);
    }

    JsonNode list(AgentReports reports) throws Exception {
        return AgentRoutes.dispatch(reports, "/document-library", "GET", json.createObjectNode()).json;
    }

    JsonNode pull(AgentReports reports, JsonNode item) throws Exception {
        var selection = json.createObjectNode().put("id", item.required("id").asText())
                .put("sha256", item.required("sha256").asText());
        return AgentRoutes.dispatch(reports, "/document-library/import", "POST", selection).json;
    }

    @Test void simulatedDocumentsUseTheNormalParserAndSurviveConcurrentImportAndRestart() throws Exception {
        var reports = service(null);
        var catalog = list(reports);
        assertTrue(catalog.required("simulated").asBoolean());
        assertTrue(reports.materials().isEmpty());
        var documents = catalog.required("documents");
        assertEquals(2, documents.size());
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> load = () -> pull(reports, documents.get(1));
            var results = pool.invokeAll(java.util.List.of(load, load));
            assertEquals(results.get(0).get(), results.get(1).get());
            var summary = results.get(0).get();
            assertEquals(documents.get(1).get("id"), summary.at("/source/documentId"));
            assertTrue(summary.at("/source/simulated").asBoolean());
            var material = reports.material(summary.required("id").asText());
            assertEquals("table", material.at("/blocks/0/type").asText());
            assertFalse(summary.has("blocks"));
            assertEquals(summary, pull(service(null), documents.get(1)));
        } finally { pool.shutdownNow(); }
        var notes = pull(reports, documents.get(0));
        assertEquals("heading", reports.material(notes.get("id").asText()).at("/blocks/0/type").asText());
        assertEquals(2, reports.materials().size());
    }

    @Test void remoteUpdatesCreateNewSnapshotsAndMismatchedBytesNeverEnterTheWorkspace() throws Exception {
        byte[] first = "已校对五份。".getBytes(StandardCharsets.UTF_8);
        byte[] second = "已校对六份。".getBytes(StandardCharsets.UTF_8);
        var file = new AtomicReference<>(first);
        var digest = new AtomicReference<>(sha(first));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/library/", exchange -> {
            byte[] data;
            switch (exchange.getRequestURI().getPath()) {
                case "/library/manifest.json":
                    var manifest = json.createObjectNode().put("name", "测试文档库");
                    manifest.putArray("documents").addObject().put("id", "notes")
                            .put("name", "周报.txt").put("sha256", digest.get());
                    data = json.writeValueAsBytes(manifest); break;
                case "/library/files/notes": data=file.get(); break;
                default: exchange.sendResponseHeaders(404, -1);exchange.close();return;
            }
            exchange.sendResponseHeaders(200, data.length);
            try (var out=exchange.getResponseBody()) { out.write(data); }
        });
        server.start();
        try {
            var reports = service("http://127.0.0.1:"+server.getAddress().getPort()+"/library");
            var catalog = list(reports);
            assertFalse(catalog.required("simulated").asBoolean());
            var old = catalog.at("/documents/0");
            var initial = pull(reports, old);
            digest.set(sha(second));
            assertEquals(409, AgentRoutes.dispatch(reports, "/document-library/import", "POST", old).status);
            var updated = list(reports).at("/documents/0");
            assertEquals(502, AgentRoutes.dispatch(reports, "/document-library/import", "POST", updated).status);
            assertEquals(1, reports.materials().size());
            file.set(second);
            var current = pull(reports, updated);
            assertNotEquals(initial.get("id"), current.get("id"));
            assertEquals("已校对五份。", reports.material(initial.get("id").asText()).at("/blocks/0/text").asText());
            assertEquals("已校对六份。", reports.material(current.get("id").asText()).at("/blocks/0/text").asText());
        } finally { server.stop(0); }
    }

    static String sha(byte[] data) throws Exception {
        var hash=MessageDigest.getInstance("SHA-256").digest(data);
        return String.format("%064x", new java.math.BigInteger(1, hash));
    }
}
