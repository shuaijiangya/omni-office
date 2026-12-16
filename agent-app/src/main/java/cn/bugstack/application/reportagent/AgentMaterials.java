package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.imageio.ImageIO;

final class AgentMaterials {
    static final ObjectMapper JSON=new ObjectMapper();
    static final int MAX_BYTES=25*1024*1024;
    private AgentMaterials(){}

    static ObjectNode parse(String name,byte[] bytes) throws IOException {
        if(name==null || name.isBlank() || name.length()>180 || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("材料文件名无效");
        if(bytes.length==0 || bytes.length>MAX_BYTES)throw new IllegalArgumentException("请选择 25 MiB 以内的非空材料");
        String ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        if(ext.equals("doc") || ext.equals("docx"))return WordDocuments.parse(bytes,name);
        var data=JSON.createObjectNode().put("title",name);
        var blocks=data.putArray("blocks");
        if(ext.equals("xlsx"))WorkbookMaterial.read(bytes,blocks);
        else if(ext.equals("pdf")){
            if(bytes.length<5 || !new String(bytes,0,5,StandardCharsets.US_ASCII).equals("%PDF-"))throw new IllegalArgumentException("PDF 文件头无效");
            try(var doc=org.apache.pdfbox.Loader.loadPDF(bytes)){
                new org.apache.pdfbox.text.PDFTextStripper(){
                    int chars=0;
                    @Override protected void writePage()throws IOException{
                        var page=new java.io.StringWriter();var previous=output;output=page;
                        try{super.writePage();}finally{output=previous;}
                        String value=page.toString().strip();chars+=value.length();
                        if(chars>3000000 || blocks.size()>=12000)throw new IllegalArgumentException("PDF 文字超出材料范围");
                        if(!value.isEmpty())blocks.addObject().put("type","paragraph").put("page",getCurrentPageNo()).put("text",value);
                    }
                }.writeText(doc,java.io.Writer.nullWriter());
                if(blocks.isEmpty())throw new IllegalArgumentException("PDF 没有可读取的文字层");
            }
        }else if(Set.of("jpg","jpeg","png").contains(ext)) {
            String mime=ext.equals("png")?"image/png":"image/jpeg";
            try(var in=ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers=ImageIO.getImageReaders(in);
                if(!readers.hasNext()) throw new IllegalArgumentException("无法识别图片");
                var reader=readers.next();
                try {
                    reader.setInput(in,true,true);
                    if(!mime.equals("image/"+reader.getFormatName().toLowerCase(Locale.ROOT))
                            || (long)reader.getWidth(0)*reader.getHeight(0)>40000000)
                        throw new IllegalArgumentException("图片类型不匹配或像素过大");
                } finally {reader.dispose();}
            }
            blocks.addObject().put("type","image").put("mime",mime).put("data",Base64.getEncoder().encodeToString(bytes)).put("alt",name);
        } else {
            if(!Set.of("txt","md","csv","json").contains(ext))throw new IllegalArgumentException("支持 Word、PDF、XLSX、CSV、UTF-8 文本、Markdown、JSON、PNG 和 JPEG");
            String text;
            try {text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();}
            catch(java.nio.charset.CharacterCodingException e){throw new IllegalArgumentException("文本材料请使用 UTF-8 编码",e);}
            if(text.startsWith("\uFEFF"))text=text.substring(1);
            if(text.length()>3000000 || text.indexOf(0)>=0)throw new IllegalArgumentException("文本过长或包含无效字符");
            if(ext.equals("json")){var json=JSON.readTree(text);if(json==null)throw new IllegalArgumentException("JSON 没有内容");blocks.addObject().put("type","paragraph").put("text",json.toPrettyString());}
            else if(ext.equals("csv")) readCsv(text,blocks.addObject().put("type","table").putArray("rows"));
            else for(String line:text.split("\\R")) {
                if(line.isBlank())continue;
                int level=0;
                if(ext.equals("md"))while(level<line.length() && level<6 && line.charAt(level)=='#')level++;
                if(level>0 && line.length()>level && line.charAt(level)==' ') {
                    blocks.addObject().put("type","heading").put("level",level).put("text",line.substring(level+1).strip());
                } else blocks.addObject().put("type","paragraph").put("text",line);
                if(blocks.size()>12000)throw new IllegalArgumentException("每份材料最多 12000 个内容块");
            }
        }
        if(blocks.isEmpty())throw new IllegalArgumentException("未识别到可用内容");
        return data;
    }

    private static void readCsv(String text,ArrayNode rows){
        ArrayNode row=JSON.createArrayNode();StringBuilder field=new StringBuilder();boolean quoted=false,closed=false;
        for(int i=0;i<text.length();i++){
            char ch=text.charAt(i);
            if(ch=='"'){
                if(quoted && i+1<text.length() && text.charAt(i+1)=='"'){field.append(ch);i++;}
                else if(quoted){quoted=false;closed=true;}
                else if(!closed && field.length()==0)quoted=true;
                else throw new IllegalArgumentException("CSV 引号位置无效");
            }else if(!quoted && (ch==',' || ch=='\n' || ch=='\r')){
                row.add(field.toString());field.setLength(0);closed=false;
                if(row.size()>256)throw new IllegalArgumentException("CSV 列数过多");
                if(ch!=','){
                    rows.add(row);row=JSON.createArrayNode();
                    if(rows.size()>10000)throw new IllegalArgumentException("CSV 行数过多");
                    if(ch=='\r' && i+1<text.length() && text.charAt(i+1)=='\n')i++;
                }
            }else if(closed)throw new IllegalArgumentException("CSV 分隔符无效");
            else field.append(ch);
        }
        if(quoted)throw new IllegalArgumentException("CSV 中的引号没有闭合");
        if(field.length()>0 || row.size()>0 || closed)rows.add(row.add(field.toString()));
        if(rows.isEmpty())throw new IllegalArgumentException("CSV 为空");
    }
}
