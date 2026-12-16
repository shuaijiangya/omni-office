package cn.bugstack.studio;

import cn.bugstack.application.ai.ModelTimeoutException;
import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.StructuredAiRequest;
import cn.bugstack.application.ai.observability.JsonLinesAiTraceStore;
import cn.bugstack.application.ai.observability.TracingStructuredAiClient;
import cn.bugstack.application.ai.openai.OpenAiCompatibleStructuredAiClient;
import cn.bugstack.application.ai.AgentModelFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** The active client changes as a unit. Only non-secret options are written to the workspace. */
final class StudioModels implements StructuredAiClient {
    private static final String OFFICIAL="https://api.openai.com/v1";
    private static final Pattern HTTP_STATUS=Pattern.compile("HTTP ([0-9]{3})");
    private static final ObjectMapper JSON=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Path file;
    private final JsonLinesAiTraceStore traces;
    private final State defaults;
    private volatile State active;

    private record Options(String baseUrl,String model,Double temperature,Double topP,Integer maxTokens,
                           int timeoutSeconds,String keySource) {
        URI endpoint(){return URI.create(baseUrl.endsWith("/chat/completions")?baseUrl:baseUrl+"/chat/completions");}
    }
    private static final class State {
        final String revision=UUID.randomUUID().toString();
        final Options options;
        final String key;
        final StructuredAiClient client;
        final boolean custom;
        State(Options options,String key,StructuredAiClient client,boolean custom){
            this.options=options;this.key=key;this.client=client;this.custom=custom;
        }
        boolean needsKey(){return key.isEmpty() && !"none".equals(options.keySource);}
        String name(){return client==null?"":options.model;}
    }

    StudioModels(Path root,Map<String,String> env,StructuredAiClient original)throws IOException{
        if (root == null || env == null || env.values().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("模型配置需要有效的工作区与环境参数");
        }
        file=root.resolve("ai/model-settings.json");
        traces=new JsonLinesAiTraceStore(root.resolve("ai/traces.jsonl"));
        String srs=env.getOrDefault("OMNI_OFFICE_SRS_OPENAI_KEY_FILE","").strip();
        boolean dedicated=!srs.isEmpty();
        boolean ollama=!dedicated && env.getOrDefault("OMNI_OFFICE_OPENAI_MODEL","").isBlank()
                && !env.getOrDefault("OMNI_OFFICE_OLLAMA_MODEL","").isBlank();
        String prefix=dedicated?"OMNI_OFFICE_SRS_":ollama?"OMNI_OFFICE_OLLAMA_":"OMNI_OFFICE_OPENAI_";
        String model=env.getOrDefault(prefix+"MODEL",dedicated?"gpt-4.1-mini":"").strip();
        String key=dedicated?Files.readString(Path.of(srs)).strip():ollama?"":env.getOrDefault(prefix+"API_KEY","").strip();
        String url=dedicated?OFFICIAL:env.getOrDefault(prefix+(ollama?"CHAT_ENDPOINT":"BASE_URL"),"").strip();
        boolean usesParameters=!dedicated && (!ollama || !url.isBlank()) && !model.isEmpty();
        String temp=usesParameters?env.getOrDefault(prefix+"TEMPERATURE",""):"";
        String seconds=usesParameters?env.getOrDefault(prefix+"TIMEOUT_SECONDS",""):"";
        var options=new Options(address(url.isEmpty()?(ollama?"http://127.0.0.1:11434/v1":OFFICIAL):url),
                model,temp.isBlank()?0.1:Double.parseDouble(temp),null,null,
                seconds.isBlank()?90:Math.min(90,Integer.parseInt(seconds)),key.isEmpty()?"none":"startup");
        var client=dedicated?new TracingStructuredAiClient(original,traces,"openai",model):original;
        defaults=new State(options,key,client,false);
        active=defaults;
        if(Files.exists(file)){
            var saved=JSON.readTree(Files.readAllBytes(file));
            var config=options(saved,saved.path("keySource").asText());
            // A changed startup URL must never repurpose an existing credential.
            String restored=config.keySource.equals("startup") && sameEndpoint(config,defaults)?defaults.key:"";
            active=build(config,restored);
        }
    }

