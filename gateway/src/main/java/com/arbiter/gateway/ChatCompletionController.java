package com.arbiter.gateway;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    private final ObjectMapper json;
    private final BudgetGuard budget;
    private final TenantLimiter limiter;

    public ChatCompletionController(
            ModelRouter router, RoutedCompletionService completions, LedgerRecorder ledger,
            ClassifierClient classifierClient,
            ExactCache exactCache, SemanticCachePolicy semanticCachePolicy, Optional<SemanticCache> semanticCache,
            ObjectMapper json, BudgetGuard budget, TenantLimiter limiter) {
        this.json = json;
        this.budget = budget;
        this.limiter = limiter;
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
            @RequestBody ObjectNode raw,
            @RequestHeader(value = "x-arbiter-request-id", required = false) String suppliedRequestId,
            ServerWebExchange exchange) {
        String authenticatedTenant = exchange.getAttribute(ApiKeyAuthFilter.TENANT_ATTRIBUTE);
        // Classifier, cache, and provider calls block; keep them off the Netty event loop.
        return Mono.<ResponseEntity<?>>fromCallable(
                        () -> handle(toRequest(raw), suppliedRequestId, authenticatedTenant))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** Typed view of the fields the gateway uses, plus every other field kept verbatim. */
    ChatCompletionRequest toRequest(ObjectNode raw) {
        ChatCompletionRequest typed;
        try {
            typed = json.treeToValue(raw, ChatCompletionRequest.class);
        } catch (JsonProcessingException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "invalid request: " + error.getOriginalMessage());
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid request: " + error.getMessage());
        }
        var extras = raw.deepCopy();
        extras.remove(ChatCompletionRequest.TYPED_FIELDS);
        return new ChatCompletionRequest(typed.model(), typed.messages(), typed.stream(), typed.arbiter(),
                typed.temperature(), typed.toolCalls(), typed.maxTokens(), extras);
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
        var retryAfter = limiter.retryAfterSeconds(tenantId);
        if (retryAfter > 0) {
            throw new RateLimitedException(tenantId, retryAfter);
        }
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
        // Past the caches a provider will be paid: enforce the spend cap and the budget.
        limiter.spendCapReached(tenantId).ifPresent(cap -> {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED,
                    "daily spend cap of $" + cap.toPlainString() + " reached for tenant " + tenantId);
        });
        plan = budget.apply(request, plan);
        if (request.stream()) {
            return streamResponse(request, requestId, tenantId, plan, classification, semanticDecision, startedAt);
        }

        var result = completions.complete(request, plan);
        var completion = result.completion();
        var response = new ChatCompletionResponse(
                "chat.completion",
                requestId,
                completion.model(),
                List.of(new Choice(0, new Message("assistant", completion.content(), completion.toolCalls()),
                        completion.finishReason())),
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
        var finishReason = new String[] {null};
        var chosen = new AtomicReference<ModelRouter.Target>(plan.targets().get(0));
        var chunks = completions.stream(request, plan, chosen)
                .<String>handle((chunk, sink) -> {
                    if (chunk.promptTokens() != null) {
                        usage[0] = chunk.promptTokens();
                    }
                    if (chunk.completionTokens() != null) {
                        usage[1] = chunk.completionTokens();
                    }
                    if (chunk.finishReason() != null) {
                        finishReason[0] = chunk.finishReason();
                    }
                    if (!chunk.hasDelta()) {
                        return;
                    }
                    if (firstTokenAt[0] == 0L) {
                        firstTokenAt[0] = System.nanoTime();
                    }
                    var delta = json.createObjectNode();
                    if (!sentRole[0]) {
                        delta.put("role", "assistant");
                        sentRole[0] = true;
                    }
                    if (chunk.hasText()) {
                        delta.put("content", chunk.text());
                    }
                    if (chunk.hasToolCalls()) {
                        delta.set("tool_calls", chunk.toolCalls());
                    }
                    sink.next(write(chunkEnvelope(requestId, chosen.get().model(), delta, null)));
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
                    var metrics = json.createObjectNode();
                    var body = metrics.putObject("arbiter_metrics");
                    body.put("ttft_ms", ttft);
                    body.put("total_ms", total);
                    body.put("provider", served.provider());
                    body.put("model", served.model());
                    body.set("prompt_tokens", usage[0] == null ? json.nullNode() : json.getNodeFactory().numberNode(usage[0]));
                    body.set("completion_tokens", usage[1] == null ? json.nullNode()
                            : json.getNodeFactory().numberNode(usage[1]));
                    return Flux.just(
                            write(chunkEnvelope(requestId, served.model(), json.createObjectNode(),
                                    finishReason[0] == null ? "stop" : finishReason[0])),
                            write(metrics),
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

    private ObjectNode chunkEnvelope(String requestId, String model, ObjectNode delta, String finishReason) {
        var chunk = json.createObjectNode();
        chunk.put("id", requestId);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("model", model);
        var choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        choice.set("delta", delta);
        if (finishReason == null) {
            choice.putNull("finish_reason");
        } else {
            choice.put("finish_reason", finishReason);
        }
        return chunk;
    }

    private String write(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot encode stream chunk", error);
        }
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
                .map(ChatCompletionRequest.Message::text)
                .orElse(request.messages().get(request.messages().size() - 1).text());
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
            if (message == null || message.role() == null
                    || !List.of("system", "developer", "user", "assistant", "tool").contains(message.role())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid message role");
            }
            var content = message.content();
            if (content != null && !content.isTextual() && !content.isArray()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "message content must be a string or an array of content parts");
            }
            if (content == null && !("assistant".equals(message.role()) && message.toolCalls() != null)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "message content is required unless an assistant message carries tool_calls");
            }
            if ("tool".equals(message.role()) && (message.toolCallId() == null || message.toolCallId().isBlank())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "tool messages need tool_call_id");
            }
        }
        var n = request.extras().get("n");
        if (n != null && !n.isNull() && n.asInt(1) != 1) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "n must be 1 (one choice per request)");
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

    public record Message(
            String role,
            String content,
            @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode tool_calls) {
        public Message(String role, String content) {
            this(role, content, null);
        }
    }

    public record Usage(
            int prompt_tokens,
            int completion_tokens,
            int total_tokens) {
    }
}
