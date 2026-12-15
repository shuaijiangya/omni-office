package cn.bugstack.agentscope;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static cn.bugstack.agentscope.ReportTools.JSON;
import static cn.bugstack.agentscope.ReportTools.sha256;

/** Read TEST-*.xml only. Never include stdout, stack traces, environment variables or local paths. */
final class SurefireEvidence {
    private static final Pattern FIXTURE = Pattern.compile("(?:^|/)(target/(?:[\\w-]+/)*[\\w-]+\\.docx)(?=\\s|$)");
    private final Set<String> suites = new HashSet<>();
    private final Set<String> javaVersions = new TreeSet<>();
    private final Counts total = new Counts();
    private final Map<String, Counts> groups = new LinkedHashMap<>();
    private final Map<String, Integer> skips = new LinkedHashMap<>();
    private final ArrayNode issues = JSON.createArrayNode();

    ObjectNode collect(List<Path> directories, ObjectNode evidence) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var parser = factory.newDocumentBuilder();
        ArrayNode sources = evidence.put("kind", "surefire").putArray("sources");
        for (Path directory : directories) {
            try (var files = Files.list(directory)) {
                var xml = files.filter(f -> f.getFileName().toString().matches("TEST-.+\\.xml")).sorted().toList();
                if (xml.isEmpty()) throw new IllegalArgumentException("缺少 TEST-*.xml: " + directory);
                for (Path file : xml) readSuite(file, parser, sources);
            }
        }
        if (total.tests == 0) throw new IllegalArgumentException("没有测试用例");
        ObjectNode facts = total.json();
        int executed = total.tests - total.skipped;
        facts.put("suites", suites.size()).put("date", LocalDate.now().toString())
                .put("java", javaVersions.isEmpty() ? "未记录" : String.join("、", javaVersions))
                .put("executed", executed).put("passRate", percent(total.passed(), executed))
                .put("executionRate", percent(executed, total.tests))
                .put("noExecution", executed == 0).put("hasIssues", !issues.isEmpty())
                .put("noIssues", issues.isEmpty() && executed > 0)
                .put("evidenceId", sha256(JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence)).substring(0, 12));
        facts.set("issues", issues);
        ArrayNode rows = facts.putArray("groups");
        groups.forEach((name, counts) -> rows.add(counts.json().put("name", name)));
        ArrayNode reasons = facts.putArray("skips");
        skips.forEach((reason, count) -> reasons.addObject().put("reason", reason).put("count", count));
        facts.put("hasSkips", !skips.isEmpty());
        return facts;
    }

    private void readSuite(Path file, DocumentBuilder parser, ArrayNode sources) throws Exception {
        byte[] bytes = Files.readAllBytes(file);
        Element suite = parser.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        String name = suite.getAttribute("name");
        if (!"testsuite".equals(suite.getTagName()) || name.isBlank() || !suites.add(name)) {
            throw new IllegalArgumentException("测试套件无效或重复: " + file.getFileName());
        }
        String area = group(name);
        ObjectNode source = sources.addObject().put("file", file.getFileName().toString())
                .put("sha256", sha256(bytes)).put("suite", name).put("group", area);
        var properties = suite.getElementsByTagName("property");
        for (int i = 0; i < properties.getLength(); i++) {
            var property = (Element) properties.item(i);
            if ("java.version".equals(property.getAttribute("name"))) {
                String version = property.getAttribute("value");
                javaVersions.add(version);
                source.put("java", version);
            }
        }
        Counts counts = new Counts();
        var cases = source.putArray("cases");
        var tests = suite.getElementsByTagName("testcase");
        for (int i = 0; i < tests.getLength(); i++) {
            var test = (Element) tests.item(i);
            String method = test.getAttribute("name");
            if (method.isBlank() || test.getParentNode() != suite) throw new IllegalArgumentException("无效用例: " + name);
            var entry = cases.addObject().put("name", method);
            Element status = result(test);
            String state = status == null ? "passed" : status.getTagName();
            entry.put("status", state);
            counts.tests++;
            switch (state) {
                case "failure", "error" -> {
                    boolean failed = state.equals("failure");
                    if (failed) counts.failures++; else counts.errors++;
                    issues.addObject().put("suite", name.substring(name.lastIndexOf('.') + 1)).put("method", method)
                            .put("status", failed ? "失败" : "报错")
                            .put("detail", issueDetail(status.getAttribute("message"), entry));
                }
                case "skipped" -> {
                    counts.skipped++;
                    String reason = skipReason(status);
                    entry.put("reason", reason);
                    skips.merge(reason, 1, Integer::sum);
                }
            }
        }
        counts.check(suite);
        source.set("counts", counts.json());
        groups.computeIfAbsent(area, key -> new Counts()).add(counts);
        total.add(counts);
    }

    private static String issueDetail(String message, ObjectNode entry) {
        String prefix = "source DOCX does not exist:";
        if (!message.startsWith(prefix)) return "请按用例名核对原始 XML 中的异常记录。";
        entry.put("reason", "source DOCX does not exist");
        var fixture = FIXTURE.matcher(message.substring(prefix.length()).strip().replace('\\', '/'));
        if (!fixture.find()) return "未找到输入的 Word 文档。请准备样本后单独重跑。";
        entry.put("fixture", fixture.group(1));
        return "用例未找到 " + fixture.group(1) + "。请恢复样本并单独重跑，确认文档补全结果。";
    }

    private static Element result(Element test) {
        Element status = null;
        for (var child = test.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Element element)) continue;
            String tag = element.getTagName();
            if (tag.equals("system-out") || tag.equals("system-err")) continue;
            if (status != null || !Set.of("failure", "error", "skipped").contains(tag)) {
                throw new IllegalArgumentException("无法唯一确定用例状态: " + test.getAttribute("name"));
            }
            status = element;
        }
        return status;
    }

    private static String skipReason(Element skip) {
        String firstLine = skip.getTextContent().lines().findFirst().orElse("");
        String message = (skip.getAttribute("message") + " " + firstLine).toLowerCase(Locale.ROOT);
        if (message.contains("ollama")) return "未启用 Ollama 实机测试";
        if (message.contains("csci.template")) return "未提供详细设计模板或源码包";
        if (message.contains("tablesample")) return "未指定表格扩展示例文件";
        if (message.contains("generate-complex-source-docx")) return "尚未生成复杂文档样例";
        if (message.contains("echarts.integration")) return "未启用 ECharts 集成测试";
        return "其他或未说明的跳过原因";
    }

    private static String group(String suite) {
        if (suite.startsWith("cn.bugstack.application.reportagent.")) return "报告智能体";
        if (suite.startsWith("cn.bugstack.application.template.")) return "模板与工作台";
        if (suite.startsWith("cn.bugstack.application.ai.") || suite.startsWith("cn.bugstack.application.completion."))
            return "AI 生成与文档补全";
        if (suite.startsWith("cn.bugstack.application.external.")) return "外部接口";
        if (suite.startsWith("cn.bugstack.office.") || suite.startsWith("cn.bugstack.export.")) return "文档渲染与导出";
        if (suite.startsWith("cn.bugstack.agent.") || suite.startsWith("cn.bugstack.agentscope.")) return "智能体框架";
        return "其他模块";
    }

    private static String percent(int numerator, int denominator) {
        if (denominator == 0) return "不适用";
        return BigDecimal.valueOf(100L * numerator).divide(BigDecimal.valueOf(denominator),
                2, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    private static final class Counts {
        int tests, failures, errors, skipped;

        int passed() { return tests - failures - errors - skipped; }

        void add(Counts other) {
            tests += other.tests;
            failures += other.failures;
            errors += other.errors;
            skipped += other.skipped;
        }

        ObjectNode json() {
            return JSON.createObjectNode().put("tests", tests).put("passed", passed())
                    .put("failures", failures).put("errors", errors).put("skipped", skipped);
        }

        void check(Element suite) {
            var actual = json();
            for (String field : List.of("tests", "failures", "errors", "skipped")) {
                if (!actual.get(field).asText().equals(suite.getAttribute(field))) {
                    throw new IllegalArgumentException(suite.getAttribute("name") + " 汇总与明细不符: " + field);
                }
            }
        }
    }
}
