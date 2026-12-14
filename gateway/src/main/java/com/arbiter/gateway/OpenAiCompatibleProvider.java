package com.arbiter.gateway;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

/**
 * Adapter for the OpenAI Chat Completions wire format. Works with OpenAI and any
 * compatible server (Ollama, vLLM, Groq, OpenRouter, Together, Gemini's compatible
 * endpoint) by changing {@code base-url}.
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
        var usage = response.path("usage");
        return new ProviderCompletion(
                response.path("model").asText(model),
                choice.path("message").path("content").asText(""),
                intOrZero(usage.path("prompt_tokens")),
                intOrZero(usage.path("completion_tokens")),
                choice.path("finish_reason").asText("stop"));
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
                    var text = node.path("choices").path(0).path("delta").path("content");
                    var usage = node.path("usage");
                    Integer prompt = usage.isObject() ? intOrZero(usage.path("prompt_tokens")) : null;
                    Integer completion = usage.isObject() ? intOrZero(usage.path("completion_tokens")) : null;
                    var chunk = new StreamChunk(text.isTextual() ? text.asText() : null, prompt, completion);
                    if (chunk.hasText() || prompt != null) {
                        sink.next(chunk);
                    }
                });
    }

    private Map<String, Object> body(ChatCompletionRequest request, String model, boolean stream) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", model);
        body.put("messages", request.messages().stream()
                .map(message -> Map.of("role", message.role(), "content", message.content()))
                .toList());
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            body.put("max_tokens", request.maxTokens());
        }
        body.put("stream", stream);
        if (stream && streamUsage) {
            body.put("stream_options", Map.of("include_usage", true));
        }
        return body;
    }
}
