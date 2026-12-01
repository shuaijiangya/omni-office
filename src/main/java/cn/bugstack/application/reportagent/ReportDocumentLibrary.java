package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** A read-only catalog of published document files. The bundled example uses the same wire format. */
final class ReportDocumentLibrary {
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,95}");
    static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private final URI base;

    ReportDocumentLibrary(String url) {
        if (url == null || url.isBlank()) {
            base = null;
        } else {
            URI value = URI.create(url.strip());
            if (!("http".equalsIgnoreCase(value.getScheme()) || "https".equalsIgnoreCase(value.getScheme()))
                    || value.getHost() == null || value.getRawUserInfo() != null
                    || value.getRawQuery() != null || value.getRawFragment() != null)
                throw new IllegalArgumentException("外部资料库需要 HTTP(S) 目录地址");
            base = URI.create(value.toString().endsWith("/") ? value.toString() : value + "/").normalize();
        }
    }

    String identity() { return base == null ? "builtin:quality-documents" : base.toASCIIString(); }

    ObjectNode catalog() throws Failure {
        JsonNode data;
        try {
            data = JSON.readTree(read("manifest.json", 512 * 1024));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw unavailable("资料清单不是有效的 JSON", e);
        } catch (IOException e) { throw unavailable("无法读取外部资料清单", e); }
        if (data == null || !validName(data.path("name")) || !data.path("documents").isArray()
                || data.get("documents").size() > 1000)
            throw unavailable("外部资料清单格式不正确", null);
        var catalog = JSON.createObjectNode().put("name", data.get("name").asText()).put("simulated", base == null);
        var entries = catalog.putArray("documents");
        Set<String> seen = new HashSet<>();
        for (JsonNode document : data.get("documents")) {
            String id = document.path("id").asText(""), hash = document.path("sha256").asText("");
            if (!document.path("id").isTextual() || !ID.matcher(id).matches() || !seen.add(id)
                    || !validName(document.path("name")) || !SHA256.matcher(hash).matches())
                throw unavailable("外部资料清单含有无效或重复的文件记录", null);
            String name = document.get("name").asText();
            if (name.contains("/") || name.contains("\\")) throw unavailable("外部文件名称无效", null);
            entries.addObject().put("id", id).put("name", name).put("sha256", hash);
        }
        return catalog;
    }

    private static boolean validName(JsonNode name) {
        return name.isTextual() && !name.asText().isBlank() && name.asText().length() <= 180
                && name.asText().codePoints().noneMatch(Character::isISOControl);
    }

    byte[] file(String id) throws Failure {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("无效的外部文档编号");
        try { return read("files/" + id, AgentMaterials.MAX_BYTES); }
        catch (IOException e) { throw unavailable("读取外部文档失败，请检查资料库后重试", e); }
    }

    private byte[] read(String path, int limit) throws IOException {
        if (base == null) {
            try (InputStream in = ReportDocumentLibrary.class.getResourceAsStream("/report-agent-library/" + path)) {
                if (in == null) throw new IOException("Missing bundled document library resource");
                return bounded(in, limit);
            }
        }
        HttpURLConnection connection = (HttpURLConnection) base.resolve(path).toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(10000);
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > limit)
                throw new IOException("Document library did not return a bounded file");
            try (InputStream in = connection.getInputStream()) { return bounded(in, limit); }
        } finally { connection.disconnect(); }
    }

    private static byte[] bounded(InputStream in, int limit) throws IOException {
        byte[] bytes = in.readNBytes(limit + 1);
        if (bytes.length > limit) throw new IOException("Document library response too large");
        return bytes;
    }

    static Failure unavailable(String message, Throwable cause) { return new Failure(502, message, cause); }
    static final class Failure extends IOException {
        final int status;
        Failure(int status, String message, Throwable cause) { super(message, cause); this.status = status; }
    }
}
