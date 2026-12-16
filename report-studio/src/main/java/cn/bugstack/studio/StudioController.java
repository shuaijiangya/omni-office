package cn.bugstack.studio;

import cn.bugstack.application.reportagent.AgentRoutes;
import cn.bugstack.application.word.WordDocuments;
import cn.bugstack.application.document.DocumentGenerationApplication;
import cn.bugstack.application.template.WordStyleSampleReport;
import cn.bugstack.export.api.ReportOutputFormat;
import cn.bugstack.protocol.document.DocumentLayoutSpec;
import org.springframework.beans.factory.annotation.Value;
import cn.bugstack.office.docx.style.FormFormatStandard;
import cn.bugstack.office.docx.style.WordFormatConfig;
import cn.bugstack.application.template.importer.TemplateTypography;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import java.util.*;

@RestController
public class StudioController {
    private static final String AGENT="/v1/report-agent", LIBRARY="/v1/word-content-templates", STYLES="/v1/word-style-templates";
    private static final int FILE_LIMIT=25*1024*1024;
    private static final MediaType DOCX=MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
    private final StudioApplication.Workspace space;
    private final ObjectMapper mapper;
    private final Map<String,String> installed=new LinkedHashMap<>();
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(StudioController.class);

    private final DocumentGenerationApplication documents;

    /**
     * 验证工作区依赖后安装随应用分发的内容模板。
     * @param space 已装配的工作区服务
     * @param mapper 请求与响应的 JSON 转换器
     * @param root 模板和预览的工作目录
     * @throws Exception 工作区配置缺失或模板安装失败
     */
    public StudioController(StudioApplication.Workspace space,ObjectMapper mapper,
                            @Value("${studio.root}") java.nio.file.Path root)throws Exception{
        if (space == null || space.reports() == null || space.templates() == null || space.styles() == null
                || space.models() == null || mapper == null || root == null) {
            throw new IllegalArgumentException("工作区、模板库、模型设置或请求解析器缺失");
        }
        this.documents=new DocumentGenerationApplication(root.resolve("style-preview"));
        this.space=space;
        this.mapper=mapper;
        install("design","软件设计说明");
        install("requirements","软件需求规格说明");
        install("analysis","数据分析报告");
    }

    private void install(String kind,String name)throws Exception{
        byte[] original=new ClassPathResource("templates/"+kind+".docx").getContentAsByteArray();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
        for(var t:space.templates().list()){
            if(!name.equals(t.path("name").asText()))continue;
            String id=t.get("templateId").asText();
            if(hash.equals(space.templates().read(id).at("/source/sha256").asText())){
                installed.put(kind,id);return;
            }
        }
        String id=space.templates().importWord(name+".docx",".docx",original).required("templateId").asText();
        installed.put(kind,id);
    }

    @GetMapping("/v1/studio")
    ObjectNode info()throws IOException{
        var data=space.models().info().put("runtime",space.runtime());
        var list=data.putArray("templates");
        Map<String,ObjectNode> all=new LinkedHashMap<>();
        for(var entry:space.templates().list())all.put(entry.path("templateId").asText(),entry.deepCopy());
        installed.forEach((kind,id)->{
            var item=all.remove(id);
            if(item!=null)list.add(item.put("kind",kind));
        });
        all.values().forEach(t->list.add(t.put("kind","custom")));
        return data;
    }

    @GetMapping("/v1/studio/model")
    ObjectNode modelSettings(){return space.models().settings();}

    @PutMapping(value="/v1/studio/model",consumes=MediaType.APPLICATION_JSON_VALUE)
    ObjectNode saveModel(@RequestBody ObjectNode input)throws IOException{
        return space.models().save(input);
    }

    @PostMapping(value="/v1/studio/model/test",consumes=MediaType.APPLICATION_JSON_VALUE)
    ObjectNode testModel(@RequestBody ObjectNode input){return space.models().test(input);}

    @GetMapping(LIBRARY)
    ObjectNode list()throws IOException{return mapper.createObjectNode().set("templates",space.templates().list());}

    @GetMapping(value="/pdfjs/{module:pdf|pdf\\.worker}.min.mjs",produces="text/javascript")
    ClassPathResource pdfModule(@PathVariable("module") String module){
        return new ClassPathResource("vendor/pdfjs/"+module+".min.mjs");
    }

