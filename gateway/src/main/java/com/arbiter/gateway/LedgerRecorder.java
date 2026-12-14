package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    @Autowired
    public LedgerRecorder(Optional<AsyncLedgerWriter> writer, PricingCatalog pricing, ModelRouter router) {
        this(writer, pricing, router, Clock.systemUTC());
    }

    LedgerRecorder(Optional<AsyncLedgerWriter> writer, PricingCatalog pricing, ModelRouter router, Clock clock) {
        this.writer = writer;
        this.pricing = pricing;
        this.router = router;
        this.clock = clock;
    }

    public void record(Entry entry) {
        if (writer.isEmpty()) {
            return;
        }
        try {
            writer.get().submit(new LedgerEvent(entry.requestId(), payload(entry)));
        } catch (RuntimeException error) {
            LOGGER.warn("Could not record ledger event {}: {}", entry.requestId(), error.getMessage());
        }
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
