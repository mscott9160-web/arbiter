package com.arbiter.gateway;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Postgres aggregation over {@code request_events}. The grouping expression comes from
 * a fixed allowlist, never from user input, and every value is a bind parameter.
 */
public final class JdbcUsageRepository implements UsageRepository {
    private static final Map<GroupBy, String> KEYS = Map.of(
            GroupBy.NONE, "'all'",
            GroupBy.MODEL, "event->'route'->>'target'",
            GroupBy.TIER, "event->'route'->>'tier'",
            GroupBy.PROVIDER, "split_part(event->'route'->>'target', '/', 1)",
            GroupBy.DAY, "to_char(ts AT TIME ZONE 'UTC', 'YYYY-MM-DD')");

    private static final String SQL = """
            SELECT %s AS usage_key,
                   count(*) AS requests,
                   count(*) FILTER (WHERE event->'cache'->>'result' LIKE 'hit%%') AS cache_hits,
                   coalesce(sum((event->'tokens'->>'prompt')::bigint), 0) AS prompt_tokens,
                   coalesce(sum((event->'tokens'->>'completion')::bigint), 0) AS completion_tokens,
                   coalesce(sum((event->'cost'->>'usd')::numeric), 0) AS cost_usd,
                   coalesce(sum((event->'cost'->>'baseline_usd')::numeric)
                            FILTER (WHERE event->'cost'->>'savings_usd' IS NOT NULL), 0) AS baseline_usd,
                   coalesce(sum((event->'cost'->>'savings_usd')::numeric), 0) AS savings_usd,
                   count(*) FILTER (WHERE event->'cost'->>'status' IS DISTINCT FROM 'priced') AS unpriced,
                   count(*) FILTER (WHERE jsonb_array_length(coalesce(event->'route'->'fallback_from', '[]'::jsonb)) > 0)
                       AS fallbacks
            FROM request_events
            WHERE tenant_id = ? AND ts >= ? AND ts < ?
            GROUP BY usage_key
            ORDER BY usage_key
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcUsageRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<UsageRow> summarize(String tenantId, Instant from, Instant to, GroupBy groupBy) {
        return jdbcTemplate.query(SQL.formatted(KEYS.get(groupBy)),
                (row, index) -> new UsageRow(
                        row.getString("usage_key"),
                        row.getLong("requests"),
                        row.getLong("cache_hits"),
                        row.getLong("prompt_tokens"),
                        row.getLong("completion_tokens"),
                        row.getBigDecimal("cost_usd"),
                        row.getBigDecimal("baseline_usd"),
                        row.getBigDecimal("savings_usd"),
                        row.getLong("unpriced"),
                        row.getLong("fallbacks")),
                tenantId, Timestamp.from(from), Timestamp.from(to));
    }
}