    @GetMapping("/v1/document-specs/word-styles")
    ObjectNode editorCatalog(){
        return mapper.createObjectNode().set("formFormat",FormFormatStandard.editorCatalog());
    }

    @GetMapping(LIBRARY+"/{id}")
    ObjectNode content(@PathVariable("id") String id)throws IOException{
        return space.templates().read(id);
    }

    @PostMapping(LIBRARY+"/{id}/copy")
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode copyContent(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        var title=name(input.path("name").textValue());
        var request=mapper.createObjectNode().put("sourceSha256",content(id).at("/source/sha256").asText());
        request.putObject("edits");
        var copy=space.templates().importWord(title+".docx",".docx",space.templates().export(id,request));
        return mapper.createObjectNode().put("templateId",copy.required("templateId").asText())
                .put("name",title).put("kind","custom").put("sectionCount",copy.required("sections").size());
    }

    @GetMapping(LIBRARY+"/{id}/preview")
    ObjectNode pages(@PathVariable("id") String id)throws IOException{
        return space.templates().preview(id);
    }

    @GetMapping(LIBRARY+"/{id}/preview.pdf")
    ResponseEntity<byte[]> pagePdf(@PathVariable("id") String id,@RequestParam("revision") int revision)throws IOException{
        return file(space.templates().previewPdf(id,revision),true,"页面预览.pdf");
    }

    @GetMapping(LIBRARY+"/{id}/recognized-styles")
    ObjectNode recognized(@PathVariable("id") String id,@RequestParam(value="anchor",required=false) String anchor,
                          @RequestParam(value="table",required=false) String table,
                          @RequestParam(value="row",required=false) Integer row,
                          @RequestParam(value="column",required=false) Integer column)throws IOException{
        if(table==null ? anchor==null || anchor.isBlank() || row!=null || column!=null
                       : table.isBlank() || row==null || column==null || row<0 || column<0)
            throw new IllegalArgumentException("请选择段落或表格单元格");
        return space.templates().recognitionStyles(id,anchor,table,row==null?0:row,column==null?0:column);
    }

    @PutMapping(LIBRARY+"/{id}/paragraph-style")
    ObjectNode paragraphStyle(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        requireCustom(id);
        return space.templates().saveParagraphStyle(id,input);
    }

    @PutMapping(LIBRARY+"/{id}/paragraph-text")
    ObjectNode paragraphText(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        requireCustom(id);
        return space.templates().saveParagraphText(id,input);
    }

    @PostMapping(LIBRARY+"/{id}/export")
    ResponseEntity<byte[]> exportContent(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        return file(space.templates().export(id,input),false,content(id).path("name").asText()+".docx");
    }

    @GetMapping(LIBRARY+"/{id}/source")
    ResponseEntity<byte[]> source(@PathVariable("id") String id)throws IOException{
        var file=space.templates().source(id);
        return file(Files.readAllBytes(file),false,space.templates().read(id).path("name").asText()+".docx");
    }

    @PostMapping(LIBRARY+"/import")
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode uploadTemplate(@RequestParam("fileName") String name,HttpServletRequest request)throws IOException{
        if(!name.toLowerCase(Locale.ROOT).endsWith(".docx"))throw new IllegalArgumentException("请上传 DOCX 模板");
        var item=space.templates().importWord(name,".docx",read(request,FILE_LIMIT));
        return mapper.createObjectNode().put("templateId",item.get("templateId").asText()).put("name",item.get("name").asText())
                .put("kind","custom").put("sectionCount",item.path("sections").size());
    }

    private static String name(String value){
        if(value==null || value.isBlank() || value.length()>180 || value.contains("/") || value.contains("\\")
                || value.codePoints().anyMatch(Character::isISOControl))throw new IllegalArgumentException("请输入有效的名称");
        return value.strip();
    }

    private void requireCustom(String id){
        if(installed.containsValue(id))throw new IllegalArgumentException("内置内容模板仅可查看和使用");
    }

