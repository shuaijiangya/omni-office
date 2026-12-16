package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Dispatch only already-authorized workspace calls. The HTTP host supplies tenant and body limits. */
public final class AgentRoutes {
    private static final String ID="([a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})";
    private static final Pattern MATERIAL=Pattern.compile("/materials/"+ID);
    private static final Pattern EXERCISE=Pattern.compile("/reports/"+ID+"/(evidence|artifacts/(analysis\\.docx|quality\\.pdf|results\\.xlsx|fit\\.docx|outline\\.docx|mapping\\.xlsx))");
    private static final Pattern REPORT=Pattern.compile("/reports/"+ID+"(?:/(name|generate|confirm|export|preview\\.pdf|generation/(?:start|next|pause|resume|cancel)|instructions(?:/apply|/discard)?|versions/([1-9][0-9]{0,17})/document\\.(?:docx|pdf)))?");
    private AgentRoutes(){}
    /**
     * 按已知的文件路由确定下载名。
     * @param path 相对于报告接口的路径
     * @return 约定文件名，普通路由返回 null
     * @throws IllegalArgumentException 路径为空
     */
    public static String artifactFilename(String path){
        if(path==null || path.isBlank())throw new IllegalArgumentException("缺少文件路径");
        var match=EXERCISE.matcher(path);
        return match.matches() && match.group(3)!=null?ExerciseArtifacts.downloadName(match.group(3)):null;
    }
    /** 供 HTTP 适配器使用的响应，文件与 JSON 分开承载。 */
    public static final class Result {
        /** HTTP 状态码。 */
        public final int status;
        /** 结构化响应，文件下载时为空。 */
        public final JsonNode json;
        /** 原始文件内容，普通查询时为空。 */
        public final byte[] file;
        Result(int status,JsonNode json,byte[] file){this.status=status;this.json=json;this.file=file;}
    }
    /**
     * 统一校验外部路由后再分发给应用服务，GET 允许没有请求体。
     * @param service 报告业务入口
     * @param path 相对路径
     * @param method HTTP 方法
     * @param request 请求对象，无请求体时可为空
     * @return JSON 或文件响应
     * @throws IllegalArgumentException 路由参数缺失或请求体类型错误
     * @throws IOException 访问文档或存储失败
     */
    public static Result dispatch(AgentReports service,String path,String method,JsonNode request) throws IOException {
        if(service==null || path==null || path.isBlank() || method==null || method.isBlank())
            throw new IllegalArgumentException("缺少报告服务、路径或请求方法");
        if(request==null || request.isMissingNode() || request.isNull()){
            boolean noPayload = path.equals("/exercise/materials") || path.equals("/review-template/materials");
            if (("POST".equals(method) && !noPayload) || "PUT".equals(method)) {
                throw new IllegalArgumentException("缺少请求对象");
            }
            request=JSON.createObjectNode();
        }
        if(!request.isObject())throw new IllegalArgumentException("请求体必须是对象");
        if(path.equals("/authoring") || path.startsWith("/authoring/"))
            return service.authoring.dispatch(path,method,request);
        if(path.equals("/exercise/materials"))return method.equals("POST")?json(service.exerciseMaterials()):unsupported();
        Matcher exercise=EXERCISE.matcher(path);
        if(exercise.matches()){
            if(exercise.group(3)!=null)return method.equals("GET")?file(service.artifact(exercise.group(1),exercise.group(3))):unsupported();
            return method.equals("POST")?json(service.evidence(exercise.group(1),request)):unsupported();
        }
        try {
            if (path.equals("/review-template/materials"))
                return method.equals("POST") ? json(service.reviewMaterials()) : unsupported();
            if (path.equals("/document-library"))
                return method.equals("GET") ? json(service.documentCatalog()) : unsupported();
            if (path.equals("/document-library/import"))
                return method.equals("POST") ? json(service.importDocument(request)) : unsupported();
        } catch (ReportDocumentLibrary.Failure failure) {
            String code = failure.status == 409 ? "DOCUMENT_LIBRARY_CHANGED" : "DOCUMENT_LIBRARY_UNAVAILABLE";
            return new Result(failure.status, JSON.createObjectNode().put("status", failure.status)
                    .put("code", code).put("detail", failure.getMessage()), null);
        }
        if(path.equals("/materials") && method.equals("GET"))return json(JSON.createObjectNode().set("materials",service.materials()));
        if(path.equals("/reports")){
            if(method.equals("GET"))return json(JSON.createObjectNode().set("reports",service.reports()));
            if(method.equals("POST"))return new Result(201,service.create(request),null);
            return unsupported();
        }
        Matcher material=MATERIAL.matcher(path);
        if(material.matches())return method.equals("GET")?json(service.material(material.group(1))):unsupported();
        Matcher target=REPORT.matcher(path);
        if(!target.matches())throw new NoSuchFileException("没有这个报告接口");
        String id=target.group(1),action=target.group(2);
        if(action==null){
            if(method.equals("GET"))return json(service.get(id));
            if(method.equals("PUT"))return json(service.save(id,request));
            if(method.equals("DELETE")){
                service.deleteConversation(id,request);
                return json(JSON.createObjectNode().put("id",id));
            }
            return unsupported();
        }
        if(target.group(3)!=null){
            if(!method.equals("GET"))return unsupported();
            byte[] version=service.version(id,Long.parseLong(target.group(3)));
            return file(action.endsWith(".pdf")?WordDocuments.pdf(version):version);
        }
        if("preview.pdf".equals(action))return method.equals("GET")?file(service.preview(id)):unsupported();
        if(action.equals("name"))return method.equals("PUT")?json(service.renameConversation(id,request)):unsupported();
        if(!method.equals("POST"))return unsupported();
        if(action.startsWith("generation/"))return json(service.advance(id,request,action.substring("generation/".length())));
        switch(action){
            case "instructions":return json(service.instruct(id,request));
            case "instructions/apply":return json(service.resolveInstruction(id,request,true));
            case "instructions/discard":return json(service.resolveInstruction(id,request,false));
            case "generate":return json(service.generate(id,request));
            case "confirm":return json(service.confirm(id,request));
            default:return file(service.export(id,request));
        }
    }
    private static Result unsupported(){return new Result(405,JSON.createObjectNode().put("detail","此接口不支持该方法"),null);}
    private static Result json(JsonNode out){return new Result(200,out,null);}
    private static Result file(byte[] bytes){return new Result(200,null,bytes);}
}
