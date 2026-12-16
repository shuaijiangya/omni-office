package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;
import java.io.ByteArrayInputStream;
import java.util.zip.ZipInputStream;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

import static cn.bugstack.application.template.importer.WordContentReader.children;
import static cn.bugstack.application.template.importer.NativeWordReport.child;

/** A template owns its anchors and styles. Callers supply ordered text/cell values only. */
public final class NativeTemplateDraft {
    private static final JsonNodeFactory JSON=JsonNodeFactory.instance;
    private NativeTemplateDraft(){}

    /**
     * 从导入记录解析内容锚点，保护不可改写的对象。
     * @param record 含章节数组的内容模板记录
     * @return 可供生成或修改的有序块
     * @throws IllegalArgumentException 缺少有效章节
     */
    public static ArrayNode read(JsonNode record) {
        if(record==null || !record.path("sections").isArray())throw new IllegalArgumentException("缺少内容模板章节");
        var blocks=JSON.arrayNode();
        Set<String> prose=new HashSet<>();
        for(var group:record.at("/format/sectionTextGroups"))
            for(var a:group.path("anchors"))prose.add(a.asText());
        for(var s:record.path("sections")){
            var heading=blocks.addObject().put("type","heading").put("id",s.required("id").asText())
                    .put("text",s.required("title").asText()).put("level",s.required("level").asInt());
            if(s.has("numberLabel"))heading.set("number",s.get("numberLabel"));
            for(var b:s.path("blocks")){
                var block=blocks.addObject().put("id",b.required("id").asText()).put("type",b.required("type").asText());
                if(b.has("rows")){
                    var rows=block.putArray("rows");
                    for(var row:b.get("rows")){
                        var cells=rows.addArray();
                        for(var cell:row.path("cells")){
                            cells.add(cell.path("text").asText());
                            if(cell.has("blocks") || cell.path("complexContent").asBoolean() || cell.path("rowSpan").asInt(1)>1)
                                block.put("locked",true);
                        }
                        if(cells.size()!=rows.get(0).size())block.put("variableRows",true);
                        if(cells.isEmpty() || cells.size()>32)block.put("locked",true);
                    }
                    if(rows.isEmpty())block.put("locked",true);
                }else{
                    block.put("text",b.required("text").asText());
                    if(!prose.contains(b.path("sourceAnchor").asText()))block.put("locked",true);
                }
            }
        }
        if(blocks.isEmpty())throw new IllegalArgumentException("未识别到章节，请先在 Word 中设置标题样式。");
        return blocks;
    }

    private static Map<String,Element> index(Element body) {
        Map<String,Element> positions=new LinkedHashMap<>();
        int section=0,offset=0;
        for(Element node:children(body,"p","tbl")){
            String anchor="s"+section+"-b"+offset++;
            positions.put(anchor,node);
            if("p".equals(node.getLocalName()) && node.getElementsByTagNameNS(node.getNamespaceURI(),"sectPr").getLength()>0){
                section++;offset=0;
            }
        }
        return positions;
    }

    private static Element position(Map<String,Element> positions,String id){
        Element node=positions.get(id.substring(id.indexOf('-')+1));
        if(node==null)throw new IllegalArgumentException("模板与原文位置不一致，请重新载入模板");
        return node;
    }