    @PutMapping(LIBRARY+"/{id}")
    ObjectNode renameTemplate(@PathVariable("id") String id,@RequestBody ObjectNode body)throws IOException{
        requireCustom(id);
        return space.templates().rename(id,name(body.path("name").textValue()));
    }

    @DeleteMapping(LIBRARY+"/{id}")
    Map<String,String> removeTemplate(@PathVariable("id") String id)throws IOException{
        requireCustom(id);
        space.templates().delete(id);
        return Map.of("deleted",id);
    }

    @GetMapping(STYLES)
    ObjectNode styles()throws IOException{
        var data=mapper.createObjectNode();
        data.set("namedSizes",FormFormatStandard.catalog().at("/options/namedSizesPt"));
        data.set("templates",space.styles().list(true));
        return data;
    }

    private static ObjectNode publicStyle(ObjectNode style){
        // The original Word layout and import metadata stay in the workspace.
        style.remove("wordImport");
        return style;
    }

    @GetMapping(STYLES+"/{id}")
    ObjectNode style(@PathVariable("id") String id)throws IOException{
        return publicStyle(space.styles().read(id));
    }

    @GetMapping(STYLES+"/{id}/editor")
    ObjectNode editorStyle(@PathVariable("id") String id)throws IOException{
        var result=space.styles().read(id);
        if(result.has("wordImport")){
            var imported=(ObjectNode)result.get("wordImport");
            imported.retain("layout","templateStyles","reviewIssues");
            ((ObjectNode)imported.get("layout")).retain("paperSize","orientation");
        }
        return result;
    }

    @PostMapping({STYLES+"/{id}/export",STYLES+"/{id}/preview.pdf"})
    ResponseEntity<byte[]> sample(@PathVariable("id") String id,@RequestBody ObjectNode draft,
                                  HttpServletRequest request)throws IOException{
        var layout=mapper.treeToValue(space.styles().reportLayout(id,draft),DocumentLayoutSpec.class);
        if(layout.getStyleTemplateBaseId()!=null)
            layout.setResolvedStyleTemplate(space.styles().openBase(layout.getStyleTemplateBaseId()));
        var word=documents.exportToBytes(WordStyleSampleReport.create(layout),ReportOutputFormat.DOCX);
        return request.getRequestURI().endsWith(".pdf") ? file(WordDocuments.pdf(word),true,"样式预览.pdf")
                : file(word,false,"样式示例.docx");
    }

    @PostMapping(STYLES+"/import")
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode importStyle(@RequestParam("fileName") String fileName,HttpServletRequest request)throws IOException{
        if(!fileName.toLowerCase(Locale.ROOT).endsWith(".docx"))throw new IllegalArgumentException("请上传 DOCX 样式模板");
        String title=name(fileName.substring(0,fileName.length()-5));
        var temp=Files.createTempFile("studio-style-", ".docx");
        try{
            Files.write(temp,read(request,FILE_LIMIT));
            return publicStyle(space.styles().importWord(title,temp));
        }finally{Files.deleteIfExists(temp);}
    }

    @PostMapping(STYLES)
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode createStyle(@RequestBody ObjectNode input)throws IOException{
        return saveStyle(null,input);
    }

    @PutMapping(STYLES+"/{id}")
    ObjectNode saveStyle(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        name(input.path("name").textValue());
        var format=mapper.createObjectNode();
        format.set("rules",input.path("rules"));
        if(input.has("regions"))format.set("regions",input.get("regions"));
        WordFormatConfig.validate(format);
        TemplateTypography.resolve(input.path("rules"));
        return publicStyle(space.styles().save(id,input));
    }

    @DeleteMapping(STYLES+"/{id}")
    Map<String,String> removeStyle(@PathVariable("id") String id,
                                   @RequestParam(value="revision",required=false) Long revision)throws IOException{
        space.styles().delete(id,revision);
        return Map.of("deleted",id);
    }

    @PostMapping(AGENT+"/materials")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode uploadMaterial(@RequestParam("filename") String name,HttpServletRequest request)throws IOException{
        return space.reports().upload(name,read(request,FILE_LIMIT));
    }

    @GetMapping(AGENT+"/materials")
    JsonNode materials()throws IOException{
        return AgentRoutes.dispatch(space.reports(),"/materials","GET",null).json;
    }

