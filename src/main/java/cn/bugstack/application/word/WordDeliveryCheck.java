package cn.bugstack.application.word;

import cn.bugstack.office.docx.render.AsposeWordsLicenseLoader;
import cn.bugstack.application.template.importer.NativeTemplateDraft;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.regex.Pattern;

/** Re-open the final bytes and paginate every page before committing a version. */
public final class WordDeliveryCheck {
    private static final Pattern SLOT=Pattern.compile("\\{\\{[^{}]{1,200}}}|\\$\\{[^{}]{1,200}}|<<[^<>]{1,100}>>");
    private WordDeliveryCheck(){}
    /**
     * 判断文本是否含未填写的模板占位符。
     * @param text 待查文本，允许为空
     * @return 是否存在占位符
     */
    public static boolean placeholder(String text){return text != null && SLOT.matcher(text).find();}
    /** DOCX 回读与预期内容不一致，调用方应停止交付。 */
    public static final class Rejected extends IOException {
        Rejected(String message){super(message);}
    }

    /**
     * 对比最终文件与预期正文，检查变更范围、残留占位符及分页。
     * @param bytes 已输出的 Word 文件
     * @param draft 期望的有序正文块
     * @param original 内容模板的原始正文块
     * @return 标题、表格、变更和分页统计
     * @throws IllegalArgumentException 输入缺失
     * @throws IOException 文件不能回读或与正文不一致
     */
    public static ObjectNode inspect(byte[] bytes, JsonNode draft, JsonNode original)throws IOException{
        if (bytes == null || bytes.length == 0 || draft == null || !draft.isArray() || original == null || !original.isArray())
            throw new IllegalArgumentException("请提供 Word 文件和原始、待交付正文数组");
        var before=new HashMap<String,JsonNode>();
        for(var b:original)before.put(b.required("id").asText(),b);
        int chapters=0,tables=0,changed=0,protectedBlocks=0;
        String section="";
        for(var b:draft){
            JsonNode old=before.remove(b.required("id").asText());
            if(b.has("level")){chapters++;section=b.get("text").asText();}
            if(b.has("rows"))tables++;
            if(b.path("locked").asBoolean())protectedBlocks++;
            if(b.equals(old))continue;
            changed++;
            if(placeholder(b.toString()))throw new Rejected("导出校验未通过，章节「"+section+"」包含未填占位符。");
        }
        try{NativeTemplateDraft.verifyOutput(bytes,draft);}
        catch(IOException e){
            var failure=new Rejected("导出校验未通过，Word 正文或表格与工作稿不一致。");
            failure.initCause(e);throw failure;
        }
        var report=paginate(bytes);
        if(protectedBlocks>0)report.withArray("warnings").add("有 "+protectedBlocks+" 个受保护的段落或表格沿用模板原文，请复核其中的示例和题注。");
        return report.put("nativeStyles",true).put("chapters",chapters).put("tables",tables)
                .put("changedBlocks",changed).put("removedBlocks",before.size());
    }

    /**
     * 实际分页并检测跨页表格和空白页。
     * @param bytes Word 二进制内容
     * @return 分页信息和警告列表
     * @throws IllegalArgumentException 文件为空
     * @throws IOException 无法渲染预览
     */
    public static ObjectNode paginate(byte[] bytes)throws IOException{
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("缺少分页文件");
        try{
            AsposeWordsLicenseLoader.applyConfiguredLicense();
            var options=new LoadOptions();
            options.setResourceLoadingCallback(args->ResourceLoadingAction.SKIP);
            var doc=new Document(new ByteArrayInputStream(bytes),options);
            if(doc.getOriginalLoadFormat()!=LoadFormat.DOCX)throw new Rejected("导出校验未通过，文件不是 DOCX。");
            var layout=new LayoutCollector(doc);
            doc.updatePageLayout();
            int pages=doc.getPageCount();
            if(pages<1)throw new Rejected("导出校验未通过，未生成可阅读页面。");
            doc.save(OutputStream.nullOutputStream(),SaveFormat.PDF);
            var report=JsonNodeFactory.instance.objectNode().put("pages",pages);
            var warnings=report.putArray("warnings");
            var tail=doc.getLastSection().getBody().getLastChild();
            if(pages>1 && tail instanceof Paragraph && tail.getPreviousSibling() instanceof Table
                    && !((Paragraph)tail).hasChildNodes() && layout.getStartPageIndex(tail)==pages
                    && layout.getEndPageIndex(tail.getPreviousSibling())==pages-1)
                warnings.add("末表后的空段落另起一页，请检查是否有空白尾页。");
            int tableIndex=0,split=0,objects=0;
            for(var n:doc.getChildNodes(NodeType.SHAPE,true))if(((Shape)n).getOleFormat()!=null)objects++;
            for(var n:doc.getChildNodes(NodeType.TABLE,true)){
                var table=(Table)n;
                tableIndex++;
                if(table.getRows().getCount()==0)throw new Rejected("导出校验未通过，第 "+tableIndex+" 张表没有内容。");
                if(layout.getEndPageIndex(table)>layout.getStartPageIndex(table))split++;
                for(int r=0;r<table.getRows().getCount();r++){
                    Row row=table.getRows().get(r);
                    int start=layout.getStartPageIndex(row),end=layout.getEndPageIndex(row);
                    if(start>0 && end>start && warnings.size()<20)
                        warnings.add("表 "+tableIndex+" 第 "+(r+1)+" 行跨第 "+start+" 至 "+end+" 页，请复核换行。");
                }
            }
            if(objects>0)warnings.add("原稿含 "+objects+" 个嵌入对象，请复核图中文字和更新后的正文是否一致。");
            return report.put("splitTables",split).put("embeddedObjects",objects);
        }catch(Rejected e){throw e;}
        catch(Exception e){
            var failure=new Rejected("Word 回读或分页渲染失败，本次未保存新版本。");
            failure.initCause(e);throw failure;
        }
    }
}
