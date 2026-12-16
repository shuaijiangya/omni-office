package cn.bugstack.application.ai;

import cn.bugstack.application.ai.ollama.OllamaStructuredAiClient;
import cn.bugstack.application.ai.openai.OpenAiCompatibleStructuredAiClient;
import cn.bugstack.application.ai.observability.JsonLinesAiTraceStore;
import cn.bugstack.application.ai.observability.TracingStructuredAiClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/** 由应用入口建立模型客户端，文档引擎无权访问模型地址或凭据。 */
public final class AgentModelFactory {
    private AgentModelFactory() {}

    /**
     * 读取通用及报告专用模型配置，允许未配置模型的本地文档操作。
     * @param env 由宿主提供的环境变量
     * @param dataRoot 存放调用记录的应用目录
     * @return 已配置的模型，未配置时返回 null
     * @throws java.io.IOException 无法读取指定的凭据文件
     * @throws IllegalArgumentException 配置缺失或冲突
     */
    public static StructuredAiClient configuredAiClient(Map<String,String> env, Path dataRoot) throws java.io.IOException {
        return withSrsModel(env, internalAiClient(env, dataRoot));
    }

    /** Limit an optional local SRS credential to the official endpoint, never the general provider. */
    private static StructuredAiClient withSrsModel(Map<String,String> env, StructuredAiClient general) throws java.io.IOException {
        String file = blankToNull(env.get("OMNI_OFFICE_SRS_OPENAI_KEY_FILE"));
        if (file == null) return general;
        String key = java.nio.file.Files.readString(Path.of(file)).strip();
        if (key.isBlank()) throw new IllegalArgumentException("SRS model key file is empty");
        var srs = new OpenAiCompatibleStructuredAiClient(env.getOrDefault("OMNI_OFFICE_SRS_MODEL","gpt-4.1-mini"),key);
        return authoringClient(srs,general);
    }

    /**
     * 根据操作名隔离报告专用凭据，禁止通用操作回退到报告密钥。
     * @param srs 报告专用客户端
     * @param general 通用客户端，可为空
     * @return 按操作路由请求的模型客户端
     * @throws IllegalArgumentException 缺少报告客户端或请求不合法
     */
    public static StructuredAiClient authoringClient(StructuredAiClient srs,StructuredAiClient general) {
        if (srs == null) throw new IllegalArgumentException("缺少报告模型");
        return request -> {
            if (request == null || request.getOperation() == null || request.getOperation().isBlank())
                throw new IllegalArgumentException("缺少模型请求或操作名称");
            if (request.getOperation().startsWith("word_agent_")
                    || "srs_draft".equals(request.getOperation()) || "srs_edit".equals(request.getOperation())
                    || "srs_review".equals(request.getOperation()) || "srs_template".equals(request.getOperation()))
                return srs.generateJson(request);
            if (general == null) throw new IllegalStateException("未配置通用模型");
            return general.generateJson(request);
        };
    }

    private static int integer(Map<String, String> env, String key, int defaultValue) {
        String value = env.get(key);
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 创建通用模型，沿用宿主的超时与调用跟踪配置。
     * @param env 宿主提供的环境变量
     * @param dataRoot 跟踪记录根目录
     * @return 通用模型，未配置时返回 null
     * @throws IllegalArgumentException 缺少必要配置或同时启用多个提供方
     */
    public static StructuredAiClient internalAiClient(Map<String, String> env, Path dataRoot) {
        if (env == null || dataRoot == null) throw new IllegalArgumentException("缺少模型环境或数据目录");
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
