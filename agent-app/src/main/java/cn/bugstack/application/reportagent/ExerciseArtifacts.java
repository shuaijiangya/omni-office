package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import cn.bugstack.application.template.FileWordFormatTemplates;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import javax.xml.stream.*;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

final class ExerciseArtifacts {
    private static final Map<String,String> TITLES=Map.of("analysis.docx","演训数据分析","quality.pdf","数据质量报告",
            "results.xlsx","能力指标计算结果","fit.docx","模板适配分析","outline.docx","报告目录方案","mapping.xlsx","章节材料映射");
    static String downloadName(String name){return TITLES.get(name)+name.substring(name.lastIndexOf('.'));}
    static byte[] create(JsonNode record,String name,FileWordFormatTemplates styles)throws IOException{
        String title=TITLES.get(name);if(title==null)throw new FileNotFoundException(name);
        var draft=JSON.createObjectNode().put("title",title);
        var blocks=draft.putArray("blocks");var x=record.required("exercise");
        String attribution=record.path("title").asText()+" · 读者服务模拟评估 · 修订 "+record.path("revision").asText();
        blocks.addObject().put("type","paragraph").put("text",attribution);
        var rows=JSON.createArrayNode();
        Map<String,String> names=new HashMap<>();
        for(JsonNode b:x.path("batches"))names.put(b.get("id").asText(),b.get("name").asText());
        switch(name){
            case "analysis.docx":
                row(rows,"资料","场次","年度","记录数","口径","用途");
                for(JsonNode b:x.path("batches"))row(rows,b.path("name"),b.path("key"),b.path("year"),b.path("count"),b.path("definition"),b.path("scope"));break;
            case "quality.pdf":
                row(rows,"来源","记录数","结构异常","缺少复核单号","原件 SHA-256");
                for(JsonNode b:x.path("batches"))row(rows,b.path("name"),b.path("count"),b.path("invalidRows"),b.path("missingReferences"),b.path("sha256"));break;
            case "results.xlsx":
                row(rows,"年度","读者服务指标","已登记值","计算口径","登记册","用于本次报告");
                for(JsonNode b:x.path("batches"))if(b.has("rate"))row(rows,b.get("year"),ReaderExercise.METRIC,b.get("rate")+"%",ReaderExercise.DEFINITION,b.get("register"),b.get("scope"));break;
            case "fit.docx":
                row(rows,"项目","本次策划");row(rows,"用户要求",record.path("prompt"));row(rows,"推荐模板",x.path("recommended"));
                row(rows,"当前采用",x.path("template"));row(rows,"推荐依据",x.path("reason"));row(rows,"适用边界",ReaderExercise.BOUNDARY);break;
            case "outline.docx":
                row(rows,"标题层级","章节","调整依据","编写重点");
                int i=0;for(JsonNode s:record.path("sections"))row(rows,s.get("level"),s.get("title"),x.path("mapping").path(i++).get("reason"),s.get("focus"));break;
            case "mapping.xlsx":
                row(rows,"章节","已绑定来源","覆盖状态","校验说明");for(JsonNode m:x.path("mapping")){
                    var refs=new ArrayList<String>();m.path("sources").forEach(id->refs.add(names.getOrDefault(id.asText(),id.asText())));
                    row(rows,m.get("title"),String.join("、",refs),m.path("gap").asText().isBlank()?"已覆盖":"待补充",m.path("gap"));
                }break;
            default:throw new FileNotFoundException(name);
        }
        if(name.endsWith(".xlsx")){row(rows,"版本",attribution,record.get("id"));return workbook(title,rows);}
        blocks.addObject().put("type","table").set("rows",rows);
        if(name.equals("quality.pdf")){
            var details=JSON.createArrayNode();row(details,"材料","原件行号（含表头）","记录编号","校验结果");
            for(JsonNode b:x.path("batches"))for(JsonNode issue:b.path("issues"))
                row(details,b.path("name"),issue.get("row"),issue.get("recordId"),issue.get("problem"));
            if(details.size()>1){
                blocks.addObject().put("type","paragraph").put("text","质量问题位置（每份材料列出前 40 条）");
                blocks.addObject().put("type","table").set("rows",details);
            }
        }
        byte[] word=WordDocuments.export(draft,styles,record.path("templateId").asText());
        return name.endsWith(".pdf")?WordDocuments.pdf(word):word;
    }
    private static void row(ArrayNode rows,Object... values){
        var row=rows.addArray();for(Object v:values)row.add(v instanceof JsonNode?((JsonNode)v).asText():String.valueOf(v));
    }
    private static final String SS="http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL="http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static String relation(String type,String target){
        return "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\""+REL+"/"+type+"\" Target=\""+target+"\"/></Relationships>";
    }
    private static void part(ZipOutputStream zip,String path,String xml)throws IOException{
        zip.putNextEntry(new ZipEntry(path));zip.write(xml.getBytes(StandardCharsets.UTF_8));zip.closeEntry();
    }
    private static byte[] workbook(String title,JsonNode rows)throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(bytes)){
            part(zip,"[Content_Types].xml","<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>");
            part(zip,"_rels/.rels",relation("officeDocument","xl/workbook.xml"));
            part(zip,"xl/workbook.xml","<workbook xmlns=\""+SS+"\" xmlns:r=\""+REL+"\"><sheets><sheet name=\""+title+"\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip,"xl/_rels/workbook.xml.rels",relation("worksheet","worksheets/sheet1.xml"));
            zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            var w=XMLOutputFactory.newFactory().createXMLStreamWriter(zip,"UTF-8");
            w.writeStartElement("worksheet");w.writeDefaultNamespace(SS);w.writeStartElement("sheetData");int n=0;
            for(JsonNode row:rows){
                w.writeStartElement("row");w.writeAttribute("r",Integer.toString(++n));int col=0;
                for(JsonNode cell:row){
                    w.writeStartElement("c");w.writeAttribute("r",String.valueOf((char)('A'+col++))+n);w.writeAttribute("t","inlineStr");
                    w.writeStartElement("is");w.writeStartElement("t");w.writeCharacters(cell.asText());w.writeEndElement();w.writeEndElement();w.writeEndElement();
                }w.writeEndElement();
            }
            w.writeEndElement();w.writeEndElement();w.flush();zip.closeEntry();
        }catch(XMLStreamException e){throw new IOException("写入工作表失败",e);}
        return bytes.toByteArray();
    }
    private ExerciseArtifacts(){}
}
