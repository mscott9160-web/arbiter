package com.arbiter.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires Postgres-backed ledger persistence and usage reporting when
 * {@code arbiter.ledger.enabled=true} (the default). Flyway applies
 * {@code ledger/migrations} at startup, so the gateway fails fast if the database
 * is unreachable or the schema cannot be migrated.
 */
@Configuration
@ConditionalOnProperty(prefix = "arbiter.ledger", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LedgerConfiguration {
    @Bean
    LedgerEventStore ledgerEventStore(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        return new JdbcLedgerEventStore(jdbcTemplate, objectMapper);
    }

    @Bean(destroyMethod = "close")
    AsyncLedgerWriter asyncLedgerWriter(LedgerEventStore store, ArbiterProperties properties, MeterRegistry meters) {
        var ledger = properties.getLedger();
        var writer = new AsyncLedgerWriter(store, ledger.getBatchSize(), ledger.getFlushInterval(),
                ledger.getMaxAttempts(), ledger.getQueueCapacity());
        Gauge.builder("arbiter.ledger.pending", writer, AsyncLedgerWriter::pendingCount)
                .description("Ledger events waiting to be written").register(meters);
        FunctionCounter.builder("arbiter.ledger.dropped", writer, w -> w.droppedCount())
                .description("Ledger events dropped because the queue was full").register(meters);
        return writer;
    }

    @Bean
    UsageRepository usageRepository(JdbcTemplate jdbcTemplate) {
        return new JdbcUsageRepository(jdbcTemplate);
    }
}
