package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import javax.xml.stream.*;
import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.zip.*;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Read worksheet display text and saved formula values without running workbook code. */
final class WorkbookMaterial {
    private WorkbookMaterial() {}
    static void read(byte[] bytes,ArrayNode blocks)throws IOException {
        var parts=new HashMap<String,byte[]>();int entries=0;
        long expanded=0;
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))){
            for(ZipEntry e;(e=zip.getNextEntry())!=null;){
                if(++entries>10000)throw new IllegalArgumentException("工作簿文件数过多");
                String name=e.getName();
                boolean keep=name.matches("xl/(?:workbook\\.xml|_rels/workbook\\.xml\\.rels|sharedStrings\\.xml|worksheets/[^/]+\\.xml)");
                var out=keep?new ByteArrayOutputStream():null;byte[] buffer=new byte[8192];
                for(int n;(n=zip.read(buffer))!=-1;){
                    expanded+=n;if(expanded>64L*1024*1024)throw new IllegalArgumentException("解压后的工作簿过大");
                    if(keep)out.write(buffer,0,n);
                }
                if(keep)parts.put(name,out.toByteArray());
            }
        }
        try{
            var paths=new HashMap<String,String>();
            scan(parts.get("xl/_rels/workbook.xml.rels"),r->{
                if(!r.getLocalName().equals("Relationship") || "External".equals(attr(r,"TargetMode")))return;
                String ref=attr(r,"Target");
                if(ref==null || ref.isBlank())throw new XMLStreamException("工作表关联缺少目标");
                URI target=URI.create("/xl/workbook.xml").resolve(ref).normalize();
                if(!target.isAbsolute() && target.getPath().startsWith("/xl/worksheets/"))
                    paths.put(attr(r,"Id"),target.getPath().substring(1));
            });
            var shared=new ArrayList<String>();
            if(parts.containsKey("xl/sharedStrings.xml"))scan(parts.get("xl/sharedStrings.xml"),r->{
                if(r.getLocalName().equals("si"))shared.add(richText(r,"si"));
            });
            int[] cells={0};
            scan(parts.get("xl/workbook.xml"),r->{
                if(!r.getLocalName().equals("sheet"))return;
                String name=attr(r,"name"),part=paths.get(attr(r,"id"));
                if(part==null)return;
                var rows=JSON.createArrayNode();var indices=JSON.createArrayNode();
                scan(parts.get(part),sheet->{
                    if(!sheet.getLocalName().equals("row"))return;
                    String number=attr(sheet,"r");var row=JSON.createArrayNode();int col=0;
                    while(sheet.hasNext()){
                        int event=sheet.next();
                        if(event==XMLStreamConstants.END_ELEMENT && sheet.getLocalName().equals("row"))break;
                        if(event!=XMLStreamConstants.START_ELEMENT || !sheet.getLocalName().equals("c"))continue;
                        String ref=attr(sheet,"r"),type=attr(sheet,"t");int target=ref==null?col:column(ref);
                        if(target<col || target>=256)throw new IllegalArgumentException("工作表超出支持的 256 列范围");
                        while(col<target){row.add("");col++;}
                        String value=richText(sheet,"c");
                        if("s".equals(type))value=shared.get(Integer.parseInt(value));
                        row.add(value);col++;
                    }
                    if(row.isEmpty())return;
                    if((cells[0]+=row.size())>150000 || rows.size()>=10000)throw new IllegalArgumentException("工作表超过可预览的行列范围");
                    rows.add(row);indices.add(number==null?rows.size():Integer.parseInt(number));
                });
                if(!rows.isEmpty()){
                    blocks.addObject().put("type","heading").put("level",1).put("text",name);
                    var table=blocks.addObject().put("type","table").put("sheet",name);table.set("rows",rows);table.set("sheetRows",indices);
                }
            });
        }catch(XMLStreamException|IndexOutOfBoundsException|NumberFormatException error){throw new IOException("工作表索引或单元格内容无效",error);}
    }
    private interface Element {void read(XMLStreamReader reader)throws XMLStreamException;}
    private static void scan(byte[] part,Element visit)throws XMLStreamException{
        if(part==null)throw new XMLStreamException("缺少工作簿文件");
        var factory=XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD,false);factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
        var r=factory.createXMLStreamReader(new ByteArrayInputStream(part));
        try{while(r.hasNext())if(r.next()==XMLStreamConstants.START_ELEMENT)visit.read(r);}finally{r.close();}
    }
    private static String attr(XMLStreamReader r,String name){
        for(int i=0;i<r.getAttributeCount();i++)if(r.getAttributeLocalName(i).equals(name))return r.getAttributeValue(i);
        return null;
    }
    private static String richText(XMLStreamReader r,String end)throws XMLStreamException{
        var text=new StringBuilder();
        while(r.hasNext()){
            int event=r.next();
            if(event==XMLStreamConstants.END_ELEMENT && r.getLocalName().equals(end))break;
            if(event==XMLStreamConstants.START_ELEMENT && (r.getLocalName().equals("t") || r.getLocalName().equals("v")))text.append(r.getElementText());
        }
        return text.toString();
    }
    private static int column(String ref){
        int n=0;
        for(int i=0;i<ref.length() && ref.charAt(i)>='A' && ref.charAt(i)<='Z';i++){
            n=n*26+ref.charAt(i)-'A'+1;if(n>256)return n;
        }
        return n-1;
    }
}
