package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Builds one ledger event per served request and hands it to the async writer.
 *
 * <p>Cost fields:
 * <ul>
 *   <li>{@code usd}: what this request cost at the served model's verified rate
 *       (0 for cache hits), or null when that rate is unknown.</li>
 *   <li>{@code baseline_usd}: an estimate of the same token usage on the large tier's
 *       primary model, i.e. "what sending everything to the premium model would cost".</li>
 *   <li>{@code savings_usd}: baseline minus actual, only when both are priced.</li>
 * </ul>
 * Recording never throws into the request path.
 */
@Component
public class LedgerRecorder {
    private static final Logger LOGGER = LoggerFactory.getLogger(LedgerRecorder.class);

    private final Optional<AsyncLedgerWriter> writer;
    private final PricingCatalog pricing;
    private final ModelRouter router;
    private final Clock clock;
    private final MeterRegistry meters;

    @Autowired
    public LedgerRecorder(Optional<AsyncLedgerWriter> writer, PricingCatalog pricing, ModelRouter router,
            MeterRegistry meters) {
        this(writer, pricing, router, Clock.systemUTC(), meters);
    }

    LedgerRecorder(Optional<AsyncLedgerWriter> writer, PricingCatalog pricing, ModelRouter router, Clock clock,
            MeterRegistry meters) {
        this.writer = writer;
        this.pricing = pricing;
        this.router = router;
        this.clock = clock;
        this.meters = meters;
    }

    public void record(Entry entry) {
        try {
            var payload = payload(entry);
            recordMetrics(entry, payload);
            writer.ifPresent(target -> target.submit(new LedgerEvent(entry.requestId(), payload)));
        } catch (RuntimeException error) {
            LOGGER.warn("Could not record ledger event {}: {}", entry.requestId(), error.getMessage());
        }
    }

    /**
     * Prometheus metrics. Tags are bounded by configuration (tiers, provider names,
     * configured targets); tenant ids are deliberately not used as tags.
     */
    @SuppressWarnings("unchecked")
    private void recordMetrics(Entry entry, Map<String, Object> payload) {
        var provider = entry.target().contains("/") ? entry.target().substring(0, entry.target().indexOf('/'))
                : entry.target();
        var tier = entry.plan().tier();
        Counter.builder("arbiter.requests")
                .description("Served chat completion requests")
                .tag("tier", tier).tag("provider", provider).tag("target", entry.target())
                .tag("cache", entry.cacheResult()).tag("stream", Boolean.toString(entry.stream()))
                .register(meters).increment();
        if (!entry.failedTargets().isEmpty()) {
            Counter.builder("arbiter.fallbacks").description("Requests served after a fallback")
                    .tag("tier", tier).register(meters).increment();
        }
        Timer.builder("arbiter.request.duration").description("Gateway time per served request")
                .tag("tier", tier).tag("stream", Boolean.toString(entry.stream()))
                .register(meters).record(java.time.Duration.ofMillis(entry.totalMs()));
        var cost = (Map<String, Object>) payload.get("cost");
        if (!"priced".equals(cost.get("status"))) {
            Counter.builder("arbiter.unpriced.requests").description("Requests with no verified rate")
                    .tag("target", entry.target()).register(meters).increment();
            return;
        }
        add("arbiter.cost.usd", "Actual cost of served requests", tier, (String) cost.get("usd"));
        if (cost.get("savings_usd") != null) {
            add("arbiter.baseline.usd", "Premium-baseline cost estimate", tier, (String) cost.get("baseline_usd"));
            add("arbiter.savings.usd", "Estimated savings versus the premium baseline", tier,
                    (String) cost.get("savings_usd"));
        }
    }

    private void add(String name, String description, String tier, String amount) {
        Counter.builder(name).description(description).baseUnit("usd").tag("tier", tier)
                .register(meters).increment(new BigDecimal(amount).doubleValue());
    }

    Map<String, Object> payload(Entry entry) {
        var usage = new TokenUsage(entry.promptTokens(), entry.completionTokens(), 0);
        var cacheHit = entry.cacheResult().startsWith("hit");

        var actual = cacheHit ? Optional.of(BigDecimal.ZERO) : price(entry.target(), usage);
        var baselineTarget = router.baselineTarget().toString();
        var baseline = price(baselineTarget, usage);
        BigDecimal savings = actual.isPresent() && baseline.isPresent()
                ? baseline.get().subtract(actual.get())
                : null;

        var route = new LinkedHashMap<String, Object>();
        route.put("requested_model", entry.requestedModel());
        route.put("tier", entry.plan().tier());
        route.put("target", entry.target());
        route.put("escalated", entry.plan().escalated());
        route.put("fallback_from", entry.failedTargets());
        route.put("task_class", entry.classification().taskClass());
        route.put("complexity", entry.classification().complexity());
        route.put("classifier_version", entry.classification().classifierVersion());

        var cost = new LinkedHashMap<String, Object>();
        cost.put("status", actual.isPresent() ? "priced" : "unpriced");
        cost.put("usd", actual.map(BigDecimal::toPlainString).orElse(null));
        cost.put("baseline_target", baselineTarget);
        cost.put("baseline_usd", baseline.map(BigDecimal::toPlainString).orElse(null));
        cost.put("savings_usd", savings == null ? null : savings.toPlainString());
        cost.put("pricing_version", pricing.rate(entry.target()).map(PricingRate::pricingVersion).orElse(null));

        var timing = new LinkedHashMap<String, Object>();
        timing.put("total_ms", entry.totalMs());
        timing.put("ttft_ms", entry.ttftMs());

        var payload = new LinkedHashMap<String, Object>();
        payload.put("request_id", entry.requestId());
        payload.put("ts", Instant.now(clock).toString());
        payload.put("tenant_id", entry.tenantId());
        payload.put("route", route);
        payload.put("cache", Map.of("result", entry.cacheResult(), "stream", entry.stream()));
        payload.put("tokens", Map.of(
                "prompt", entry.promptTokens(),
                "completion", entry.completionTokens(),
                "cached_prompt", 0));
        payload.put("timing", timing);
        payload.put("gpu", null);
        payload.put("cost", cost);
        payload.put("quality", Map.of("status", "unscored"));
        return payload;
    }

    private Optional<BigDecimal> price(String target, TokenUsage usage) {
        if (pricing.rate(target).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(pricing.calculator().calculate(target, usage).totalUsd().stripTrailingZeros());
    }

    public record Entry(
            String requestId,
            String tenantId,
            String requestedModel,
            ModelRouter.RoutePlan plan,
            ClassificationResult classification,
            String target,
            List<String> failedTargets,
            String cacheResult,
            boolean stream,
            int promptTokens,
            int completionTokens,
            long totalMs,
            Long ttftMs) {
    }
}
