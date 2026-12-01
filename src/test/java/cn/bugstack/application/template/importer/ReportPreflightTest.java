package cn.bugstack.application.template.importer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReportPreflightTest {
    @TempDir Path dir;
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    @Test void distinguishesOriginalAndNewMarkersEvenAfterHeadingsMove() throws Exception {
        String first = heading("项目概况"), second = heading("数据核对");
        String table = table(p(run("{{sco") + run("re}}")));
        Path source = docx("source", first + p(run("旧内容")) + second + table);
        Path result = docx("result", first + p(run("旧内容")) + p(run("新增段")) + second
                + table + p(run("当前为 ${newValue}")));
        ObjectNode record = record("项目概况", "s0-b0", "数据核对", "s0-b2");

        ArrayNode issues = ReportPreflight.inspect(source, result, record);

        assertEquals(2, issues.size(), issues::toPrettyString);
        issue(issues, "UNFILLED_PLACEHOLDER", "source", "s0-b2", "s0-b4-r0c0-b0");
        issue(issues, "UNFILLED_PLACEHOLDER", "generated", "s0-b2", "s0-b5");
    }

    @Test void reportsLostBookmarkAndBrokenLocalReferencesIncludingNestedAndSplitFields() throws Exception {
        String mark = "<w:bookmarkStart w:id='1' w:name='Target'/><w:bookmarkEnd w:id='1'/>";
        String refs = p(begin() + code("TOC") + separator() + begin() + code("PAGE") + code("REF Target")
                + separator() + run("1") + end() + end())
                + p(simple("REF Target", "目标"))
                + p("<w:hyperlink w:anchor='Target'>" + run("转到") + "</w:hyperlink>")
                + p(simple("HYPERLINK &#92;l &quot;Target&quot;", "链接"))
                + p(simple("HYPERLINK &quot;other.docx&quot; &#92;l Elsewhere", "外部链接"));
        String h = heading("详细设计");
        Path source = docx("source", h + p(mark + run("目标")) + refs);
        Path result = docx("result", h + p(run("目标")) + refs);
        ArrayNode issues = ReportPreflight.inspect(source, result, record("详细设计", "s0-b0"));
        assertEquals(5, issues.size(), issues::toPrettyString);
        issue(issues, "BOOKMARK_LOST", "generated", "s0-b0", "s0-b1");
        for (int i = 2; i <= 5; i++) issue(issues, "BROKEN_BOOKMARK_REFERENCE", "generated", "s0-b0", "s0-b" + i);
    }

    @Test void checksSequenceNumberAndAdjacentObjectAccountingForExplicitRestarts() throws Exception {
        String h = heading("数据表");
        String t = table(p(run("记录")));
        String first = p(run("表 ") + simple("SEQ 表 &#92;r 4", "4") + run(" 说明"));
        String next = p(run("表 ") + begin() + code("SE") + code("Q 表") + separator() + run("5") + end());
        Path source = docx("source", h + first + t + next + t);
        Path result = docx("result", h + first + t + p(run("介绍")) + next.replace(">5<", ">7<") + p(run("正文")));
        ObjectNode record = record("数据表", "s0-b0");
        assertTrue(ReportPreflight.inspect(source, source, record).isEmpty());
        ArrayNode issues = ReportPreflight.inspect(source, result, record);
        assertEquals(2, issues.size(), issues::toPrettyString);
        issue(issues, "CAPTION_NUMBER", "generated", "s0-b0", "s0-b4");
        issue(issues, "CAPTION_OBJECT_MISSING", "generated", "s0-b0", "s0-b4");
    }

    @Test void distinguishesAnOldBrokenReferenceFromTheSameReferenceAddedToAnotherSection() throws Exception {
        String broken = p(simple("PAGEREF Missing", "？"));
        String body = heading("第一节") + broken + heading("第二节");
        Path source = docx("source", body);
        Path result = docx("result", body + broken);
        ArrayNode issues = ReportPreflight.inspect(source, result, record("第一节", "s0-b0", "第二节", "s0-b2"));
        assertEquals(2, issues.size(), issues::toPrettyString);
        issue(issues, "BROKEN_BOOKMARK_REFERENCE", "source", "s0-b0", "s0-b1");
        issue(issues, "BROKEN_BOOKMARK_REFERENCE", "generated", "s0-b2", "s0-b3");
    }

    @Test void detectsCaptionReferenceWithStaleDisplayedNumber() throws Exception {
        String caption = p("<w:bookmarkStart w:id='1' w:name='Caption'/>" + run("表 ")
                + simple("SEQ 表", "1") + "<w:bookmarkEnd w:id='1'/>" + run(" 说明"));
        String body = heading("数据表") + caption + table(p(run("记录")));
        Path source = docx("source", body + p(simple("REF Caption", "表 1")));
        Path result = docx("result", body + p(simple("REF Caption", "表 2")));
        ArrayNode issues = ReportPreflight.inspect(source, result, record("数据表", "s0-b0"));
        assertEquals(1, issues.size(), issues::toPrettyString);
        issue(issues, "CAPTION_REFERENCE_MISMATCH", "generated", "s0-b0", "s0-b3");
    }

    @Test void checksBookmarksCrossingBodyBlocksAndMissingRangeEnds() throws Exception {
        String body = heading("摘要") + "<w:bookmarkStart w:id='2' w:name='Across'/>"
                + p(run("文字")) + "<w:bookmarkEnd w:id='2'/>" + p(simple("REF Across", "文字"));
        Path source = docx("source", body);
        Path result = docx("result", body.replace("<w:bookmarkEnd w:id='2'/>", ""));
        ObjectNode record = record("摘要", "s0-b0");
        assertTrue(ReportPreflight.inspect(source, source, record).isEmpty());
        ArrayNode issues = ReportPreflight.inspect(source, result, record);
        assertEquals(1, issues.size(), issues::toPrettyString);
        issue(issues, "BOOKMARK_RANGE", "generated", "s0-b0", "s0-b1");
    }

    @Test void detectsBlockContentControlStillShowingItsPlaceholder() throws Exception {
        String start = heading("摘要");
        Path source = docx("source", start + p(run("文字")));
        String control = "<w:sdt><w:sdtPr><w:showingPlcHdr/></w:sdtPr><w:sdtContent>"
                + p(run("单击此处输入文字")) + "</w:sdtContent></w:sdt>";
        Path result = docx("result", start + control);
        ArrayNode issues = ReportPreflight.inspect(source, result, record("摘要", "s0-b0"));
        assertEquals(1, issues.size(), issues::toPrettyString);
        issue(issues, "UNFILLED_PLACEHOLDER", "generated", "s0-b0", "s0-b1");
    }

    @Test void reportsOnlyUnfilledMergeFieldsAndVisibleCachedReferenceErrors() throws Exception {
        String base = heading("摘要") + p(simple("MERGEFIELD name", "张三"));
        Path source = docx("source", base);
        Path result = docx("result", base + p(simple("MERGEFIELD metric", "«metric»"))
                + p(run("引用：错误！未定义书签。")));
        ArrayNode issues = ReportPreflight.inspect(source, result, record("摘要", "s0-b0"));
        assertEquals(2, issues.size(), issues::toPrettyString);
        issue(issues, "UNFILLED_PLACEHOLDER", "generated", "s0-b0", "s0-b2");
        issue(issues, "WORD_FIELD_ERROR", "generated", "s0-b0", "s0-b3");
    }

    @Test void usesSourceHeadingAnchorAfterTitleIsEditedWithoutWordParagraphId() throws Exception {
        String body = heading("原节名");
        Path source = docx("source", body);
        Path result = docx("result", heading("现节名") + p(run("待填写")));
        ArrayNode issues = ReportPreflight.inspect(source, result, record("原节名", "s0-b0"));
        assertEquals(1, issues.size(), issues::toPrettyString);
        issue(issues, "UNFILLED_PLACEHOLDER", "generated", "s0-b0", "s0-b1");
    }

    @Test void matchesWordParagraphIdsBeforeIdenticalTextInEarlierBlocks() throws Exception {
        String sameText = heading("重复文字");
        String markedTitle = sameText.replace("<w:p>", "<w:p xmlns:w14='http://schemas.microsoft.com/office/word/2010/wordml' w14:paraId='AAA00001'>");
        String old = sameText + p(run("待填")) + markedTitle + p(run("正文"));
        Path source = docx("source", old);
        Path result = docx("result", old + p(run("待填")));
        ArrayNode issues = ReportPreflight.inspect(source, result, record("重复文字", "s0-b2"));
        assertEquals(2, issues.size(), issues::toPrettyString);
        issue(issues, "UNFILLED_PLACEHOLDER", "source", "", "s0-b1");
        issue(issues, "UNFILLED_PLACEHOLDER", "generated", "s0-b2", "s0-b4");
    }

    @Test void checksMalformedArabicSequenceResultsAfterHiddenAndRomanFields() throws Exception {
        String head = heading("数据表"), t = table(p(run("记录")));
        String initial = head + p(simple("SEQ 表 &#92;h", ""))
                + p(run("表 ") + simple("SEQ 表 &#92;* ROMAN", "II")) + t;
        Path source = docx("source", initial + p(run("表 ") + simple("SEQ 表 &#92;* ARABIC", "3")) + t);
        Path result = docx("result", initial + p(run("表 ") + simple("SEQ 表 &#92;* ARABIC", "?")) + t);
        ObjectNode record = record("数据表", "s0-b0");
        assertTrue(ReportPreflight.inspect(source, source, record).isEmpty());
        ArrayNode issues = ReportPreflight.inspect(source, result, record);
        assertEquals(1, issues.size(), issues::toPrettyString);
        issue(issues, "CAPTION_NUMBER", "generated", "s0-b0", "s0-b4");
    }

    @Test void propagatesCorruptPackageCauseWithPath() throws Exception {
        Path broken = Files.writeString(dir.resolve("corrupt.docx"), "corrupt");
        IOException failure = assertThrows(IOException.class, () -> ReportPreflight.inspect(broken, broken, record()));
        assertTrue(failure.getMessage().contains("corrupt.docx"));
        assertNotNull(failure.getCause());
    }

    private void issue(ArrayNode issues, String code, String origin, String section, String anchor) {
        for (JsonNode i : issues) {
            if (i.path("code").asText().equals(code) && i.path("anchor").asText().equals(anchor)) {
                assertEquals(section, i.path("section").asText());
                assertEquals(origin, i.path("origin").asText());
                assertEquals("source".equals(origin) ? "warning" : "error", i.path("severity").asText());
                assertFalse(i.path("message").asText().isBlank());
                return;
            }
        }
        fail(code + " @ " + anchor + " " + issues);
    }

    private ObjectNode record(String... sections) {
        ObjectNode record = JsonNodeFactory.instance.objectNode();
        ArrayNode array = record.putArray("sections");
        for (int i = 0; i < sections.length; i += 2)
            array.addObject().put("title", sections[i]).put("sourceAnchor", sections[i + 1]);
        return record;
    }

    private Path docx(String name, String body) throws IOException {
        Path path = dir.resolve(name + ".docx");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new ZipEntry("word/document.xml"));
            out.write(("<w:document xmlns:w='" + W + "'><w:body>" + body
                    + "</w:body></w:document>").getBytes(StandardCharsets.UTF_8));
        }
        return path;
    }

    private static String heading(String title) { return p("<w:pPr><w:pStyle w:val='Heading1'/></w:pPr>" + run(title)); }
    private static String table(String cell) { return "<w:tbl><w:tr><w:tc>" + cell + "</w:tc></w:tr></w:tbl>"; }
    private static String p(String content) { return "<w:p>" + content + "</w:p>"; }
    private static String run(String text) { return "<w:r><w:t>" + text + "</w:t></w:r>"; }
    private static String begin() { return "<w:r><w:fldChar w:fldCharType='begin'/></w:r>"; }
    private static String separator() { return "<w:r><w:fldChar w:fldCharType='separate'/></w:r>"; }
    private static String end() { return "<w:r><w:fldChar w:fldCharType='end'/></w:r>"; }
    private static String code(String instr) { return "<w:r><w:instrText>" + instr + "</w:instrText></w:r>"; }
    private static String simple(String instr, String value) {
        return "<w:fldSimple w:instr='" + instr + "'>" + run(value) + "</w:fldSimple>";
    }
}
