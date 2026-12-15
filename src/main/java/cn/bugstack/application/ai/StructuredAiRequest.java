package cn.bugstack.application.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 发送给内部结构化生成模型的供应商无关请求。 */
public final class StructuredAiRequest {

    private final String operation;
    private final String systemInstruction;
    private final String userInstruction;
    private final JsonNode context;
    private final JsonNode outputSchema;
    private final int attempt;
    private final List<String> validationFeedback;
    private final String preparedUserMessage;
    private final Duration timeoutLimit;

    public StructuredAiRequest(String operation, String systemInstruction, String userInstruction,
                               JsonNode context, JsonNode outputSchema, int attempt,
                               List<String> validationFeedback) {
        this(operation, systemInstruction, userInstruction, context, outputSchema, attempt, validationFeedback, null, null);
    }

    /** The caller supplies the complete JSON user message and describes its result format in the system message. */
    public static StructuredAiRequest jsonMessage(String operation, String systemInstruction, String userInstruction,
                                                  JsonNode message, JsonNode outputSchema, int attempt,
                                                  List<String> feedback, Duration timeoutLimit) {
        if (message == null || !message.isObject() || timeoutLimit == null || timeoutLimit.isNegative() || timeoutLimit.isZero()) {
            throw new IllegalArgumentException("A JSON message and positive time limit are required");
        }
        return new StructuredAiRequest(operation, systemInstruction, userInstruction, message, outputSchema, attempt,
                feedback, message.toString(), timeoutLimit);
    }

    private StructuredAiRequest(String operation, String systemInstruction, String userInstruction,
                                JsonNode context, JsonNode outputSchema, int attempt, List<String> validationFeedback,
                                String preparedUserMessage, Duration timeoutLimit) {
        this.operation = operation;
        this.systemInstruction = systemInstruction;
        this.userInstruction = userInstruction;
        this.context = context == null ? null : context.deepCopy();
        this.outputSchema = outputSchema == null ? null : outputSchema.deepCopy();
        this.attempt = attempt;
        this.validationFeedback = validationFeedback == null ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(validationFeedback));
        this.preparedUserMessage = preparedUserMessage;
        this.timeoutLimit = timeoutLimit;
    }

    public StructuredAiRequest withOutputSchema(JsonNode schema) {
        return new StructuredAiRequest(operation, systemInstruction, userInstruction, context, schema, attempt,
                validationFeedback, preparedUserMessage, timeoutLimit);
    }

    public StructuredAiRequest within(Duration remaining) {
        if (timeoutLimit != null && timeoutLimit.compareTo(remaining) <= 0) return this;
        return new StructuredAiRequest(operation, systemInstruction, userInstruction, context, outputSchema,
                attempt, validationFeedback, preparedUserMessage, remaining);
    }

    public String getPreparedUserMessage() { return preparedUserMessage; }

    public Duration getTimeoutLimit() { return timeoutLimit; }

    public String getOperation() {
        return operation;
    }

    public String getSystemInstruction() {
        return systemInstruction;
    }

    public String getUserInstruction() {
        return userInstruction;
    }

    public JsonNode getContext() {
        return context == null ? null : context.deepCopy();
    }

    public JsonNode getOutputSchema() {
        return outputSchema == null ? null : outputSchema.deepCopy();
    }

    public int getAttempt() {
        return attempt;
    }

    public List<String> getValidationFeedback() {
        return validationFeedback;
    }
}
