package cn.bugstack.application.template;

import cn.bugstack.application.document.DocumentSpecLimits;
import cn.bugstack.application.document.DocumentSpecValidationResult;
import cn.bugstack.application.document.DocumentSpecValidator;
import cn.bugstack.application.document.DocumentSpecViolation;
import cn.bugstack.office.docx.style.WordFormatConfig;
import cn.bugstack.protocol.document.DocumentSpec;
import cn.bugstack.protocol.document.DocumentSpecJsonCodec;
import cn.bugstack.protocol.template.DocumentTemplateSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** 模板数据校验、JSON 结构展开和 DocumentSpec 二次校验流水线。 */
public final class TemplateDocumentAssembler {

    private final TemplateDataValidator dataValidator;
    private final DocumentTemplateExpander expander;
    private final DocumentSpecJsonCodec documentCodec;
    private final DocumentSpecValidator documentValidator;

    public TemplateDocumentAssembler() {
        this(new JsonSchemaTemplateDataValidator(), new DocumentTemplateExpander(),
                new DocumentSpecJsonCodec(), new DocumentSpecValidator(DocumentSpecLimits.defaults(), true));
    }

    public TemplateDocumentAssembler(TemplateDataValidator dataValidator, DocumentTemplateExpander expander,
                                     DocumentSpecJsonCodec documentCodec,
                                     DocumentSpecValidator documentValidator) {
        if (dataValidator == null || expander == null || documentCodec == null || documentValidator == null) {
            throw new IllegalArgumentException("template assembler dependencies must not be null");
        }
        this.dataValidator = dataValidator;
        this.expander = expander;
        this.documentCodec = documentCodec;
        this.documentValidator = documentValidator;
    }

    /** 严格双模板模式。样式采用工作台 rules/regions 快照，不参与业务占位符展开。 */
    public DocumentSpec assembleStyled(DocumentTemplateSpec template, JsonNode data, JsonNode format) {
        new DocumentTemplateSpecValidator().validateOrThrow(template);
        WordFormatConfig.validate(format);
        if (format.findValues("enabled").stream().noneMatch(JsonNode::asBoolean)) {
            throw new IllegalArgumentException("Word 样式模板至少需要一条启用的规则");
        }
        JsonNode expanded = expand(template, data);
        if (!expanded.path("layout").isObject()) {
            throw new IllegalArgumentException("内容模板需要 layout 对象");
        }
        for (String key : List.of("styleProfile", "wordStyles", "styleTemplateId", "styleTemplateArtifactId",
                "styleTemplateBaseId", "formFormat", "styleName", "fontColor", "textRanges",
                "headerTextStyle", "bodyTextStyle")) {
            if (expanded.findValue(key) != null) {
                throw new IllegalArgumentException("内容模板不能覆盖 Word 样式模板: " + key);
            }
        }
        ObjectNode layout = (ObjectNode) expanded.get("layout");
        layout.put("styleProfile", "WORD_NATIVE").set("formFormat", format);
        return decodeAndValidate(expanded);
    }

    public DocumentSpec assemble(DocumentTemplateSpec template, JsonNode data) {
        return decodeAndValidate(expand(template, data));
    }

    private JsonNode expand(DocumentTemplateSpec template, JsonNode data) {
        if (template == null) {
            throw new IllegalArgumentException("document template must not be null");
        }
        dataValidator.validateOrThrow(template.getDataSchema(), data);
        return expander.expand(template.getDocumentTemplate(), data);
    }

    private DocumentSpec decodeAndValidate(JsonNode expanded) {
        DocumentSpec document;
        try {
            document = documentCodec.read(expanded.toString());
        } catch (IllegalArgumentException e) {
            List<DocumentTemplateViolation> errors = new ArrayList<>();
            errors.add(new DocumentTemplateViolation("/documentTemplate", "INVALID_DOCUMENT_SPEC", e.getMessage()));
            throw new DocumentTemplateValidationException("expanded template is not a DocumentSpec", errors);
        }
        DocumentSpecValidationResult result = documentValidator.validate(document);
        if (!result.isValid()) {
            List<DocumentTemplateViolation> errors = new ArrayList<>();
            for (DocumentSpecViolation violation : result.getViolations()) {
                errors.add(new DocumentTemplateViolation("/documentTemplate" + violation.getPath(),
                        violation.getCode(), violation.getMessage()));
            }
            throw new DocumentTemplateValidationException("expanded DocumentSpec is invalid", errors);
        }
        return document;
    }
}
