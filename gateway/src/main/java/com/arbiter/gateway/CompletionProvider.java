package com.arbiter.gateway;

import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;

import reactor.core.publisher.Flux;

/**
 * One upstream inference provider. Implementations call the provider synchronously
 * for {@link #complete} (the controller runs off the event loop) and return a cold
 * {@link Flux} for {@link #stream}.
 *
 * <p>Failures are reported as {@link ProviderException} so the router can decide
 * whether falling back to the next target is safe.
 */
public interface CompletionProvider {
    String name();

    ProviderCompletion complete(ChatCompletionRequest request, String model);

    Flux<StreamChunk> stream(ChatCompletionRequest request, String model);

    /**
     * Why this provider cannot serve the request (for example a feature its API lacks),
     * or empty when it can. The router skips targets that return a reason.
     */
    default Optional<String> unsupported(ChatCompletionRequest request) {
        return Optional.empty();
    }

    /**
     * @param content    assistant text, or null when the reply is only tool calls
     * @param toolCalls  OpenAI-format tool_calls array, or null
     */
    record ProviderCompletion(
            String model, String content, int promptTokens, int completionTokens, String finishReason,
            JsonNode toolCalls) {
        public ProviderCompletion(
                String model, String content, int promptTokens, int completionTokens, String finishReason) {
            this(model, content, promptTokens, completionTokens, finishReason, null);
        }
    }

    /**
     * One streamed increment: a text delta, OpenAI-format tool_calls deltas, usage, a
     * finish reason, or a combination. Null fields were not reported in this chunk.
     */
    record StreamChunk(
            String text, Integer promptTokens, Integer completionTokens, JsonNode toolCalls, String finishReason) {
        public StreamChunk(String text, Integer promptTokens, Integer completionTokens) {
            this(text, promptTokens, completionTokens, null, null);
        }

        static StreamChunk text(String text) {
            return new StreamChunk(text, null, null, null, null);
        }

        static StreamChunk usage(Integer promptTokens, Integer completionTokens) {
            return new StreamChunk(null, promptTokens, completionTokens, null, null);
        }

        static StreamChunk tools(JsonNode toolCalls) {
            return new StreamChunk(null, null, null, toolCalls, null);
        }

        static StreamChunk finish(String finishReason) {
            return new StreamChunk(null, null, null, null, finishReason);
        }

        boolean hasText() {
            return text != null && !text.isEmpty();
        }

        boolean hasToolCalls() {
            return toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty();
        }

        /** True when this chunk carries something the client should see. */
        boolean hasDelta() {
            return hasText() || hasToolCalls();
        }
    }
}
