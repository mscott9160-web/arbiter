package com.arbiter.gateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

/**
 * Adapter for the Anthropic Messages API. Translates OpenAI-style chat requests:
 * system messages become the top-level {@code system} field, and {@code max_tokens}
 * (required by Anthropic) falls back to the provider's {@code default-max-tokens}.
 */
final class AnthropicProvider extends HttpProviderSupport {
    static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    static final String API_VERSION = "2023-06-01";
    private final String apiKey;
    private final int defaultMaxTokens;

    AnthropicProvider(ArbiterProperties.Provider config, ObjectMapper json) {
        super(config, DEFAULT_BASE_URL, json);
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalStateException("provider '" + config.getName() + "' (anthropic) requires api-key");
        }
        this.apiKey = config.getApiKey();
        this.defaultMaxTokens = config.getDefaultMaxTokens();
    }

    @Override
    protected Map<String, String> headers() {
        return Map.of("x-api-key", apiKey, "anthropic-version", API_VERSION);
    }

    @Override
    public ProviderCompletion complete(ChatCompletionRequest request, String model) {
        var response = postJson("/v1/messages", body(request, model, false));
        var text = new StringBuilder();
        for (var block : response.path("content")) {
            if ("text".equals(block.path("type").asText())) {
                text.append(block.path("text").asText());
            }
        }
        var usage = response.path("usage");
        return new ProviderCompletion(
                response.path("model").asText(model),
                text.toString(),
                intOrZero(usage.path("input_tokens")),
                intOrZero(usage.path("output_tokens")),
                finishReason(response.path("stop_reason").asText("end_turn")));
    }

    @Override
    public Flux<StreamChunk> stream(ChatCompletionRequest request, String model) {
        return postForLines("/v1/messages", body(request, model, true))
                .filter(line -> line.startsWith("data:"))
                .map(line -> line.substring(5).trim())
                .filter(data -> !data.isEmpty())
                .<StreamChunk>handle((data, sink) -> {
                    var node = parse(data);
                    switch (node.path("type").asText()) {
                        case "message_start" -> sink.next(StreamChunk.usage(
                                intOrZero(node.path("message").path("usage").path("input_tokens")), null));
                        case "content_block_delta" -> {
                            var delta = node.path("delta");
                            if ("text_delta".equals(delta.path("type").asText())) {
                                sink.next(StreamChunk.text(delta.path("text").asText()));
                            }
                        }
                        case "message_delta" -> sink.next(StreamChunk.usage(
                                null, intOrZero(node.path("usage").path("output_tokens"))));
                        case "message_stop" -> sink.complete();
                        case "error" -> {
                            var type = node.path("error").path("type").asText();
                            var retryable = "overloaded_error".equals(type) || "api_error".equals(type);
                            sink.error(new ProviderException(name, 0, retryable,
                                    name + " stream error: " + type, null));
                        }
                        default -> {
                            // ping, content_block_start/stop: nothing to forward
                        }
                    }
                });
    }

    private Map<String, Object> body(ChatCompletionRequest request, String model, boolean stream) {
        var system = request.messages().stream()
                .filter(message -> "system".equals(message.role()))
                .map(ChatCompletionRequest.Message::content)
                .collect(Collectors.joining("\n\n"));
        var messages = new ArrayList<Map<String, String>>();
        for (var message : request.messages()) {
            switch (message.role()) {
                case "system" -> {
                    // carried in the top-level system field
                }
                case "assistant" -> messages.add(Map.of("role", "assistant", "content", message.content()));
                case "tool" -> messages.add(Map.of("role", "user", "content", "Tool result:\n" + message.content()));
                default -> messages.add(Map.of("role", "user", "content", message.content()));
            }
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("model", model);
        body.put("max_tokens", request.maxTokens() != null ? request.maxTokens() : defaultMaxTokens);
        if (!system.isEmpty()) {
            body.put("system", system);
        }
        body.put("messages", messages);
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (stream) {
            body.put("stream", true);
        }
        return body;
    }

    private static String finishReason(String stopReason) {
        return switch (stopReason) {
            case "max_tokens" -> "length";
            case "tool_use" -> "tool_calls";
            default -> "stop";
        };
    }
}