    /**
     * 检查内容块标识、锁定对象、章节顺序及表格形状。
     * @param original 模板原始正文数组
     * @param draft 待导出正文数组
     * @throws IllegalArgumentException 结构不满足模板约束
     */
    public static void validate(JsonNode original,JsonNode draft){
        if(original==null || !original.isArray() || original.isEmpty() || draft==null)throw new IllegalArgumentException("缺少模板或正文块");
        if(!draft.isArray() || draft.isEmpty() || draft.size()>5000 || draft.toString().length()>2_000_000)
            throw new IllegalArgumentException("模板稿件为空或超出处理上限");
        var remaining=new LinkedHashMap<String,JsonNode>();
        for (var b : original) {
            if (remaining.put(blockId(b), b) != null) {
                throw new IllegalArgumentException("模板中的内容位置重复");
            }
        }
        Set<String> ids=new HashSet<>();
        int cursor=0;
        for(var b:draft){
            String id=blockId(b);
            if(!ids.add(id))throw new IllegalArgumentException("内容位置重复");
            JsonNode old=remaining.remove(id);
            if(old==null){
                if(!Set.of("paragraph","table").contains(b.path("type").asText()) || cursor==0)
                    throw new IllegalArgumentException("只能在模板章节中新增正文和表格");
                continue;
            }
            while(cursor<original.size() && !id.equals(original.get(cursor).path("id").asText()))cursor++;
            if(cursor++>=original.size() || !old.path("type").equals(b.path("type")))
                throw new IllegalArgumentException("不能重新排列模板内容");
            if((old.has("level") || old.path("locked").asBoolean()) && !old.equals(b))
                throw new IllegalArgumentException("模板标题及含域、嵌套或纵向合并的内容仅可保留");
            if(old.has("rows") && !old.equals(b)){
                if(b.has("sourceColumns"))throw new IllegalArgumentException("模板表格需保留原列结构");
                var rows=b.path("rows");
                if(rows.isEmpty() || rows.size()>250)throw new IllegalArgumentException("请保留表格结构");
                for(int r=0;r<rows.size();r++){
                    var source=old.path("rows").path(rowIndex(b,r,old.path("rows").size()));
                    if(source.size()!=rows.get(r).size())throw new IllegalArgumentException("表格列数与模板行不一致");
                }
            }
        }
        for(var old:remaining.values())if(old.has("level") || old.path("locked").asBoolean())
            throw new IllegalArgumentException("不能删除模板标题或受保护的内容");
    }
    // 先检查每个锚点的结构，防止缺失值被 asText() 隐式写成 "null"。
    private static String blockId(JsonNode block) {
        if (block == null || !block.isObject() || !block.path("id").isTextual() || block.path("id").asText().isBlank()
                || !block.path("type").isTextual() || block.path("type").asText().isBlank()) {
            throw new IllegalArgumentException("正文块缺少有效的标识或类型");
        }
        if (block.has("rows")) {
            if (!block.path("rows").isArray()) throw new IllegalArgumentException("缺少表格行数组");
            for (var row : block.path("rows")) {
                if (!row.isArray()) throw new IllegalArgumentException("表格行必须为数组");
                for (var cell : row) {
                    if (!cell.isTextual()) throw new IllegalArgumentException("单元格内容必须为文字");
                }
            }
        } else if (!block.path("text").isTextual()) {
            throw new IllegalArgumentException("正文块缺少文字");
        }
        return block.path("id").asText();
    }

    private static int rowIndex(JsonNode b,int r,int size){
        return Math.min(size-1,b.path("sourceRows").path(r).asInt(r));
    }

    /**
     * 按模板锚点回填正文，保留原生排版。
     * @param frozen 内容模板文件
     * @param original 模板原始正文块
     * @param draft 待导出的正文块
     * @return DOCX 字节
     * @throws IllegalArgumentException 模板、正文或排版参数无效
     * @throws IOException 无法读取或写入 Word 文件
     */
    public static byte[] render(Path frozen,JsonNode original,JsonNode draft)throws IOException{
        return render(frozen,original,draft,JSON.objectNode());
    }

    /**
     * 按模板锚点回填正文，对全文应用文字样式。
     * @param frozen 内容模板文件
     * @param original 模板原始正文块
     * @param draft 待导出的正文块
     * @param typography 已解析的样式规则，空对象表示保留原排版
     * @return DOCX 字节
     * @throws IllegalArgumentException 模板、正文或排版参数无效
     * @throws IOException 无法读取或写入 Word 文件
     */
    public static byte[] render(Path frozen,JsonNode original,JsonNode draft,JsonNode typography)throws IOException{
        return render(frozen,original,draft,typography,false);
    }

