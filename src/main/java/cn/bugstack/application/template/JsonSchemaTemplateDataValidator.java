package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** 基于 JSON Schema draft 2020-12 的模板数据校验器。 */
public final class JsonSchemaTemplateDataValidator implements TemplateDataValidator {

    private final SchemaRegistry schemaFactory;

    public JsonSchemaTemplateDataValidator() {
        this(SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12));
    }

    public JsonSchemaTemplateDataValidator(SchemaRegistry schemaFactory) {
        if (schemaFactory == null) {
            throw new IllegalArgumentException("json schema factory must not be null");
        }
        this.schemaFactory = schemaFactory;
    }

    @Override
    public List<DocumentTemplateViolation> validate(JsonNode schemaNode, JsonNode data) {
        List<DocumentTemplateViolation> errors = new ArrayList<>();
        if (schemaNode == null || !schemaNode.isObject()) {
            errors.add(new DocumentTemplateViolation("/", "INVALID_SCHEMA",
                    "template data schema must be an object"));
            return errors;
        }
        if (data == null) {
            errors.add(new DocumentTemplateViolation("/", "REQUIRED", "template data must not be null"));
            return errors;
        }
        try {
            Schema schema = schemaFactory.getSchema(schemaNode);
            List<com.networknt.schema.Error> messages = schema.validate(data);
            messages.stream()
                    .sorted(Comparator.comparing(message -> message.getInstanceLocation().toString()
                            + "|" + message.getKeyword()))
                    .forEach(message -> errors.add(toViolation(message)));
        } catch (RuntimeException e) {
            errors.add(new DocumentTemplateViolation("/", "INVALID_SCHEMA",
                    "template data schema could not be compiled: " + e.getMessage()));
        }
        return errors;
    }

    private DocumentTemplateViolation toViolation(com.networknt.schema.Error message) {
        String path = message.getInstanceLocation() == null ? "/" : message.getInstanceLocation().toString();
        if (path == null || path.isEmpty() || "$".equals(path)) {
            path = "/";
        }
        String code = message.getKeyword() == null ? "SCHEMA_VIOLATION"
                : message.getKeyword().replace('.', '_').toUpperCase(Locale.ROOT);
        return new DocumentTemplateViolation(path, code, message.getMessage());
    }
}
