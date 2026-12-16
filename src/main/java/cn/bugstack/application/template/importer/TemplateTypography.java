package cn.bugstack.application.template.importer;

import cn.bugstack.office.docx.style.FormFormatStandard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Element;

import java.util.List;
import java.util.Map;

import static cn.bugstack.application.template.importer.WordContentReader.children;

/** Apply the library's text rules to editable blocks, leaving the content template in charge of page geometry. */
public final class TemplateTypography {
    private static final JsonNode SIZES=FormFormatStandard.catalog().at("/options/namedSizesPt");
    private static final Map<String,String> ALIGN=Map.of("居中","center","居中对齐","center",
            "左对齐","left","右对齐","right","两端对齐","both");
    private TemplateTypography(){}

    /**
     * 将样式模板中已启用的规则解析为可冻结的排版参数。
     * @param rules 样式规则对象
     * @return 按标题、正文、表头和表体分组的规则
     * @throws IllegalArgumentException 规则缺失或不支持
     */
    public static ObjectNode resolve(JsonNode rules) {
        if (rules == null || !rules.isObject()) throw new IllegalArgumentException("缺少样式模板规则");
        ObjectNode result=JsonNodeFactory.instance.objectNode();
        FormFormatStandard.activeRules(rules).fields().forEachRemaining(entry->{
            String role=entry.getKey();
            if(!role.matches("heading([1-9]|10)|body|tableHeader|tableBody"))return;
            JsonNode fields=entry.getValue();
            ObjectNode style=JsonNodeFactory.instance.objectNode();
            for(String key:List.of("eastAsia","latin","bold","italic","color","spaceBeforePt","spaceAfterPt"))
                if(fields.has(key))style.set(key,fields.get(key));
            if(fields.has("size")){
                JsonNode size=fields.get("size");
                style.set("sizePt",size.isNumber()?size:SIZES.required(size.asText()));
            }
            if(fields.has("alignment"))style.put("alignment",ALIGN.get(fields.get("alignment").asText()));
            if(fields.has("indentChars"))style.set("leftIndentChars",fields.get("indentChars"));
            if(fields.has("indent")){
                var indent=fields.get("indent");
                String mode=indent.path("mode").asText();
                boolean hanging="悬挂缩进".equals(mode);
                var special=style.putObject("specialIndent");
                if("无".equals(mode) || indent.path("chars").asDouble()==0)special.put("mode","none");
                else special.put("mode",hanging?"hanging":"firstLine").set("chars",indent.required("chars"));
                style.put("leftIndentChars",hanging?indent.path("chars").asDouble():0);
            }
            if(fields.has("lineSpacing")){
                JsonNode line=fields.get("lineSpacing");
                var target=style.putObject("lineSpacing");
                String mode=line.path("mode").asText();
                if("固定值".equals(mode) || "最小值".equals(mode))
                    target.put("rule","固定值".equals(mode)?"exact":"atLeast").set("value",line.required("valuePt"));
                else target.put("rule","auto").put("value",line.path("multiple").asDouble("1.5倍行距".equals(mode)?1.5:1));
            }
            if(style.isEmpty())return;
            WordParagraphStyle.validate(style);
            result.set(role,style);
        });
        if(result.isEmpty())throw new IllegalArgumentException("样式模板中缺少标题、正文或表格的文字样式，请先编辑样式。");
        return result;
    }

    static void apply(Element node,JsonNode block,JsonNode styles){
        if(styles.isEmpty() || block.path("locked").asBoolean())return;
        if(!block.has("rows")){
            String role=block.has("level")?"heading"+block.get("level").asInt():"body";
            if(styles.has(role))WordParagraphStyle.apply(node,styles.get(role));
            return;
        }
        boolean first=true;
        for(var row:children(node,"tr")){
            var style=styles.get(first?"tableHeader":"tableBody");
            first=false;
            if(style==null)continue;
            for(var cell:children(row,"tc"))
                for(var paragraph:children(cell,"p"))WordParagraphStyle.apply(paragraph,style);
        }
    }
}
