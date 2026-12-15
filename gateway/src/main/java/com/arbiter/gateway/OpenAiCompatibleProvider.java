package com.arbiter.gateway;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Flux;

/**
 * Adapter for the OpenAI Chat Completions wire format. Works with OpenAI and any
 * compatible server (Ollama, vLLM, Groq, OpenRouter, Together, Gemini's compatible
 * endpoint) by changing {@code base-url}. The client's request is forwarded close to
 * verbatim: messages keep their content parts, tool calls and tool results, and every
 * extra field (tools, tool_choice, response_format, stop, top_p, seed, ...) passes through.
 */
final class OpenAiCompatibleProvider extends HttpProviderSupport {
    static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private final String apiKey;
    private final boolean streamUsage;

    OpenAiCompatibleProvider(ArbiterProperties.Provider config, ObjectMapper json) {
        super(config, DEFAULT_BASE_URL, json);
        this.apiKey = config.getApiKey();
        this.streamUsage = config.isStreamUsage();
    }

    @Override
    protected Map<String, String> headers() {
        return apiKey == null || apiKey.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + apiKey);
    }

    @Override
    public ProviderCompletion complete(ChatCompletionRequest request, String model) {
        var response = postJson("/chat/completions", body(request, model, false));
        var choice = response.path("choices").path(0);
        var message = choice.path("message");
        var usage = response.path("usage");
        var content = message.path("content");
        var toolCalls = message.path("tool_calls");
        return new ProviderCompletion(
                response.path("model").asText(model),
                content.isTextual() ? content.asText() : null,
                intOrZero(usage.path("prompt_tokens")),
                intOrZero(usage.path("completion_tokens")),
                choice.path("finish_reason").asText("stop"),
                toolCalls.isArray() && !toolCalls.isEmpty() ? toolCalls : null);
    }

    @Override
    public Flux<StreamChunk> stream(ChatCompletionRequest request, String model) {
        return postForLines("/chat/completions", body(request, model, true))
                .filter(line -> line.startsWith("data:"))
                .map(line -> line.substring(5).trim())
                .takeWhile(data -> !"[DONE]".equals(data))
                .filter(data -> !data.isEmpty())
                .<StreamChunk>handle((data, sink) -> {
                    var node = parse(data);
                    if (node.has("error")) {
                        sink.error(new ProviderException(name, 0, true,
                                name + " stream error: " + node.path("error").path("message").asText(), null));
                        return;
                    }
                    var choice = node.path("choices").path(0);
                    var delta = choice.path("delta");
                    var text = delta.path("content");
                    var toolCalls = delta.path("tool_calls");
                    var finish = choice.path("finish_reason");
                    var usage = node.path("usage");
                    var chunk = new StreamChunk(
                            text.isTextual() ? text.asText() : null,
                            usage.isObject() ? intOrZero(usage.path("prompt_tokens")) : null,
                            usage.isObject() ? intOrZero(usage.path("completion_tokens")) : null,
                            toolCalls.isArray() && !toolCalls.isEmpty() ? toolCalls : null,
                            finish.isTextual() ? finish.asText() : null);
                    if (chunk.hasDelta() || chunk.promptTokens() != null || chunk.finishReason() != null) {
                        sink.next(chunk);
                    }
                });
    }

    ObjectNode body(ChatCompletionRequest request, String model, boolean stream) {
        var body = request.extras().deepCopy();
        body.put("model", model);
        var messages = body.putArray("messages");
        for (var message : request.messages()) {
            messages.add(toWire(message));
        }
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            body.put("max_tokens", request.maxTokens());
        }
        body.put("stream", stream);
        if (stream && streamUsage) {
            body.putObject("stream_options").put("include_usage", true);
        }
        return body;
    }

    private ObjectNode toWire(ChatCompletionRequest.Message message) {
        var node = json.createObjectNode();
        node.put("role", message.role());
        if (message.content() == null) {
            node.putNull("content");
        } else {
            node.set("content", message.content());
        }
        if (message.toolCallId() != null) {
            node.put("tool_call_id", message.toolCallId());
        }
        if (message.name() != null) {
            node.put("name", message.name());
        }
        if (message.toolCalls() != null) {
            node.set("tool_calls", message.toolCalls());
        }
        return node;
    }

    static boolean isEmpty(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }
}
