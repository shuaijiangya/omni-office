package cn.bugstack.application.external.http;

import cn.bugstack.application.external.ExternalDocumentToolApplication;
import cn.bugstack.application.external.ExternalArtifactReference;
import cn.bugstack.application.external.ResolvedExternalArtifact;
import cn.bugstack.application.external.ExternalArtifactStoreProvider;
import cn.bugstack.application.external.LocalExternalArtifactStoreProvider;
import cn.bugstack.application.audit.AuditEvent;
import cn.bugstack.application.audit.AuditLog;
import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.concurrent.BoundedExecutors;
import cn.bugstack.application.external.mcp.McpJsonRpcServer;
import cn.bugstack.application.external.security.AuthenticationException;
import cn.bugstack.application.external.security.HttpAuthenticationRequest;
import cn.bugstack.application.external.security.HttpAuthenticator;
import cn.bugstack.application.external.security.RequestIdentity;
import cn.bugstack.application.generation.GenerationArtifact;
import cn.bugstack.application.generation.GenerationJobApplication;
import cn.bugstack.application.generation.GenerationJobConflictException;
import cn.bugstack.application.generation.GenerationJobRecord;
import cn.bugstack.application.generation.GenerationJobStatus;
import cn.bugstack.application.generation.GenerationJobPage;
import cn.bugstack.application.generation.FileGenerationJobRepositoryProvider;
import cn.bugstack.application.generation.GenerationJobRepositoryProvider;
import cn.bugstack.application.generation.GenerationQuotaPolicy;
import cn.bugstack.application.generation.GenerationQuotaExceededException;
import cn.bugstack.application.document.DocumentSpecValidationException;
import cn.bugstack.application.document.DocumentSpecViolation;
import cn.bugstack.office.docx.style.WordStyleTemplate;
import cn.bugstack.protocol.document.DocumentLayoutSpec;
import cn.bugstack.application.template.DocumentTemplateValidationException;
import cn.bugstack.application.template.DocumentTemplateViolation;
import cn.bugstack.application.template.governance.TemplateLifecycleStatus;
import cn.bugstack.application.template.governance.TemplateManagementApplication;
import cn.bugstack.application.template.governance.TemplateRevision;
import cn.bugstack.application.template.governance.TemplateWorkflowConflictException;
import cn.bugstack.application.schema.SchemaCompatibilityResult;
import cn.bugstack.application.generation.webhook.JsonFileWebhookEndpointRegistry;
import cn.bugstack.application.generation.webhook.WebhookDeliveryRepository;
import cn.bugstack.application.generation.webhook.WebhookDeliveryRecord;
import cn.bugstack.application.generation.webhook.WebhookDispatcher;
import cn.bugstack.application.generation.webhook.WebhookEndpointRegistry;
import cn.bugstack.application.generation.webhook.WebhookOutboxPublisher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import com.sun.net.httpserver.HttpHandler;

/** MCP 2025-11-25 Streamable HTTP（JSON 响应模式）与受控工件下载服务。 */
public final class McpHttpServer implements AutoCloseable {
    static final RequestIdentity PUBLIC_BROWSER = new RequestIdentity("public", "browser",
            Set.of("templates:read", "templates:write"));

    private static final String SESSION_HEADER = "MCP-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private final McpHttpServerConfig config;
    private final HttpAuthenticator authenticator;
    private final TenantApplicationRegistry tenants;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final HttpServer server;
    private final ThreadPoolExecutor httpExecutor;
    private final ThreadPoolExecutor operationExecutor;
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final IdentityRateLimiter rateLimiter;
    private final Semaphore concurrency;
    private final Clock clock;
    private final AuditLog auditLog;
    private final ScheduledExecutorService maintenanceExecutor;
    private final WebhookDeliveryRepository webhookDeliveries;
    private final WebhookDispatcher webhookDispatcher;
    private final GenerationJobRepositoryProvider jobRepositories;
    private final Duration generationJobRetention;
    private final Duration webhookRetention;
    private final AtomicLong requestsTotal = new AtomicLong();
    private final AtomicLong errorsTotal = new AtomicLong();
    private final AtomicLong downloadsTotal = new AtomicLong();
    private final ConcurrentMap<String, AtomicLong> httpRequestsByRouteStatus = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AtomicLong> httpDurationNanosByRoute = new ConcurrentHashMap<>();
    private final ThreadLocal<Integer> responseStatus = new ThreadLocal<>();
    private final AtomicLong artifactCleanupRunsTotal = new AtomicLong();
    private final AtomicLong artifactCleanupErrorsTotal = new AtomicLong();
    private final AtomicLong artifactsPurgedTotal = new AtomicLong();
    private final AtomicLong generationJobsPurgedTotal = new AtomicLong();
    private final AtomicLong webhookDeliveriesPurgedTotal = new AtomicLong();
    private final AtomicLong lifecycleCleanupErrorsTotal = new AtomicLong();
    private final Instant serviceStartedAt;

