package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Aggregates the request ledger for one tenant over a time window. */
public interface UsageRepository {
    List<UsageRow> summarize(String tenantId, Instant from, Instant to, GroupBy groupBy);

    enum GroupBy {
        NONE, MODEL, TIER, PROVIDER, DAY;

        static GroupBy parse(String value) {
            try {
                return value == null || value.isBlank() ? NONE : valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("group_by must be one of none, model, tier, provider, day");
            }
        }
    }

    record UsageRow(
            String key,
            long requests,
            long cacheHits,
            long promptTokens,
            long completionTokens,
            BigDecimal costUsd,
            BigDecimal baselineUsd,
            BigDecimal savingsUsd,
            long unpricedRequests,
            long fallbacks) {
    }
}
