package com.arbiter.gateway;

import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * An OpenAI Chat Completions request. Fields the gateway acts on are typed; every
 * other top-level field (tools, tool_choice, response_format, stop, top_p, seed, ...)
 * is kept verbatim in {@link #extras()} and forwarded to the provider, so clients get
 * the provider's behavior rather than a silently reduced request.
 */
// Unknown fields are expected (they travel in extras), whatever the mapper's defaults.
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatCompletionRequest(
        String model,
        List<Message> messages,
        boolean stream,
        @JsonProperty("x_arbiter") ArbiterOptions arbiter,
        Double temperature,
        @JsonProperty("tool_calls") List<ToolCall> toolCalls,
        @JsonProperty("max_tokens") Integer maxTokens,
        @JsonIgnore ObjectNode extras) {

    /** Top-level fields the gateway handles itself; everything else is an extra. */
    static final Set<String> TYPED_FIELDS = Set.of(
            "model", "messages", "stream", "x_arbiter", "temperature", "tool_calls", "max_tokens",
            "stream_options");

    public ChatCompletionRequest {
        if (arbiter == null) {
            arbiter = new ArbiterOptions(null, null, null, null);
        }
        if (extras == null) {
            extras = JsonNodeFactory.instance.objectNode();
        }
    }

    public ChatCompletionRequest(
            String model, List<Message> messages, boolean stream, ArbiterOptions arbiter,
            Double temperature, List<ToolCall> toolCalls, Integer maxTokens) {
        this(model, messages, stream, arbiter, temperature, toolCalls, maxTokens, null);
    }

    public ChatCompletionRequest(
            String model, List<Message> messages, boolean stream, ArbiterOptions arbiter,
            Double temperature, List<ToolCall> toolCalls) {
        this(model, messages, stream, arbiter, temperature, toolCalls, null, null);
    }

    /** Copy with a tenant id fixed by the gateway (from the API key), overriding any client value. */
    public ChatCompletionRequest withTenant(String tenantId) {
        var options = new ArbiterOptions(arbiter.maxCostUsd(), arbiter.minQualityTier(), arbiter.cache(), tenantId);
        return new ChatCompletionRequest(model, messages, stream, options, temperature, toolCalls, maxTokens, extras);
    }

    public ChatCompletionRequest withMaxTokens(Integer value) {
        return new ChatCompletionRequest(model, messages, stream, arbiter, temperature, toolCalls, value, extras);
    }

    /** The output-token limit the client asked for, from max_tokens or max_completion_tokens. */
    public Integer outputTokenLimit() {
        if (maxTokens != null) {
            return maxTokens;
        }
        var completion = extras.get("max_completion_tokens");
        return completion != null && completion.canConvertToInt() ? completion.asInt() : null;
    }

    public boolean hasExtra(String field) {
        var value = extras.get(field);
        return value != null && !value.isNull();
    }

    public boolean usesTools() {
        return hasExtra("tools") || hasExtra("functions")
                || messages.stream().anyMatch(message -> message.toolCalls() != null || "tool".equals(message.role()));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(
            String role,
            JsonNode content,
            @JsonProperty("tool_call_id") String toolCallId,
            String name,
            @JsonProperty("tool_calls") JsonNode toolCalls) {

        @JsonCreator
        public Message {
            if (content != null && content.isNull()) {
                content = null;
            }
            if (toolCalls != null && toolCalls.isNull()) {
                toolCalls = null;
            }
        }

        public Message(String role, String content) {
            this(role, content == null ? null : TextNode.valueOf(content), null, null, null);
        }

        /** Plain text of the message: the string content, or its text parts joined. */
        public String text() {
            if (content == null) {
                return "";
            }
            if (content.isTextual()) {
                return content.asText();
            }
            var text = new StringBuilder();
            if (content.isArray()) {
                for (var part : content) {
                    if ("text".equals(part.path("type").asText())) {
                        if (!text.isEmpty()) {
                            text.append('\n');
                        }
                        text.append(part.path("text").asText());
                    }
                }
            }
            return text.toString();
        }

        public boolean hasImage() {
            if (content == null || !content.isArray()) {
                return false;
            }
            for (var part : content) {
                if ("image_url".equals(part.path("type").asText())) {
                    return true;
                }
            }
            return false;
        }
    }

    public record ToolCall(String id) {
    }

    public record ArbiterOptions(
            @JsonProperty("max_cost_usd") Double maxCostUsd,
            @JsonProperty("min_quality_tier") String minQualityTier,
            String cache,
            @JsonProperty("tenant_id") String tenantId) {
    }
}