    /**
     * 按模板锚点回填正文，按范围应用文字样式。
     * @param frozen 内容模板文件
     * @param original 模板原始正文块
     * @param draft 待导出的正文块
     * @param typography 已解析的样式规则，空对象表示保留原排版
     * @param editedOnly 为真时只修改变更块的排版
     * @return DOCX 字节
     * @throws IllegalArgumentException 模板、正文或排版参数无效
     * @throws IOException 无法读取或写入 Word 文件
     */
    public static byte[] render(Path frozen,JsonNode original,JsonNode draft,JsonNode typography,boolean editedOnly)throws IOException{
        if (frozen == null || !Files.isRegularFile(frozen) || typography == null
                || (!typography.isObject() && !typography.isMissingNode())) {
            throw new IllegalArgumentException("缺少可读取的 Word 模板或有效的样式规则");
        }
        validate(original,draft);
        try(ZipFile zip=new ZipFile(frozen.toFile());
            var in=zip.getInputStream(zip.getEntry(NativeWordStyles.MAIN))){
            var xml=NativeWordReport.parser().parse(in);
            var root=xml.getDocumentElement();
            var body=children(root,"body").get(0);
            var styles=NativeWordStyles.read(zip,root).snapshot();
            var positions=index(body);
            var old=new LinkedHashMap<String,JsonNode>();
            var donors=new HashMap<String,Element>();
            String section="";
            for(var block:original){
                String id=block.get("id").asText();
                Element p=position(positions,id);
                old.put(id,block);
                if(block.has("level"))section=id;
                else if(block.has("text") && !block.path("locked").asBoolean()){
                    donors.putIfAbsent(section,p);donors.putIfAbsent("",p);
                }
            }
            Element last=null;
            for(var block:draft){
                String id=block.get("id").asText();
                if(block.has("level"))section=id;
                var source=old.remove(id);
                if(source!=null){
                    last=position(positions,id);
                    if(block.has("rows")){
                        if(!Objects.equals(source.get("rows"),block.get("rows")))fill(last,source,block);
                    }else if(!Objects.equals(source.get("text"),block.get("text"))){
                        if(!WordSectionEdits.isProse(last))throw new IllegalArgumentException("该段含受保护的 Word 对象");
                        Element p=WordSectionEdits.newParagraph(last,last,block.required("text").asText());
                        last.getParentNode().replaceChild(p,last);last=p;
                    }
                }else{
                    if(last==null || last.getParentNode()!=body)throw new IllegalArgumentException("新增位置不在模板正文中");
                    Element next=block.has("rows")?table(body,block,styles):
                            WordSectionEdits.newParagraph(body,donors.getOrDefault(section,donors.get("")),block.required("text").asText());
                    body.insertBefore(next,last.getNextSibling());last=next;
                }
                if(!editedOnly || !block.equals(source))TemplateTypography.apply(last,block,typography);
            }
            for(var removed:old.keySet()){
                Element node=position(positions,removed);
                if(node.getParentNode()!=body || "p".equals(node.getLocalName()) && !WordSectionEdits.isProse(node))
                    throw new IllegalArgumentException("该位置包含受保护的 Word 对象");
                body.removeChild(node);
            }
            reserveTableEnd(body,last);
            if(WordTocCache.hasTableCaptions(root))WordTocCache.refreshTableReferences(zip,xml);
            if(WordTocCache.hasToc(root))WordTocCache.refresh(zip,xml);
            else if(WordTocCache.hasTableCaptions(root))WordTocCache.refreshPages(zip,xml);
            byte[] bytes=NativeWordReport.packageWithMain(zip,xml);
            NativeWordStyles.verify(bytes,NativeWordStyles.expectedAfterReflow(root,styles),Set.of(),root);
            if(!typography.isEmpty())verifyOutput(bytes,draft,typography,editedOnly?original:null);
            return bytes;
        }catch(IllegalArgumentException | IOException e){throw e;}
        catch(Exception e){throw new IOException("无法按冻结的 Word 模板导出",e);}
    }

