package cn.bugstack.application.external.http;

import cn.bugstack.application.external.security.AuthenticationException;
import cn.bugstack.application.external.security.CompositeHttpAuthenticator;
import cn.bugstack.application.external.security.HmacJwtAuthenticator;
import cn.bugstack.application.external.security.OidcJwksAuthenticator;
import cn.bugstack.application.external.security.CompositeBearerAuthenticator;
import cn.bugstack.application.external.security.HttpAuthenticator;
import cn.bugstack.application.external.security.RequestIdentity;
import cn.bugstack.application.external.security.StaticApiKeyAuthenticator;
import cn.bugstack.application.audit.JsonLinesAuditLog;
import cn.bugstack.application.external.ExternalArtifactStoreProvider;
import cn.bugstack.application.external.LocalExternalArtifactStoreProvider;
import cn.bugstack.application.external.storage.S3ExternalArtifactStoreProvider;
import cn.bugstack.application.generation.FileGenerationJobRepositoryProvider;
import cn.bugstack.application.generation.GenerationJobRepositoryProvider;
import cn.bugstack.application.generation.PostgresGenerationJobRepositoryProvider;
import cn.bugstack.application.generation.GenerationQuotaPolicy;
import cn.bugstack.application.generation.JsonGenerationQuotaPolicy;
import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.ollama.OllamaStructuredAiClient;
import cn.bugstack.application.ai.openai.OpenAiCompatibleStructuredAiClient;
import cn.bugstack.application.ai.observability.JsonLinesAiTraceStore;
import cn.bugstack.application.ai.observability.TracingStructuredAiClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** 可通过环境变量配置的独立 HTTP 服务入口。 */
public final class McpHttpServerMain {