    @Override public StructuredAiClient snapshot(){return active.client;}
    String revision(){return active.revision;}
    @Override public String modelName(){return active.name();}
    @Override public String generateJson(StructuredAiRequest request){
        if (request == null) throw new IllegalArgumentException("模型请求不能为空");
        var selected=snapshot();
        if(selected==null)throw new IllegalStateException("请先配置生成模型和密钥。");
        String result = selected.generateJson(request);
        if (result == null || result.isBlank()) throw new IllegalStateException("模型未返回内容");
        return result;
    }

    ObjectNode info(){
        var state=active;
        return JSON.createObjectNode().put("model",state.name()).put("modelRevision",state.revision)
                .put("needsKey",state.needsKey());
    }
    ObjectNode settings(){
        var state=active;
        ObjectNode data=JSON.valueToTree(state.options);
        data.put("custom",state.custom).put("revision",state.revision).put("needsKey",state.needsKey());
        data.set("defaults",JSON.valueToTree(defaults.options));
        return data;
    }

    private static String address(String raw){
        String value=raw.strip();
        try{
            URI uri=URI.create(value);
            if(value.length()>2048 || uri.getHost()==null || uri.getPort()>65535 || uri.getPort()==0
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null
                    || !uri.normalize().equals(uri))throw new IllegalArgumentException();
            value=value.replaceFirst("/+$","");
            if(uri.getPath().isEmpty() || uri.getPath().equals("/"))return value+"/v1";
            if(value.endsWith("/api/chat"))return value.substring(0,value.length()-9)+"/v1";
            if(value.endsWith("/v1/chat/completions"))return value.substring(0,value.length()-"/chat/completions".length());
            return value;
        }catch(IllegalArgumentException invalid){
            throw new IllegalArgumentException("请输入有效的 HTTP 或 HTTPS 地址，地址中不要包含账号、密钥、查询参数或片段。");
        }
    }
    private static Double decimal(JsonNode input,String field,String name,int max){
        var value=input.path(field);
        if(value.isNull() || value.isMissingNode())return null;
        double n=value.asDouble();
        if(!value.isNumber() || !Double.isFinite(n) || n<0 || n>max)
            throw new IllegalArgumentException(name+"应在 0 到 "+max+" 之间。");
        return n;
    }
    private static int integer(JsonNode value,String name,int max){
        if(!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt()<1 || value.asInt()>max)
            throw new IllegalArgumentException(name+"应为 1 到 "+max+" 之间的整数。");
        return value.intValue();
    }
    private static Options options(JsonNode input,String source){
        String name=input.path("model").asText("").strip();
        if(!input.path("model").isTextual() || name.isEmpty() || name.length()>200 || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请填写服务端实际使用的模型名称，最多 200 个字符。");
        if(!List.of("startup","none","session").contains(source))throw new IllegalArgumentException("密钥来源无效。");
        return new Options(address(input.path("baseUrl").asText("")),name,
                decimal(input,"temperature","温度",2),decimal(input,"topP","Top P ",1),
                input.hasNonNull("maxTokens")?integer(input.get("maxTokens"),"输出上限",1_000_000):null,
                integer(input.path("timeoutSeconds"),"单次超时秒数",90),source);
    }
    private static boolean sameEndpoint(Options options,State state){
        return options.endpoint().equals(state.options.endpoint());
    }
    private State build(Options options,String key){
        if(key.isEmpty() && !options.keySource.equals("none"))return new State(options,"",null,true);
        if(key.isEmpty() && "api.openai.com".equalsIgnoreCase(options.endpoint().getHost()))
            throw new IllegalArgumentException("使用 OpenAI 官方服务需要 API Key。");
        var client=new OpenAiCompatibleStructuredAiClient(options.endpoint(),options.model,key,
                Duration.ofSeconds(options.timeoutSeconds),options.temperature,options.topP,options.maxTokens,
                null,OpenAiCompatibleStructuredAiClient.ResponseFormatMode.JSON_OBJECT,http,JSON);
        var reports=AgentModelFactory.authoringClient(client,defaults.client);
        return new State(options,key,new TracingStructuredAiClient(reports,traces,"openai-compatible",options.model),true);
    }

    private State candidate(JsonNode input){
        if (input == null || !input.isObject()) throw new IllegalArgumentException("请提供模型配置对象");
        var current=active;
        if(!current.revision.equals(input.path("revision").asText()))throw new ConcurrentModificationException();
        if(input.path("reset").isBoolean() && input.get("reset").booleanValue())
            return new State(defaults.options,defaults.key,defaults.client,false);
        String mode=input.path("keyMode").asText("keep");
        if(input.hasNonNull("apiKey") && !mode.equals("replace"))throw new IllegalArgumentException("请确认新密钥的使用方式。");
        switch(mode){
            case "keep":
            case "startup":{
                State previous=mode.equals("keep")?current:defaults;
                var config=options(input,previous.options.keySource);
                if(!sameEndpoint(config,previous) && !previous.key.isEmpty())
                    throw new IllegalArgumentException("服务地址已更改，请重新输入新地址的密钥，或选择不使用密钥。");
                if(previous.needsKey())throw new IllegalArgumentException("服务已重启，请重新填写 API Key。");
                return build(config,previous.key);
            }
            case "replace":{
                String key=input.path("apiKey").asText("").strip();
                if(!input.path("apiKey").isTextual() || key.isEmpty() || key.length()>4096
                        || key.chars().anyMatch(c->c<33 || c>126))
                    throw new IllegalArgumentException("请检查 API Key，不能包含空格或换行。");
                return build(options(input,"session"),key);
            }
            case "none":return build(options(input,"none"),"");
            default:throw new IllegalArgumentException("请重新选择密钥的使用方式。");
        }
    }

    synchronized ObjectNode save(JsonNode input)throws IOException{
        var next=candidate(input);
        if(!next.custom)Files.deleteIfExists(file);
        else{
            Path temp=Files.createTempFile(file.getParent(),"model-",".tmp");
            try{
                Files.write(temp,JSON.writeValueAsBytes(next.options));
                Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            }finally{Files.deleteIfExists(temp);}
        }
        active=next;
        return settings();
    }

    ObjectNode test(JsonNode input){
        var next=candidate(input);
        if(next.client==null)throw new IllegalArgumentException("请先配置模型与密钥。");
        var request=StructuredAiRequest.jsonMessage("word_agent_connection","仅返回 JSON 对象 {\"ok\":true}。",
                "连接测试",JSON.createObjectNode().put("test","connection"),
                JSON.createObjectNode().put("type","object"),1,List.of(),Duration.ofSeconds(20));
        long start=System.nanoTime();
        try{
            var response=JSON.readTree(next.client.generateJson(request));
            if(response==null || !response.path("ok").isBoolean() || !response.get("ok").booleanValue())
                throw new IOException();
        }catch(ModelTimeoutException e){
            throw new IllegalArgumentException("测试超时，请检查地址及服务状态。连接测试最多等待 20 秒。");
        }catch(IOException e){
            throw new IllegalArgumentException("服务已响应，但未返回预期的 JSON 对象。请检查模型的结构化输出能力。");
        }catch(RuntimeException e){
            var status=HTTP_STATUS.matcher(String.valueOf(e.getMessage()));
            if(status.find()){
                String code=status.group(1);
                String hint=switch(code){
                    case "401","403"->"请检查 API Key 和模型访问权限。";
                    case "404"->"请检查服务地址和模型名称。";
                    case "429"->"请检查额度或稍后重试。";
                    default->"请核对模型名称、参数和 JSON 输出支持。";
                };
                throw new IllegalArgumentException("模型服务返回 HTTP "+code+"，"+hint);
            }
            throw new IllegalArgumentException("连接或响应校验失败，请检查地址与 Chat Completions 兼容性。");
        }
        return JSON.createObjectNode().put("ok",true).put("latencyMs",(System.nanoTime()-start)/1_000_000);
    }
}