    // Word supplies a full-height paragraph after a terminal table. Give only that implicit
    // paragraph a compact height so a full page does not acquire an empty trailing page.
    private static void reserveTableEnd(Element body,Element last){
        if(last==null || last.getParentNode()!=body || !"tbl".equals(last.getLocalName()))return;
        var next=last.getNextSibling();
        while(next!=null && !(next instanceof Element))next=next.getNextSibling();
        if(next!=null && !"sectPr".equals(next.getLocalName()))return;
        var p=child(body,"p");body.insertBefore(p,next);
        var props=child(p,"pPr");p.appendChild(props);
        String ns=body.getNamespaceURI();
        var grid=child(props,"snapToGrid");props.appendChild(grid);
        grid.setAttributeNS(ns,"w:val","0");
        var spacing=child(props,"spacing");props.appendChild(spacing);
        spacing.setAttributeNS(ns,"w:before","0");
        spacing.setAttributeNS(ns,"w:after","0");
        spacing.setAttributeNS(ns,"w:line","20");
        spacing.setAttributeNS(ns,"w:lineRule","exact");
        var mark=child(props,"rPr");props.appendChild(mark);
        var size=child(mark,"sz");mark.appendChild(size);
        size.setAttributeNS(ns,"w:val","2");
    }

    private static void fill(Element table,JsonNode old,JsonNode block){
        var samples=children(table,"tr");
        if(samples.size()!=old.get("rows").size())throw new IllegalArgumentException("样表行数与识别结果不一致");
        var rows=block.get("rows");
        var replacement=new ArrayList<Element>();
        Set<Integer> used=new HashSet<>();
        for(int r=0;r<rows.size();r++){
            int from=rowIndex(block,r,samples.size());
            var row=(Element)samples.get(from).cloneNode(true);
            if(!used.add(from)){
                row.removeAttributeNS("http://schemas.microsoft.com/office/word/2010/wordml","paraId");
                for(var p:children(row,"tc"))for(var line:children(p,"p"))
                    line.removeAttributeNS("http://schemas.microsoft.com/office/word/2010/wordml","paraId");
            }
            var cells=children(row,"tc");
            if(cells.size()!=rows.get(r).size())throw new IllegalArgumentException("样表含不支持的跨列合并");
            for(int c=0;c<cells.size();c++){
                var value=rows.get(r).get(c);
                if(!value.equals(old.path("rows").path(from).path(c))){
                    NativeWordReport.validateText(value.asText());
                    ReportTableExpansion.writeCell(cells.get(c),value.asText());
                }
            }
            replacement.add(row);
        }
        for(var tr:replacement)table.insertBefore(tr,samples.get(0));
        for(var tr:samples)table.removeChild(tr);
    }