    @GetMapping(AGENT+"/materials/{id}")
    ObjectNode material(@PathVariable("id") String id)throws IOException{
        return space.reports().materialPreview(id);
    }

    @GetMapping(AGENT+"/materials/{id}/source")
    ResponseEntity<byte[]> downloadMaterial(@PathVariable("id") String id)throws IOException{
        return file(space.reports().materialSource(id),false,space.reports().materialName(id),MediaType.APPLICATION_OCTET_STREAM);
    }

    @PutMapping(AGENT+"/materials/{id}")
    ObjectNode renameMaterial(@PathVariable("id") String id,@RequestBody ObjectNode input)throws IOException{
        return space.reports().renameMaterial(id,name(input.path("name").textValue()));
    }

    @DeleteMapping(AGENT+"/materials/{id}")
    Map<String,String> removeMaterial(@PathVariable("id") String id)throws IOException{
        space.reports().deleteMaterial(id);
        return Map.of("deleted",id);
    }

    @RequestMapping(value={AGENT+"/authoring",AGENT+"/authoring/**"},method={RequestMethod.POST,RequestMethod.GET})
    ResponseEntity<?> dispatch(HttpServletRequest request)throws IOException{
        var path=request.getRequestURI().substring(AGENT.length());
        JsonNode body=null;
        if("POST".equals(request.getMethod())){
            if(!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(
                    Objects.toString(request.getContentType(),"application/octet-stream"))))throw new IllegalArgumentException("请提交 JSON 数据");
            body=mapper.readTree(read(request,2*1024*1024));
            if(body==null || !body.isObject())throw new IllegalArgumentException("请求格式错误");
        }
        AgentRoutes.Result result;
        String seen=request.getHeader("X-Studio-Model-Revision");
        if(body!=null && seen!=null){
            // Keep the model selection stable until SrsAuthoring has enqueued the turn.
            synchronized(space.models()){
                if(!space.models().revision().equals(seen))
                    return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED)
                            .body(Map.of("detail","模型配置已在其他页面更新，请打开「模型设置」核对后重新提交。"));
                result=AgentRoutes.dispatch(space.reports(),path,request.getMethod(),body);
            }
        }else result=AgentRoutes.dispatch(space.reports(),path,request.getMethod(),body);
        if(result.file==null)return ResponseEntity.status(result.status).body(result.json);
        boolean pdf=path.endsWith(".pdf");
        String[] segments=path.split("/");
        String version=segments[3].equals("versions")?segments[4]:"工作稿";
        var document=AgentRoutes.dispatch(space.reports(),"/authoring/"+segments[2],"GET",null).json;
        String title=document.path("title").asText("报告");
        return file(result.file,pdf,title+"-"+version+(pdf?".pdf":".docx"));
    }

    private static ResponseEntity<byte[]> file(byte[] bytes,boolean pdf,String name){
        return file(bytes,pdf,name,pdf?MediaType.APPLICATION_PDF:DOCX);
    }

    private static ResponseEntity<byte[]> file(byte[] bytes,boolean pdf,String name,MediaType type){
        var disposition=ContentDisposition.builder(pdf?"inline":"attachment")
                .filename(name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]","_"),StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION,disposition.toString()).body(bytes);
    }

    private static byte[] read(HttpServletRequest request,int limit)throws IOException{
        byte[] data=request.getInputStream().readNBytes(limit+1);
        if(data.length>limit)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"文件过大");
        if(data.length==0)throw new IllegalArgumentException("内容为空");
        return data;
    }

    @ExceptionHandler(NoSuchFileException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String,String> missing(){return Map.of("detail","文档、模板或资料不存在，请刷新后重试");}

    @ExceptionHandler(ConcurrentModificationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String,String> conflict(){return Map.of("detail","版本已变化，请刷新后再操作");}

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    Map<String,String> invalid(IllegalArgumentException e){
        return Map.of("detail",Objects.toString(e.getMessage(),"输入不符合要求"));
    }

    @ExceptionHandler(IOException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    Map<String,String> failure(IOException e){
        LOG.warn("Report I/O error: {}",e.getClass().getSimpleName());
        return Map.of("detail","读写或校验失败，原稿已保留。请检查文件格式和内容。");
    }
}
