package com.arbiter.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;

/**
 * Executes a {@link ModelRouter.RoutePlan}: tries each target in order and falls back
 * only on retryable failures. Streams fall back only before the first token is sent,
 * so a client never receives output from two different models.
 */
@Component
public class RoutedCompletionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(RoutedCompletionService.class);
    private final ProviderRegistry registry;

    public RoutedCompletionService(ProviderRegistry registry) {
        this.registry = registry;
    }

    public Result complete(ChatCompletionRequest request, ModelRouter.RoutePlan plan) {
        var failures = new ArrayList<String>();
        for (var target : plan.targets()) {
            try {
                var completion = registry.get(target.provider())
                        .complete(plan.requestFor(target, request), target.model());
                return new Result(target, completion, List.copyOf(failures));
            } catch (ProviderException error) {
                LOGGER.warn("target {} failed (status {}, retryable {}): {}",
                        target, error.status(), error.retryable(), error.getMessage());
                if (!error.retryable()) {
                    throw toResponse(error);
                }
                failures.add(target.toString());
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "all targets failed for tier " + plan.tier() + ": " + failures);
    }

    /**
     * Streams from the first target that produces output. {@code chosen} is set to the
     * target actually serving the stream.
     */
    public Flux<CompletionProvider.StreamChunk> stream(
            ChatCompletionRequest request, ModelRouter.RoutePlan plan, AtomicReference<ModelRouter.Target> chosen) {
        return attempt(request, plan, 0, chosen);
    }

    private Flux<CompletionProvider.StreamChunk> attempt(
            ChatCompletionRequest request, ModelRouter.RoutePlan plan, int index,
            AtomicReference<ModelRouter.Target> chosen) {
        var targets = plan.targets();
        if (index >= targets.size()) {
            return Flux.error(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "all stream targets failed"));
        }
        var target = targets.get(index);
        var emitted = new AtomicBoolean(false);
        return Flux.defer(() -> {
            chosen.set(target);
            return registry.get(target.provider()).stream(plan.requestFor(target, request), target.model());
        })
                .doOnNext(chunk -> emitted.set(true))
                .onErrorResume(ProviderException.class, error -> {
                    LOGGER.warn("stream target {} failed (retryable {}): {}", target, error.retryable(), error.getMessage());
                    if (!emitted.get() && error.retryable()) {
                        return attempt(request, plan, index + 1, chosen);
                    }
                    return Flux.error(toResponse(error));
                });
    }

    private static ResponseStatusException toResponse(ProviderException error) {
        if (error.isAuthFailure()) {
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "provider " + error.provider() + " rejected the gateway's credentials", error);
        }
        if (error.status() >= 400 && error.status() < 500) {
            return new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error);
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, error.getMessage(), error);
    }

    public record Result(ModelRouter.Target target, CompletionProvider.ProviderCompletion completion,
            List<String> failedTargets) {
    }
}