    /** New tables inherit the template's named grid or default table style. */
    private static Element table(Element body,JsonNode block,JsonNode styles){
        Element tbl=child(body,"tbl");
        String style=styles.path("namedStyles").has("TableGrid")?"TableGrid":styles.at("/defaultStyles/table").asText();
        if(!style.isBlank()){
            var props=child(tbl,"tblPr");tbl.appendChild(props);
            var ref=child(props,"tblStyle");props.appendChild(ref);
            ref.setAttributeNS(body.getNamespaceURI(),"w:val",style);
        }
        var grid=child(tbl,"tblGrid");tbl.appendChild(grid);
        for(var ignored:block.at("/rows/0"))grid.appendChild(child(grid,"gridCol"));
        for(var values:block.required("rows")){
            var row=child(tbl,"tr");tbl.appendChild(row);
            for(var value:values){
                var cell=child(row,"tc");row.appendChild(cell);
                cell.appendChild(WordSectionEdits.newParagraph(cell,null,value.asText()));
            }
        }
        return tbl;
    }
    /**
     * 从已序列化文件重新读取正文和表格，避免只检查渲染器内存中的数据。
     * @param bytes Word 文件内容
     * @param draft 预期正文块
     * @throws IllegalArgumentException 缺少正文或文件
     * @throws IOException 回读失败或内容不一致
     */
    public static void verifyOutput(byte[] bytes,JsonNode draft)throws IOException{
        if (bytes == null || bytes.length == 0 || draft == null || !draft.isArray() || draft.isEmpty()) {
            throw new IllegalArgumentException("缺少已导出的 Word 文件或正文块");
        }
        for (var block : draft) blockId(block);
        verifyOutput(bytes,draft,JSON.objectNode(),null);
    }
    private static void verifyOutput(byte[] bytes,JsonNode draft,JsonNode typography,JsonNode unchanged)throws IOException{
        var original=new HashMap<String,JsonNode>();
        if(unchanged!=null)for(var b:unchanged)original.put(b.required("id").asText(),b);
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))){
            for(var entry=zip.getNextEntry();entry!=null;entry=zip.getNextEntry()){
                if(!NativeWordStyles.MAIN.equals(entry.getName()))continue;
                var xml=NativeWordReport.parser().parse(zip);
                var body=children(xml.getDocumentElement(),"body").get(0);
                var positions=index(body);
                var first=position(positions,draft.get(0).get("id").asText());
                var fields=new ArrayDeque<StringBuilder>();
                int next=0;
                boolean started=false;
                for(Element node:positions.values()){
                    boolean table=node.getLocalName().equals("tbl");
                    if(!table && WordContentReader.inTocField(node,fields))continue;
                    if(node==first)started=true;
                    if(!started || !table && WordContentReader.text(node).isBlank())continue;
                    var b=draft.path(next++);
                    if(b.isMissingNode() || b.has("rows")!=table)throw new IOException("正文块数量或顺序不一致");
                    if(!b.path("locked").asBoolean())verifyText(node,b);
                    if(!typography.isEmpty() && !b.equals(original.get(b.get("id").asText()))){
                        // Reapplying the frozen rules to the saved XML must be a no-op.
                        Element expected=(Element)node.cloneNode(true);
                        TemplateTypography.apply(expected,b,typography);
                        if(!expected.isEqualNode(node))throw new IOException("导出样式与冻结的样式模板不一致");
                    }
                }
                if(next!=draft.size())throw new IOException("回读的正文块数量不一致");
                return;
            }
            throw new IOException("DOCX 缺少正文");
        }catch(IOException e){throw e;}
        catch(Exception e){throw new IOException("无法回读 DOCX",e);}
    }

    private static void verifyText(Element node,JsonNode block)throws IOException{
        if(block.has("rows")){
            var rows=children(node,"tr");
            if(rows.size()!=block.get("rows").size())throw new IOException("导出表格行数不一致");
            for(int r=0;r<rows.size();r++){
                var cells=children(rows.get(r),"tc");
                if(cells.size()!=block.get("rows").get(r).size())throw new IOException("导出表格列数不一致");
                for(int c=0;c<cells.size();c++){
                    StringJoiner text=new StringJoiner("\n");
                    for(var p:children(cells.get(c),"p"))text.add(WordContentReader.text(p));
                    if(!text.toString().strip().equals(block.get("rows").get(r).get(c).asText().strip()))
                        throw new IOException("导出表格内容不一致，第 "+(r+1)+" 行，第 "+(c+1)+" 列");
                }
            }
        }else if(!WordContentReader.text(node).equals(block.get("text").asText()))throw new IOException("导出段落内容不一致");
    }
}
