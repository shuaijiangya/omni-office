package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReportTableExpansionTest {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test void exportsThreeEditableClassTablesWithTwoFourAndZeroMethods() throws Exception {
        String title = "<w:p><w:bookmarkStart w:id='7' w:name='Sample'/>" +
                "<w:r><w:t xml:space='preserve'>表 </w:t></w:r><w:fldSimple w:instr=' SEQ 表 '><w:r><w:t>1</w:t></w:r></w:fldSimple>" +
                "<w:bookmarkEnd w:id='7'/><w:r><w:t> 原题</w:t></w:r></w:p>";
        String ref = "<w:p><w:fldSimple w:instr=' REF Sample '><w:r><w:t>旧编号</w:t></w:r></w:fldSimple></w:p>";
        String table = "<w:tbl><w:tblPr><w:tblBorders><w:bottom w:val='single'/></w:tblBorders></w:tblPr>" +
                "<w:tblGrid><w:gridCol w:w='1000'/><w:gridCol w:w='2000'/><w:gridCol w:w='3000'/></w:tblGrid>" +
                "<w:tr>" + cell("类名称", true) + cell("原类", false) + "</w:tr>" +
                "<w:tr>" + cell("方法", true) + cell("说明", false) + "</w:tr>" +
                "<w:tr>" + cell("示例", true) + cell("示例描述", false) + "</w:tr>" +
                "<w:tr>" + cell("尾注", true) + cell("固定内容", false) + "</w:tr></w:tbl>";
        Path source = source(title + table + ref);
        ArrayNode plans = JSON.createArrayNode();
        ArrayNode instances = plans.addObject().put("tableAnchor","s0-b1").put("mode","tables")
                .put("templateRow",2).put("endRow",2).putArray("tables");
        int[] counts = {2,4,0};
        String[] titles = {"采集模块／采集类","采集模块／解析类","统计模块／结果类"};
        for (int i=0;i<counts.length;i++) {
            ObjectNode instance=instances.addObject().put("title",titles[i]);
            instance.putObject("values").put("r0c2",titles[i]);
            ArrayNode rows=instance.putArray("rows");
            for (int j=0;j<counts[i];j++) rows.addArray().add("method"+j).add("描述"+j);
        }
        Document output = export(source, plans);
        var tables = output.getElementsByTagNameNS(W,"tbl");
        assertEquals(3,tables.getLength());
        for (int i=0;i<3;i++) {
            Element t=(Element)tables.item(i);
            List<Element> rows=WordContentReader.children(t,"tr");
            assertEquals(3+counts[i],rows.size());
            assertTrue(rows.get(0).getTextContent().contains(titles[i]));
            assertEquals("尾注固定内容",rows.get(rows.size()-1).getTextContent());
            assertEquals(3,t.getElementsByTagNameNS(W,"gridCol").getLength());
            assertEquals(1,t.getElementsByTagNameNS(W,"bottom").getLength());
            for(int j=0;j<counts[i];j++) {
                Element row=rows.get(j+2);
                assertEquals("method"+j+"描述"+j,row.getTextContent());
                assertEquals("2",((Element)row.getElementsByTagNameNS(W,"gridSpan").item(0)).getAttributeNS(W,"val"));
                assertEquals(2,row.getElementsByTagNameNS(W,"b").getLength());
            }
            Element caption = (Element)t.getPreviousSibling();
            assertEquals("表 "+(i+1)+" "+titles[i],caption.getTextContent().strip());
        }
        var marks=output.getElementsByTagNameNS(W,"bookmarkStart");
        Set<String> names=new HashSet<>(), ids=new HashSet<>();
        for(int i=0;i<marks.getLength();i++) {
            Element mark=(Element)marks.item(i);
            assertTrue(names.add(mark.getAttributeNS(W,"name")));
            assertTrue(ids.add(mark.getAttributeNS(W,"id")));
        }
        assertTrue(names.contains("Sample"));
        assertTrue(marks.getLength()>=3);
        var fields=output.getElementsByTagNameNS(W,"fldSimple");
        assertEquals("表 1",fields.item(fields.getLength()-1).getTextContent().strip());
    }

    @Test void exportsOmittedTrailingCellsAsEmptyWhenUsingColumnRulesWithoutChangingDraft() throws Exception {
        String sample=cell("示例",false)+cell("示例职责",false)+cell("示例备注",false);
        Path source=source("<w:tbl><w:tr>"+sample+"</w:tr><w:tr>"+sample+"</w:tr></w:tbl>");
        ArrayNode plans=JSON.createArrayNode();
        ObjectNode plan=plans.addObject().put("tableAnchor","s0-b0").put("templateRow",1).put("mode","rows");
        plan.putObject("columnRequirements").put("1","required").put("2","optional");
        ArrayNode row=plan.putArray("tables").addObject().putArray("rows").addArray().add("检查").add("检查输入");
        var cells=WordContentReader.children((Element)export(source,plans).getElementsByTagNameNS(W,"tr").item(1),"tc");
        assertEquals(3,cells.size());
        assertEquals("检查输入",cells.get(1).getTextContent());
        assertEquals("",cells.get(2).getTextContent());
        assertEquals(2,row.size());
    }

    @Test void rejectsInvalidColumnCountAndUnknownOriginalAnchor() throws Exception {
        Path source=source("<w:tbl><w:tr>"+cell("名称",false)+"</w:tr><w:tr>"+cell("原例",false)+"</w:tr></w:tbl>");
        ArrayNode plans=JSON.createArrayNode();
        ObjectNode plan=plans.addObject().put("tableAnchor","s0-b0").put("templateRow",1).put("mode","rows");
        plan.putArray("tables").addObject().putArray("rows").addArray().add("A").add("B");
        assertThrows(IllegalArgumentException.class,()->export(source,plans));
        plan.put("tableAnchor","s0-b88");
        assertThrows(IllegalArgumentException.class,()->export(source,plans));
    }

    @Test void removesAllExampleRowsAndPreservesReferencesInsideEachCopy() throws Exception {
        String ref = "<w:p><w:fldSimple w:instr=' REF LocalName '><w:r><w:t>原名</w:t></w:r></w:fldSimple></w:p>";
        String target = "<w:p><w:bookmarkStart w:id='9' w:name='LocalName'/><w:r><w:t>原名</w:t></w:r><w:bookmarkEnd w:id='9'/></w:p>";
        Path source = source("<w:tbl><w:tr><w:tc>"+target+"</w:tc><w:tc>"+ref+"</w:tc></w:tr>"+
                "<w:tr>"+cell("示例1",false)+cell("示例2",false)+"</w:tr><w:tr>"+cell("多余",false)+cell("多余",false)+"</w:tr></w:tbl>");
        ArrayNode plans=JSON.createArrayNode();
        ArrayNode tables=plans.addObject().put("tableAnchor","s0-b0").put("mode","tables").put("templateRow",1).putArray("tables");
        for (String name : List.of("一类","二类")) {
            ObjectNode instance=tables.addObject().put("title",name);
            instance.putObject("values").put("r0c0",name);
            instance.putArray("rows");
        }
        Document output=export(source,plans);
        var copies=output.getElementsByTagNameNS(W,"tbl");
        assertEquals(2,copies.getLength());
        for (int i=0;i<2;i++) {
            Element table=(Element)copies.item(i);
            assertEquals(1,WordContentReader.children(table,"tr").size());
            Element mark=(Element)table.getElementsByTagNameNS(W,"bookmarkStart").item(0);
            Element field=(Element)table.getElementsByTagNameNS(W,"fldSimple").item(0);
            assertEquals("REF "+mark.getAttributeNS(W,"name"),field.getAttributeNS(W,"instr").strip());
            assertEquals(i==0?"一类":"二类",field.getTextContent());
        }
    }

    @Test void keepsVerticalMergeGroupsWhenExpandedRowValuesRepeat() throws Exception {
        String start=cell("样本模块",false).replace("<w:tcPr>","<w:tcPr><w:vMerge w:val='restart'/>");
        String continued=cell("",false).replace("<w:tcPr>","<w:tcPr><w:vMerge/>");
        Path source=source("<w:tbl><w:tr>"+cell("模块",false)+cell("方法",false)+"</w:tr><w:tr>"+
                start+cell("原方法1",false)+"</w:tr><w:tr>"+continued+cell("原方法2",false)+"</w:tr></w:tbl>");
        ArrayNode plans=JSON.createArrayNode();
        ArrayNode data=plans.addObject().put("tableAnchor","s0-b0").put("mode","rows").put("templateRow",1)
                .putArray("tables").addObject().putArray("rows");
        data.addArray().add("模块甲").add("提取");
        data.addArray().add("模块甲").add("转换");
        data.addArray().add("模块乙").add("保存");
        var rows=export(source,plans).getElementsByTagNameNS(W,"tr");
        assertEquals(4,rows.getLength());
        for(int row=1;row<=3;row++){
            Element tc=(Element)((Element)rows.item(row)).getElementsByTagNameNS(W,"tc").item(0);
            Element merge=(Element)tc.getElementsByTagNameNS(W,"vMerge").item(0);
            assertEquals(row==2?"continue":"restart",merge.getAttributeNS(W,"val"));
            assertEquals(row==2?"":row==1?"模块甲":"模块乙",tc.getTextContent());
        }
    }

    @Test void advancesNumberingAfterCopyingARestartedSequence() throws Exception {
        String caption="<w:p><w:r><w:t>表</w:t></w:r><w:fldSimple w:instr=' SEQ 表 \\r 8 '><w:r><w:t>8</w:t></w:r></w:fldSimple></w:p>";
        Path source=source(caption+"<w:tbl><w:tr>"+cell("表头",false)+"</w:tr><w:tr>"+cell("原内容",false)+"</w:tr></w:tbl>");
        ArrayNode plans=JSON.createArrayNode();
        ArrayNode tables=plans.addObject().put("tableAnchor","s0-b1").put("templateRow",1).put("mode","tables").putArray("tables");
        tables.addObject().put("title","甲").putArray("rows").addArray().add("甲类");
        tables.addObject().put("title","乙").putArray("rows").addArray().add("乙类");
        var seq=export(source,plans).getElementsByTagNameNS(W,"fldSimple");
        assertEquals("8",seq.item(0).getTextContent());
        assertEquals("9",seq.item(1).getTextContent());
    }

    @Test void rejectsDeletionLeavingAnExternalReferenceDangling() throws Exception {
        String target="<w:p><w:bookmarkStart w:id='5' w:name='OldTable'/><w:r><w:t>表 1 旧表</w:t></w:r><w:bookmarkEnd w:id='5'/></w:p>";
        String ref="<w:p><w:fldSimple w:instr=' REF OldTable '><w:r><w:t>表 1</w:t></w:r></w:fldSimple></w:p>";
        Path source=source(target+"<w:tbl><w:tr>"+cell("字段",false)+"</w:tr><w:tr>"+cell("示例",false)+"</w:tr></w:tbl>"+ref);
        ArrayNode plans=JSON.createArrayNode();
        plans.addObject().put("tableAnchor","s0-b1").put("mode","tables").put("templateRow",1).putArray("tables");
        IllegalArgumentException error=assertThrows(IllegalArgumentException.class,()->export(source,plans));
        assertTrue(error.getMessage().contains("OldTable"));
    }

    @Test
    @EnabledIfSystemProperty(named="omni.tableSample",matches=".+")
    void expandsTwoModulePrototypesExtractedFromOriginalDesignDocument() throws Exception {
        Path original=Path.of(System.getProperty("omni.tableSample"));
        Path sample=directory.resolve("design-excerpt.docx");
        try (ZipFile zip=new ZipFile(original.toFile()); var input=zip.getInputStream(zip.getEntry("word/document.xml"))) {
            Document xml=NativeWordReport.parser().parse(input);
            Element body=(Element)xml.getElementsByTagNameNS(W,"body").item(0);
            var selected=new java.util.ArrayList<org.w3c.dom.Node>();
            for (Element table : WordContentReader.children(body,"tbl")) {
                List<Element> rows=WordContentReader.children(table,"tr");
                if (rows.size()!=2 || !rows.get(0).getTextContent().contains("CSU名称")) continue;
                Element title=(Element)table.getPreviousSibling();
                assertTrue(title.getTextContent().contains("SEQ"));
                selected.add(title); selected.add(table);
                if (selected.size()==4) break;
            }
            assertEquals(4,selected.size());
            Element section=(Element)body.getElementsByTagNameNS(W,"sectPr").item(body.getElementsByTagNameNS(W,"sectPr").getLength()-1);
            while (body.hasChildNodes()) body.removeChild(body.getFirstChild());
            selected.forEach(body::appendChild);
            body.appendChild(section);
            Files.write(sample,NativeWordReport.packageWithMain(zip,xml));
        }
        ArrayNode plans=JSON.createArrayNode();
        for(int module=0;module<2;module++){
            ArrayNode instances=plans.addObject().put("mode","tables").put("tableAnchor",module==0?"s0-b1":"s0-b3")
                    .put("templateRow",1).putArray("tables");
            for(int count : (module==0?new int[]{2,4}:new int[]{0})){
                ObjectNode table=instances.addObject().put("title","模块"+module+" 类"+count);
                table.putObject("values").put("r0c0","方法名").put("r0c1","参数").put("r0c2","返回类型").put("r0c3","职责");
                ArrayNode rows=table.putArray("rows");
                for(int i=0;i<count;i++) rows.addArray().add("method"+i).add("String").add("void").add("处理输入"+i);
            }
        }
        Document result=export(sample,plans);
        var tables=result.getElementsByTagNameNS(W,"tbl");
        assertEquals(3,tables.getLength());
        int[] expected={3,5,1};
        for(int i=0;i<3;i++){
            Element t=(Element)tables.item(i);
            assertEquals(expected[i],WordContentReader.children(t,"tr").size());
            assertEquals("方法名参数返回类型职责",WordContentReader.children(t,"tr").get(0).getTextContent());
            assertFalse(WordContentReader.children(t,"tblGrid").isEmpty());
            Element title=(Element)t.getPreviousSibling();
            assertEquals(Integer.toString(i+1),WordTocCache.fields(title).get(0).text.get(0).getTextContent());
        }
    }

    @Test
    @EnabledIfSystemProperty(named="omni.fullTableSample",matches=".+")
    void exportsCompleteDesignDocumentKeepingUntouchedTables() throws Exception {
        Path original=Path.of(System.getProperty("omni.fullTableSample"));
        String anchor=null;
        int count;
        try (ZipFile zip=new ZipFile(original.toFile()); var input=zip.getInputStream(zip.getEntry("word/document.xml"))) {
            Element body=(Element)NativeWordReport.parser().parse(input).getElementsByTagNameNS(W,"body").item(0);
            count=WordContentReader.children(body,"tbl").size();
            int section=0,index=0;
            for(Element block:WordContentReader.children(body,"p","tbl")){
                String location="s"+section+"-b"+index++;
                if ("tbl".equals(block.getLocalName())) {
                    List<Element> rows=WordContentReader.children(block,"tr");
                    if(rows.size()==2 && rows.get(0).getTextContent().contains("CSU名称")) { anchor=location; break; }
                } else if(block.getElementsByTagNameNS(W,"sectPr").getLength()>0) { section++; index=0; }
            }
        }
        assertNotNull(anchor);
        ArrayNode plans=JSON.createArrayNode();
        ArrayNode instances=plans.addObject().put("tableAnchor",anchor).put("mode","tables").put("templateRow",1).putArray("tables");
        for(int n:new int[]{2,4,0}) {
            ObjectNode table=instances.addObject().put("title",(n==0?"统计模块":"采集模块")+" 类"+n);
            table.putObject("values").put("r0c0","方法名").put("r0c1","参数").put("r0c2","返回类型").put("r0c3","职责");
            ArrayNode rows=table.putArray("rows");
            for(int j=0;j<n;j++) rows.addArray().add("method"+j).add("String").add("void").add("处理"+j);
        }
        String evidence=System.getProperty("omni.tableExportOutput");
        Document result=export(original,plans,evidence==null?null:Path.of(evidence));
        Element body=(Element)result.getElementsByTagNameNS(W,"body").item(0);
        List<Element> tables=WordContentReader.children(body,"tbl");
        assertEquals(count+2,tables.size());
        List<Integer> counts=new java.util.ArrayList<>();
        for(Element table:tables){
            List<Element> rows=WordContentReader.children(table,"tr");
            if("方法名参数返回类型职责".equals(rows.get(0).getTextContent())) counts.add(rows.size()-1);
        }
        assertEquals(List.of(2,4,0),counts);
    }

    private static String cell(String text,boolean span) {
        return "<w:tc><w:tcPr>"+(span?"<w:gridSpan w:val='2'/>":"")+"</w:tcPr><w:p><w:r><w:rPr><w:b/></w:rPr><w:t>"
                +text+"</w:t></w:r></w:p></w:tc>";
    }
    private Path source(String blocks) throws Exception {
        Path empty=directory.resolve("empty.docx"), source=directory.resolve("source.docx");
        new com.aspose.words.Document().save(empty.toString());
        String xml="<w:document xmlns:w='"+W+"'><w:body>"+blocks+"<w:sectPr/></w:body></w:document>";
        var doc=NativeWordReport.parser().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        try(var zip=new ZipFile(empty.toFile())) { Files.write(source,NativeWordReport.packageWithMain(zip,doc)); }
        return source;
    }
    private static Document export(Path source,ArrayNode plans) throws Exception {
        return export(source,plans,null);
    }
    private static Document export(Path source,ArrayNode plans,Path evidence) throws Exception {
        ObjectNode format=JSON.createObjectNode();
        format.putObject("bindings");
        format.set("native",NativeWordStyles.readSnapshot(source));
        byte[] result=NativeWordReport.export(source,format,JSON.createObjectNode(),
                new WordSectionEdits(JSON.createObjectNode(), MissingNode.getInstance()), JSON.createObjectNode(),plans);
        if (evidence!=null) Files.write(evidence,result,java.nio.file.StandardOpenOption.CREATE_NEW);
        try(var zip=new ZipInputStream(new ByteArrayInputStream(result))) {
            for(var entry=zip.getNextEntry();entry!=null;entry=zip.getNextEntry())
                if("word/document.xml".equals(entry.getName())) return NativeWordReport.parser().parse(zip);
        }
        throw new AssertionError("导出包缺少 word/document.xml");
    }
}
