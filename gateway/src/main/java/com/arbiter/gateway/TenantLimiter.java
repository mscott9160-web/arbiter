package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Per-tenant request-rate and daily-spend guardrails.
 *
 * <p>Rate limits use an in-memory token bucket per tenant, so with several gateway
 * replicas each enforces its own share. The daily spend cap reads today's (UTC) priced
 * cost from the ledger, cached briefly per tenant, so it can overshoot by the requests
 * in flight during the cache window and the ledger flush interval.
 */
@Component
public class TenantLimiter {
    static final long SPEND_CACHE_MILLIS = 15_000; // default arbiter.limits.spend-check-interval

    private final ArbiterProperties.Limits limits;
    private final Optional<UsageRepository> usage;
    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, CachedSpend> spend = new ConcurrentHashMap<>();

    @Autowired
    public TenantLimiter(ArbiterProperties properties, Optional<UsageRepository> usage) {
        this(properties, usage, Clock.systemUTC());
    }

    TenantLimiter(ArbiterProperties properties, Optional<UsageRepository> usage, Clock clock) {
        this.limits = properties.getLimits();
        this.usage = usage;
        this.clock = clock;
        var anySpendCap = limits.getDailySpendUsd().signum() > 0 || limits.getTenants().values().stream()
                .anyMatch(tenant -> tenant.getDailySpendUsd() != null && tenant.getDailySpendUsd().signum() > 0);
        if (anySpendCap && usage.isEmpty()) {
            throw new IllegalStateException("arbiter.limits daily-spend-usd needs the ledger "
                    + "(ARBITER_LEDGER_ENABLED=true with Postgres)");
        }
    }

    /** Seconds to wait before retrying, or 0 when the request may proceed. */
    public long retryAfterSeconds(String tenant) {
        var perMinute = limits.requestsPerMinuteFor(tenant);
        if (perMinute <= 0) {
            return 0;
        }
        var bucket = buckets.computeIfAbsent(tenant, key -> new Bucket(perMinute, clock.millis()));
        return bucket.take(perMinute, clock.millis());
    }

    /** The tenant's spend cap when today's priced spend has reached it, otherwise empty. */
    public Optional<BigDecimal> spendCapReached(String tenant) {
        var cap = limits.dailySpendUsdFor(tenant);
        if (cap == null || cap.signum() <= 0 || usage.isEmpty()) {
            return Optional.empty();
        }
        var now = clock.millis();
        var cached = spend.get(tenant);
        if (cached == null || now - cached.readAt() > limits.getSpendCheckInterval().toMillis()) {
            var dayStart = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC)
                    .atStartOfDay(ZoneOffset.UTC).toInstant();
            var rows = usage.get().summarize(tenant, dayStart, Instant.ofEpochMilli(now + 1),
                    UsageRepository.GroupBy.NONE);
            var total = rows.stream().map(UsageRepository.UsageRow::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
            cached = new CachedSpend(total, now);
            spend.put(tenant, cached);
        }
        return cached.total().compareTo(cap) >= 0 ? Optional.of(cap) : Optional.empty();
    }

    private record CachedSpend(BigDecimal total, long readAt) {
    }

    private static final class Bucket {
        private double tokens;
        private long updated;

        Bucket(int capacity, long now) {
            this.tokens = capacity;
            this.updated = now;
        }

        synchronized long take(int perMinute, long now) {
            var refillPerMilli = perMinute / 60_000.0;
            tokens = Math.min(perMinute, tokens + (now - updated) * refillPerMilli);
            updated = now;
            if (tokens >= 1) {
                tokens -= 1;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((1 - tokens) / refillPerMilli / 1000.0));
        }
    }
}
