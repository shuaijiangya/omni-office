package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;

class ReportMaterialReviewTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    final ObjectNode source = JSON.objectNode();
    final ObjectNode draft = JSON.objectNode();
    final ObjectNode supplements = JSON.objectNode();
    final ObjectNode section = source.putArray("sections").addObject().put("sourceAnchor","s0-b0").put("title","设计");
    final ArrayNode blocks = section.putArray("blocks");
    final ObjectNode plan = draft.putArray("tablePlans").addObject().put("tableAnchor","s0-b2").put("templateRow",1);
    final ArrayNode copies = plan.putArray("tables");
    final ObjectNode table = copies.addObject().put("title","文档模块-校验类");
    final ArrayNode rows = table.putArray("rows");

    ReportMaterialReviewTest() {
        var original = blocks.addObject().put("sourceAnchor","s0-b2").put("type","table").putArray("rows");
        for (int r=0; r<2; r++) {
            var cells = original.addObject().putArray("cells");
            cells.addObject().put("columnIndex",0).put("colSpan",2).put("text",r==0?"方法":"样例");
            cells.addObject().put("columnIndex",2).put("text",r==0?"需求编号":"REQ-000");
            cells.addObject().put("columnIndex",3).put("text",r==0?"指标":"");
        }
        rows.addArray().add("检查").add("REQ-7").add("");
        draft.put("materials","需求编号 REQ-7 已确认。");
        draft.putObject("strategies").putObject("s0-b0").put("material","文档模块-校验类提供检查方法。");
        draft.put("prompt","请务必采用 95%。");
        draft.putObject("paragraphEdits");
        draft.putObject("sectionEdits");
    }

    @Test void checksTheSameLogicalColumnAcrossThreeCopiesAndCountsPerCell() {
        rows.removeAll();
        rows.addArray().add("读取").add("REQ-1").add("");
        rows.addArray().add("保存").add("REQ-2").add("");
        var second=copies.addObject().put("title","校验类").putArray("rows");
        second.addArray().add("检查").add("REQ-3").add("已补说明");
        second.addArray().add("定位").add("REQ-4").add("手工修改");
        second.addArray().add("修复").add("REQ-5").add("");
        second.addArray().add("复核").add("REQ-6").add("  ");
        copies.addObject().put("title","标记类").putArray("rows");
        var baseline=copies.deepCopy();
        assertEquals(4,review().path("missingCount").asInt(-1));
        assertEquals(0,review().path("defectCount").asInt(-1));
        var rules=plan.putObject("columnRequirements");
        rules.put("3","required");
        JsonNode required=review();
        assertEquals(4,required.path("defectCount").asInt(-1));
        assertEquals(4,java.util.stream.StreamSupport.stream(required.path("items").spliterator(),false)
                .filter(i->i.path("isDefect").asBoolean() && i.path("logicalColumn").asInt()==3
                        && "required".equals(i.path("columnRequirement").asText())).count());
        rules.put("3","optional");
        assertEquals(0,review().path("defectCount").asInt(-1));
        assertEquals(0,review().path("missingCount").asInt(-1));
        assertEquals(baseline,copies);
        rules.put("3","required");
        ((ArrayNode)rows.get(0)).set(2,JSON.textNode("{{甲}} 和 {{乙}}"));
        assertEquals(4,review().path("defectCount").asInt(-1));
        assertEquals(5,review().path("missingCount").asInt(-1));
        fill(first("tableCell","missing"),"结果甲","材料甲");
        assertEquals(4,review().path("defectCount").asInt(-1));
        fill(first("tableCell","missing"),"结果乙","材料乙");
        assertEquals(3,review().path("defectCount").asInt(-1));
    }

    @Test void usesDeclaredHeadersInsteadOfAnIntermediateExampleDataRow() {
        ArrayNode original=(ArrayNode)blocks.path(0).path("rows");
        ((ObjectNode)original.get(0)).put("role","header");
        original.add(original.get(1).deepCopy());
        ((ObjectNode)original.at("/1/cells/2")).put("text","示例数据");
        plan.put("templateRow",2).putObject("columnRequirements").put("3","required");
        var missing=first("tableCell","missing");
        assertEquals("指标",missing.path("label").asText());
        assertEquals("文档模块-校验类 · 检查",missing.path("entity").asText());
        assertEquals("指标",ReportMaterialReview.requiredColumnIssues(source,draft).at("/0/label").asText());
    }

    @Test void reviewsVisibleColumnsOfEachActualRowWithExactQuotesAndNoPromptEvidence() {
        table.putObject("values").put("r0c3","及时率");
        copies.addObject().put("title","零方法类").putArray("rows");
        rows.addArray().add("并发检查").add("REQ-13").add("95%");
        assertEquals(1,review().path("missingCount").asInt());
        var missing = item("tableCell","及时率","");
        assertEquals("missing",missing.path("status").asText());
        assertEquals("文档模块-校验类 · 检查",missing.path("entity").asText());
        assertEquals(2,missing.path("columnIndex").asInt());
        assertEquals(3,missing.path("logicalColumn").asInt());
        var fact = item("tableCell","需求编号","REQ-7").path("evidence").get(0);
        assertEquals("shared",fact.path("source").asText());
        assertTrue(draft.path("materials").asText().contains(fact.path("quote").asText()));
        assertTrue(fact.path("quote").asText().contains("REQ-7"));
        assertEquals("chapter",item("tableCell","方法","检查").at("/evidence/0/source").asText());
        assertEquals("unverified",item("tableCell","及时率","95%").path("status").asText());
        assertEquals("matched",item("tableTitle","表题","文档模块-校验类").path("status").asText());
    }

    @Test void supplementsStayInTheirFieldAndNeverAttachToADifferentEntityAtTheSameCoordinates() {
        ((ArrayNode)rows.get(0)).set(1,JSON.textNode(""));
        rows.addArray().add("导出").add("REQ-8").add("95%");
        fill(item("tableCell","需求编号",""),"REQ-51","需求表第 51 行");
        fill(item("tableCell","指标",""),"95%","校验报告第 6 页");
        assertTrue(plan.path("manuallyEdited").asBoolean());
        assertEquals("manual",item("tableCell","需求编号","REQ-51").path("status").asText());
        assertEquals("校验报告第 6 页",item("tableCell","指标","95%").at("/evidence/0/quote").asText());
        assertThrows(IllegalArgumentException.class,()->fill(item("tableCell","指标","95%"),"100%","误填"));
        rows.remove(0);
        assertEquals("unverified",item("tableCell","指标","95%").path("status").asText());
    }

    @Test void fillsOnlyOneOccurrenceAndKeepsIndependentSourcesAcrossSubsequentFills() {
        paragraph("s0-b1","负责人：{{姓名}}，评审人：{{姓名}}。");
        var original = draft.deepCopy();
        var one=first("paragraph","missing");
        assertThrows(IllegalArgumentException.class,()->fill(one," ","纪要"));
        assertThrows(IllegalArgumentException.class,()->ReportMaterialReview.fill(source,draft,supplements,"伪造","张三","纪要"));
        assertEquals(original,draft);
        fill(one,"张三","纪要第一项");
        assertEquals("负责人：张三，评审人：{{姓名}}。",draft.at("/paragraphEdits/s0-b1").asText());
        fill(first("paragraph","missing"),"张三","纪要第三项");
        assertEquals("负责人：张三，评审人：张三。",draft.at("/paragraphEdits/s0-b1").asText());
        var manual = StreamSupport.stream(review().required("items").spliterator(),false)
                .filter(i -> i.path("kind").asText().equals("paragraph") && i.path("status").asText().equals("manual"))
                .map(i -> i.at("/evidence/0/quote").asText()).collect(java.util.stream.Collectors.toSet());
        assertEquals(java.util.Set.of("纪要第一项","纪要第三项"),manual);
        draft.with("paragraphEdits").put("s0-b1","负责人：李四，评审人：张三。");
        assertFalse(review().toString().contains("纪要第一项"));
    }

    @Test void reviewsEffectiveSectionLinesAndOriginalBoundCellsWithoutReportingDecorativeBlanks() {
        paragraph("s0-b3","原段待填");
        source.with("format").with("sectionTextGroups").putObject("s0-b3").put("section","s0-b0")
                .putArray("anchors").add("s0-b3");
        draft.with("sectionEdits").putArray("s0-b3").addObject().put("text","要求 REQ-7，实测 TBD。");
        var nativeRows=blocks.addObject().put("type","table").put("sourceAnchor","s0-b4").putArray("rows");
        var cells=nativeRows.addObject().putArray("cells");
        cells.addObject().put("columnIndex",0).put("text","实施者：待填写");
        cells.addObject().put("columnIndex",1).put("text","");
        bind("s0-b4-r0c0-b0","实施者：待填写");
        bind("s0-b4-r0c1-b0","");
        assertEquals(3,review().path("missingCount").asInt());
        fill(first("sectionLine","missing"),"33%","实测");
        fill(first("sourceCell","missing"),"陈工","排班记录");
        assertEquals("要求 REQ-7，实测 33%。",draft.at("/sectionEdits/s0-b3/0/text").asText());
        assertEquals("实施者：陈工",draft.at("/paragraphEdits/s0-b4-r0c0-b0").asText());
        assertEquals("matched",item("sectionLine","需求编号","REQ-7").path("status").asText());
    }

    @Test void optionalEvidenceIdentifiesUserEntryAndSurvivesEditsToSiblingFieldsOfAUniqueMethod() {
        fill(item("tableCell","指标",""),"95%","");
        ((ArrayNode) rows.get(0)).set(1,JSON.textNode("REQ-29"));
        ReportMaterialReview.prune(source,draft,supplements);
        var entry=item("tableCell","指标","95%");
        assertEquals("manual",entry.path("status").asText());
        assertEquals("95%",entry.at("/evidence/0/quote").asText());
        assertTrue(entry.at("/evidence/0/label").asText().contains("未提供外部出处"));
        ((ArrayNode) rows.get(0)).set(2,JSON.textNode("96%"));
        ReportMaterialReview.prune(source,draft,supplements);
        ((ArrayNode) rows.get(0)).set(2,JSON.textNode("95%"));
        assertTrue(supplements.isEmpty());
        assertEquals("unverified",item("tableCell","指标","95%").path("status").asText());
    }

    @Test void separatesClassNameFromModuleNameAndGivesMissingCellOnlyEntityContext() {
        draft.with("strategies").with("s0-b0").put("material","文档模块包括文档类（方法：读取、保存）和校验类（方法：检查、定位）。");
        assertEquals("matched",item("tableTitle","模块","文档模块").path("status").asText());
        assertEquals("chapter",item("tableTitle","类名","校验类").at("/evidence/0/source").asText());
        var missing=item("tableCell","指标","");
        assertTrue(missing.path("evidence").isEmpty());
        assertTrue(missing.at("/contextEvidence/0/quote").asText().contains("检查"));
        assertEquals("missing",missing.path("status").asText());
    }

    @Test void handlesFrontMatterAndAddedChapterButSuppressesRemovedNativeTableData() {
        ((ObjectNode)source.at("/sections/0/blocks/0/rows/1/cells/0")).put("text","待填写");
        bind("s0-b2-r1c0-b0","待填写");
        copies.removeAll();
        var front=source.putArray("frontMatter").addObject().put("type","table").put("sourceAnchor","s0-front").putArray("rows");
        front.addObject().putArray("cells").addObject().put("columnIndex",0).put("text","待填写");
        bind("s0-front-r0c0-b0","待填写");
        var lines=draft.putArray("addedChapters").addObject().put("afterSection","s0-b0").put("title","补录章").putArray("paragraphs");
        lines.add("确认 REQ-7，实测 {{数值}}。");
        assertEquals(2,review().path("missingCount").asInt());
        assertEquals("s0-front-r0c0-b0",first("sourceCell","missing").path("anchor").asText());
        fill(first("addedParagraph","missing"),"10 ms","实验台账");
        assertEquals("确认 REQ-7，实测 10 ms。",lines.path(0).asText());
    }

    @Test void matchesWholeIdentifiersAndMeasurementsAndRejectsInvalidWordCharactersBeforeWriting() {
        draft.put("materials","需求 REQ-7.1 的实测值是 1.95%。");
        assertEquals("unverified",item("tableCell","需求编号","REQ-7").path("status").asText());
        var target=item("tableCell","指标","");
        assertThrows(IllegalArgumentException.class,()->fill(target,String.valueOf((char)0xd800),"台账"));
        assertThrows(IllegalArgumentException.class,()->fill(target,String.valueOf((char)0xfffe),"台账"));
        ((ArrayNode)rows.get(0)).set(2,JSON.textNode("95%"));
        assertEquals("unverified",item("tableCell","指标","95%").path("status").asText());
    }

    @Test void derivesOriginalTableFieldsFromHeadersAcrossRowsAndIgnoresDecorativeCells() {
        var body=blocks.addObject().put("type","table").put("sourceAnchor","s0-b8").putArray("rows");
        String[][] data={{"方法","响应时间","备注"},{"查询","20 ms",""},{"同步","",""}};
        for(int r=0;r<data.length;r++) {
            var cells=body.addObject().putArray("cells");
            for(int c=0;c<data[r].length;c++) {
                cells.addObject().put("columnIndex",c).put("text",data[r][c]);
                bind("s0-b8-r"+r+"c"+c+"-b0",data[r][c]);
            }
        }
        assertEquals(2,review().path("missingCount").asInt());
        assertEquals("s0-b8-r2c1-b0",item("sourceCell","响应时间","").path("anchor").asText());
        assertEquals("unverified",item("sourceCell","方法","同步").path("status").asText());
    }

    @Test void missingContextUsesTheRequirementIdentityAndSkipsAnUnrelatedSerialNumber() {
        ((ObjectNode)source.at("/sections/0/blocks/0/rows/0/cells/0")).put("text","序号");
        ((ArrayNode)rows.get(0)).set(0,JSON.textNode("1"));
        draft.put("materials","1 个需求，REQ-7 需要补齐指标。");
        var missing=item("tableCell","指标","");
        assertEquals("文档模块-校验类 · REQ-7",missing.path("entity").asText());
        assertEquals("shared",missing.at("/contextEvidence/0/source").asText());
        ((ObjectNode)source.at("/sections/0/blocks/0/rows/0/cells/1")).put("text","排序");
        assertTrue(item("tableCell","指标","").path("contextEvidence").isEmpty());
    }

    private void paragraph(String anchor,String text) {
        blocks.addObject().put("type","paragraph").put("sourceAnchor",anchor).put("text",text);
        bind(anchor,text);
    }
    private void bind(String anchor,String text) {
        source.with("format").with("bindings").putObject(anchor+"-slot").put("anchor",anchor).put("text",text);
    }
    private ObjectNode review() { return ReportMaterialReview.inspect(source,draft,supplements); }
    private JsonNode item(String kind,String label,String value) {
        return StreamSupport.stream(review().required("items").spliterator(),false)
                .filter(i->kind.equals(i.path("kind").asText()) && label.equals(i.path("label").asText()) && value.equals(i.path("value").asText()))
                .findFirst().orElseThrow(()->new AssertionError(kind+" "+label+" "+value));
    }
    private JsonNode first(String kind,String status) {
        return StreamSupport.stream(review().required("items").spliterator(),false)
                .filter(i->kind.equals(i.path("kind").asText()) && status.equals(i.path("status").asText()))
                .findFirst().orElseThrow();
    }
    private void fill(JsonNode item,String value,String evidence) {
        ReportMaterialReview.fill(source,draft,supplements,item.required("id").asText(),value,evidence);
    }
}
