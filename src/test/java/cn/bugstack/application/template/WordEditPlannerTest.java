package cn.bugstack.application.template;

import static org.junit.jupiter.api.Assertions.*;

import cn.bugstack.application.ai.StructuredAiClient;
import cn.bugstack.application.ai.ModelTimeoutException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class WordEditPlannerTest {
    private static final ObjectMapper M = new ObjectMapper();
    private static final String REQUIREMENT = "保存申请时记录经办人，并支持按编号查询";
    private static final String NOTE = "人工别名保留";

    @Test
    void oneMalformedCellSuggestionCannotSuppressAnotherRequirementsValidRow() throws Exception {
        var calls = new ArrayList<String>();
        StructuredAiClient extractor = model(calls, false);
        StructuredAiClient responder =
                request -> {
                    var ctx = request.getContext();
                    if (request.getOperation().equals("word_edit_extract"))
                        return extractor.generateJson(request);
                    var answer = M.createObjectNode();
                    if (request.getOperation().equals("word_edit_compare")) {
                        var items = answer.putArray("verdicts");
                        for (JsonNode item : ctx.required("requirements"))
                            items.addObject()
                                    .put("id", item.get("id").asText())
                                    .put("status", "missing")
                                    .put("reason", "仍需补充")
                                    .putArray("evidence");
                    } else {
                        var ops = answer.putArray("proposals");
                        for (JsonNode item : ctx.required("requirements")) {
                            var op =
                                    ops.addObject()
                                            .put("requirementId", item.get("id").asText())
                                            .put("anchor", "T1");
                            if (item.get("text").asText().equals("按编号查询")) {
                                op.put("type", "appendRow")
                                        .put("prototypeRow", 1)
                                        .putArray("values")
                                        .add("查询")
                                        .add("按编号查询");
                            } else {
                                op.put("type", "setCell").put("row", 1).put("column", 1);
                            }
                        }
                    }
                    return answer.toString();
                };
        var doc = view();
        var plan =
                WordEditPlanner.plan(responder, doc, doc, request(), M.createObjectNode(), p -> {});
        assertEquals(1, plan.required("operations").size(), plan.toString());
        assertEquals("appendRow", plan.at("/operations/0/type").asText());
        assertTrue(plan.at("/coverage/0/needsReview").asBoolean());
        assertTrue(plan.at("/coverage/0/reason").asText().contains("setCell"));
    }

    private static ObjectNode view() {
        var doc = M.createObjectNode();
        var sections = doc.putArray("sections");
        var src =
                sections.addObject()
                        .put("anchor", "s1")
                        .put("title", "登记需求")
                        .put("path", "需求 / 登记需求")
                        .put("level", 2);
        src.putArray("blocks")
                .addObject()
                .put("anchor", "s1p")
                .put("type", "paragraph")
                .put("text", REQUIREMENT);
        var dst =
                sections.addObject()
                        .put("anchor", "s2")
                        .put("title", "登记设计")
                        .put("path", "设计 / 登记设计")
                        .put("level", 2);
        var blocks = dst.putArray("blocks");
        blocks.addObject().put("anchor", "s2p").put("type", "paragraph").put("text", "不应改动的正文");
        var table =
                blocks.addObject().put("anchor", "T1").put("type", "table").put("title", "登记明细表");
        table.putArray("rows").addArray().add("方法").add("功能");
        table.withArray("rows").addArray().add(NOTE).add("保存申请时记录经办人");
        var t = blocks.addObject().put("anchor", "T2").put("type", "table").put("title", "审核结果表");
        t.putArray("rows").addArray().add("保留另外一张表").add("状态");
        return doc;
    }

    private static StructuredAiClient model(List<String> calls, boolean invalidQuote) {
        return req -> {
            calls.add(req.getOperation());
            var ctx = req.getContext();
            var out = M.createObjectNode();
            if (req.getOperation().equals("word_edit_extract")) {
                var reviewed = out.putArray("reviewed");
                for (JsonNode u : ctx.required("source")) reviewed.add(u.required("key"));
                var items = out.putArray("requirements");
                for (String part : List.of("保存申请时记录经办人", "按编号查询"))
                    items.addObject()
                            .put("key", ctx.at("/source/0/key").asText())
                            .put("quote", part)
                            .put("text", part);
            } else if (req.getOperation().equals("word_edit_compare")) {
                var verdicts = out.putArray("verdicts");
                assertFalse(ctx.get("target").toString().contains("保留另外一张表"));
                for (JsonNode r : ctx.required("requirements")) {
                    JsonNode match = null;
                    String excerpt = r.get("text").asText();
                    for (JsonNode target : ctx.required("target"))
                        if (target.path("text").asText().contains(excerpt)) match = target;
                    boolean has = match != null;
                    var v =
                            verdicts.addObject()
                                    .put("id", r.get("id").asText())
                                    .put("status", has ? "covered" : "missing")
                                    .put("reason", has ? "已有保存规则" : "表内没有按编号查询的记录");
                    var evidence = v.putArray("evidence");
                    if (has)
                        evidence.addObject()
                                .put("key", match.required("key").asText())
                                .put("quote", invalidQuote ? "无效摘录" : excerpt);
                }
            } else if (req.getOperation().equals("word_edit_propose")) {
                var proposals = out.putArray("proposals");
                var r = ctx.at("/requirements/0");
                var op =
                        proposals
                                .addObject()
                                .put("requirementId", r.required("id").asText())
                                .put("type", "appendRow")
                                .put("anchor", "T1")
                                .put("prototypeRow", 1);
                op.putArray("values").add("查询").add("按编号查询");
            } else throw new AssertionError(req.getOperation());
            return out.toString();
        };
    }

    private static ObjectNode request() {
        return M.createObjectNode().put("prompt", "根据登记需求，补充登记设计下的登记明细表");
    }

    private static final String INTERFACE_REQUEST =
            "用户管理需求、数据采集需求、指标管理需求，根据这几个需求补充内部接口数据";

    private static ObjectNode interfaceTemplate() {
        ObjectNode doc = M.createObjectNode();
        var chapters = doc.putArray("sections");
        for (String[] row : List.of(new String[]{"root", "3 需求"}, new String[]{"external", "3.3 CSCI 外部接口需求"},
                new String[]{"internal", "3.4 CSCI 内部接口需求"}, new String[]{"data", "3.5 CSCI 内部数据需求"})) {
            chapters.addObject().put("anchor", row[0]).put("title", row[1])
                    .put("level", row[0].equals("root") ? 1 : 2)
                    .putArray("blocks").addObject().put("type", "paragraph")
                    .put("anchor", row[0] + "-p").put("text", "［请填写］");
        }
        return doc;
    }

    @Test
    void shorthandTargetsTheInternalInterfaceSectionAndAmbiguousNamesNeedConfirmation() {
        var doc = interfaceTemplate();
        var req = M.createObjectNode().put("prompt", INTERFACE_REQUEST);
        assertEquals("internal", WordEditScope.resolve(doc, doc, req).path("targetSection").asText());
        var other = ((ObjectNode) doc.at("/sections/2")).deepCopy().put("anchor", "another");
        doc.withArray("sections").add(other);
        assertEquals(2, WordEditScope.resolve(doc, doc, req).at("/choices/targetSections").size());
        assertEquals("data", WordEditScope.resolve(doc, doc, req.put("targetSection", "data"))
                .path("targetSection").asText());
    }

    @Test
    void namedDraftTopicsKeepTheirEvidenceAndCanProduceSeparateEditableParagraphs() throws Exception {
        var doc = interfaceTemplate();
        var req = M.createObjectNode().put("prompt", INTERFACE_REQUEST).put("targetSection", "internal");
        var plan = WordEditPlanner.plan(call -> {
            var answer = M.createObjectNode();
            var ctx = call.getContext();
            if (call.getOperation().equals("word_edit_extract")) {
                var keys = answer.putArray("reviewed");
                ctx.required("source").forEach(s -> keys.add(s.required("key")));
                answer.putArray("requirements");
            } else if (call.getOperation().equals("word_edit_compare")) {
                var verdicts = answer.putArray("verdicts");
                for (JsonNode r : ctx.required("requirements"))
                    verdicts.addObject().put("id", r.required("id").asText()).put("status","missing")
                            .put("reason","目标中只有填写说明").putArray("evidence");
            } else {
                var edits = answer.putArray("proposals");
                for (JsonNode r : ctx.required("requirements"))
                    edits.addObject().put("requirementId",r.required("id").asText())
                            .put("type","insertParagraphAfter").put("anchor","internal-p")
                            .put("text", r.required("quote").asText() + "接口建议稿\r\n"+r.required("quote").asText()+"的调用方待确认。");
            }
            return answer.toString();
        }, doc, doc, req, M.createObjectNode(), ignored -> {});
        assertEquals("ready", plan.path("status").asText());
        var quotes = new ArrayList<String>();
        plan.path("coverage").forEach(r -> quotes.add(r.required("quote").asText()));
        assertEquals(List.of("用户管理需求","数据采集需求","指标管理需求"), quotes);
        assertEquals(6, plan.path("operations").size());
        assertEquals("用户管理需求的调用方待确认。", plan.at("/operations/1/text").asText());
        for (JsonNode op : plan.path("operations")) {
            assertEquals("internal-p", op.path("anchor").asText());
            assertEquals("prompt", op.at("/evidence/sourceAnchor").asText());
        }
    }

    @Test
    void inlineRequirementsAreTheSourceEvenWhenTheTemplateHasARequirementsChapter() {
        var doc = view();
        ((ObjectNode) doc.at("/sections/0")).put("title", "3 需求").put("path", "3 需求");
        var instruction = request().put("prompt", "用户管理需求、数据采集需求、指标管理需求，根据这几个需求完善当前报告的内容");
        var scope = WordEditScope.resolve(doc, doc, instruction);
        assertEquals("prompt", scope.path("sourceMode").asText());
        assertEquals("s1", scope.path("targetSection").asText());
        assertEquals("document", WordEditScope.resolve(doc, doc, instruction.put("sourceSection", "s2"))
                .path("sourceMode").asText());
    }

    @Test
    void transientTimeoutRetriesOnlyTheInterruptedBatchAndPublishesProgressWhileWaiting()
            throws Exception {
        var history = new ArrayList<ObjectNode>();
        var calls = new ArrayList<String>();
        var normal = model(new ArrayList<>(), false);
        var doc = view();
        var result = WordEditPlanner.plan(r -> {
            String op = r.getOperation();
            boolean first = !calls.contains(op);
            calls.add(op);
            if (op.equals("word_edit_compare") && first)
                throw new ModelTimeoutException(new java.util.concurrent.TimeoutException());
            return normal.generateJson(r);
        }, doc, doc, request(), M.createObjectNode(), history::add);
        assertEquals("ready", result.path("status").asText());
        assertEquals(List.of("word_edit_extract", "word_edit_compare", "word_edit_compare", "word_edit_propose"), calls);
        assertEquals("extract", history.get(0).path("stage").asText());
        assertEquals(0, history.get(0).path("done").asInt(-1));
        assertTrue(history.stream().anyMatch(p -> p.path("stage").asText().equals("compare")
                && p.path("message").asText().contains("重试") && p.path("done").asInt(-1) == 0));
    }

    @Test
    void persistentTimeoutStopsAfterTheRetryWithoutIssuingEdits() {
        var calls = new AtomicInteger();
        var doc = view();
        assertThrows(ModelTimeoutException.class, () -> WordEditPlanner.plan(r -> {
            calls.incrementAndGet();
            throw new ModelTimeoutException(new java.util.concurrent.TimeoutException());
        }, doc, doc, request(), M.createObjectNode(), ignored -> {}));
        assertEquals(2, calls.get());
    }

    @Test
    void fillsOnlyNamedTableUsingRequirementsFromNamedSectionAndResumes() throws Exception {
        var calls = new ArrayList<String>();
        var checkpoints = new ArrayList<ObjectNode>();
        var doc = view();
        var result =
                WordEditPlanner.plan(
                        model(calls, false),
                        doc,
                        doc,
                        request(),
                        M.createObjectNode(),
                        checkpoints::add);
        assertEquals("ready", result.path("status").asText(), result.toString());
        assertEquals("T1", result.at("/scope/targetTable").asText());
        assertEquals(
                List.of("covered", "missing"), result.get("coverage").findValuesAsText("status"));
        assertEquals(1, result.path("operations").size());
        assertEquals("T1", result.at("/operations/0/anchor").asText());
        assertEquals("按编号查询", result.at("/operations/0/evidence/quote").asText());
        assertEquals(2, result.at("/operations/0/expectedRowCount").asInt());
        assertFalse(checkpoints.isEmpty());
        var restored =
                WordEditPlanner.plan(
                        r -> {
                            throw new AssertionError("重开已完成批次不得重发模型请求");
                        },
                        doc,
                        doc,
                        request(),
                        checkpoints.get(checkpoints.size() - 1),
                        ignored -> {});
        assertEquals(result.get("operations"), restored.get("operations"));
    }

    @Test
    void invalidEvidenceTwicePreventsWritingAndDuplicateTitlesNeedDisambiguation()
            throws Exception {
        var doc = view();
        var calls = new ArrayList<String>();
        var result =
                WordEditPlanner.plan(
                        model(calls, true),
                        doc,
                        doc,
                        request(),
                        M.createObjectNode(),
                        ignored -> {});
        assertTrue(result.path("operations").isEmpty());
        assertTrue(result.findValuesAsText("status").contains("insufficient"));
        assertEquals(2, calls.stream().filter("word_edit_compare"::equals).count());
        var duplicate =
                ((ObjectNode) doc.at("/sections/1"))
                        .deepCopy()
                        .put("anchor", "s3")
                        .put("path", "另一个模块 / 登记设计");
        doc.withArray("sections").add(duplicate);
        var count = new AtomicInteger();
        var ambiguous =
                WordEditPlanner.plan(
                        r -> {
                            count.incrementAndGet();
                            return "{}";
                        },
                        doc,
                        doc,
                        request(),
                        M.createObjectNode(),
                        ignored -> {});
        assertEquals("needsInput", ambiguous.path("status").asText());
        assertEquals(2, ambiguous.at("/choices/targetSections").size());
        assertEquals(0, count.get());
    }

    @Test
    void rerunReadsLatestTableAndDoesNotAppendAnExistingRequirement() throws Exception {
        var doc = view();
        var table = (ObjectNode) doc.at("/sections/1/blocks/1");
        table.withArray("rows").addArray().add("我的手工方法名").add("按编号查询");
        var calls = new ArrayList<String>();
        var result =
                WordEditPlanner.plan(
                        model(calls, false),
                        doc,
                        doc,
                        request(),
                        M.createObjectNode(),
                        ignored -> {});
        assertEquals(
                List.of("covered", "covered"),
                result.required("coverage").findValuesAsText("status"));
        assertTrue(result.required("operations").isEmpty());
        assertFalse(calls.contains("word_edit_propose"));
        assertEquals("我的手工方法名", doc.at("/sections/1/blocks/1/rows/2/0").asText());
    }

    @Test
    void explicitMissingTableNameNeverFallsBackToTheOnlyTableAndCanChooseOrdinal() {
        var doc = view();
        var target = (ObjectNode) doc.at("/sections/1");
        target.withArray("blocks").remove(2);
        var absent = request().put("prompt", "根据登记需求，补充登记设计下的《其他设计表》");
        var missing = WordEditScope.resolve(doc, doc, absent);
        assertEquals("needsInput", missing.path("status").asText());
        assertEquals("T1", missing.at("/choices/targetTables/0/anchor").asText());
        var ordinal = request().put("prompt", "根据登记需求，补充登记设计下的第一张表");
        assertEquals("T1", WordEditScope.resolve(doc, doc, ordinal).path("targetTable").asText());
        var natural = request().put("prompt", "识别登记需求下所有的需求内容，按照登记设计下的样表补充所有未出现的内容");
        var scope = WordEditScope.resolve(doc, doc, natural);
        assertEquals("s1", scope.required("sourceSection").asText());
        assertEquals("s2", scope.required("targetSection").asText());
    }

    @Test
    void missingReadsOnLongSourceStayUnresolvedWithoutProposal() throws Exception {
        var doc = view();
        var source = (ObjectNode) doc.at("/sections/0");
        for (int i = 0; i < 6; i++)
            source.withArray("blocks")
                    .addObject()
                    .put("type", "paragraph")
                    .put("anchor", "long-" + i)
                    .put("text", "待查材料".repeat(650));
        var targetCalls = new AtomicInteger();
        var extracts = new AtomicInteger();
        StructuredAiClient incomplete =
                req -> {
                    if (!req.getOperation().equals("word_edit_extract")) {
                        targetCalls.incrementAndGet();
                        return "{}";
                    }
                    extracts.incrementAndGet();
                    return "{\"reviewed\":[],\"requirements\":[]}";
                };
        var result =
                WordEditPlanner.plan(
                        incomplete, doc, doc, request(), M.createObjectNode(), ignored -> {});
        assertTrue(extracts.get() >= 4);
        assertEquals(7, result.required("coverage").size());
        for (JsonNode r : result.path("coverage"))
            assertEquals("insufficient", r.path("status").asText());
        assertTrue(result.required("operations").isEmpty());
        assertEquals(0, targetCalls.get());
    }

    @Test
    void protectedDocumentNodesCannotBeUsedForInsertions() throws Exception {
        var doc = view();
        var original = model(new ArrayList<>(), false);
        var p = (ObjectNode) doc.at("/sections/1/blocks/0");
        p.put("editable", false);
        var req = request().put("prompt", "根据登记需求，补充登记设计的正文");
        var result =
                WordEditPlanner.plan(
                        call -> {
                            if (call.getOperation().equals("word_edit_compare")) {
                                var verdicts = M.createObjectNode();
                                var all = verdicts.putArray("verdicts");
                                for (JsonNode r : call.getContext().path("requirements"))
                                    all.addObject()
                                            .put("id", r.path("id").asText())
                                            .put("status", "missing")
                                            .put("reason", "需要补写正文")
                                            .putArray("evidence");
                                return verdicts.toString();
                            }
                            if (call.getOperation().equals("word_edit_propose")) {
                                var resultNode = M.createObjectNode();
                                var proposals = resultNode.putArray("proposals");
                                for (JsonNode r : call.getContext().path("requirements"))
                                    proposals
                                            .addObject()
                                            .put("requirementId", r.path("id").asText())
                                            .put("type", "insertParagraphAfter")
                                            .put("anchor", "s2p")
                                            .put("text", r.path("text").asText());
                                return resultNode.toString();
                            }
                            return original.generateJson(call);
                        },
                        doc,
                        doc,
                        req,
                        M.createObjectNode(),
                        ignored -> {});
        assertTrue(result.required("operations").isEmpty());
        for (JsonNode r : result.required("coverage"))
            assertTrue(r.path("needsReview").asBoolean());
    }

    @Test
    void supplementaryPromptCannotReplaceManualCellEvenWithItsExactExpectedText() throws Exception {
        var doc = view();
        var normal = model(new ArrayList<>(), false);
        var result =
                WordEditPlanner.plan(
                        call -> {
                            if (!call.getOperation().equals("word_edit_propose"))
                                return normal.generateJson(call);
                            var invalid = M.createObjectNode();
                            invalid.putArray("proposals")
                                    .addObject()
                                    .put("type", "setCell")
                                    .put("anchor", "T1")
                                    .put("row", 1)
                                    .put("column", 0)
                                    .put(
                                            "requirementId",
                                            call.getContext().at("/requirements/0/id").asText())
                                    .put("expectedText", NOTE)
                                    .put("text", "替换原有方法名");
                            return invalid.toString();
                        },
                        doc,
                        doc,
                        request(),
                        M.createObjectNode(),
                        ignored -> {});
        assertTrue(result.required("operations").isEmpty());
        assertTrue(result.at("/coverage/1/needsReview").asBoolean());
        assertEquals(NOTE, doc.at("/sections/1/blocks/1/rows/1/0").asText());
    }
}