    private static final Set<String> DEFAULT_API_KEY_SCOPES = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList("mcp:invoke", "artifacts:read", "source-docx:upload", "generation:create",
                    "generation:read", "generation:cancel")));

    private McpHttpServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> env = System.getenv();
        String host = env.getOrDefault("OMNI_OFFICE_HOST", "127.0.0.1");
        int port = integer(env, "OMNI_OFFICE_PORT", 8080);
        Path dataRoot = Path.of(env.getOrDefault("OMNI_OFFICE_DATA_ROOT", "target/omni-office-service"));
        Set<String> origins = csv(env.get("OMNI_OFFICE_ALLOWED_ORIGINS"));
        URI oidcIssuer = uri(env.get("OMNI_OFFICE_OIDC_ISSUER"));
        URI resourceIdentifier = uri(env.get("OMNI_OFFICE_RESOURCE_IDENTIFIER"));
        if ((oidcIssuer == null) != (resourceIdentifier == null)) {
            throw new IllegalArgumentException("OIDC issuer and resource identifier must be configured together");
        }
        McpHttpServerConfig config = new McpHttpServerConfig(new InetSocketAddress(host, port), dataRoot,
                origins, integer(env, "OMNI_OFFICE_MAX_REQUEST_BYTES", 2 * 1024 * 1024),
                integer(env, "OMNI_OFFICE_REQUESTS_PER_MINUTE", 120),
                integer(env, "OMNI_OFFICE_MAX_CONCURRENT_REQUESTS", 8),
                Duration.ofSeconds(integer(env, "OMNI_OFFICE_REQUEST_TIMEOUT_SECONDS", 60)),
                Duration.ofMinutes(integer(env, "OMNI_OFFICE_SESSION_TTL_MINUTES", 480)),
                absolutePath(env.get("OMNI_OFFICE_WEBHOOK_CONFIG_PATH")), oidcIssuer, resourceIdentifier);
        HttpAuthenticator apiKeys = apiKeyAuthenticator(env.get("OMNI_OFFICE_API_KEYS"));
        List<HttpAuthenticator> bearerAuthenticators = new ArrayList<>();
        String jwtSecret = env.get("OMNI_OFFICE_JWT_SECRET");
        if (jwtSecret != null && !jwtSecret.isBlank()) {
            bearerAuthenticators.add(new HmacJwtAuthenticator(jwtSecret,
                    env.get("OMNI_OFFICE_JWT_ISSUER"), env.get("OMNI_OFFICE_JWT_AUDIENCE")));
        }
        if (oidcIssuer != null) {
            String audience = env.get("OMNI_OFFICE_OIDC_AUDIENCE");
            if (audience == null || audience.isBlank()) {
                throw new IllegalArgumentException("OMNI_OFFICE_OIDC_AUDIENCE is required with OIDC");
            }
            bearerAuthenticators.add(new OidcJwksAuthenticator(oidcIssuer, audience));
        }
        HttpAuthenticator bearer = bearerAuthenticators.isEmpty() ? null
                : bearerAuthenticators.size() == 1 ? bearerAuthenticators.get(0)
                : new CompositeBearerAuthenticator(bearerAuthenticators);
        HttpAuthenticator authenticator = apiKeys == null && bearer == null
                ? request -> { throw new AuthenticationException("no credential provider configured"); }
                : new CompositeHttpAuthenticator(apiKeys, bearer);
        Duration jobRetention = Duration.ofDays(integer(env, "OMNI_OFFICE_GENERATION_JOB_RETENTION_DAYS", 30));
        Duration webhookRetention = Duration.ofDays(integer(env, "OMNI_OFFICE_WEBHOOK_RETENTION_DAYS", 30));
        Duration artifactRetention = Duration.ofHours(integer(env, "OMNI_OFFICE_ARTIFACT_RETENTION_HOURS", 720));
        if (artifactRetention.compareTo(jobRetention) < 0) {
            throw new IllegalArgumentException("artifact retention must not be shorter than generation job retention");
        }
        GenerationJobRepositoryProvider jobRepositories = generationRepositories(env, dataRoot);
        ExternalArtifactStoreProvider artifactStores;
        try {
            artifactStores = artifactStores(env, artifactRetention);
        } catch (RuntimeException e) {
            jobRepositories.close();
            throw e;
        }
        McpHttpServer server;
        GenerationQuotaPolicy quotaPolicy = quotaPolicy(env);
        StructuredAiClient aiClient = configuredAiClient(env, dataRoot);
        try {
            server = new McpHttpServer(config, authenticator,
                    new JsonLinesAuditLog(dataRoot.resolve("audit/events.jsonl")),
                    jobRepositories, artifactStores, quotaPolicy,
                    jobRetention, webhookRetention, aiClient);
        } catch (RuntimeException e) {
            jobRepositories.close();
            artifactStores.close();
            throw e;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "omni-office-shutdown"));
        server.start();
        System.err.println("Omni Office HTTP service listening on http://" + host + ":" + server.getAddress().getPort());
        new CountDownLatch(1).await();
    }

    /** Share the same provider selection and credential boundaries with the local report studio. */
    public static StructuredAiClient configuredAiClient(Map<String,String> env, Path dataRoot) throws java.io.IOException {
        return withSrsModel(env, internalAiClient(env, dataRoot));
    }

    /** Limit an optional local SRS credential to the official endpoint, never the general provider. */
    static StructuredAiClient withSrsModel(Map<String,String> env, StructuredAiClient general) throws java.io.IOException {
        String file = blankToNull(env.get("OMNI_OFFICE_SRS_OPENAI_KEY_FILE"));
        if (file == null) return general;
        String key = java.nio.file.Files.readString(Path.of(file)).strip();
        if (key.isBlank()) throw new IllegalArgumentException("SRS model key file is empty");
        var srs = new OpenAiCompatibleStructuredAiClient(env.getOrDefault("OMNI_OFFICE_SRS_MODEL","gpt-4.1-mini"),key);
        return authoringClient(srs,general);
    }

    /** Keep report-only credentials separate from unrelated AI operations. */
    public static StructuredAiClient authoringClient(StructuredAiClient srs,StructuredAiClient general) {
        return request -> {
            if (request.getOperation().startsWith("word_agent_")
                    || "srs_draft".equals(request.getOperation()) || "srs_edit".equals(request.getOperation())
                    || "srs_review".equals(request.getOperation()) || "srs_template".equals(request.getOperation()))
                return srs.generateJson(request);
            if (general == null) throw new IllegalStateException("未配置通用模型");
            return general.generateJson(request);
        };
    }

    static HttpAuthenticator apiKeyAuthenticator(String configuration) {
        if (configuration == null || configuration.isBlank()) {
            return null;
        }
        Map<String, RequestIdentity> keys = new LinkedHashMap<>();
        for (String entry : configuration.split(",")) {
            String[] sides = entry.trim().split("=", 2);
            String[] identity = sides.length == 2 ? sides[1].split(":", 3) : new String[0];
            if (identity.length < 2 || sides[0].isBlank()) {
                throw new IllegalArgumentException(
                        "OMNI_OFFICE_API_KEYS uses key=tenant:principal[:scope1|scope2] entries");
            }
            Set<String> scopes = identity.length == 2 ? DEFAULT_API_KEY_SCOPES : scopes(identity[2]);
            keys.put(sides[0], new RequestIdentity(identity[0], identity[1], scopes));
        }
        return new StaticApiKeyAuthenticator(keys);
    }

    private static Set<String> scopes(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("API key scopes must not be blank");
        }
        Set<String> result = new LinkedHashSet<>();
        for (String scope : value.split("\\|")) {
            String normalized = scope.trim();
            if (!normalized.matches("(?:\\*|[A-Za-z0-9._-]+:[A-Za-z0-9._-]+)")) {
                throw new IllegalArgumentException("API key scope is invalid: " + normalized);
            }
            result.add(normalized);
        }
        return Collections.unmodifiableSet(result);
    }

    private static Set<String> csv(String value) {
        if (value == null || value.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(value.split(",")).map(String::trim).filter(item -> !item.isEmpty()).forEach(result::add);
        return result;
    }

    private static int integer(Map<String, String> env, String key, int defaultValue) {
        String value = env.get(key);
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value);
    }

    private static Path absolutePath(String value) {
        if (value == null || value.isBlank()) return null;
        Path path = Path.of(value.trim());
        if (!path.isAbsolute()) throw new IllegalArgumentException("webhook config path must be absolute");
        return path.normalize();
    }

    private static URI uri(String value) {
        return value == null || value.isBlank() ? null : URI.create(value.trim());
    }

    private static GenerationJobRepositoryProvider generationRepositories(Map<String, String> env,
                                                                           Path dataRoot) {
        String jdbcUrl = env.get("OMNI_OFFICE_DATABASE_URL");
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return new FileGenerationJobRepositoryProvider(dataRoot);
        }
        String username = env.get("OMNI_OFFICE_DATABASE_USERNAME");
        String password = env.get("OMNI_OFFICE_DATABASE_PASSWORD");
        return new PostgresGenerationJobRepositoryProvider(jdbcUrl.trim(), username, password,
                integer(env, "OMNI_OFFICE_DATABASE_POOL_SIZE", 10));
    }

    private static ExternalArtifactStoreProvider artifactStores(Map<String, String> env, Duration retention) {
        String bucket = env.get("OMNI_OFFICE_S3_BUCKET");
        if (bucket == null || bucket.isBlank()) return new LocalExternalArtifactStoreProvider(retention);
        String region = env.getOrDefault("OMNI_OFFICE_S3_REGION", "us-east-1");
        String prefix = env.getOrDefault("OMNI_OFFICE_S3_PREFIX", "omni-office");
        URI endpoint = uri(env.get("OMNI_OFFICE_S3_ENDPOINT"));
        String accessKey = blankToNull(env.get("OMNI_OFFICE_S3_ACCESS_KEY"));
        String secretKey = blankToNull(env.get("OMNI_OFFICE_S3_SECRET_KEY"));
        boolean pathStyle = Boolean.parseBoolean(env.getOrDefault("OMNI_OFFICE_S3_PATH_STYLE", "false"));
        return new S3ExternalArtifactStoreProvider(bucket.trim(), region.trim(), prefix, endpoint,
                accessKey, secretKey, pathStyle,
                retention);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static GenerationQuotaPolicy quotaPolicy(Map<String, String> env) {
        String value = env.get("OMNI_OFFICE_QUOTA_CONFIG_PATH");
        if (value == null || value.isBlank()) return GenerationQuotaPolicy.unlimited();
        Path path = Path.of(value.trim());
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("generation quota config path must be absolute");
        }
        return new JsonGenerationQuotaPolicy(path.normalize());
    }

    static StructuredAiClient internalAiClient(Map<String, String> env, Path dataRoot) {
        String openAiModel = blankToNull(env.get("OMNI_OFFICE_OPENAI_MODEL"));
        String model = blankToNull(env.get("OMNI_OFFICE_OLLAMA_MODEL"));
        if (openAiModel != null && model != null) {
            throw new IllegalArgumentException("configure only one of OMNI_OFFICE_OPENAI_MODEL and OMNI_OFFICE_OLLAMA_MODEL");
        }
        if (openAiModel != null) {
            String endpoint = blankToNull(env.get("OMNI_OFFICE_OPENAI_BASE_URL"));
            String apiKey = blankToNull(env.get("OMNI_OFFICE_OPENAI_API_KEY"));
            if (endpoint == null && apiKey == null) {
                throw new IllegalArgumentException("OMNI_OFFICE_OPENAI_API_KEY is required for the official OpenAI endpoint");
            }
            StructuredAiClient client = new OpenAiCompatibleStructuredAiClient(
                    endpoint == null ? OpenAiCompatibleStructuredAiClient.OPENAI_ENDPOINT : URI.create(endpoint),
                    openAiModel, apiKey,
                    Duration.ofSeconds(integer(env, "OMNI_OFFICE_OPENAI_TIMEOUT_SECONDS", 300)),
                    decimal(env, "OMNI_OFFICE_OPENAI_TEMPERATURE", 0.1D),
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                    new ObjectMapper());
            return new TracingStructuredAiClient(client,
                    new JsonLinesAiTraceStore(dataRoot.resolve("ai/traces.jsonl")), "openai-compatible", openAiModel);
        }
        if (model == null) return null;
        String endpointValue = blankToNull(env.get("OMNI_OFFICE_OLLAMA_CHAT_ENDPOINT"));
        StructuredAiClient client;
        if (endpointValue == null) {
            client = new OllamaStructuredAiClient(model);
        } else {
            client = new OllamaStructuredAiClient(URI.create(endpointValue), model,
                    Duration.ofSeconds(integer(env, "OMNI_OFFICE_OLLAMA_TIMEOUT_SECONDS", 300)),
                    decimal(env, "OMNI_OFFICE_OLLAMA_TEMPERATURE", 0.1D),
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                    new ObjectMapper());
        }
        return new TracingStructuredAiClient(client,
                new JsonLinesAiTraceStore(dataRoot.resolve("ai/traces.jsonl")), "ollama", model);
    }

    private static double decimal(Map<String, String> env, String key, double defaultValue) {
        String value = env.get(key);
        return value == null || value.isBlank() ? defaultValue : Double.parseDouble(value);
    }
}
