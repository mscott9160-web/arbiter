package com.arbiter.gateway;

import java.time.Duration;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * Deterministic offline provider used by tests, the smoke check, and as the default
 * when no real providers are configured. It never makes a network call.
 */
public class FakeCompletionProvider implements CompletionProvider {
    private final String name;

    public FakeCompletionProvider(String name) {
        this.name = name;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public ProviderCompletion complete(ChatCompletionRequest request, String model) {
        var lastMessage = request.messages().get(request.messages().size() - 1);
        var content = "Fake provider response: " + lastMessage.content();
        var promptTokens = request.messages().stream()
                .mapToInt(message -> message.content().length())
                .sum();
        return new ProviderCompletion(model, content, promptTokens, content.length(), "stop");
    }

    @Override
    public Flux<StreamChunk> stream(ChatCompletionRequest request, String model) {
        var completion = complete(request, model);
        return Flux.fromArray(completion.content().split("(?<=\\s)"))
                .delayElements(Duration.ofMillis(10), Schedulers.parallel())
                .map(StreamChunk::text)
                .concatWithValues(StreamChunk.usage(completion.promptTokens(), completion.completionTokens()));
    }
}
