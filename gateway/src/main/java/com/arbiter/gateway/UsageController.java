package com.arbiter.gateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * {@code GET /v1/usage}: cost and savings for the caller's tenant.
 *
 * <p>Query parameters: {@code from} and {@code to} (ISO-8601 instant or YYYY-MM-DD,
 * UTC; default the last 30 days, {@code to} exclusive), and {@code group_by}
 * ({@code none}, {@code model}, {@code tier}, {@code provider}, {@code day}). With auth
 * on, the tenant always comes from the API key; with auth off (local development only)
 * {@code tenant_id} may be passed.
 */
@RestController
public class UsageController {
    static final Duration DEFAULT_WINDOW = Duration.ofDays(30);
    static final Duration MAX_WINDOW = Duration.ofDays(366);

    private final Optional<UsageRepository> repository;

    public UsageController(Optional<UsageRepository> repository) {
        this.repository = repository;
    }

    @GetMapping("/v1/usage")
    public Mono<Map<String, Object>> usage(
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "group_by", required = false) String groupBy,
            @RequestParam(value = "tenant_id", required = false) String tenantParam,
            ServerWebExchange exchange) {
        String authenticated = exchange.getAttribute(ApiKeyAuthFilter.TENANT_ATTRIBUTE);
        var tenant = authenticated != null ? authenticated
                : tenantParam == null || tenantParam.isBlank() ? "default" : tenantParam;
        return Mono.fromCallable(() -> report(tenant, from, to, groupBy))
                .subscribeOn(Schedulers.boundedElastic());
    }

    Map<String, Object> report(String tenant, String fromText, String toText, String groupByText) {
        var repo = repository.orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "usage reporting needs the ledger (arbiter.ledger.enabled=true and a database)"));
        UsageRepository.GroupBy groupBy;
        try {
            groupBy = UsageRepository.GroupBy.parse(groupByText);
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, error.getMessage());
        }
        var to = toText == null ? Instant.now() : parse(toText, "to");
        var from = fromText == null ? to.minus(DEFAULT_WINDOW) : parse(fromText, "from");
        if (!from.isBefore(to)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "from must be before to");
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "window must be at most 366 days");
        }

        var rows = repo.summarize(tenant, from, to, groupBy);
        var body = new LinkedHashMap<String, Object>();
        body.put("object", "usage.report");
        body.put("tenant_id", tenant);
        body.put("from", from.toString());
        body.put("to", to.toString());
        body.put("group_by", groupBy.name().toLowerCase());
        body.put("totals", toJson(total(rows)));
        body.put("groups", groupBy == UsageRepository.GroupBy.NONE ? List.of()
                : rows.stream().map(UsageController::toJson).toList());
        body.put("notes", List.of(
                "cost_usd covers priced requests only; unpriced_requests have no verified rate",
                "baseline_usd estimates the same tokens on the large tier's primary model; "
                        + "savings compare only requests where both are priced"));
        return body;
    }

    private static Instant parse(String value, String field) {
        try {
            return value.length() == 10
                    ? LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant()
                    : Instant.parse(value);
        } catch (DateTimeParseException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    field + " must be an ISO-8601 instant or YYYY-MM-DD");
        }
    }

    private static UsageRepository.UsageRow total(List<UsageRepository.UsageRow> rows) {
        long requests = 0, hits = 0, prompt = 0, completion = 0, unpriced = 0, fallbacks = 0;
        var cost = BigDecimal.ZERO;
        var baseline = BigDecimal.ZERO;
        var savings = BigDecimal.ZERO;
        for (var row : rows) {
            requests += row.requests();
            hits += row.cacheHits();
            prompt += row.promptTokens();
            completion += row.completionTokens();
            unpriced += row.unpricedRequests();
            fallbacks += row.fallbacks();
            cost = cost.add(row.costUsd());
            baseline = baseline.add(row.baselineUsd());
            savings = savings.add(row.savingsUsd());
        }
        return new UsageRepository.UsageRow("total", requests, hits, prompt, completion,
                cost, baseline, savings, unpriced, fallbacks);
    }

    private static Map<String, Object> toJson(UsageRepository.UsageRow row) {
        var json = new LinkedHashMap<String, Object>();
        json.put("key", row.key());
        json.put("requests", row.requests());
        json.put("cache_hits", row.cacheHits());
        json.put("fallbacks", row.fallbacks());
        json.put("prompt_tokens", row.promptTokens());
        json.put("completion_tokens", row.completionTokens());
        json.put("cost_usd", money(row.costUsd()));
        json.put("baseline_usd", money(row.baselineUsd()));
        json.put("savings_usd", money(row.savingsUsd()));
        json.put("savings_pct", row.baselineUsd().signum() == 0 ? null
                : row.savingsUsd().multiply(BigDecimal.valueOf(100))
                        .divide(row.baselineUsd(), 2, RoundingMode.HALF_UP));
        json.put("unpriced_requests", row.unpricedRequests());
        return json;
    }

    private static String money(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP).toPlainString();
    }
}
