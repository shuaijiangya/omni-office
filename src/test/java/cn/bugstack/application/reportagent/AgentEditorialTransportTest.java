package cn.bugstack.application.reportagent;

import cn.bugstack.application.ai.openai.OpenAiCompatibleStructuredAiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AgentEditorialTransportTest {
    final ObjectMapper json = new ObjectMapper();
    final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    final ExecutorService workers = Executors.newCachedThreadPool();
    final CountDownLatch retryStarted = new CountDownLatch(1);
    HttpServer server;
    int stallAttempts;
    int responseStatus = 200;
    boolean invalidFirst;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                requests.add(json.readTree(exchange.getRequestBody()));
                int attempt = requests.size();
                String content = invalidFirst && attempt == 1 ? "{\"groups\":[]}"
                        : "{\"groups\":[{\"chapter\":0,\"refs\":[0,1]}]}";
                var response = json.createObjectNode();
                response.putArray("choices").addObject().putObject("message").put("content", content);
                byte[] bytes = json.writeValueAsBytes(response);
                exchange.sendResponseHeaders(responseStatus, bytes.length);
                if (attempt > stallAttempts) retryStarted.countDown();
                if (attempt <= stallAttempts) {
                    exchange.getResponseBody().write(bytes, 0, 1);
                    exchange.getResponseBody().flush();
                    try { retryStarted.await(4, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
                } else {
                    exchange.getResponseBody().write(bytes);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach void stop() {
        retryStarted.countDown();
        server.stop(0);
        workers.shutdownNow();
    }

    ArrayNode compose() throws Exception {
        var model = new OpenAiCompatibleStructuredAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                "configured-model", null, Duration.ofMillis(500), 0.1, HttpClient.newHttpClient(), json);
        var materials = json.createArrayNode();
        var blocks = materials.addObject().put("id", "source").putArray("blocks");
        blocks.addObject().put("type", "paragraph").put("text", "已复核三份记录。");
        blocks.addObject().put("type", "table").putArray("rows").addArray().add("数量");
        return AgentEditorial.compose(model, "保留数字与表格。", json.createArrayNode().add("校对结果"), materials);
    }

    @Test void sendsOneJsonObjectWithTheActualInstructionsAndIndexedSources() throws Exception {
        assertEquals(3, compose().size());
        JsonNode messages = requests.get(0).get("messages");
        String system = messages.get(0).get("content").asText();
        assertTrue(system.contains("{\"groups\":["));
        JsonNode input = json.readTree(messages.get(1).get("content").asText());
        assertEquals("保留数字与表格。", input.path("要求").asText());
        assertEquals("校对结果", input.at("/chapterTitles/0").asText());
        assertEquals("已复核三份记录。", input.at("/sourceBlocks/0/excerpt").asText());
        assertEquals(1, input.at("/sourceBlocks/1/ref").intValue());
    }

    @Test void retriesSameBatchWhenProviderStallsAfterStartingTheBody() throws Exception {
        stallAttempts = 1;
        ArrayNode result = assertTimeoutPreemptively(Duration.ofSeconds(3), this::compose);
        assertEquals(3, result.size());
        assertEquals(2, requests.size());
        assertEquals(requests.get(0), requests.get(1));
    }

    @Test void stopsAfterTwoTimeoutsAndDistinguishesThemFromAnUnavailableService() {
        stallAttempts = 2;
        var error = assertTimeoutPreemptively(Duration.ofSeconds(3),
                () -> assertThrows(IllegalStateException.class, this::compose));
        assertTrue(error.getMessage().contains("超时"));
        assertEquals(2, requests.size());
    }

    @Test void keepsValidationFeedbackWhenCorrectingAnOmittedTable() throws Exception {
        invalidFirst = true;
        assertEquals(3, compose().size());
        var input = json.readTree(requests.get(1).at("/messages/1/content").asText());
        assertFalse(input.path("校验提示").isEmpty());
        assertEquals(2, input.path("sourceBlocks").size());
    }

    @Test void doesNotRetryAnInvalidCredential() {
        responseStatus = 401;
        assertTrue(assertThrows(IllegalStateException.class, this::compose).getMessage().contains("401"));
        assertEquals(1, requests.size());
    }
}
