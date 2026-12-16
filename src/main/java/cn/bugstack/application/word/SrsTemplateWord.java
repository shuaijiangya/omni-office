package cn.bugstack.application.word;

import cn.bugstack.office.docx.render.AsposeWordsLicenseLoader;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Rebuild the generated body using the uploaded document's own style, numbering and table prototypes. */
public final class SrsTemplateWord {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Document doc;
    private final Map<String,Paragraph> headings=new LinkedHashMap<>(),bodyStyles=new HashMap<>(),front=new HashMap<>();
    private final Map<String,Table> tables=new LinkedHashMap<>();
    private final ObjectNode labels=JSON.createObjectNode();
    private Paragraph tableCaption,figureCaption,signature;
    private static final String[] ROOTS={"范围","引用(文档|文件|资料)","(软件)?需求","合格性规定","需求(可)?(追踪|追溯|跟踪)性?","注释"};

    private SrsTemplateWord(byte[] bytes)throws Exception{
        AsposeWordsLicenseLoader.applyConfiguredLicense();
        var options=new LoadOptions();options.setResourceLoadingCallback(a->ResourceLoadingAction.SKIP);
        doc=new Document(new ByteArrayInputStream(bytes),options);
        if(doc.getOriginalLoadFormat()!=LoadFormat.DOCX || doc.hasMacros())throw new IllegalArgumentException("请上传不含宏的 DOCX 模板");
        int[] n=new int[3];int ordinal=0;
        String key="front";
        for(Section section:doc.getSections())for(Node node=section.getBody().getFirstChild();node!=null;node=node.getNextSibling()){
            if(node instanceof Table){
                tables.put(key+"#"+ordinal++, (Table)node);continue;
            }
            if(!(node instanceof Paragraph))continue;
            Paragraph p=(Paragraph)node;ParagraphFormat fmt=p.getParagraphFormat();
            String raw=p.toString(SaveFormat.TEXT).strip();
            String text=raw.replaceFirst("^\\d+(?:\\.\\d+)*[.、\\s　]*","").strip();
            int level=fmt.getOutlineLevel()-OutlineLevel.LEVEL_1+1;
            if(raw.isEmpty() || fmt.getStyleName().matches("(?i)TOC.*|目录 [0-9]+"))continue;
            if(level>=1 && level<=3 && (n[0]>0 || text.equals("范围"))){
                if(level==1 && text.startsWith("附录"))key="A";
                else{
                    n[level-1]++;
                    for(int i=level;i<3;i++)n[i]=0;
                    key=""+n[0]+(level>=2?"."+n[1]:"")+(level==3?"."+n[2]:"");
                    if(level==1 && (n[0]>6 || !text.replace(" ","").matches(ROOTS[n[0]-1])))
                        throw new IllegalArgumentException("一级标题与需求规格说明不匹配，请检查范围、引用文档、需求、合格性规定、需求可追踪性、注释。");
                }
                ordinal=0;
                labels.put(key,text);headings.put(key,p);
            }else if(fmt.getStyleIdentifier()==StyleIdentifier.CAPTION){
                if(key.equals("front") && text.equals("签署记录"))signature=p;
                else if(text.startsWith("图"))figureCaption=p;
                else if(text.startsWith("表"))tableCaption=p;
            }else if(key.equals("front")){
                front.putIfAbsent(fmt.getStyleName(),p);
                if(text.equals("修改页") || text.equals("目录"))front.put(text,p);
            }else if(fmt.getStyleIdentifier()==StyleIdentifier.NORMAL)bodyStyles.putIfAbsent(key,p);
        }
        if(n[0]!=6 || !labels.path("3.2").asText().matches(".*(能力|功能).*"))
            throw new IllegalArgumentException("请选择含六个正文一级标题和 3.2 能力需求的附录 J 模板。请使用 Word 标题或大纲级别。");
        if(headings.size()>100)throw new IllegalArgumentException("请使用空白规格说明模板，不要选择已展开的项目全文。");
    }
    /**
     * 读取附录 J 样表与章节标签。
     * @param bytes 内容模板字节
     * @return 章节标签、表格数量和模板类型
     * @throws IllegalArgumentException 模板缺失或结构不支持
     */
    public static ObjectNode inspect(byte[] bytes){
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("缺少规格说明模板");
        try{
            var template=new SrsTemplateWord(bytes);
            ObjectNode info=JSON.createObjectNode().put("profile","GJB 438C—2021 附录 J")
                    .put("tableCount",template.tables.size());
            info.set("headings",template.labels);
            return info;
        }catch(IllegalArgumentException e){throw e;}
        catch(Exception e){throw new IllegalArgumentException("无法识别规格说明模板标题及样表",e);}
    }
    /**
     * 将结构化需求写入附录 J 模板，沿用原文样表、编号和分节。
     * @param source 模板字节
     * @param state 含 title 和 blocks 的规格说明
     * @param version 版本标签
     * @return 可下载的 DOCX 文件
     * @throws IllegalArgumentException 模板、内容或版本缺失
     * @throws IOException 写入失败
     */
    public static byte[] render(byte[] source,JsonNode state,String version)throws IOException{
        if (source == null || source.length == 0 || state == null || !state.path("blocks").isArray()
                || state.path("title").asText("").isBlank() || version == null || version.isBlank())
            throw new IllegalArgumentException("缺少规格说明模板、标题、正文或版本");
        try{return new SrsTemplateWord(source).write(state,version);}
        catch(Exception e){throw new IOException("无法按上传的规格说明模板生成 Word",e);}
    }
    private Paragraph line(Paragraph sample,String style,String text)throws Exception{
        Paragraph p=sample==null?new Paragraph(doc):(Paragraph)sample.deepClone(false);
        if(sample==null && doc.getStyles().get(style)!=null)p.getParagraphFormat().setStyleName(style);
        Run run=sample!=null && sample.getRuns().getCount()>0 ? (Run)sample.getRuns().get(0).deepClone(true):new Run(doc);
        run.setText(text);run.getFont().setLocaleIdFarEast(2052);
        p.getParagraphFormat().setFarEastLineBreakControl(true);
        p.appendChild(run);return p;
    }
    private Section section(Section original,int numberStyle,String header)throws Exception{
        var section=(Section)original.deepClone(false);
        doc.appendChild(section);
        section.appendChild(new Body(doc));
        var page=section.getPageSetup();
        page.setSectionStart(SectionStart.NEW_PAGE);
        page.setDifferentFirstPageHeaderFooter(false);
        page.setOddAndEvenPagesHeaderFooter(false);
        if(numberStyle<0)return section;
        page.setPageNumberStyle(numberStyle);page.setRestartPageNumbering(true);page.setPageStartingNumber(1);
        for(int type:List.of(HeaderFooterType.HEADER_PRIMARY,HeaderFooterType.FOOTER_PRIMARY)){
            boolean footer=type==HeaderFooterType.FOOTER_PRIMARY;
            var story=new HeaderFooter(doc,type);section.getHeadersFooters().add(story);
            var old=original.getHeadersFooters().getByHeaderFooterType(type);
            var p=line(old==null?null:old.getFirstParagraph(),footer?"Footer":"Header",footer?"":header);
            story.appendChild(p);
            var format=p.getParagraphFormat();format.setAlignment(ParagraphAlignment.CENTER);
            format.setLeftIndent(0);format.setRightIndent(0);format.setFirstLineIndent(0);
            if(footer){var b=new DocumentBuilder(doc);b.moveTo(p);b.insertField("PAGE","");}
        }
        return section;
    }
    private void numbered(Body out,String label)throws Exception{
        boolean figure=label.startsWith("图");
        String prefix=figure?"图":"表";
        Paragraph p=line(figure?figureCaption:tableCaption,"Caption",prefix+" ");
        var fmt=p.getParagraphFormat();fmt.setKeepWithNext(!figure);fmt.setPageBreakBefore(false);
        out.appendChild(p);
        var b=new DocumentBuilder(doc);b.moveTo(p);
        b.insertField("SEQ "+prefix+" \\* ARABIC","1");
        b.write("　"+label.replaceFirst("^[表图]\\s*\\d+[　\\s]*",""));
    }
    private void grid(Body body,Table prototype,JsonNode rows,boolean fixedRows,JsonNode block)throws Exception{
        int cols=rows.get(0).size();
        boolean capability=block!=null && "capability".equals(block.path("binding").asText());
        boolean projected=block!=null && block.has("sourceColumns");
        int[] source=new int[cols];
        for(int c=0;c<cols;c++)source[c]=projected?block.path("sourceColumns").path(c).asInt(c):c;
        // Chain a short form to its last row. Long forms must still be able to span pages.
        boolean together=capability && rows.size()<=8 && rows.toString().length()<=700;
        int width=prototype==null?0:prototype.getFirstRow().getCells().getCount();
        if(projected?source[cols-1]>=width:width!=cols)prototype=null;
        Table table=prototype==null?new Table(doc):(Table)prototype.deepClone(false);
        body.appendChild(table);
        for(int index=0;index<rows.size();index++){
            int original=block==null?index:block.path("sourceRows").path(index).asInt(index);
            Row old=prototype==null?null:prototype.getRows().get(Math.min(original,prototype.getRows().getCount()-1));
            if(old!=null && old.getCells().getCount()!=width)old=prototype.getFirstRow();
            double available=0;
            if(projected && old!=null)for(int c:source)available+=Math.max(1,old.getCells().get(c).getCellFormat().getWidth());
            Row row=old==null?new Row(doc):(Row)old.deepClone(false);table.appendChild(row);
            row.getRowFormat().setHeadingFormat(!fixedRows && index==0);
            row.getRowFormat().setAllowBreakAcrossPages(rows.get(index).toString().length()>350);
            if(!fixedRows)row.getRowFormat().setHeightRule(HeightRule.AUTO);
            for(int c=0;c<cols;c++){
                Cell sample=old==null?null:old.getCells().get(source[c]);
                Cell cell=sample==null?new Cell(doc):(Cell)sample.deepClone(false);row.appendChild(cell);
                Paragraph p=line(sample==null?null:sample.getFirstParagraph(),"Normal",rows.get(index).get(c).asText());
                if(capability)p.getParagraphFormat().setKeepWithNext(together && index+1<rows.size());
                cell.appendChild(p);
                if(sample==null)cell.getCellFormat().setPreferredWidth(PreferredWidth.fromPercent(100.0/cols));
                else if(projected)cell.getCellFormat().setPreferredWidth(PreferredWidth.fromPercent(
                        100.0*Math.max(1,sample.getCellFormat().getWidth())/available));
            }
        }
        if(prototype==null || projected){
            if(prototype==null && doc.getStyles().get("Table Grid")!=null)table.setStyleName("Table Grid");
            table.setPreferredWidth(PreferredWidth.fromPercent(100));table.setAllowAutoFit(true);
            table.getFirstRow().getRowFormat().setHeadingFormat(!fixedRows);
        }
    }
    private void front(Section cover,Section prelim,String project,String version)throws Exception{
        Body out=cover.getBody();
        out.appendChild(line(front.get("填写提示"),"Normal","密级　待核定"));
        out.appendChild(line(front.get("封面软件名"),"Title",project));
        out.appendChild(line(front.get("Title"),"Title","软件需求规格说明"));
        grid(out,tables.get("front#0"),JSON.valueToTree(new String[][]{
                {"文档号","待确认","版本／修订号",version},{"系统标识","待确认","软件标识","待确认"},
                {"编制单位","待确认","卷号／总卷数","待确认"},{"编制日期","待确认","修订日期","待确认"}}),true,null);
        out.appendChild(line(signature,"Caption","签署记录"));
        grid(out,tables.get("front#1"),JSON.valueToTree(new String[][]{
                {"编写","审核","会签","批准"},{"","","",""},{"","","",""}}),true,null);
        out.appendChild(new Paragraph(doc));
        out=prelim.getBody();
        var first=line(front.get("修改页"),"Normal","修改页");first.getParagraphFormat().setPageBreakBefore(false);
        out.appendChild(first);numbered(out,"表 1　文档修改记录");
        grid(out,tables.get("front#2"),JSON.valueToTree(new String[][]{
                {"版本","修改日期","涉及章条","修改原因和内容","修改人"},
                {version,"待确认","正文及附录","评审稿，未签署","待确认"}}),false,null);
        var title=line(front.get("目录"),"TOC Heading","目录");
        title.getParagraphFormat().setPageBreakBefore(true);title.getParagraphFormat().setOutlineLevel(OutlineLevel.BODY_TEXT);
        out.appendChild(title);
        var toc=new Paragraph(doc);out.appendChild(toc);
        var b=new DocumentBuilder(doc);b.moveTo(toc);b.insertTableOfContents("\\o \"1-3\" \\h \\z \\u");
    }
    private byte[] write(JsonNode state,String version)throws Exception{
        String title=state.get("title").asText(),project=title.replaceFirst("软件需求规格说明$","");
        Section first=doc.getFirstSection(),last=doc.getLastSection();
        doc.removeAllChildren();
        var cover=section(first,-1,"");
        var prelim=section(first,NumberStyle.UPPERCASE_ROMAN,title);
        var main=section(last,NumberStyle.ARABIC,title);
        front(cover,prelim,project,version);
        Body out=main.getBody();
        for(JsonNode block:state.path("blocks")){
            String key=block.path("slot").asText(),value=block.path("text").asText(),binding=block.path("binding").asText();
            String sourceKey=key.startsWith("3.2.")?"3.2.1":key;
            if(block.has("level")){
                int level=block.get("level").asInt();
                var sample=headings.get(block.path("styleSlot").asText(sourceKey));
                if(sample==null)for(var entry:headings.entrySet()){
                    if(entry.getKey().split("\\.").length==level && !"A".equals(entry.getKey())){
                        sample=entry.getValue();break;
                    }
                }
                var p=line(sample,"Heading "+level,value);
                if(!p.getListFormat().isListItem() && !block.path("number").asText().isEmpty())
                    p.getRuns().get(0).setText(block.get("number").asText()+"　"+value);
                p.getParagraphFormat().setOutlineLevel(OutlineLevel.LEVEL_1+level-1);
                p.getParagraphFormat().setKeepWithNext(true);out.appendChild(p);
            }else if(block.has("rows")){
                if(block.has("caption"))numbered(out,block.path("caption").asText());
                int ordinal=Set.of("qualification","reverse","records").contains(binding)?1:0;
                grid(out,tables.get(sourceKey+"#"+ordinal),block.get("rows"),false,block);
            }else if("figureCaption".equals(binding))numbered(out,value);
            else out.appendChild(line(bodyStyles.get(key),"Normal",value));
        }
        if(out.getLastChild() instanceof Table)out.appendChild(new Paragraph(doc));
        doc.getBuiltInDocumentProperties().setTitle(title);
        doc.getBuiltInDocumentProperties().setAuthor("");
        doc.getBuiltInDocumentProperties().setLastSavedBy("");
        SrsTableFormatting.apply(doc);
        doc.updateListLabels();doc.updateFields();doc.updatePageLayout();
        for(Field f:doc.getRange().getFields())if(f instanceof FieldToc)((FieldToc)f).updatePageNumbers();
        doc.updatePageLayout();
        var bytes=new ByteArrayOutputStream();doc.save(bytes,SaveFormat.DOCX);return bytes.toByteArray();
    }
}
