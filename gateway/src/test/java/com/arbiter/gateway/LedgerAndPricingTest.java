package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerAndPricingTest {
    private static final ClassificationResult SIMPLE =
            new ClassificationResult(0.1, "general", "heuristic-v1", false, false);

    @Test
    void loadsOnlyVerifiedRatesWithSourcesAndExactDecimals() {
        var parsed = PricingCatalog.parse(yaml("""
                version: "2026-12-14"
                rates:
                  - target: openai/cheap
                    status: verified
                    input_per_million_usd: "0.15"
                    output_per_million_usd: "0.60"
                    source_url: https://example.com/pricing
                    retrieved: 2026-12-14
                  - target: openai/draft
                    status: unverified
                    input_per_million_usd: "9.99"
                    output_per_million_usd: "9.99"
                """));

        assertThat(parsed.rates()).containsOnlyKeys("openai/cheap");
        var rate = parsed.rates().get("openai/cheap");
        assertThat(rate.inputPerMillionTokens()).isEqualByComparingTo("0.15");
        assertThat(rate.pricingVersion()).isEqualTo("2026-12-14");
    }

    @Test
    void readsUnquotedYamlDatesWithoutTimeZoneShift() {
        var original = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"));
            Object parsed = ((Map<?, ?>) yaml("retrieved: 2026-12-14")).get("retrieved");
            assertThat(PricingCatalog.retrievedDate(parsed, "t")).isEqualTo(java.time.LocalDate.of(2026, 12, 14));
        } finally {
            java.util.TimeZone.setDefault(original);
        }
    }

    @Test
    void longPromptsUseTheLongContextRateForTheWholeRequest() {
        var parsed = PricingCatalog.parse(yaml("""
                version: "v1"
                rates:
                  - target: anthropic/claude-haiku-5-5
                    status: verified
                    input_per_million_usd: "0.10"
                    output_per_million_usd: "0.50"
                    long_context:
                      above_prompt_tokens: 100000
                      input_per_million_usd: "0.50"
                      output_per_million_usd: "2.50"
                    source_url: https://claude.com/pricing
                    retrieved: 2026-12-14
                """));
        var calculator = new CostCalculator(parsed.rates());

        // At the threshold: short rate. 100K * $0.10 + 1M * $0.50 = $0.51
        assertThat(calculator.calculate("anthropic/claude-haiku-5-5", new TokenUsage(100_000, 1_000_000, 0))
                .totalUsd()).isEqualByComparingTo("0.51");
        // One token over: long rate for everything. 100,001 * $0.50/M + 1M * $2.50 = $2.5500005
        assertThat(calculator.calculate("anthropic/claude-haiku-5-5", new TokenUsage(100_001, 1_000_000, 0))
                .totalUsd()).isEqualByComparingTo("2.5500005");
    }

    @Test
    void shippedPricingFileLoadsAndEveryRateIsVerifiedWithOfficialSources() throws Exception {
        var file = java.nio.file.Path.of("..", "config", "pricing", "pricing.yml");
        var parsed = PricingCatalog.parse(new Yaml().load(java.nio.file.Files.readString(file)));
        @SuppressWarnings("unchecked")
        var entries = (List<Map<String, Object>>) ((Map<String, Object>) new Yaml()
                .load(java.nio.file.Files.readString(file))).get("rates");

        assertThat(parsed.rates()).hasSize(entries.size());
        for (var entry : entries) {
            assertThat(entry.get("status")).isEqualTo("verified");
            assertThat((String) entry.get("source_url")).isIn(
                    "https://claude.com/pricing", "https://developers.openai.com/api/docs/pricing");
        }
        assertThat(parsed.rates()).containsKeys("anthropic/claude-opus-5-5", "openai/gpt-5.5");
        assertThat(parsed.rates().get("openai/gpt-5.5").longContext().abovePromptTokens()).isEqualTo(272_000);
    }

    @Test
    void rejectsUnsafePricingEntries() {
        assertThatThrownBy(() -> PricingCatalog.parse(yaml(verified("input_per_million_usd: 0.15", "https://x.io"))))
                .hasMessageContaining("quoted string");
        assertThatThrownBy(() -> PricingCatalog.parse(yaml(verified("input_per_million_usd: \"0.15\"", "http://x.io"))))
                .hasMessageContaining("https source_url");
        assertThatThrownBy(() -> PricingCatalog.parse(yaml("""
                version: "v1"
                rates:
                  - target: openai/m
                    status: verified
                    input_per_million_usd: "1"
                    output_per_million_usd: "1"
                    source_url: https://x.io
                    retrieved: last week
                """))).hasMessageContaining("retrieved");
    }

    @Test
    void recordsCostBaselineAndSavingsForARoutedRequest() {
        var recorder = recorder(Map.of(
                "fake/fake-small", rate("fake/fake-small", "1.00", "2.00"),
                "fake/fake-large", rate("fake/fake-large", "10.00", "30.00")));

        var payload = recorder.payload(entry("fake/fake-small", "miss", 1_000_000, 500_000));

        @SuppressWarnings("unchecked")
        var cost = (Map<String, Object>) payload.get("cost");
        // 1M prompt * $1 + 0.5M completion * $2 = $2; baseline: $10 + $15 = $25.
        assertThat(new BigDecimal((String) cost.get("usd"))).isEqualByComparingTo("2");
        assertThat(new BigDecimal((String) cost.get("baseline_usd"))).isEqualByComparingTo("25");
        assertThat(new BigDecimal((String) cost.get("savings_usd"))).isEqualByComparingTo("23");
        assertThat(cost.get("status")).isEqualTo("priced");
        assertThat(cost.get("baseline_target")).isEqualTo("fake/fake-large");
        assertThat(payload).containsKey("gpu").containsEntry("gpu", null);
        assertThat(payload).containsOnlyKeys("request_id", "ts", "tenant_id", "route", "cache", "tokens",
                "timing", "gpu", "cost", "quality");
        assertThat(payload.get("ts")).isEqualTo("2026-12-14T12:00:00Z");
    }

    @Test
    void cacheHitsCostNothingAndUnknownRatesAreUnpriced() {
        var recorder = recorder(Map.of("fake/fake-large", rate("fake/fake-large", "10.00", "30.00")));

        @SuppressWarnings("unchecked")
        var hit = (Map<String, Object>) recorder.payload(entry("fake/fake-small", "hit-exact", 1_000_000, 0)).get("cost");
        assertThat(hit.get("status")).isEqualTo("priced");
        assertThat(new BigDecimal((String) hit.get("usd"))).isEqualByComparingTo("0");
        assertThat(new BigDecimal((String) hit.get("savings_usd"))).isEqualByComparingTo("10");

        @SuppressWarnings("unchecked")
        var miss = (Map<String, Object>) recorder.payload(entry("fake/fake-small", "miss", 10, 10)).get("cost");
        assertThat(miss.get("status")).isEqualTo("unpriced");
        assertThat(miss.get("usd")).isNull();
        assertThat(miss.get("savings_usd")).isNull();
    }

    @Test
    void ledgerEventPayloadRoundTripsThroughJson() throws Exception {
        var recorder = recorder(Map.of());
        var event = new LedgerEvent("3f2b8f7e-1c3a-4a8e-9b1d-2f6c8e4a1b00",
                recorder.payload(entry("fake/fake-small", "miss", 3, 4)));
        var json = new ObjectMapper().writeValueAsString(event.payload());
        assertThat(json).contains("\"gpu\":null").contains("\"status\":\"unpriced\"");
    }

    @Test
    void boundedWriterDropsInsteadOfGrowingWithoutLimit() {
        LedgerEventStore failing = events -> {
            throw new IllegalStateException("db down");
        };
        try (var writer = new AsyncLedgerWriter(failing, 100, java.time.Duration.ofHours(1), 1, 2)) {
            assertThat(writer.submit(new LedgerEvent("a", Map.of()))).isTrue();
            assertThat(writer.submit(new LedgerEvent("b", Map.of()))).isTrue();
            assertThat(writer.submit(new LedgerEvent("c", Map.of()))).isFalse();
            assertThat(writer.droppedCount()).isEqualTo(1);
            assertThat(writer.pendingCount()).isEqualTo(2);
        }
    }

    private static LedgerRecorder recorder(Map<String, PricingRate> rates) {
        var properties = new ArbiterProperties();
        var router = new ModelRouter(properties, new ProviderRegistry(properties, new ObjectMapper()));
        return new LedgerRecorder(Optional.empty(), new PricingCatalog(rates), router,
                Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private static LedgerRecorder.Entry entry(String target, String cacheResult, int prompt, int completion) {
        var plan = new ModelRouter.RoutePlan("small", List.of(new ModelRouter.Target("fake", "fake-small")), false);
        return new LedgerRecorder.Entry("3f2b8f7e-1c3a-4a8e-9b1d-2f6c8e4a1b00", "acme", "auto", plan, SIMPLE,
                target, List.of(), cacheResult, false, prompt, completion, 12, null);
    }

    private static PricingRate rate(String target, String input, String output) {
        return new PricingRate(target, new BigDecimal(input), new BigDecimal(output), null, "test");
    }

    private static String verified(String inputLine, String source) {
        return """
                version: "v1"
                rates:
                  - target: openai/m
                    status: verified
                    %s
                    output_per_million_usd: "1"
                    source_url: %s
                    retrieved: 2026-12-14
                """.formatted(inputLine, source);
    }

    private static Object yaml(String text) {
        return new Yaml().load(text);
    }
}
