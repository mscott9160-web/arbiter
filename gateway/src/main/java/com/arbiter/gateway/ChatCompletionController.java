package com.arbiter.gateway;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.server.ServerWebExchange;

import java.util.concurrent.atomic.AtomicReference;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
public class ChatCompletionController {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChatCompletionController.class);
    private final ModelRouter router;
    private final RoutedCompletionService completions;
    private final LedgerRecorder ledger;
    private final ClassifierClient classifierClient;
    private final ExactCache exactCache;
    private final SemanticCachePolicy semanticCachePolicy;
    private final Optional<SemanticCache> semanticCache;

    public ChatCompletionController(
            ModelRouter router, RoutedCompletionService completions, LedgerRecorder ledger,
            ClassifierClient classifierClient,
            ExactCache exactCache, SemanticCachePolicy semanticCachePolicy, Optional<SemanticCache> semanticCache) {
        this.router = router;
        this.completions = completions;
        this.ledger = ledger;
        this.classifierClient = classifierClient;
        this.exactCache = exactCache;
        this.semanticCachePolicy = semanticCachePolicy;
        this.semanticCache = semanticCache;
    }

    @PostMapping("/v1/chat/completions")
    public Mono<ResponseEntity<?>> create(
            @RequestBody ChatCompletionRequest body,
            @RequestHeader(value = "x-arbiter-request-id", required = false) String suppliedRequestId,
            ServerWebExchange exchange) {
        String authenticatedTenant = exchange.getAttribute(ApiKeyAuthFilter.TENANT_ATTRIBUTE);
        // Classifier, cache, and provider calls block; keep them off the Netty event loop.
        return Mono.<ResponseEntity<?>>fromCallable(() -> handle(body, suppliedRequestId, authenticatedTenant))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ResponseEntity<?> handle(
            ChatCompletionRequest body, String suppliedRequestId, String authenticatedTenant) {
        var startedAt = System.nanoTime();
        validate(body);
        var request = authenticatedTenant == null ? body : body.withTenant(authenticatedTenant);
        var requestId = requestId(suppliedRequestId);
        var classification = classifierClient.classify(lastUserPrompt(request));
        var plan = router.plan(request, classification);
        var semanticDecision = semanticCachePolicy.evaluate(request, classification);
        var tenantId = tenantId(request);
        var cacheMode = cacheMode(request);
        var cacheable = !request.stream() && !"bypass".equals(cacheMode);
        if (cacheable && !"refresh".equals(cacheMode)) {
            var cached = exactCache.get(tenantId, request);
            if (cached != null) {
                recordCacheHit(requestId, tenantId, request, plan, classification, cached, "hit-exact", startedAt);
                return new ResponseEntity<>(cached,
                    arbiterHeaders(requestId, cached.model(), plan, classification, "hit-exact", semanticDecision), HttpStatus.OK);
            }
                if (semanticDecision.eligible()) {
                    var semanticCached = semanticFind(tenantId, classification.taskClass(), lastUserPrompt(request));
                if (semanticCached != null) {
                    recordCacheHit(requestId, tenantId, request, plan, classification, semanticCached,
                            "hit-semantic", startedAt);
                    return new ResponseEntity<>(semanticCached,
                        arbiterHeaders(requestId, semanticCached.model(), plan, classification,
                            "hit-semantic", semanticDecision), HttpStatus.OK);
                }
                }
        }
        if (request.stream()) {
            return streamResponse(request, requestId, tenantId, plan, classification, semanticDecision, startedAt);
        }

        var result = completions.complete(request, plan);
        var completion = result.completion();
        var response = new ChatCompletionResponse(
                "chat.completion",
                requestId,
                completion.model(),
                List.of(new Choice(0, new Message("assistant", completion.content()), completion.finishReason())),
                new Usage(completion.promptTokens(), completion.completionTokens(),
                        completion.promptTokens() + completion.completionTokens()));
        if (cacheable) {
            exactCache.put(tenantId, request, response);
            if (semanticDecision.eligible()) {
                semanticPut(tenantId, classification.taskClass(), lastUserPrompt(request), response);
            }
        }
        var cacheResult = cacheable ? "miss" : "bypass";
        ledger.record(new LedgerRecorder.Entry(requestId, tenantId, request.model(), plan, classification,
                result.target().toString(), result.failedTargets(), cacheResult, false,
                completion.promptTokens(), completion.completionTokens(), elapsedMs(startedAt), null));
        var headers = arbiterHeaders(requestId, completion.model(), plan, classification, cacheResult, semanticDecision);
        headers.set("x-arbiter-provider", result.target().provider());
        if (!result.failedTargets().isEmpty()) {
            headers.set("x-arbiter-fallback-from", String.join(",", result.failedTargets()));
        }
        return new ResponseEntity<>(response, headers, HttpStatus.OK);
    }

    private ChatCompletionResponse semanticFind(String tenantId, String taskClass, String prompt) {
        try {
            return semanticCache.map(cache -> cache.find(tenantId, taskClass, prompt)).orElse(null);
        } catch (RuntimeException error) {
            LOGGER.warn("semantic cache lookup unavailable; continuing without semantic hit", error);
            return null;
        }
    }

    private void semanticPut(String tenantId, String taskClass, String prompt, ChatCompletionResponse response) {
        try {
            semanticCache.ifPresent(cache -> cache.put(tenantId, taskClass, prompt, response));
        } catch (RuntimeException error) {
            LOGGER.warn("semantic cache write unavailable: {}", error.getMessage());
        }
    }

    private ResponseEntity<Flux<ServerSentEvent<String>>> streamResponse(
            ChatCompletionRequest request, String requestId, String tenantId, ModelRouter.RoutePlan plan,
            ClassificationResult classification, SemanticCachePolicy.Decision semanticDecision, long startedAt) {
        var firstTokenAt = new long[] {0L};
        var sentRole = new boolean[] {false};
        var usage = new Integer[] {null, null};
        var chosen = new AtomicReference<ModelRouter.Target>(plan.targets().get(0));
        var chunks = completions.stream(request, plan, chosen)
                .<String>handle((chunk, sink) -> {
                    if (chunk.promptTokens() != null) {
                        usage[0] = chunk.promptTokens();
                    }
                    if (chunk.completionTokens() != null) {
                        usage[1] = chunk.completionTokens();
                    }
                    if (!chunk.hasText()) {
                        return;
                    }
                    if (firstTokenAt[0] == 0L) {
                        firstTokenAt[0] = System.nanoTime();
                    }
                    var role = sentRole[0] ? "" : "\"role\":\"assistant\",";
                    sentRole[0] = true;
                    sink.next("{\"id\":\"" + requestId
                            + "\",\"object\":\"chat.completion.chunk\",\"model\":\"" + escapeJson(chosen.get().model())
                            + "\",\"choices\":[{\"index\":0,\"delta\":{" + role
                            + "\"content\":\"" + escapeJson(chunk.text()) + "\"},\"finish_reason\":null}]}");
                })
                .concatWith(Flux.defer(() -> {
                    var endedAt = System.nanoTime();
                    var ttft = firstTokenAt[0] == 0L ? 0L : (firstTokenAt[0] - startedAt) / 1_000_000;
                    var total = (endedAt - startedAt) / 1_000_000;
                    var served = chosen.get();
                    var failed = plan.targets().subList(0, plan.targets().indexOf(served)).stream()
                            .map(ModelRouter.Target::toString).toList();
                    ledger.record(new LedgerRecorder.Entry(requestId, tenantId, request.model(), plan,
                            classification, served.toString(), failed, "bypass", true,
                            usage[0] == null ? 0 : usage[0], usage[1] == null ? 0 : usage[1], total, ttft));
                    return Flux.just(
                            "{\"id\":\"" + requestId + "\",\"object\":\"chat.completion.chunk\",\"model\":\""
                                    + escapeJson(chosen.get().model())
                                    + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}",
                            "{\"arbiter_metrics\":{\"ttft_ms\":" + ttft
                                    + ",\"total_ms\":" + total
                                    + ",\"provider\":\"" + escapeJson(chosen.get().provider())
                                    + "\",\"model\":\"" + escapeJson(chosen.get().model())
                                    + "\",\"prompt_tokens\":" + usage[0]
                                    + ",\"completion_tokens\":" + usage[1] + "}}",
                            "[DONE]");
                }))
                .onErrorResume(error -> {
                    LOGGER.warn("stream {} failed: {}", requestId, error.getMessage());
                    return Flux.just(
                            "{\"error\":{\"message\":\"upstream stream failed\",\"type\":\"upstream_error\"}}",
                            "[DONE]");
                })
                .map(data -> ServerSentEvent.builder(data).build());

        var headers = arbiterHeaders(requestId, chosen.get().model(), plan, classification, "bypass", semanticDecision);
        headers.set("x-arbiter-provider", chosen.get().provider());
        headers.setContentType(MediaType.TEXT_EVENT_STREAM);
        headers.set("x-arbiter-stream-metrics", "final-event");
        return new ResponseEntity<>(chunks, headers, HttpStatus.OK);
    }

        private HttpHeaders arbiterHeaders(
                String requestId, String model, ModelRouter.RoutePlan plan, ClassificationResult classification,
                String cacheResult, SemanticCachePolicy.Decision semanticDecision) {
        var headers = new HttpHeaders();
        headers.set("x-arbiter-request-id", requestId);
        headers.set("x-arbiter-model", model);
        headers.set("x-arbiter-tier", plan.tier());
        headers.set("x-arbiter-cache", cacheResult);
        headers.set("x-arbiter-semantic-cache",
            semanticDecision.eligible() ? "eligible" : "denied:" + semanticDecision.reason());
        headers.set("x-arbiter-complexity", Double.toString(classification.complexity()));
        headers.set("x-arbiter-task-class", classification.taskClass());
        headers.set("x-arbiter-classifier-version", classification.classifierVersion());
        headers.set("x-arbiter-escalated", Boolean.toString(plan.escalated()));
        // The classifier's own recommendation, even when the client chose a tier directly.
        headers.set("x-arbiter-route-up", Boolean.toString(classification.routeUp()));
        headers.set("x-arbiter-cost-usd", "unpriced");
        headers.set("x-arbiter-baseline-cost-usd", "unpriced");
        return headers;
    }

    private String escapeJson(String value) {
        var escaped = new StringBuilder(value.length() + 8);
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            switch (c) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (c < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
                }
            }
        }
        return escaped.toString();
    }

    private String lastUserPrompt(ChatCompletionRequest request) {
        return request.messages().stream()
                .filter(message -> "user".equals(message.role()))
                .reduce((first, second) -> second)
                .map(ChatCompletionRequest.Message::content)
                .orElse(request.messages().get(request.messages().size() - 1).content());
    }

    private void recordCacheHit(String requestId, String tenantId, ChatCompletionRequest request,
            ModelRouter.RoutePlan plan, ClassificationResult classification, ChatCompletionResponse cached,
            String cacheResult, long startedAt) {
        try {
            var usage = cached.usage();
            // Attribute the hit to the model that originally produced the cached answer.
            var origin = plan.targets().stream()
                    .filter(target -> target.model().equals(cached.model()))
                    .map(ModelRouter.Target::toString)
                    .findFirst()
                    .orElse("cache/" + cached.model());
            ledger.record(new LedgerRecorder.Entry(requestId, tenantId, request.model(), plan, classification,
                    origin, List.of(), cacheResult, false,
                    usage == null ? 0 : usage.prompt_tokens(), usage == null ? 0 : usage.completion_tokens(),
                    elapsedMs(startedAt), null));
        } catch (RuntimeException error) {
            // Ledger bookkeeping must never fail a request that was otherwise served.
            LOGGER.warn("could not record cache hit {}: {}", requestId, error.getMessage());
        }
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000;
    }

    private static String requestId(String supplied) {
        if (supplied == null || supplied.isBlank()) {
            return UUID.randomUUID().toString();
        }
        try {
            // The ledger keys on UUID; normalize so equivalent spellings are one request.
            return UUID.fromString(supplied.trim()).toString();
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "x-arbiter-request-id must be a UUID");
        }
    }

    private String tenantId(ChatCompletionRequest request) {
        var tenantId = request.arbiter().tenantId();
        return tenantId == null || tenantId.isBlank() ? "default" : tenantId;
    }

    private String cacheMode(ChatCompletionRequest request) {
        var cacheMode = request.arbiter().cache();
        return cacheMode == null || cacheMode.isBlank() ? "allow" : cacheMode;
    }

    private void validate(ChatCompletionRequest request) {
        if (request.model() == null || request.model().isBlank()
                || request.messages() == null || request.messages().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "model and messages are required");
        }
        for (var message : request.messages()) {
            if (message == null || message.role() == null || message.content() == null
                    || !List.of("system", "user", "assistant", "tool").contains(message.role())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid message");
            }
        }
        var cacheMode = request.arbiter().cache();
        if (cacheMode != null && !List.of("allow", "bypass", "refresh").contains(cacheMode)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid cache mode");
        }
    }

    public record ChatCompletionResponse(
            String object,
            String id,
            String model,
            List<Choice> choices,
            Usage usage) {
    }

    public record Choice(int index, Message message, String finish_reason) {
    }

    public record Message(String role, String content) {
    }

    public record Usage(
            int prompt_tokens,
            int completion_tokens,
            int total_tokens) {
    }
}
