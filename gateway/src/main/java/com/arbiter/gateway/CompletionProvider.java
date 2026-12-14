package com.arbiter.gateway;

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

    record ProviderCompletion(
            String model, String content, int promptTokens, int completionTokens, String finishReason) {
    }

    /** A text delta, a usage report, or both. Usage fields are null when not reported. */
    record StreamChunk(String text, Integer promptTokens, Integer completionTokens) {
        static StreamChunk text(String text) {
            return new StreamChunk(text, null, null);
        }

        static StreamChunk usage(Integer promptTokens, Integer completionTokens) {
            return new StreamChunk(null, promptTokens, completionTokens);
        }

        boolean hasText() {
            return text != null && !text.isEmpty();
        }
    }
}
