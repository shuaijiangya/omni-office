package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 校验样表重复行的列规则。以 Word 逻辑起始列为键，允许不同副本使用不同表头文字。 */
final class ReportColumnRequirements {
    static final String REQUIRED = "required";
    static final String OPTIONAL = "optional";
    private ReportColumnRequirements() { }

    /**
     * 检查规则是否绑定到冻结原件中选定样行的可见单元格；旧草稿可以省略规则。
     * @param source 创建报告时冻结的文档记录
     * @param plans 本次提交的样表方案数组
     * @throws IllegalArgumentException 规则不是对象、枚举无效、表定位重复或列不存在
     */
    static void validate(JsonNode source, JsonNode plans) {
        Map<String,JsonNode> pending = new HashMap<>();
        Set<String> repeated = new HashSet<>(), seen = new HashSet<>();
        for (JsonNode plan : plans) {
            String anchor = plan.path("tableAnchor").asText();
            if (!seen.add(anchor)) repeated.add(anchor);
            JsonNode rules = plan.get("columnRequirements");
            if (rules == null) continue;
            if (!rules.isObject()) throw new IllegalArgumentException("列规则须为按逻辑列编号保存的对象");
            if (!rules.isEmpty()) pending.put(anchor,plan);
        }
        if (pending.isEmpty()) return;
        for (String anchor : repeated) if (pending.containsKey(anchor))
            throw new IllegalArgumentException("同一样表不能提交多个列规则方案");
        checkBlocks(source.path("frontMatter"),pending);
        for (JsonNode chapter : source.path("sections")) {
            if (pending.isEmpty()) break;
            checkBlocks(chapter.path("blocks"),pending);
        }
        if (!pending.isEmpty()) throw new IllegalArgumentException("列规则指定的原文样表不存在");
    }

    private static void checkBlocks(JsonNode blocks, Map<String,JsonNode> pending) {
        for (JsonNode block : blocks) {
            if (pending.isEmpty()) return;
            if (!"table".equals(block.path("type").asText())) continue;
            JsonNode plan = pending.remove(block.path("sourceAnchor").asText());
            if (plan != null) validateColumns(block,plan);
            if (!pending.isEmpty()) for (JsonNode row : block.path("rows"))
                for (JsonNode cell : row.path("cells")) checkBlocks(cell.path("blocks"),pending);
        }
    }

    private static void validateColumns(JsonNode table, JsonNode plan) {
        JsonNode row = plan.path("templateRow");
        if (!row.isIntegralNumber() || !row.canConvertToInt() || !table.path("rows").has(row.intValue()))
            throw new IllegalArgumentException("列规则所对应的重复样行不存在");
        Set<String> columns = new HashSet<>();
        int visible = 0;
        for (JsonNode cell : table.path("rows").get(row.intValue()).path("cells"))
            columns.add(Integer.toString(cell.path("columnIndex").asInt(visible++)));
        plan.get("columnRequirements").fields().forEachRemaining(entry -> {
            if (!columns.contains(entry.getKey())) throw new IllegalArgumentException("规则指定的列不在该样行的可见列中");
            String value = entry.getValue().asText();
            if (!REQUIRED.equals(value) && !OPTIONAL.equals(value))
                throw new IllegalArgumentException("列规则仅支持必填和选填");
        });
    }
}