    /**
     * 创建使用默认无操作审计和本地持久化的 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator) {
        this(config, authenticator, AuditLog.noop());
    }

    /**
     * 创建使用本地任务和工件存储的 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog) {
        this(config, authenticator, auditLog, Clock.systemUTC(),
                new FileGenerationJobRepositoryProvider(config.getDataRoot()),
                new LocalExternalArtifactStoreProvider());
    }

    /**
     * 创建使用指定任务仓储和本地工件存储的 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     * @param jobRepositories 任务仓储提供器
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog,
                         GenerationJobRepositoryProvider jobRepositories) {
        this(config, authenticator, auditLog, Clock.systemUTC(), jobRepositories,
                new LocalExternalArtifactStoreProvider());
    }

    /**
     * 创建使用指定任务仓储和工件存储的 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     * @param jobRepositories 任务仓储提供器
     * @param artifactStores 工件库提供器
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog,
                         GenerationJobRepositoryProvider jobRepositories,
                         ExternalArtifactStoreProvider artifactStores) {
        this(config, authenticator, auditLog, Clock.systemUTC(), jobRepositories, artifactStores);
    }

    /**
     * 创建完整配置的 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     * @param jobRepositories 任务仓储提供器
     * @param artifactStores 工件库提供器
     * @param quotaPolicy 租户配额策略
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog,
                         GenerationJobRepositoryProvider jobRepositories,
                         ExternalArtifactStoreProvider artifactStores,
                         GenerationQuotaPolicy quotaPolicy) {
        this(config, authenticator, auditLog, Clock.systemUTC(), jobRepositories, artifactStores,
                quotaPolicy, Duration.ofDays(30), Duration.ofDays(30));
    }

    /**
     * 创建带持久化生命周期策略的完整 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     * @param jobRepositories 任务仓储提供器
     * @param artifactStores 工件库提供器
     * @param quotaPolicy 租户配额策略
     * @param generationJobRetention 终态任务保留时间
     * @param webhookRetention 终态 Webhook 记录保留时间
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog,
                         GenerationJobRepositoryProvider jobRepositories,
                         ExternalArtifactStoreProvider artifactStores,
                         GenerationQuotaPolicy quotaPolicy, Duration generationJobRetention,
                         Duration webhookRetention) {
        this(config, authenticator, auditLog, Clock.systemUTC(), jobRepositories, artifactStores,
                quotaPolicy, generationJobRetention, webhookRetention);
    }

    /**
     * 创建带持久化生命周期策略和可选内部 AI 的完整 HTTP 服务。
     *
     * @param config 服务配置
     * @param authenticator HTTP 身份认证器
     * @param auditLog 审计日志
     * @param jobRepositories 任务仓储提供器
     * @param artifactStores 工件库提供器
     * @param quotaPolicy 租户配额策略
     * @param generationJobRetention 终态任务保留时间
     * @param webhookRetention 终态 Webhook 记录保留时间
     * @param aiClient 结构化 AI 客户端；为空时关闭 AI 任务模式
     */
    public McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, AuditLog auditLog,
                         GenerationJobRepositoryProvider jobRepositories,
                         ExternalArtifactStoreProvider artifactStores,
                         GenerationQuotaPolicy quotaPolicy, Duration generationJobRetention,
                         Duration webhookRetention, StructuredAiClient aiClient) {
        this(config, authenticator, auditLog, Clock.systemUTC(), jobRepositories, artifactStores,
                quotaPolicy, generationJobRetention, webhookRetention, aiClient);
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator, Clock clock) {
        this(config, authenticator, AuditLog.noop(), clock,
                new FileGenerationJobRepositoryProvider(config.getDataRoot()),
                new LocalExternalArtifactStoreProvider());
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator,
                  AuditLog auditLog, Clock clock) {
        this(config, authenticator, auditLog, clock,
                new FileGenerationJobRepositoryProvider(config.getDataRoot()),
                new LocalExternalArtifactStoreProvider());
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator,
                  AuditLog auditLog, Clock clock, GenerationJobRepositoryProvider jobRepositories,
                  ExternalArtifactStoreProvider artifactStores) {
        this(config, authenticator, auditLog, clock, jobRepositories, artifactStores,
                GenerationQuotaPolicy.unlimited(), Duration.ofDays(30), Duration.ofDays(30));
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator,
                  AuditLog auditLog, Clock clock, GenerationJobRepositoryProvider jobRepositories,
                  ExternalArtifactStoreProvider artifactStores, GenerationQuotaPolicy quotaPolicy) {
        this(config, authenticator, auditLog, clock, jobRepositories, artifactStores, quotaPolicy,
                Duration.ofDays(30), Duration.ofDays(30));
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator,
                  AuditLog auditLog, Clock clock, GenerationJobRepositoryProvider jobRepositories,
                  ExternalArtifactStoreProvider artifactStores, GenerationQuotaPolicy quotaPolicy,
                  Duration generationJobRetention, Duration webhookRetention) {
        this(config, authenticator, auditLog, clock, jobRepositories, artifactStores, quotaPolicy,
                generationJobRetention, webhookRetention, null);
    }

    McpHttpServer(McpHttpServerConfig config, HttpAuthenticator authenticator,
                  AuditLog auditLog, Clock clock, GenerationJobRepositoryProvider jobRepositories,
                  ExternalArtifactStoreProvider artifactStores, GenerationQuotaPolicy quotaPolicy,
                  Duration generationJobRetention, Duration webhookRetention,
                  StructuredAiClient aiClient) {
        if (config == null || authenticator == null || clock == null) {
            throw new IllegalArgumentException("MCP HTTP config, authenticator and clock are required");
        }
        if (jobRepositories == null || artifactStores == null || quotaPolicy == null
                || generationJobRetention == null || generationJobRetention.isZero()
                || generationJobRetention.isNegative() || webhookRetention == null
                || webhookRetention.isZero() || webhookRetention.isNegative()
                || generationJobRetention.compareTo(webhookRetention) < 0
                || artifactStores.retention() == null
                || artifactStores.retention().compareTo(generationJobRetention) < 0) {
            throw new IllegalArgumentException("MCP HTTP persistence and retention configuration is invalid");
        }
        this.config = config;
        this.authenticator = authenticator;
        this.clock = clock;
        this.serviceStartedAt = clock.instant();
        this.auditLog = auditLog == null ? AuditLog.noop() : auditLog;
        this.jobRepositories = jobRepositories;
        this.generationJobRetention = generationJobRetention;
        this.webhookRetention = webhookRetention;
        if (config.getWebhookConfigPath() == null) {
            this.webhookDeliveries = null;
            this.webhookDispatcher = null;
            this.tenants = new TenantApplicationRegistry(config.getDataRoot(),
                    new cn.bugstack.application.generation.NoopGenerationEventPublisher(), jobRepositories,
                    artifactStores, quotaPolicy, aiClient, generationJobRetention);
        } else {
            WebhookEndpointRegistry endpoints = new JsonFileWebhookEndpointRegistry(
                    config.getWebhookConfigPath());
            this.webhookDeliveries = jobRepositories.webhookRepository(
                    config.getDataRoot().resolve("webhook-outbox"));
            WebhookOutboxPublisher publisher = new WebhookOutboxPublisher(endpoints, webhookDeliveries);
            this.webhookDispatcher = new WebhookDispatcher(endpoints, webhookDeliveries);
            this.tenants = new TenantApplicationRegistry(config.getDataRoot(), publisher, jobRepositories,
                    artifactStores, quotaPolicy, aiClient, generationJobRetention);
        }
        this.rateLimiter = new IdentityRateLimiter(config.getRequestsPerMinute(), clock);
        this.concurrency = new Semaphore(config.getMaxConcurrentRequests());
        int workers = config.getMaxConcurrentRequests();
        this.httpExecutor = BoundedExecutors.fixed(workers, workers * 32,
                "omni-http", new ThreadPoolExecutor.CallerRunsPolicy());
        this.operationExecutor = BoundedExecutors.fixed(workers, workers * 4,
                "omni-operation", new ThreadPoolExecutor.AbortPolicy());
        this.maintenanceExecutor = Executors.newSingleThreadScheduledExecutor();
        try {
            this.server = HttpServer.create(config.getAddress(), 0);
        } catch (IOException e) {
            tenants.close();
            if (webhookDispatcher != null) webhookDispatcher.close();
            throw new IllegalStateException("failed to bind MCP HTTP server", e);
        }
        server.createContext("/mcp", observed("mcp", this::handleMcp));
        server.createContext("/artifacts", observed("artifacts", this::handleArtifact));
        server.createContext("/v1/source-documents", observed("source_documents", this::handleSourceDocumentUpload));
        server.createContext("/v1/generation-jobs", observed("generation_jobs", this::handleGenerationJobs));
        server.createContext("/word-style-templates", observed("word_style_editor", this::wordStyleEditor));
        server.createContext("/word-content-templates", observed("word_content_editor", this::wordStyleEditor));
        server.createContext("/report-agent", observed("report_agent_ui", this::agentPage));
        server.createContext("/v1/report-agent", observed("report_agent",publicWorkspace("GET, POST, PUT, DELETE",this::agentApi)));
        server.createContext("/v1/word-content-templates", observed("word_content_templates", publicWorkspace("GET, POST, PUT, DELETE", this::wordContentTemplates)));
        server.createContext("/v1/word-reports", observed("word_reports", publicWorkspace("GET, POST, PUT", this::wordReports)));
        server.createContext("/v1/word-style-templates", observed("word_style_templates", publicWorkspace("GET, POST, PUT, DELETE", this::wordFormatTemplates)));
        server.createContext("/v1/document-specs/word-styles", observed("word_styles", publicWorkspace("GET", this::wordStyles)));
        server.createContext("/v1/document-specs/validate", observed("document_validation",
                this::handleDocumentValidation));
        server.createContext("/v1/templates", observed("template_validation", this::handleTemplateValidation));
        server.createContext("/v1/admin/templates", observed("template_management",
                this::handleTemplateManagement));
        server.createContext("/v1/admin/operations/summary", observed("operations_summary",
                this::handleOperationsSummary));
        server.createContext("/v1/webhook-deliveries", observed("webhook_deliveries",
                this::handleWebhookDeliveries));
        server.createContext("/v1/openapi.json", observed("openapi", this::openApi));
        server.createContext("/.well-known/oauth-protected-resource", observed("oauth_metadata",
                this::protectedResourceMetadata));
        server.createContext("/health/live", observed("health_live", exchange -> health(exchange, "UP")));
        server.createContext("/health/ready", observed("health_ready", this::readiness));
        server.createContext("/metrics", observed("metrics", this::metrics));
        server.setExecutor(httpExecutor);
    }

    // Build the native Word defaults on the startup thread. A first export and a catalog
    // request can otherwise enter the Word library's class initializers concurrently.
    private JsonNode editorFormatCatalog;

    /** 启动 HTTP、Webhook 投递和工件维护任务。 */
    public void start() {
        editorFormatCatalog = cn.bugstack.office.docx.style.FormFormatStandard.editorCatalog();
        tenants.recoverPersistedGenerationJobs(clock.instant());
        if (webhookDispatcher != null) webhookDispatcher.start();
        server.start();
        maintenanceExecutor.scheduleAtFixedRate(() -> {
            artifactCleanupRunsTotal.incrementAndGet();
            try { artifactsPurgedTotal.addAndGet(tenants.purgeExpiredArtifacts(clock.instant())); }
            catch (RuntimeException ignored) { artifactCleanupErrorsTotal.incrementAndGet(); }
        }, 1, 1, TimeUnit.HOURS);
        maintenanceExecutor.scheduleAtFixedRate(() -> {
            try {
                Instant now = clock.instant();
                tenants.expirePendingReviews(now);
                if (webhookDeliveries != null) {
                    webhookDeliveriesPurgedTotal.addAndGet(
                            webhookDeliveries.purgeTerminalBefore(now.minus(webhookRetention), 1_000));
                }
                generationJobsPurgedTotal.addAndGet(
                        jobRepositories.purgeTerminalBefore(now.minus(generationJobRetention), 1_000));
            } catch (RuntimeException ignored) {
                lifecycleCleanupErrorsTotal.incrementAndGet();
            }
        }, 1, 1, TimeUnit.HOURS);
    }

    /** @return 实际绑定地址；端口配置为 0 时可用于获取系统分配端口 */
    public InetSocketAddress getAddress() {
        return server.getAddress();
    }

    /** 停止服务并释放线程池、会话和持久化资源。 */
    @Override
    public void close() {
        server.stop(1);
        sessions.values().forEach(session -> session.server.close());
        sessions.clear();
        tenants.close();
        operationExecutor.shutdownNow();
        httpExecutor.shutdownNow();
        maintenanceExecutor.shutdownNow();
        if (webhookDispatcher != null) webhookDispatcher.close();
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        RequestIdentity identity = authenticate(exchange, "mcp:invoke");
        if (identity == null) {
            return;
        }
        if (!rateLimiter.allow(identity.bindingKey())) {
            exchange.getResponseHeaders().set("Retry-After", "60");
            sendText(exchange, 429, "rate limit exceeded");
            return;
        }
        cleanupExpiredSessions();
        switch (exchange.getRequestMethod()) {
            case "POST":
                handlePost(exchange, identity);
                break;
            case "GET":
                exchange.getResponseHeaders().set("Allow", "POST, DELETE");
                sendText(exchange, 405, "SSE listener is not enabled; use POST JSON responses");
                break;
            case "DELETE":
                deleteSession(exchange, identity);
                break;
            default:
                exchange.getResponseHeaders().set("Allow", "POST, GET, DELETE");
                sendText(exchange, 405, "method not allowed");
        }
    }

    private void handlePost(HttpExchange exchange, RequestIdentity identity) throws IOException {
        if (!acceptsMcp(exchange.getRequestHeaders().getFirst("Accept"))) {
            sendText(exchange, 406, "Accept must include application/json and text/event-stream");
            return;
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase().startsWith("application/json")) {
            sendText(exchange, 415, "Content-Type must be application/json");
            return;
        }
        final JsonNode message;
        try {
            message = mapper.readTree(readBounded(exchange.getRequestBody(), config.getMaxRequestBytes()));
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
            return;
        } catch (JsonProcessingException e) {
            sendJson(exchange, 400, jsonRpcError(-32700, "Parse error"));
            return;
        }
        boolean initialize = message != null && "initialize".equals(message.path("method").asText())
                && message.has("id");
        Session session;
        if (initialize) {
            if (exchange.getRequestHeaders().getFirst(SESSION_HEADER) != null) {
                sendText(exchange, 400, "initialize must not include MCP-Session-Id");
                return;
            }
            ExternalDocumentToolApplication application = tenants.require(identity.getTenantId());
            session = new Session(UUID.randomUUID().toString(), identity,
                    new McpJsonRpcServer(application, true, identity.getPrincipalId(),
                            identity.hasScope("artifacts:read:any")), clock.instant());
        } else {
            session = requireSession(exchange, identity);
            if (session == null || !validProtocolHeader(exchange, session)) {
                return;
            }
        }
        if (!concurrency.tryAcquire()) {
            sendText(exchange, 503, "server concurrency limit reached");
            return;
        }
        ObjectNode response;
        CompletableFuture<ObjectNode> future = null;
        try {
            future = CompletableFuture.supplyAsync(
                    () -> session.server.handle(message), operationExecutor);
            response = future.get(config.getRequestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (future != null) future.cancel(true);
            if (initialize) session.server.close();
            sendText(exchange, 504, "MCP operation timed out");
            return;
        } catch (RejectedExecutionException e) {
            if (initialize) session.server.close();
            sendText(exchange, 503, "MCP operation queue is full");
            return;
        } catch (InterruptedException e) {
            if (future != null) future.cancel(true);
            if (initialize) session.server.close();
            Thread.currentThread().interrupt();
            sendText(exchange, 503, "MCP operation interrupted");
            return;
        } catch (Exception e) {
            if (initialize) session.server.close();
            sendJson(exchange, 500, jsonRpcError(-32603, "Internal server error"));
            return;
        } finally {
            concurrency.release();
        }
        session.touch(clock.instant());
        if (initialize && response != null && !response.has("error")) {
            sessions.put(session.id, session);
            exchange.getResponseHeaders().set(SESSION_HEADER, session.id);
        }
        audit(identity, message.path("method").asText("unknown"),
                response != null && response.has("error") ? "ERROR" : "SUCCESS");
        if (response == null) {
            responseStatus.set(202);
            exchange.sendResponseHeaders(202, -1);
        } else {
            sendJson(exchange, 200, response);
        }
    }

    private void deleteSession(HttpExchange exchange, RequestIdentity identity) throws IOException {
        String id = exchange.getRequestHeaders().getFirst(SESSION_HEADER);
        Session session = id == null ? null : sessions.get(id);
        if (session == null) {
            sendText(exchange, 404, "MCP session not found");
            return;
        }
        if (!session.identity.bindingKey().equals(identity.bindingKey())) {
            sendText(exchange, 403, "MCP session belongs to another identity");
            return;
        }
        sessions.remove(id, session);
        session.server.close();
        responseStatus.set(204);
        exchange.sendResponseHeaders(204, -1);
    }

    private Session requireSession(HttpExchange exchange, RequestIdentity identity) throws IOException {
        String id = exchange.getRequestHeaders().getFirst(SESSION_HEADER);
        if (id == null || id.isEmpty()) {
            sendText(exchange, 400, "MCP-Session-Id is required after initialize");
            return null;
        }
        Session session = sessions.get(id);
        if (session == null) {
            sendText(exchange, 404, "MCP session not found or expired");
            return null;
        }
        if (!session.identity.bindingKey().equals(identity.bindingKey())) {
            sendText(exchange, 403, "MCP session belongs to another identity");
            return null;
        }
        return session;
    }

    private boolean validProtocolHeader(HttpExchange exchange, Session session) throws IOException {
        String actual = exchange.getRequestHeaders().getFirst(PROTOCOL_HEADER);
        if (actual == null || !actual.equals(session.server.getNegotiatedVersion())) {
            sendText(exchange, 400, PROTOCOL_HEADER + " must match negotiated version");
            return false;
        }
        return true;
    }

    private void handleArtifact(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        RequestIdentity identity = authenticateAny(exchange, "artifacts:read", "artifacts:read:any");
        if (identity == null) {
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String prefix = "/artifacts/";
        if (!path.startsWith(prefix) || path.length() <= prefix.length() || path.indexOf('/', prefix.length()) >= 0) {
            sendText(exchange, 404, "artifact not found");
            return;
        }
        String id;
        try {
            id = UUID.fromString(path.substring(prefix.length())).toString();
        } catch (IllegalArgumentException e) {
            sendText(exchange, 404, "artifact not found");
            return;
        }
        try {
            ResolvedExternalArtifact artifact = tenants.require(identity.getTenantId())
                    .readResource("omni-office://artifacts/" + id, identity.getPrincipalId(),
                            identity.hasScope("artifacts:read:any"));
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", artifact.getReference().getMediaType());
            headers.set("Content-Length", Long.toString(artifact.getReference().getSize()));
            headers.set("Content-Disposition", "attachment; filename=\"" + artifact.getReference().getFileName() + "\"");
            headers.set("X-Checksum-SHA256", artifact.getReference().getSha256());
            headers.set("Cache-Control", "private, no-store");
            responseStatus.set(200);
            exchange.sendResponseHeaders(200, artifact.getReference().getSize());
            try (OutputStream output = exchange.getResponseBody()) {
                Files.copy(artifact.getContentPath(), output);
            }
            audit(identity, "artifact.download", "SUCCESS");
            downloadsTotal.incrementAndGet();
        } catch (RuntimeException e) {
            sendText(exchange, 404, "artifact not found");
        }
    }

    private void handleSourceDocumentUpload(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendProblem(exchange, 405, "METHOD_NOT_ALLOWED", "POST is required");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        boolean importStyles = path.matches("/v1/source-documents/[0-9a-fA-F-]{36}/style-template");
        if (!importStyles && !"/v1/source-documents".equals(path)) {
            sendProblem(exchange, 404, "SOURCE_ENDPOINT_NOT_FOUND", "source document endpoint not found");
            return;
        }
        if (!validOrigin(exchange)) {
            sendProblem(exchange, 403, "INVALID_ORIGIN", "invalid Origin");
            return;
        }
        RequestIdentity identity = authenticate(exchange, "source-docx:upload");
        if (identity == null || !allow(identity, exchange)) return;
        if (!concurrency.tryAcquire()) {
            sendProblem(exchange, 503, "SOURCE_UPLOAD_BUSY", "source upload capacity is exhausted");
            return;
        }
        try {
            if (importStyles) {
                String id = path.substring("/v1/source-documents/".length(), path.lastIndexOf('/'));
                try {
                    String category = queryValue(exchange.getRequestURI().getRawQuery(), "category");
                    ObjectNode result = tenants.require(identity.getTenantId()).importReportStyles(
                            id, identity.getPrincipalId(), category == null ? "SRS" : category);
                    sendJson(exchange, 201, result);
                    audit(identity, "source_docx.import_styles", "SUCCESS");
                } catch (IllegalArgumentException e) {
                    sendProblem(exchange, 422, "STYLE_TEMPLATE_INVALID", safeMessage(e));
                } catch (RuntimeException e) {
                    sendProblem(exchange, 500, "STYLE_IMPORT_FAILED", "could not create the report style template");
                }
                return;
            }
            String mediaType = wordUploadMediaType(exchange);
            if (mediaType == null) return;
            try {
                byte[] source = readBounded(exchange.getRequestBody(), ExternalDocumentToolApplication.MAX_SOURCE_UPLOAD_BYTES);
                ExternalArtifactReference artifact = tenants.require(identity.getTenantId())
                        .uploadSourceWord(source, mediaType, identity.getPrincipalId());
                ObjectNode response = mapper.createObjectNode();
                response.put("sourceArtifactId", artifact.getArtifactId());
                response.put("resourceUri", artifact.getResourceUri());
                response.put("sha256", artifact.getSha256());
                response.put("size", artifact.getSize());
                sendJson(exchange, 201, response);
                audit(identity, "source_docx.upload", "SUCCESS");
            } catch (PayloadTooLargeException e) {
                sendProblem(exchange, 413, "SOURCE_TOO_LARGE", "source Word document exceeds 25 MiB");
            } catch (IllegalArgumentException e) {
                sendProblem(exchange, 422, "SOURCE_DOCX_INVALID", safeMessage(e));
            } catch (IllegalStateException e) {
                sendProblem(exchange, 500, "SOURCE_DOCX_UPLOAD_FAILED", "source Word upload failed");
            }
        } finally {
            concurrency.release();
        }
    }

    private String wordUploadMediaType(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim();
        if (ExternalDocumentToolApplication.DOCX_MEDIA_TYPE.equalsIgnoreCase(mediaType))
            return ExternalDocumentToolApplication.DOCX_MEDIA_TYPE;
        if (ExternalDocumentToolApplication.DOC_MEDIA_TYPE.equalsIgnoreCase(mediaType))
            return ExternalDocumentToolApplication.DOC_MEDIA_TYPE;
        sendProblem(exchange, 415, "UNSUPPORTED_MEDIA_TYPE", "请选择 DOC 或 DOCX 格式的 Word 文件");
        return null;
    }

    private void handleGenerationJobs(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String base = "/v1/generation-jobs";
        String suffix = path.length() <= base.length() ? "" : path.substring(base.length());
        try {
            if (suffix.isEmpty() || "/".equals(suffix)) {
                handleGenerationCollection(exchange);
                return;
            }
            String[] segments = suffix.substring(1).split("/");
            if (segments.length < 1 || segments.length > 2) {
                sendText(exchange, 404, "generation endpoint not found");
                return;
            }
            String jobId;
            try {
                jobId = UUID.fromString(segments[0]).toString();
            } catch (IllegalArgumentException e) {
                sendText(exchange, 404, "generation job not found");
                return;
            }
            if (segments.length == 1 && "GET".equals(exchange.getRequestMethod())) {
                RequestIdentity identity = authenticateAny(exchange, "generation:read", "generation:read:any");
                if (identity == null) return;
                sendJson(exchange, 200, jobNode(requireGeneration(identity).get(jobId,
                        identity.getPrincipalId(), identity.hasScope("generation:read:any"))));
                audit(identity, "generation.get", "SUCCESS");
                return;
            }
            if (segments.length == 2 && "cancel".equals(segments[1])
                    && "POST".equals(exchange.getRequestMethod())) {
                RequestIdentity identity = authenticateAny(exchange, "generation:cancel", "generation:cancel:any");
                if (identity == null) return;
                sendJson(exchange, 200, jobNode(requireGeneration(identity).cancel(jobId,
                        identity.getPrincipalId(), identity.hasScope("generation:cancel:any"))));
                audit(identity, "generation.cancel", "SUCCESS");
                return;
            }
            if (segments.length == 2 && ("approve".equals(segments[1]) || "reject".equals(segments[1]))
                    && "POST".equals(exchange.getRequestMethod())) {
                RequestIdentity identity = authenticate(exchange, "ai:review");
                if (identity == null || !allow(identity, exchange)) return;
                JsonNode body = readJsonBody(exchange);
                if (body == null) return;
                String comment = reviewComment(body);
                GenerationJobRecord job = "approve".equals(segments[1])
                        ? requireGeneration(identity).approveReview(jobId, identity.getPrincipalId(), comment)
                        : requireGeneration(identity).rejectReview(jobId, identity.getPrincipalId(), comment);
                sendJson(exchange, 200, jobNode(job));
                audit(identity, "generation.review." + segments[1], "SUCCESS");
                return;
            }
            if (segments.length == 2 && "artifacts".equals(segments[1])
                    && "GET".equals(exchange.getRequestMethod())) {
                RequestIdentity identity = authenticateAny(exchange, "generation:read", "generation:read:any");
                if (identity == null) return;
                GenerationJobRecord job = requireGeneration(identity).get(jobId,
                        identity.getPrincipalId(), identity.hasScope("generation:read:any"));
                ObjectNode result = mapper.createObjectNode();
                result.put("jobId", job.getJobId());
                ArrayNode artifacts = result.putArray("artifacts");
                job.getArtifacts().forEach(item -> artifacts.add(artifactNode(item)));
                sendJson(exchange, 200, result);
                audit(identity, "generation.artifacts", "SUCCESS");
                return;
            }
            exchange.getResponseHeaders().set("Allow", "GET, POST");
            sendText(exchange, 405, "method not allowed");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (JsonProcessingException e) {
            sendProblem(exchange, 400, "INVALID_JSON", "request body is not valid JSON");
        } catch (GenerationJobConflictException e) {
            sendProblem(exchange, 409, "GENERATION_JOB_CONFLICT", e.getMessage());
        } catch (GenerationQuotaExceededException e) {
            exchange.getResponseHeaders().set("Retry-After", "60");
            sendProblem(exchange, 429, "GENERATION_QUOTA_EXCEEDED", e.getMessage());
        } catch (DocumentSpecValidationException e) {
            sendDocumentValidationProblem(exchange, e);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("does not exist")) {
                sendProblem(exchange, 404, "GENERATION_JOB_NOT_FOUND", "generation job not found");
            } else {
                sendProblem(exchange, 400, "INVALID_GENERATION_REQUEST", safeMessage(e));
            }
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().contains("internal AI generation is not configured")) {
                sendProblem(exchange, 503, "AI_GENERATION_NOT_CONFIGURED",
                        "internal AI generation is not configured");
            } else {
                sendProblem(exchange, 500, "GENERATION_SERVICE_ERROR", "generation service failed");
            }
        }
    }

    private void handleGenerationCollection(HttpExchange exchange) throws IOException {
        if ("POST".equals(exchange.getRequestMethod())) {
            RequestIdentity identity = authenticate(exchange, "generation:create");
            if (identity == null) return;
            if (!allow(identity, exchange)) return;
            JsonNode request;
            try {
                request = readJsonBody(exchange);
            } catch (PayloadTooLargeException e) {
                sendText(exchange, 413, "request body is too large");
                return;
            } catch (JsonProcessingException e) {
                sendProblem(exchange, 400, "INVALID_JSON", "request body is not valid JSON");
                return;
            }
            if (request == null) return;
            String mode = request.path("mode").asText();
            if (mode.startsWith("AI_") && !identity.hasScope("ai:generate")) {
                sendText(exchange, 403, "insufficient scope: ai:generate");
                return;
            }
            GenerationJobRecord job = requireGeneration(identity).submit(identity.getPrincipalId(),
                    exchange.getRequestHeaders().getFirst("X-Correlation-Id"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"), request);
            exchange.getResponseHeaders().set("Location", "/v1/generation-jobs/" + job.getJobId());
            sendJson(exchange, 202, jobNode(job));
            audit(identity, "generation.submit", "SUCCESS");
            return;
        }
        if ("GET".equals(exchange.getRequestMethod())) {
            RequestIdentity identity = authenticateAny(exchange, "generation:read", "generation:read:any");
            if (identity == null || !allow(identity, exchange)) return;
            int limit = queryLimit(exchange.getRequestURI().getRawQuery());
            String statusValue = queryValue(exchange.getRequestURI().getRawQuery(), "status");
            GenerationJobStatus status = statusValue == null || statusValue.isBlank() ? null
                    : GenerationJobStatus.valueOf(statusValue);
            String cursor = queryValue(exchange.getRequestURI().getRawQuery(), "cursor");
            GenerationJobPage page = identity.hasScope("generation:read:any")
                    ? requireGeneration(identity).list(status, cursor, limit)
                    : requireGeneration(identity).listForPrincipal(identity.getPrincipalId(), status, cursor, limit);
            ArrayNode jobs = mapper.createArrayNode();
            page.getJobs().forEach(item -> jobs.add(jobNode(item)));
            ObjectNode result = mapper.createObjectNode();
            result.set("jobs", jobs);
            result.put("limit", limit);
            if (page.getNextCursor() != null) result.put("nextCursor", page.getNextCursor());
            sendJson(exchange, 200, result);
            audit(identity, "generation.list", "SUCCESS");
            return;
        }
        exchange.getResponseHeaders().set("Allow", "GET, POST");
        sendText(exchange, 405, "method not allowed");
    }

    private boolean allow(RequestIdentity identity, HttpExchange exchange) throws IOException {
        String key = identity.bindingKey();
        if (identity == PUBLIC_BROWSER) key += ":" + exchange.getRemoteAddress().getAddress().getHostAddress();
        if (rateLimiter.allow(key)) return true;
        exchange.getResponseHeaders().set("Retry-After", "60");
        sendText(exchange, 429, "rate limit exceeded");
        return false;
    }

    private void handleDocumentValidation(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        RequestIdentity identity = authenticate(exchange, "generation:create");
        if (identity == null || !allow(identity, exchange)) return;
        try {
            JsonNode document = readJsonBody(exchange);
            if (document == null) return;
            cn.bugstack.application.document.DocumentCostEstimate estimate =
                    tenants.require(identity.getTenantId()).estimateDocument(document, identity.getPrincipalId());
            ObjectNode result = mapper.createObjectNode();
            result.put("valid", true);
            result.put("schemaVersion", document.path("schemaVersion").asText());
            result.set("estimate", mapper.valueToTree(estimate));
            sendJson(exchange, 200, result);
            audit(identity, "document.validate", "SUCCESS");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (JsonProcessingException e) {
            sendProblem(exchange, 400, "INVALID_JSON", "request body is not valid JSON");
        } catch (DocumentSpecValidationException e) {
            sendDocumentValidationProblem(exchange, e);
        } catch (IllegalArgumentException e) {
            sendProblem(exchange, 422, "DOCUMENT_SPEC_INVALID", safeMessage(e));
        } catch (RuntimeException e) {
            sendProblem(exchange, 500, "VALIDATION_SERVICE_ERROR", "document validation failed");
        }
    }

    private void handleTemplateValidation(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        String prefix = "/v1/templates/";
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith(prefix)) {
            sendText(exchange, 404, "template endpoint not found");
            return;
        }
        String[] segments = path.substring(prefix.length()).split("/");
        if (segments.length != 4 || !"versions".equals(segments[1])
                || !"validate-data".equals(segments[3])) {
            sendText(exchange, 404, "template endpoint not found");
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        RequestIdentity identity = authenticate(exchange, "generation:create");
        if (identity == null || !allow(identity, exchange)) return;
        try {
            JsonNode data = readJsonBody(exchange);
            if (data == null) return;
            tenants.require(identity.getTenantId()).validateTemplateData(segments[0], segments[2], data);
            ObjectNode result = mapper.createObjectNode();
            result.put("valid", true);
            result.put("templateId", segments[0]);
            result.put("templateVersion", segments[2]);
            sendJson(exchange, 200, result);
            audit(identity, "template.validate-data", "SUCCESS");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (JsonProcessingException e) {
            sendProblem(exchange, 400, "INVALID_JSON", "request body is not valid JSON");
        } catch (DocumentTemplateValidationException e) {
            sendTemplateValidationProblem(exchange, e);
        } catch (IllegalArgumentException e) {
            sendProblem(exchange, 422, "TEMPLATE_DATA_INVALID", safeMessage(e));
        } catch (RuntimeException e) {
            sendProblem(exchange, 500, "VALIDATION_SERVICE_ERROR", "template data validation failed");
        }
    }

    private void handleTemplateManagement(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        String base = "/v1/admin/templates";
        String path = exchange.getRequestURI().getPath();
        String suffix = path.length() <= base.length() ? "" : path.substring(base.length());
        try {
            if (suffix.isEmpty() || "/".equals(suffix)) {
                handleTemplateManagementCollection(exchange);
                return;
            }
            String[] segments = suffix.substring(1).split("/");
            if (segments.length == 2 && "compare".equals(segments[1])
                    && "GET".equals(exchange.getRequestMethod())) {
                RequestIdentity identity = authenticate(exchange, "templates:read");
                if (identity == null || !allow(identity, exchange)) return;
                String from = requiredQuery(exchange, "fromVersion");
                String to = requiredQuery(exchange, "toVersion");
                SchemaCompatibilityResult comparison = templateManagement(identity)
                        .compare(segments[0], from, to);
                ObjectNode result = mapper.createObjectNode();
                result.put("templateId", segments[0]);
                result.put("fromVersion", from);
                result.put("toVersion", to);
                result.put("backwardCompatible", comparison.isCompatible());
                ArrayNode violations = result.putArray("violations");
                comparison.getViolations().forEach(violations::add);
                sendJson(exchange, 200, result);
                audit(identity, "template.compare", "SUCCESS");
                return;
            }
            if (segments.length >= 3 && "versions".equals(segments[1])) {
                String templateId = segments[0];
                String version = segments[2];
                if (segments.length == 3 && "GET".equals(exchange.getRequestMethod())) {
                    RequestIdentity identity = authenticate(exchange, "templates:read");
                    if (identity == null || !allow(identity, exchange)) return;
                    sendJson(exchange, 200, templateRevisionNode(
                            templateManagement(identity).get(templateId, version)));
                    audit(identity, "template.get", "SUCCESS");
                    return;
                }
                if (segments.length == 4 && "POST".equals(exchange.getRequestMethod())) {
                    handleTemplateAction(exchange, templateId, version, segments[3]);
                    return;
                }
            }
            sendText(exchange, 404, "template management endpoint not found");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (JsonProcessingException e) {
            sendProblem(exchange, 400, "INVALID_JSON", "request body is not valid JSON");
        } catch (DocumentTemplateValidationException e) {
            sendTemplateValidationProblem(exchange, e);
        } catch (TemplateWorkflowConflictException e) {
            sendProblem(exchange, 409, "TEMPLATE_STATE_CONFLICT", safeMessage(e));
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("does not exist")) {
                sendProblem(exchange, 404, "TEMPLATE_NOT_FOUND", "template version not found");
            } else {
                sendProblem(exchange, 400, "INVALID_TEMPLATE_REQUEST", safeMessage(e));
            }
        } catch (RuntimeException e) {
            sendProblem(exchange, 500, "TEMPLATE_MANAGEMENT_ERROR", "template management failed");
        }
    }

    private void handleTemplateManagementCollection(HttpExchange exchange)
            throws IOException, PayloadTooLargeException, JsonProcessingException {
        if ("GET".equals(exchange.getRequestMethod())) {
            RequestIdentity identity = authenticate(exchange, "templates:read");
            if (identity == null || !allow(identity, exchange)) return;
            String statusValue = queryValue(exchange.getRequestURI().getRawQuery(), "status");
            TemplateLifecycleStatus status = statusValue == null ? null
                    : TemplateLifecycleStatus.valueOf(statusValue);
            int limit = queryLimit(exchange.getRequestURI().getRawQuery());
            ArrayNode revisions = mapper.createArrayNode();
            templateManagement(identity).list(status, limit)
                    .forEach(item -> revisions.add(templateRevisionNode(item)));
            ObjectNode result = mapper.createObjectNode();
            result.set("templates", revisions);
            result.put("limit", limit);
            sendJson(exchange, 200, result);
            audit(identity, "template.list", "SUCCESS");
            return;
        }
        if ("POST".equals(exchange.getRequestMethod())) {
            RequestIdentity identity = authenticate(exchange, "templates:write");
            if (identity == null || !allow(identity, exchange)) return;
            JsonNode body = readJsonBody(exchange);
            if (body == null) return;
            TemplateRevision created = templateManagement(identity)
                    .createDraft(body, identity.getPrincipalId());
            String templateId = created.getTemplate().getTemplateId();
            String version = created.getTemplate().getVersion();
            exchange.getResponseHeaders().set("Location", "/v1/admin/templates/" + templateId
                    + "/versions/" + version);
            sendJson(exchange, 201, templateRevisionNode(created));
            audit(identity, "template.create", "SUCCESS");
            return;
        }
        exchange.getResponseHeaders().set("Allow", "GET, POST");
        sendText(exchange, 405, "method not allowed");
    }

    private void handleTemplateAction(HttpExchange exchange, String templateId, String version,
                                      String action)
            throws IOException, PayloadTooLargeException, JsonProcessingException {
        String scope = "submit".equals(action) ? "templates:write" : "templates:review";
        RequestIdentity identity = authenticate(exchange, scope);
        if (identity == null || !allow(identity, exchange)) return;
        TemplateManagementApplication management = templateManagement(identity);
        TemplateRevision result;
        if ("submit".equals(action)) {
            result = management.submit(templateId, version, identity.getPrincipalId());
        } else {
            JsonNode body = readJsonBody(exchange);
            if (body == null) return;
            String comment = optionalComment(body, "approve".equals(action));
            switch (action) {
                case "approve":
                    result = management.approve(templateId, version, identity.getPrincipalId(), comment,
                            body.path("sampleData"));
                    break;
                case "reject":
                    result = management.reject(templateId, version, identity.getPrincipalId(), comment);
                    break;
                case "retire":
                    result = management.retire(templateId, version, identity.getPrincipalId(), comment);
                    break;
                default:
                    sendText(exchange, 404, "template action not found");
                    return;
            }
        }
        sendJson(exchange, 200, templateRevisionNode(result));
        audit(identity, "template." + action, "SUCCESS");
    }

    private TemplateManagementApplication templateManagement(RequestIdentity identity) {
        return tenants.requireTemplateManagement(identity.getTenantId());
    }

    private ObjectNode templateRevisionNode(TemplateRevision revision) {
        return mapper.valueToTree(revision);
    }

    private String optionalComment(JsonNode body, boolean allowSampleData) {
        if (!body.isObject()) throw new IllegalArgumentException("template action body must be an object");
        java.util.Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!"comment".equals(field) && !(allowSampleData && "sampleData".equals(field))) {
                throw new IllegalArgumentException("template action body contains an unexpected field");
            }
        }
        if (!body.has("comment") || body.path("comment").isNull()) return null;
        if (!body.path("comment").isTextual()) {
            throw new IllegalArgumentException("template action comment must be text");
        }
        return body.path("comment").asText();
    }

    private String reviewComment(JsonNode body) {
        if (!body.isObject()) throw new IllegalArgumentException("AI review body must be an object");
        java.util.Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            if (!"comment".equals(fields.next())) {
                throw new IllegalArgumentException("AI review body contains an unexpected field");
            }
        }
        if (!body.has("comment") || body.path("comment").isNull()) return null;
        if (!body.path("comment").isTextual()) {
            throw new IllegalArgumentException("AI review comment must be text");
        }
        return body.path("comment").asText();
    }

    private JsonNode readJsonBody(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase().startsWith("application/json")) {
            sendText(exchange, 415, "Content-Type must be application/json");
            return null;
        }
        return mapper.readTree(readBounded(exchange.getRequestBody(), config.getMaxRequestBytes()));
    }

    private void handleWebhookDeliveries(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        if (webhookDeliveries == null) {
            sendProblem(exchange, 404, "WEBHOOK_NOT_CONFIGURED", "webhook delivery is not configured");
            return;
        }
        try {
            String base = "/v1/webhook-deliveries";
            String path = exchange.getRequestURI().getPath();
            String suffix = path.length() <= base.length() ? "" : path.substring(base.length());
            if (!suffix.isEmpty() && !"/".equals(suffix)) {
                String[] segments = suffix.substring(1).split("/");
                if (segments.length == 2 && "redrive".equals(segments[1])
                        && "POST".equals(exchange.getRequestMethod())) {
                    RequestIdentity identity = authenticate(exchange, "webhook:redrive");
                    if (identity == null || !allow(identity, exchange)) return;
                    String eventId = UUID.fromString(segments[0]).toString();
                    WebhookDeliveryRecord redriven = webhookDeliveries.redrive(
                            identity.getTenantId(), eventId, clock.instant(), 5);
                    sendJson(exchange, 200, webhookDeliveryNode(redriven));
                    audit(identity, "webhook.delivery.redrive", "SUCCESS");
                    return;
                }
                sendText(exchange, 404, "webhook delivery endpoint not found");
                return;
            }
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                sendText(exchange, 405, "method not allowed");
                return;
            }
            RequestIdentity identity = authenticate(exchange, "webhook:read");
            if (identity == null || !allow(identity, exchange)) return;
            int limit = queryLimit(exchange.getRequestURI().getRawQuery());
            ObjectNode result = mapper.createObjectNode();
            ArrayNode deliveries = result.putArray("deliveries");
            webhookDeliveries.list(identity.getTenantId(), limit)
                    .forEach(item -> deliveries.add(webhookDeliveryNode(item)));
            result.put("limit", limit);
            sendJson(exchange, 200, result);
            audit(identity, "webhook.deliveries.list", "SUCCESS");
        } catch (IllegalArgumentException e) {
            sendProblem(exchange, 400, "INVALID_WEBHOOK_QUERY", safeMessage(e));
        } catch (IllegalStateException e) {
            sendProblem(exchange, 409, "WEBHOOK_REDRIVE_CONFLICT", safeMessage(e));
        }
    }

    private void handleOperationsSummary(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!validOrigin(exchange)) {
            sendText(exchange, 403, "invalid Origin");
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        RequestIdentity identity = authenticate(exchange, "operations:read");
        if (identity == null || !allow(identity, exchange)) return;
        ObjectNode value = mapper.createObjectNode();
        value.put("tenantId", identity.getTenantId());
        value.put("time", clock.instant().toString());
        value.put("startedAt", serviceStartedAt.toString());
        ObjectNode checks = value.putObject("checks");
        tenants.readinessChecks().forEach(checks::put);
        ObjectNode jobs = value.putObject("generationJobs");
        tenants.generationCounts(identity.getTenantId()).forEach((status, count) ->
                jobs.put(status.name(), count));
        ObjectNode webhooks = value.putObject("webhookDeliveries");
        if (webhookDeliveries != null) {
            webhookDeliveries.countsByStatus(identity.getTenantId()).forEach((status, count) ->
                    webhooks.put(status.name(), count));
        }
        sendJson(exchange, 200, value);
        audit(identity, "operations.summary", "SUCCESS");
    }

    private ObjectNode webhookDeliveryNode(WebhookDeliveryRecord record) {
        ObjectNode value = mapper.createObjectNode();
        value.put("eventId", record.getEventId());
        value.put("eventType", record.getEventType());
        value.put("webhookId", record.getWebhookId());
        value.put("jobId", record.getJobId());
        value.put("status", record.getStatus().name());
        value.put("attemptCount", record.getAttemptCount());
        value.put("maxAttempts", record.getMaxAttempts());
        if (record.getResponseStatus() != null) value.put("responseStatus", record.getResponseStatus());
        if (record.getLastError() != null) value.put("lastError", record.getLastError());
        if (record.getNextAttemptAt() != null) value.put("nextAttemptAt", record.getNextAttemptAt().toString());
        value.put("createdAt", record.getCreatedAt().toString());
        value.put("updatedAt", record.getUpdatedAt().toString());
        if (record.getDeliveredAt() != null) value.put("deliveredAt", record.getDeliveredAt().toString());
        return value;
    }

    private GenerationJobApplication requireGeneration(RequestIdentity identity) {
        return tenants.requireGeneration(identity.getTenantId());
    }

    private ObjectNode jobNode(GenerationJobRecord job) {
        ObjectNode value = mapper.createObjectNode();
        value.put("jobId", job.getJobId());
        value.put("tenantId", job.getTenantId());
        value.put("principalId", job.getPrincipalId());
        value.put("correlationId", job.getCorrelationId());
        value.put("mode", job.getMode().name());
        value.put("status", job.getStatus().name());
        if (job.getCurrentStage() != null) value.put("currentStage", job.getCurrentStage().name());
        value.put("attemptCount", job.getAttemptCount());
        value.put("maxAttempts", job.getMaxAttempts());
        if (job.getRequest() != null && job.getRequest().has("webhookId")) {
            value.put("webhookId", job.getRequest().path("webhookId").asText());
        }
        if (job.getTerminalEventId() != null) value.put("terminalEventId", job.getTerminalEventId());
        if (job.getDraftId() != null) value.put("draftId", job.getDraftId());
        if (job.getTerminalEventQueuedAt() != null) {
            value.put("terminalEventQueuedAt", job.getTerminalEventQueuedAt().toString());
        }
        value.put("createdAt", job.getCreatedAt().toString());
        value.put("updatedAt", job.getUpdatedAt().toString());
        if (job.getStartedAt() != null) value.put("startedAt", job.getStartedAt().toString());
        if (job.getStageStartedAt() != null) value.put("stageStartedAt", job.getStageStartedAt().toString());
        if (job.getDeadlineAt() != null) value.put("deadlineAt", job.getDeadlineAt().toString());
        if (job.getCompletedAt() != null) value.put("completedAt", job.getCompletedAt().toString());
        if (job.getErrorCode() != null) value.put("errorCode", job.getErrorCode());
        if (job.getErrorMessage() != null) value.put("errorMessage", job.getErrorMessage());
        ArrayNode artifacts = value.putArray("artifacts");
        job.getArtifacts().forEach(item -> artifacts.add(artifactNode(item)));
        return value;
    }

    private ObjectNode artifactNode(GenerationArtifact artifact) {
        ObjectNode value = mapper.createObjectNode();
        value.put("artifactId", artifact.getArtifactId());
        value.put("resourceUri", artifact.getResourceUri());
        value.put("fileName", artifact.getFileName());
        value.put("mediaType", artifact.getMediaType());
        value.put("size", artifact.getSize());
        value.put("sha256", artifact.getSha256());
        if (artifact.getCreatedAt() != null) value.put("createdAt", artifact.getCreatedAt().toString());
        if (artifact.getExpiresAt() != null) value.put("expiresAt", artifact.getExpiresAt().toString());
        return value;
    }

    private int queryLimit(String query) {
        if (query == null || query.isBlank()) return 20;
        for (String item : query.split("&")) {
            String[] parts = item.split("=", 2);
            if (parts.length == 2 && "limit".equals(parts[0])) {
                try {
                    int value = Integer.parseInt(parts[1]);
                    if (value < 1 || value > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
                    return value;
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("limit must be an integer", e);
                }
            }
        }
        return 20;
    }

    private String requiredQuery(HttpExchange exchange, String name) {
        String value = queryValue(exchange.getRequestURI().getRawQuery(), name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("query parameter is required: " + name);
        }
        return value;
    }

    private int requiredIndex(HttpExchange exchange, String name) {
        String value = requiredQuery(exchange, name);
        try {
            int index = Integer.parseInt(value);
            if (index >= 0) return index;
        } catch (NumberFormatException ignored) {
            // Report the same parameter error for non-integers and indices outside the supported range.
        }
        throw new IllegalArgumentException(name + " 必须是从 0 开始的整数");
    }

    private String queryValue(String query, String name) {
        if (query == null || query.isBlank()) return null;
        for (String item : query.split("&")) {
            String[] parts = item.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return parts.length == 1 ? ""
                        : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private void sendProblem(HttpExchange exchange, int status, String code, String detail) throws IOException {
        ObjectNode value = mapper.createObjectNode();
        value.put("status", status);
        value.put("code", code);
        value.put("detail", detail);
        sendJson(exchange, status, value);
    }

    private void sendDocumentValidationProblem(HttpExchange exchange,
                                               DocumentSpecValidationException error) throws IOException {
        ObjectNode value = problemNode(422, "DOCUMENT_SPEC_INVALID", "DocumentSpec validation failed");
        ArrayNode violations = value.putArray("violations");
        for (DocumentSpecViolation item : error.getViolations()) {
            violations.addObject().put("path", item.getPath()).put("code", item.getCode())
                    .put("message", item.getMessage());
        }
        sendJson(exchange, 422, value);
    }

    private void sendTemplateValidationProblem(HttpExchange exchange,
                                               DocumentTemplateValidationException error) throws IOException {
        ObjectNode value = problemNode(422, "TEMPLATE_DATA_INVALID", "Template data validation failed");
        ArrayNode violations = value.putArray("violations");
        for (DocumentTemplateViolation item : error.getViolations()) {
            violations.addObject().put("path", item.getPath()).put("code", item.getCode())
                    .put("message", item.getMessage());
        }
        sendJson(exchange, 422, value);
    }

    private ObjectNode problemNode(int status, String code, String detail) {
        ObjectNode value = mapper.createObjectNode();
        value.put("status", status);
        value.put("code", code);
        value.put("detail", detail);
        return value;
    }

    private void agentPage(HttpExchange exchange) throws IOException {
        String path=exchange.getRequestURI().getPath();
        if(!exchange.getRequestMethod().equals("GET")) {sendText(exchange,405,"method not allowed");return;}
        if(path.equals("/report-agent")){
            String query=exchange.getRequestURI().getRawQuery();
            exchange.getResponseHeaders().set("Location","/report-agent/"+(query==null?"":"?"+query));
            responseStatus.set(302);exchange.sendResponseHeaders(302,-1);exchange.close();return;
        }
        if(!path.matches("/report-agent/(?:index\\.html|acceptance\\.html|app\\.css|library\\.css|workflow\\.js|exercise\\.js|template-plan\\.js|app\\.js)?")){sendText(exchange,404,"not found");return;}
        String file=path.endsWith("/")?path+"index.html":path;
        try(var in=getClass().getResourceAsStream(file)){
            if(in==null){sendText(exchange,404,"not found");return;}
            byte[] bytes=in.readAllBytes();
            String mime=file.endsWith(".html")?"text/html":file.endsWith(".js")?"text/javascript":"text/css";
            exchange.getResponseHeaders().set("Content-Type",mime+"; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control","no-cache");
            responseStatus.set(200);exchange.sendResponseHeaders(200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        }
    }

    private void agentApi(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        String path=exchange.getRequestURI().getPath().substring("/v1/report-agent".length()), method=exchange.getRequestMethod();
        var identity=wordFormatIdentity(exchange,method.equals("GET")?"templates:read":"templates:write");
        if(identity==null || !allow(identity,exchange))return;
        boolean limited=!method.equals("GET");
        if(limited && !concurrency.tryAcquire()){sendProblem(exchange,503,"REPORT_BUSY","报告服务正忙，请稍后重试");return;}
        try {
            var agent=tenants.require(identity.getTenantId()).reportAgent();
            exchange.getResponseHeaders().set("Cache-Control","no-store");
            if(method.equals("POST") && path.equals("/materials")){
                String filename=requiredQuery(exchange,"filename");
                sendJson(exchange,201,agent.upload(filename,readBounded(exchange.getRequestBody(),ExternalDocumentToolApplication.MAX_SOURCE_UPLOAD_BYTES)));
                return;
            }
            JsonNode body=mapper.createObjectNode();
            if(method.equals("PUT") || method.equals("POST") || method.equals("DELETE")){
                String contentType=exchange.getRequestHeaders().getFirst("Content-Type");
                if(contentType==null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")){
                    sendProblem(exchange,415,"JSON_REQUIRED","请提交 JSON 数据");return;
                }
                int limit=method.equals("PUT")?48*1024*1024:config.getMaxRequestBytes();
                body=mapper.readTree(readBounded(exchange.getRequestBody(),limit));
                if(body==null || !body.isObject())throw new IllegalArgumentException("需要 JSON 对象");
            }
            var result=cn.bugstack.application.reportagent.AgentRoutes.dispatch(agent,path,method,body);
            if(result.file==null){sendJson(exchange,result.status,result.json);return;}
            boolean pdf=path.endsWith(".pdf");
            boolean workbook=path.endsWith(".xlsx");
            exchange.getResponseHeaders().set("Content-Type",pdf?"application/pdf":workbook?"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet":ExternalDocumentToolApplication.DOCX_MEDIA_TYPE);
            String filename=path.contains("/artifacts/")?path.substring(path.lastIndexOf('/')+1):pdf?"report.pdf":"report.docx";
            if(path.startsWith("/authoring/") && path.contains("/versions/"))
                filename="SRS-"+path.split("/")[4]+(pdf?".pdf":".docx");
            if(path.startsWith("/authoring/") && path.contains("/working/"))
                filename="SRS-draft-"+path.split("/")[4]+(pdf?".pdf":".docx");
            String disposition=(pdf?"inline":"attachment")+"; filename=\""+filename+"\"";
            String artifactName=cn.bugstack.application.reportagent.AgentRoutes.artifactFilename(path);
            if(artifactName!=null)disposition+="; filename*=UTF-8''"+java.net.URLEncoder.encode(artifactName,java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Disposition",disposition);
            responseStatus.set(200);exchange.sendResponseHeaders(200,result.file.length);
            try(var out=exchange.getResponseBody()){out.write(result.file);}
        }catch(PayloadTooLargeException e){sendProblem(exchange,413,"TOO_LARGE","材料或正文超过大小上限");
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){sendProblem(exchange,400,"INVALID_JSON","无法识别 JSON 格式");
        }catch(java.nio.file.NoSuchFileException e){sendProblem(exchange,404,"NOT_FOUND","没有找到对应材料、报告或版本");
        }catch(java.util.ConcurrentModificationException e){sendProblem(exchange,409,"REVISION_CONFLICT",e.getMessage());
        }catch(IllegalArgumentException e){sendProblem(exchange,422,"INVALID_REPORT",safeMessage(e));
        }catch(cn.bugstack.application.ai.ModelTimeoutException e){
            sendProblem(exchange,504,"REPORT_MODEL_TIMEOUT","模型摘编超时，可以从当前报告方案重新生成。");
        }catch(IllegalStateException e){sendProblem(exchange,503,"REPORT_UNAVAILABLE",safeMessage(e));
        }catch(IOException e){
            if(responseStatus.get()!=null && responseStatus.get()==200)throw e;
            java.util.logging.Logger.getLogger(getClass().getName()).log(java.util.logging.Level.WARNING,"Report agent I/O failure",e);
            sendProblem(exchange,422,"REPORT_IO","无法解析材料或完成报告排版");
        }finally{if(limited)concurrency.release();}
    }

    private void wordStyleEditor(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        boolean content = path.startsWith("/word-content-templates");
        String page = content ? "/word-content-templates" : "/word-style-templates";
        boolean stylesheet = content && (page + "/workspace.css").equals(path);
        boolean viewer=content && java.util.Set.of(page+"/pages.js",page+"/reports.js",page+"/edit-plans.js",page+"/recognized.html",page+"/agent-links.js",
                page+"/recognized.js",page+"/pdf/pdf.min.mjs",page+"/pdf/pdf.worker.min.mjs").contains(path);
        if (!page.equals(path) && !(page + "/editor.js").equals(path) && !stylesheet && !viewer) {
            sendText(exchange, 404, "not found"); return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) { sendText(exchange, 405, "method not allowed"); return; }
        boolean script = path.endsWith(".js") || path.endsWith(".mjs");
        String filename = page.equals(path) ? "index.html" : path.substring(page.length()+1);
        String mime = stylesheet ? "text/css" : script ? "text/javascript" : "text/html";
        String resource = filename.startsWith("pdf/") ? "/vendor/pdfjs/" + filename.substring(4)
                : (content ? "/word-content/" : "/word-styles/editor/") + filename;
        try (InputStream in = McpHttpServer.class.getResourceAsStream(resource)) {
            byte[] bytes = java.util.Objects.requireNonNull(in).readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", mime + "; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            responseStatus.set(200);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        }
    }

    /**
     * 处理报告草稿、定版、预览与下载。原件和报告使用同一浏览器身份及租户边界；
     * 下载只读取已发布的文件，模型不可用时仍可下载已有审阅版。
     * @param exchange 已由观测中间件接管的 HTTP 请求
     * @throws IOException 客户端断连或协议响应无法写入
     */
    private void wordReports(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        String path=exchange.getRequestURI().getPath(), base="/v1/word-reports";
        String suffix=path.substring(base.length());
        if (!suffix.matches("(?:/[a-f0-9-]{36}(?:/(?:generate|material-review|edit-scope|edit-plans(?:/[a-f0-9-]{36}(?:/(?:apply|preview\\.pdf|document\\.docx))?)?|versions(?:/[1-9][0-9]{0,8}/(?:preview\\.pdf|document\\.docx))?))?)?")) {
            sendProblem(exchange,404,"REPORT_ENDPOINT_NOT_FOUND","报告地址不存在"); return;
        }
        String method=exchange.getRequestMethod();
        String[] parts=suffix.split("/");
        boolean collection=suffix.isEmpty(), detail=parts.length==2;
        boolean plans=parts.length>=3 && "edit-plans".equals(parts[2]);
        boolean editScope=parts.length==3 && "edit-scope".equals(parts[2]);
        boolean applyPlan=plans && parts.length==5 && "apply".equals(parts[4]);
        boolean artifact=parts.length==5 && !applyPlan;
        boolean materialReview=parts.length==3 && "material-review".equals(parts[2]);
        String allowed=plans?(parts.length==3?"GET, POST":applyPlan?"POST":"GET")
                :collection || materialReview?"GET, POST":detail?"GET, PUT":(artifact||editScope)?"GET":"POST";
        if (!java.util.Arrays.asList(allowed.split(", ")).contains(method)) {
            exchange.getResponseHeaders().set("Allow",allowed);
            sendProblem(exchange,405,"METHOD_NOT_ALLOWED","此地址不支持当前操作"); return;
        }
        boolean get="GET".equals(method);
        var identity=wordFormatIdentity(exchange,get?"templates:read":"templates:write");
        if (identity==null || !allow(identity,exchange)) return;
        boolean expensive=materialReview || (!get && !detail);
        if (expensive && !concurrency.tryAcquire()) { sendProblem(exchange,503,"REPORT_BUSY","正在处理其他报告，请稍后重试");return; }
        try {
            var reports=tenants.require(identity.getTenantId()).wordContents().reports();
            exchange.getResponseHeaders().set("Cache-Control","no-store");
            if (artifact) {
                boolean pdf="preview.pdf".equals(parts[4]);
                var file=plans?reports.editPlans().artifact(parts[1],parts[3],pdf):reports.artifact(parts[1],Integer.parseInt(parts[3]),pdf);
                exchange.getResponseHeaders().set("Content-Type",pdf?"application/pdf":ExternalDocumentToolApplication.DOCX_MEDIA_TYPE);
                if (!pdf) exchange.getResponseHeaders().set("Content-Disposition",plans?"attachment; filename=\"candidate.docx\"":"attachment; filename=\"report-v"+parts[3]+".docx\"");
                try (var channel=java.nio.channels.FileChannel.open(file)) {
                    responseStatus.set(200);
                    exchange.sendResponseHeaders(200,channel.size());
                    try (var out=exchange.getResponseBody()) { java.nio.channels.Channels.newInputStream(channel).transferTo(out); }
                }
            } else if (get && editScope) {
                sendJson(exchange,200,reports.editPlans().scope(parts[1]));
            } else if (get && plans) {
                sendJson(exchange,200,parts.length==3?mapper.createObjectNode().set("plans",reports.editPlans().list(parts[1]))
                        :reports.editPlans().get(parts[1],parts[3]));
            } else if (get && materialReview) {
                sendJson(exchange,200,reports.materialReview(parts[1]));
            } else if (get) {
                sendJson(exchange,200,collection?mapper.createObjectNode().set("reports",reports.list()):reports.read(parts[1]));
            } else {
                JsonNode body=readJsonBody(exchange);
                if(body==null) return;
                if(!body.isObject()) throw new IllegalArgumentException("请求应为 JSON 对象");
                if(plans) sendJson(exchange,applyPlan?200:202,applyPlan?reports.editPlans().apply(parts[1],parts[3],body)
                        :reports.editPlans().create(parts[1],body));
                else if(collection) sendJson(exchange,201,reports.create(body.path("sourceId").asText(),body.path("name").asText()));
                else if(detail) sendJson(exchange,200,reports.save(parts[1],body));
                else if(materialReview) sendJson(exchange,200,reports.supplementMaterial(parts[1],body));
                else if("generate".equals(parts[2])) sendJson(exchange,200,reports.generate(parts[1],body));
                else sendJson(exchange,201,reports.publish(parts[1],body));
            }
        } catch (PayloadTooLargeException e) {
            sendProblem(exchange,413,"REPORT_REQUEST_TOO_LARGE","提交的报告资料过大");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            sendProblem(exchange,400,"REPORT_INVALID_JSON","请求必须是有效的 JSON");
        } catch (java.util.ConcurrentModificationException e) {
            sendProblem(exchange,409,"REPORT_REVISION_CONFLICT",e.getMessage());
        } catch (java.nio.file.NoSuchFileException e) {
            sendProblem(exchange,404,"REPORT_NOT_FOUND","指定的原件、报告或版本不存在");
        } catch (IllegalArgumentException e) {
            sendProblem(exchange,422,"REPORT_INVALID_INPUT",safeMessage(e));
        } catch (IllegalStateException e) {
            java.util.logging.Logger.getLogger(getClass().getName()).log(java.util.logging.Level.WARNING,"报告生成或快照校验失败",e);
            sendProblem(exchange,503,"REPORT_GENERATION_UNAVAILABLE","暂时无法生成，请核对模型配置、资料和所选样表后重试");
        } catch (IOException e) {
            java.util.logging.Logger.getLogger(getClass().getName()).log(java.util.logging.Level.WARNING,"报告文件读写或排版失败",e);
            if(responseStatus.get()!=null && responseStatus.get()==200 && artifact) throw e;
            sendProblem(exchange,500,"REPORT_STORAGE_FAILED","报告文件读取、保存或排版失败");
        } finally { if(expensive) concurrency.release(); }
    }

    private void wordContentTemplates(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        String base = "/v1/word-content-templates";
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        boolean upload = path.equals(base + "/import");
        boolean report = path.matches(base + "/[a-f0-9-]{36}/(export|draft)");
        boolean style=path.matches(base+"/[a-f0-9-]{36}/paragraph-style");
        boolean preview=path.matches(base+"/[a-f0-9-]{36}/preview(\\.pdf)?");
        boolean delete="DELETE".equals(method) && path.matches(base+"/[a-f0-9-]{36}");
        if (!delete && !(style ? "PUT" : upload || report ? "POST" : "GET").equals(method)) { sendText(exchange, 405, "method not allowed"); return; }
        RequestIdentity identity = wordFormatIdentity(exchange, upload || style || delete ? "templates:write" : "templates:read");
        if (identity == null || !allow(identity, exchange)) return;
        var library = tenants.require(identity.getTenantId()).wordContents();
        if (path.matches(base + "/[a-f0-9-]{36}/recognized-styles")) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            String id = path.substring(base.length() + 1, path.lastIndexOf('/'));
            ObjectNode result;
            try {
                String query = exchange.getRequestURI().getRawQuery();
                String anchor = queryValue(query, "anchor"), table = queryValue(query, "table");
                if (anchor != null && anchor.isBlank() || table != null && table.isBlank()
                        || anchor == null && table == null)
                    throw new IllegalArgumentException("请选择段落或表格单元格");
                if (table == null && (queryValue(query,"row") != null || queryValue(query,"column") != null))
                    throw new IllegalArgumentException("指定行列时需要表格锚点");
                result = library.recognitionStyles(id, anchor, table, table == null ? 0 : requiredIndex(exchange,"row"),
                        table == null ? 0 : requiredIndex(exchange,"column"));
            } catch (IllegalArgumentException e) {
                sendProblem(exchange, 400, "INVALID_STYLE_QUERY", safeMessage(e));
                return;
            } catch (java.nio.file.NoSuchFileException e) {
                sendProblem(exchange, 404, "RECOGNITION_NOT_FOUND", "找不到该内容模板的识别记录");
                return;
            } catch (UnsupportedOperationException e) {
                sendProblem(exchange, 501, "STYLE_QUERY_UNSUPPORTED", "当前存储提供方不支持查询识别样式");
                return;
            } catch (IOException e) {
                java.util.logging.Logger.getLogger(getClass().getName()).log(java.util.logging.Level.WARNING, "识别样式读取失败", e);
                sendProblem(exchange, 500, "STYLE_QUERY_FAILED", "无法读取已存储的识别样式");
                return;
            }
            sendJson(exchange, 200, result);
            return;
        }
        if(style || preview) {
            String id=path.substring(base.length()+1,base.length()+37);
            if(!concurrency.tryAcquire()) { sendProblem(exchange,503,"PREVIEW_BUSY","正在处理其他文档，请稍后重试");return; }
            try {
                exchange.getResponseHeaders().set("Cache-Control","no-store");
                if(style) {
                    JsonNode request=readJsonBody(exchange);
                    if(request!=null) sendJson(exchange,200,library.saveParagraphStyle(id,request));
                } else if(path.endsWith(".pdf")) {
                    String revision=queryValue(exchange.getRequestURI().getRawQuery(),"revision");
                    byte[] bytes=library.previewPdf(id,Integer.parseInt(revision));
                    exchange.getResponseHeaders().set("Content-Type","application/pdf");
                    responseStatus.set(200);
                    exchange.sendResponseHeaders(200,bytes.length);
                    try(var out=exchange.getResponseBody()) { out.write(bytes); }
                } else sendJson(exchange,200,library.preview(id));
            } catch(java.util.ConcurrentModificationException e) {
                sendProblem(exchange,409,"STYLE_CONFLICT",e.getMessage());
            } catch(java.nio.file.NoSuchFileException e) {
                sendProblem(exchange,404,"TEMPLATE_NOT_FOUND","内容模板不存在");
            } catch(PayloadTooLargeException e) {
                sendText(exchange,413,"request body is too large");
            } catch(com.fasterxml.jackson.core.JsonProcessingException e) {
                sendProblem(exchange,400,"INVALID_PARAGRAPH_STYLE","请求必须是有效的 JSON");
            } catch(IllegalArgumentException e) {
                sendProblem(exchange,400,"INVALID_PARAGRAPH_STYLE",safeMessage(e));
            } catch(IOException e) {
                java.util.logging.Logger.getLogger(McpHttpServer.class.getName()).log(java.util.logging.Level.WARNING,"Document preview failed",e);
                sendProblem(exchange,422,"PREVIEW_UNAVAILABLE","未能处理此版面，可切换到章节内容查看原文");
            } finally { concurrency.release(); }
            return;
        }
        if (report) {
            if (!concurrency.tryAcquire()) { sendProblem(exchange, 503, "REPORT_BUSY", "正在处理其他报告，请稍后重试"); return; }
            try {
                JsonNode request = readJsonBody(exchange);
                if (request == null) return;
                String id = path.substring(base.length()+1, base.length()+37);
                if (path.endsWith("/draft")) {
                    sendJson(exchange, 200, library.draft(id, request));
                } else {
                    byte[] bytes = library.export(id, request);
                    exchange.getResponseHeaders().set("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE);
                    exchange.getResponseHeaders().set("X-Word-Format-Check", "matched");
                    exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"report.docx\"");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    responseStatus.set(200);
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var out = exchange.getResponseBody()) { out.write(bytes); }
                }
            } catch (PayloadTooLargeException e) {
                sendText(exchange, 413, "request body is too large");
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                sendProblem(exchange, 400, "INVALID_REPORT_DRAFT", "请求必须是有效的 JSON");
            } catch (java.nio.file.NoSuchFileException e) {
                sendProblem(exchange, 404, "TEMPLATE_NOT_FOUND", "内容模板不存在");
            } catch (IllegalArgumentException e) {
                sendProblem(exchange, 400, "INVALID_REPORT_DRAFT", safeMessage(e));
            } catch (IllegalStateException e) {
                sendProblem(exchange, 503, "DRAFT_UNAVAILABLE", safeMessage(e));
            } finally { concurrency.release(); }
            return;
        }
        if (upload) {
            String mediaType = wordUploadMediaType(exchange);
            if (mediaType == null) return;
            if (!concurrency.tryAcquire()) { sendProblem(exchange, 503, "UPLOAD_BUSY", "正在处理其他文档，请稍后重试"); return; }
            try {
                String name = queryValue(exchange.getRequestURI().getRawQuery(), "fileName");
                byte[] bytes = readBounded(exchange.getRequestBody(), ExternalDocumentToolApplication.MAX_SOURCE_UPLOAD_BYTES);
                String extension = ExternalDocumentToolApplication.DOC_MEDIA_TYPE.equals(mediaType) ? ".doc" : ".docx";
                sendJson(exchange, 201, library.importWord(name, extension, bytes));
            } catch (PayloadTooLargeException e) {
                sendProblem(exchange, 413, "SOURCE_TOO_LARGE", "Word 文件不能超过 25 MiB");
            } catch (IllegalArgumentException e) {
                sendProblem(exchange, 422, "INVALID_WORD_CONTENT", e.getMessage());
            } finally { concurrency.release(); }
            return;
        }
        if (base.equals(path)) { sendJson(exchange, 200, mapper.createObjectNode().set("templates", library.list())); return; }
        if (!path.matches(base + "/[a-f0-9-]{36}(/source)?")) { sendText(exchange, 404, "not found"); return; }
        String id = path.substring(base.length() + 1, base.length() + 37);
        try {
            if (delete) {
                library.delete(id);
                responseStatus.set(204);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!path.endsWith("/source")) { sendJson(exchange, 200, library.read(id)); return; }
            var source = library.source(id);
            boolean binary = source.toString().endsWith(".doc");
            exchange.getResponseHeaders().set("Content-Type", binary ? ExternalDocumentToolApplication.DOC_MEDIA_TYPE
                    : ExternalDocumentToolApplication.DOCX_MEDIA_TYPE);
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=" + source.getFileName());
            try (var input = java.nio.channels.FileChannel.open(source)) {
                responseStatus.set(200);
                exchange.sendResponseHeaders(200, input.size());
                try (var out = exchange.getResponseBody()) { java.nio.channels.Channels.newInputStream(input).transferTo(out); }
            }
        } catch (java.nio.file.NoSuchFileException | IllegalArgumentException e) {
            sendProblem(exchange, 404, "TEMPLATE_NOT_FOUND", "内容模板不存在");
        }
    }

    private void wordFormatTemplates(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        String base = "/v1/word-style-templates";
        String path = exchange.getRequestURI().getPath();
        if (path.matches(base + "/[A-Za-z0-9-]+/export")) {
            String templateId = path.substring(base.length() + 1, path.lastIndexOf('/'));
            exportWordStyleReport(exchange, templateId);
            return;
        }
        if (!path.equals(base) && !path.matches(base + "/[A-Za-z0-9-]+")) {
            sendText(exchange, 404, "not found"); return;
        }
        String id = path.equals(base) ? null : path.substring(base.length() + 1);
        String method = exchange.getRequestMethod();
        if ("import".equals(id)) {
            if (!"POST".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendText(exchange, 405, "method not allowed");
                return;
            }
            RequestIdentity identity = wordFormatIdentity(exchange, "templates:write");
            if (identity != null && allow(identity, exchange)) importWordFormat(exchange, identity);
            return;
        }
        boolean read = "GET".equals(method);
        boolean delete = id != null && "DELETE".equals(method);
        if (!read && !delete && !(id == null ? "POST" : "PUT").equals(method)) {
            exchange.getResponseHeaders().set("Allow", id == null ? "GET, POST" : "GET, PUT, DELETE");
            sendText(exchange, 405, "method not allowed"); return;
        }
        RequestIdentity identity = wordFormatIdentity(exchange, read ? "templates:read" : "templates:write");
        if (identity == null || !allow(identity, exchange)) return;
        var store = tenants.require(identity.getTenantId()).wordFormats();
        try {
            if (read) {
                if (id == null) sendJson(exchange, 200, mapper.createObjectNode().set("templates", store.list()));
                else sendJson(exchange, 200, store.read(id));
            } else if (delete) {
                store.delete(id);
                responseStatus.set(204);
                exchange.sendResponseHeaders(204, -1);
            } else {
                JsonNode body = readJsonBody(exchange);
                if (body != null) sendJson(exchange, id == null ? 201 : 200, store.save(id, body));
            }
        } catch (java.nio.file.NoSuchFileException e) {
            sendProblem(exchange, 404, "STYLE_TEMPLATE_NOT_FOUND", "模板不存在");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
            sendProblem(exchange, 400, "INVALID_STYLE_TEMPLATE", e.getMessage());
        }
    }

    private RequestIdentity wordFormatIdentity(HttpExchange exchange, String scope) throws IOException {
        if (!hasWorkspaceCredentials(exchange)) return PUBLIC_BROWSER;
        return authenticate(exchange, scope);
    }

    private static boolean hasWorkspaceCredentials(HttpExchange exchange) {
        Headers headers = exchange.getRequestHeaders();
        return headers.containsKey("Authorization") || headers.containsKey("X-API-Key");
    }

    private HttpHandler publicWorkspace(String methods, HttpHandler handler) {
        return exchange -> {
            Headers request = exchange.getRequestHeaders(), response = exchange.getResponseHeaders();
            response.add("Vary", "Origin, Authorization, X-API-Key");
            String origin = request.getFirst("Origin");
            if (origin != null) {
                boolean trusted = sameOrigin(exchange) || validOrigin(exchange);
                if (!trusted && (hasWorkspaceCredentials(exchange) || !isWebOrigin(origin))) {
                    sendProblem(exchange,403,"INVALID_ORIGIN","请求来源无效");
                    return;
                }
                response.set("Access-Control-Allow-Origin", "*");
                response.set("Access-Control-Expose-Headers", "Content-Disposition, X-Word-Format-Check");
                if ("OPTIONS".equals(exchange.getRequestMethod()) && request.containsKey("Access-Control-Request-Method")) {
                    response.add("Vary", "Access-Control-Request-Method, Access-Control-Request-Headers, Access-Control-Request-Private-Network");
                    response.set("Access-Control-Allow-Methods", methods);
                    response.set("Access-Control-Allow-Headers", trusted ? "Content-Type, Accept, Authorization, X-API-Key" : "Content-Type, Accept");
                    response.set("Access-Control-Max-Age", "600");
                    if ("true".equalsIgnoreCase(request.getFirst("Access-Control-Request-Private-Network")))
                        response.set("Access-Control-Allow-Private-Network","true");
                    responseStatus.set(204);
                    exchange.sendResponseHeaders(204,-1);
                    exchange.close();
                    return;
                }
            }
            handler.handle(exchange);
        };
    }

    private static boolean isWebOrigin(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawPath().isEmpty()
                    && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void exportWordStyleReport(HttpExchange exchange, String id) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        RequestIdentity identity = wordFormatIdentity(exchange, "templates:read");
        if (identity == null || !allow(identity, exchange)) return;
        if (!concurrency.tryAcquire()) {
            sendProblem(exchange, 503, "EXPORT_BUSY", "正在生成其他文档，请稍后重试");
            return;
        }
        try {
            Headers headers = exchange.getRequestHeaders();
            JsonNode draft = mapper.createObjectNode();
            if (headers.containsKey("Transfer-Encoding") || !"0".equals(headers.getFirst("Content-Length"))
                    && headers.containsKey("Content-Length")) {
                draft = readJsonBody(exchange);
                if (draft == null) return;
            }
            byte[] bytes = tenants.require(identity.getTenantId()).exportWordStyleReport(id, draft, identity.getPrincipalId());
            Headers response = exchange.getResponseHeaders();
            response.set("Content-Type", ExternalDocumentToolApplication.DOCX_MEDIA_TYPE);
            response.set("Content-Disposition", "attachment; filename=\"sample-report.docx\"");
            response.set("Cache-Control", "no-store");
            responseStatus.set(200);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        } catch (java.nio.file.NoSuchFileException e) {
            sendProblem(exchange, 404, "STYLE_TEMPLATE_NOT_FOUND", "模板不存在");
        } catch (PayloadTooLargeException e) {
            sendText(exchange, 413, "request body is too large");
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
            sendProblem(exchange, 400, "INVALID_STYLE_TEMPLATE", e.getMessage());
        } finally {
            concurrency.release();
        }
    }

    private boolean sameOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        String host = exchange.getRequestHeaders().getFirst("Host");
        return host != null && (("http://" + host).equalsIgnoreCase(origin) || ("https://" + host).equalsIgnoreCase(origin));
    }

    private void importWordFormat(HttpExchange exchange, RequestIdentity identity) throws IOException {
        String mediaType = wordUploadMediaType(exchange);
        if (mediaType == null) return;
        String name = queryValue(exchange.getRequestURI().getRawQuery(), "name");
        if (name == null || name.isBlank()) {
            sendProblem(exchange, 400, "INVALID_STYLE_TEMPLATE", "请提供模板名称");
            return;
        }
        if (!concurrency.tryAcquire()) {
            sendProblem(exchange, 503, "SOURCE_UPLOAD_BUSY", "正在处理其他文档，请稍后重试");
            return;
        }
        try {
            byte[] source = readBounded(exchange.getRequestBody(), ExternalDocumentToolApplication.MAX_SOURCE_UPLOAD_BYTES);
            var saved = tenants.require(identity.getTenantId()).importWordFormat(name, source, mediaType);
            sendJson(exchange, 201, saved);
            audit(identity, "word_style_template.import", "SUCCESS");
        } catch (PayloadTooLargeException e) {
            sendProblem(exchange, 413, "SOURCE_TOO_LARGE", "Word 文件不能超过 25 MiB");
        } catch (IllegalArgumentException e) {
            sendProblem(exchange, 422, "STYLE_TEMPLATE_INVALID", "无法解析 Word 文件。" + safeMessage(e));
        } finally {
            concurrency.release();
        }
    }

    private void wordStyles(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"/v1/document-specs/word-styles".equals(exchange.getRequestURI().getPath())) {
            sendText(exchange, 404, "not found");
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        ObjectNode catalog = mapper.createObjectNode();
        catalog.put("version", "1.0");
        catalog.set("roles", mapper.valueToTree(new java.util.TreeSet<>(DocumentLayoutSpec.WORD_STYLE_ROLES)));
        catalog.set("formFormat", editorFormatCatalog);
        ObjectNode profiles = catalog.putObject("profiles");
        for (WordStyleTemplate template : WordStyleTemplate.values()) {
            ObjectNode profile = profiles.putObject(template.name());
            profile.set("paragraphStyles", mapper.valueToTree(template.names(WordStyleTemplate.Kind.PARAGRAPH)));
            profile.set("characterStyles", mapper.valueToTree(template.names(WordStyleTemplate.Kind.CHARACTER)));
            profile.set("tableStyles", mapper.valueToTree(template.names(WordStyleTemplate.Kind.TABLE)));
        }
        sendJson(exchange, 200, catalog);
    }

    private void openApi(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        try (InputStream input = McpHttpServer.class.getResourceAsStream("/omni-service/1.0/openapi.json")) {
            if (input == null) {
                sendProblem(exchange, 503, "OPENAPI_UNAVAILABLE", "OpenAPI document is unavailable");
                return;
            }
            byte[] content = input.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=300");
            responseStatus.set(200);
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(content);
            }
        }
    }

    private void protectedResourceMetadata(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "method not allowed");
            return;
        }
        if (config.getAuthorizationServer() == null || config.getResourceIdentifier() == null) {
            sendText(exchange, 404, "OAuth protected resource metadata is not configured");
            return;
        }
        ObjectNode value = mapper.createObjectNode();
        value.put("resource", config.getResourceIdentifier().toString());
        value.putArray("authorization_servers").add(config.getAuthorizationServer().toString());
        value.putArray("scopes_supported").add("mcp:invoke").add("artifacts:read")
                .add("source-docx:upload")
                .add("artifacts:read:any").add("generation:create").add("generation:read")
                .add("generation:read:any").add("generation:cancel").add("generation:cancel:any")
                .add("ai:generate")
                .add("webhook:read").add("webhook:redrive")
                .add("templates:read").add("templates:write")
                .add("templates:review").add("operations:read");
        sendJson(exchange, 200, value);
    }

    private String safeMessage(RuntimeException error) {
        String value = error.getMessage();
        if (value == null || value.isBlank()) return error.getClass().getSimpleName();
        return value.length() > 1000 ? value.substring(0, 1000) : value;
    }

    private RequestIdentity authenticate(HttpExchange exchange, String scope) throws IOException {
        return authenticateAny(exchange, scope);
    }

    private RequestIdentity authenticateAny(HttpExchange exchange, String... scopes) throws IOException {
        try {
            RequestIdentity identity = authenticator.authenticate(new HttpAuthenticationRequest(
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("X-API-Key")));
            boolean allowed = false;
            for (String scope : scopes) {
                if (identity.hasScope(scope)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                sendText(exchange, 403, "insufficient scope: " + String.join(" or ", scopes));
                return null;
            }
            return identity;
        } catch (AuthenticationException e) {
            String challenge = "Bearer";
            if (config.getResourceIdentifier() != null) {
                challenge += " resource_metadata=\"" + trimTrailingSlash(
                        config.getResourceIdentifier().toString())
                        + "/.well-known/oauth-protected-resource\"";
            }
            exchange.getResponseHeaders().set("WWW-Authenticate", challenge);
            sendText(exchange, 401, "authentication required");
            return null;
        }
    }

    private boolean validOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        return origin == null || config.getAllowedOrigins().contains(origin);
    }

    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private boolean acceptsMcp(String accept) {
        if (accept == null) {
            return false;
        }
        String lower = accept.toLowerCase();
        return lower.contains("application/json") && lower.contains("text/event-stream");
    }

    private byte[] readBounded(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) >= 0) {
            total += count;
            if (total > maximum) {
                throw new PayloadTooLargeException();
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private void cleanupExpiredSessions() {
        Instant threshold = clock.instant().minus(config.getSessionTtl());
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            if (entry.getValue().lastAccess.isBefore(threshold)) {
                if (sessions.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().server.close();
                }
            }
        }
    }

    private void health(HttpExchange exchange, String status) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendText(exchange, 405, "method not allowed");
            return;
        }
        ObjectNode value = mapper.createObjectNode();
        value.put("status", status);
        value.put("time", clock.instant().toString());
        sendJson(exchange, 200, value);
    }

    private void readiness(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        Map<String, Boolean> checks = tenants.readinessChecks();
        boolean ready = checks.values().stream().allMatch(Boolean::booleanValue);
        ObjectNode value = mapper.createObjectNode();
        value.put("status", ready ? "READY" : "NOT_READY");
        value.put("time", clock.instant().toString());
        ObjectNode checkValues = value.putObject("checks");
        checks.forEach(checkValues::put);
        sendJson(exchange, ready ? 200 : 503, value);
    }

    private void metrics(HttpExchange exchange) throws IOException {
        requestsTotal.incrementAndGet();
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendText(exchange, 405, "method not allowed");
            return;
        }
        Map<GenerationJobStatus, Long> generationCounts = tenants.generationCounts();
        StringBuilder jobs = new StringBuilder("# TYPE omni_office_generation_jobs gauge\n");
        generationCounts.forEach((status, count) -> jobs.append("omni_office_generation_jobs{status=\"")
                .append(status.name().toLowerCase()).append("\"} ").append(count).append('\n'));
        StringBuilder webhookMetrics = new StringBuilder();
        if (webhookDeliveries != null) {
            webhookMetrics.append("# TYPE omni_office_webhook_deliveries gauge\n");
            webhookDeliveries.countsByStatus().forEach((status, count) -> webhookMetrics
                    .append("omni_office_webhook_deliveries{status=\"")
                    .append(status.name().toLowerCase()).append("\"} ").append(count).append('\n'));
        }
        String value = "# TYPE omni_office_http_requests_total counter\n"
                + "omni_office_http_requests_total " + requestsTotal.get() + "\n"
                + "# TYPE omni_office_http_errors_total counter\n"
                + "omni_office_http_errors_total " + errorsTotal.get() + "\n"
                + "# TYPE omni_office_artifact_downloads_total counter\n"
                + "omni_office_artifact_downloads_total " + downloadsTotal.get() + "\n"
                + "# TYPE omni_office_mcp_sessions gauge\n"
                + "omni_office_mcp_sessions " + sessions.size() + "\n"
                + "# TYPE omni_office_http_executor_queue_size gauge\n"
                + "omni_office_http_executor_queue_size " + httpExecutor.getQueue().size() + "\n"
                + "# TYPE omni_office_operation_executor_queue_size gauge\n"
                + "omni_office_operation_executor_queue_size " + operationExecutor.getQueue().size() + "\n"
                + "# TYPE omni_office_generation_worker_queue_size gauge\n"
                + "omni_office_generation_worker_queue_size " + tenants.generationWorkerQueueSize() + "\n"
                + "# TYPE omni_office_generation_workers_active gauge\n"
                + "omni_office_generation_workers_active " + tenants.generationWorkersActive() + "\n"
                + "# TYPE omni_office_uptime_seconds gauge\n"
                + "omni_office_uptime_seconds "
                + Math.max(0L, Duration.between(serviceStartedAt, clock.instant()).getSeconds()) + "\n"
                + routeMetrics()
                + "# TYPE omni_office_artifact_cleanup_runs_total counter\n"
                + "omni_office_artifact_cleanup_runs_total " + artifactCleanupRunsTotal.get() + "\n"
                + "# TYPE omni_office_artifact_cleanup_errors_total counter\n"
                + "omni_office_artifact_cleanup_errors_total " + artifactCleanupErrorsTotal.get() + "\n"
                + "# TYPE omni_office_artifacts_purged_total counter\n"
                + "omni_office_artifacts_purged_total " + artifactsPurgedTotal.get() + "\n"
                + "# TYPE omni_office_generation_jobs_purged_total counter\n"
                + "omni_office_generation_jobs_purged_total " + generationJobsPurgedTotal.get() + "\n"
                + "# TYPE omni_office_webhook_deliveries_purged_total counter\n"
                + "omni_office_webhook_deliveries_purged_total " + webhookDeliveriesPurgedTotal.get() + "\n"
                + "# TYPE omni_office_lifecycle_cleanup_errors_total counter\n"
                + "omni_office_lifecycle_cleanup_errors_total " + lifecycleCleanupErrorsTotal.get() + "\n"
                + jobs + webhookMetrics;
        byte[] content = value.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
        responseStatus.set(200);
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(content); }
    }

    private ObjectNode jsonRpcError(int code, String message) {
        ObjectNode value = mapper.createObjectNode();
        value.put("jsonrpc", "2.0");
        value.set("id", NullNode.getInstance());
        value.putObject("error").put("code", code).put("message", message);
        return value;
    }

    private void sendJson(HttpExchange exchange, int status, JsonNode value) throws IOException {
        if (status >= 400) errorsTotal.incrementAndGet();
        responseStatus.set(status);
        byte[] content = mapper.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, content.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    private void sendText(HttpExchange exchange, int status, String value) throws IOException {
        if (status >= 400) errorsTotal.incrementAndGet();
        responseStatus.set(status);
        byte[] content = value.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, content.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    private HttpHandler observed(String route, HttpHandler delegate) {
        return exchange -> {
            long started = System.nanoTime();
            responseStatus.remove();
            try {
                delegate.handle(exchange);
            } finally {
                int status = responseStatus.get() == null ? 500 : responseStatus.get();
                responseStatus.remove();
                String key = route + "\n" + status;
                httpRequestsByRouteStatus.computeIfAbsent(key, ignored -> new AtomicLong())
                        .incrementAndGet();
                httpDurationNanosByRoute.computeIfAbsent(route, ignored -> new AtomicLong())
                        .addAndGet(Math.max(0L, System.nanoTime() - started));
            }
        };
    }

    private String routeMetrics() {
        StringBuilder value = new StringBuilder("# TYPE omni_office_http_route_requests_total counter\n");
        httpRequestsByRouteStatus.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    String[] parts = entry.getKey().split("\\n", 2);
                    value.append("omni_office_http_route_requests_total{route=\"")
                            .append(parts[0]).append("\",status=\"").append(parts[1])
                            .append("\"} ").append(entry.getValue().get()).append('\n');
                });
        value.append("# TYPE omni_office_http_route_duration_seconds summary\n");
        httpDurationNanosByRoute.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    long count = httpRequestsByRouteStatus.entrySet().stream()
                            .filter(item -> item.getKey().startsWith(entry.getKey() + "\n"))
                            .mapToLong(item -> item.getValue().get()).sum();
                    value.append("omni_office_http_route_duration_seconds_sum{route=\"")
                            .append(entry.getKey()).append("\"} ")
                            .append(entry.getValue().get() / 1_000_000_000.0d).append('\n')
                            .append("omni_office_http_route_duration_seconds_count{route=\"")
                            .append(entry.getKey()).append("\"} ").append(count).append('\n');
                });
        return value.toString();
    }

    private void audit(RequestIdentity identity, String action, String outcome) {
        try {
            AuditEvent event = new AuditEvent();
            event.setTime(clock.instant());
            event.setAction(action);
            event.setTenantId(identity.getTenantId());
            event.setPrincipalId(identity.getPrincipalId());
            event.setOutcome(outcome);
            event.setAttributes(Collections.emptyMap());
            auditLog.record(event);
        } catch (RuntimeException ignored) {
            // 审计后端故障不应把已经完成的文档响应改写为失败。
        }
    }

    private static final class Session {
        private final String id;
        private final RequestIdentity identity;
        private final McpJsonRpcServer server;
        private volatile Instant lastAccess;

        private Session(String id, RequestIdentity identity, McpJsonRpcServer server, Instant lastAccess) {
            this.id = id;
            this.identity = identity;
            this.server = server;
            this.lastAccess = lastAccess;
        }

        private void touch(Instant value) {
            lastAccess = value;
        }
    }

    private static final class PayloadTooLargeException extends IOException {
    }
}
