package com.arbiter.gateway;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BudgetAndLimitsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ModelRouter.Target CHEAP = new ModelRouter.Target("p", "cheap");
    private static final ModelRouter.Target PRICEY = new ModelRouter.Target("p", "pricey");
    private static final ModelRouter.Target UNPRICED = new ModelRouter.Target("p", "mystery");
    private static final ModelRouter.RoutePlan PLAN =
            new ModelRouter.RoutePlan("large", List.of(PRICEY, UNPRICED, CHEAP), false);

    // cheap: $1 in / $2 out per 1M; pricey: $10 in / $40 out per 1M
    private final BudgetGuard guard = new BudgetGuard(new PricingCatalog(Map.of(
            "p/cheap", rate("p/cheap", "1", "2"),
            "p/pricey", rate("p/pricey", "10", "40"))), new ArbiterProperties(), JSON);

    @Test
    void noBudgetLeavesThePlanAlone() throws Exception {
        assertThat(guard.apply(request(null, null, "hi"), PLAN)).isSameAs(PLAN);
    }

    @Test
    void skipsTargetsThatCouldExceedTheBudgetAndUnpricedTargets() throws Exception {
        // ~1K prompt tokens and 1,000 output tokens: pricey worst case is about $0.05, cheap about $0.003.
        var plan = guard.apply(request(0.01, 1000, "x".repeat(2700)), PLAN);
        assertThat(plan.targets()).containsExactly(CHEAP);
        assertThat(plan.maxTokens()).isEmpty();
    }

    @Test
    void setsTheLargestOutputCapThatFitsWhenTheClientSetsNone() throws Exception {
        var plan = guard.apply(request(0.001, null, "short question"), PLAN);
        // pricey: (0.001 - prompt cost) / $0.00004 per token, about 24 tokens;
        // cheap: (0.001 - prompt cost) / $0.000002 per token, just under 500.
        assertThat(plan.targets()).containsExactly(PRICEY, CHEAP);
        assertThat(plan.maxTokens().get(PRICEY)).isBetween(1, 25);
        assertThat(plan.maxTokens().get(CHEAP)).isBetween(400, 500);
        // A generous budget is limited by the default cap instead.
        assertThat(guard.apply(request(10.0, null, "hi"), PLAN).maxTokens().get(CHEAP)).isEqualTo(4096);
        assertThat(plan.requestFor(PRICEY, request(0.001, null, "short question")).maxTokens())
                .isEqualTo(plan.maxTokens().get(PRICEY));
        // The cap really fits: worst case at the cap stays within budget.
        var prompt = guard.estimatePromptTokens(request(0.001, null, "short question"));
        var worst = new BigDecimal(prompt).multiply(new BigDecimal("0.00001"))
                .add(new BigDecimal(plan.maxTokens().get(PRICEY)).multiply(new BigDecimal("0.00004")));
        assertThat(worst).isLessThanOrEqualTo(new BigDecimal("0.001"));
    }

    @Test
    void returns402WhenNothingFits() {
        assertThatThrownBy(() -> guard.apply(request(0.0000001, null, "hello there"), PLAN))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
                    assertThat(error.getReason()).contains("p/mystery: no verified price");
                });
        assertThatThrownBy(() -> guard.apply(request(-1.0, null, "hi"), PLAN))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    @Test
    void estimateOverCountsEnglishAndUsesAnAllowanceForImagesInsteadOfTheirBytes() throws Exception {
        var english = "The quick brown fox jumps over the lazy dog. ".repeat(100); // ~1,000 real tokens
        assertThat(guard.estimatePromptTokens(request(1.0, null, english))).isGreaterThan(1_000);

        var hugeImage = "data:image/png;base64," + "A".repeat(3_000_000);
        var withImage = parse("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\","
                + "\"text\":\"what is this\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + hugeImage + "\"}}]}]}");
        assertThat(guard.estimatePromptTokens(withImage)).isBetween(2_000, 2_100);
    }

    @Test
    void rateLimitIsPerTenantAndRefillsOverTime() {
        var properties = new ArbiterProperties();
        properties.getLimits().setRequestsPerMinute(2);
        var vip = new ArbiterProperties.TenantLimits();
        vip.setRequestsPerMinute(0);
        properties.getLimits().getTenants().put("vip", vip);
        var clock = new MutableClock();
        var limiter = new TenantLimiter(properties, Optional.empty(), clock);

        assertThat(limiter.retryAfterSeconds("acme")).isZero();
        assertThat(limiter.retryAfterSeconds("acme")).isZero();
        assertThat(limiter.retryAfterSeconds("acme")).isEqualTo(30);
        assertThat(limiter.retryAfterSeconds("globex")).isZero();
        for (var i = 0; i < 10; i++) {
            assertThat(limiter.retryAfterSeconds("vip")).as("0 disables the limit for vip").isZero();
        }
        clock.advanceMillis(30_000);
        assertThat(limiter.retryAfterSeconds("acme")).isZero();
    }

    @Test
    void dailySpendCapReadsTheLedgerAndCachesBriefly() {
        var properties = new ArbiterProperties();
        properties.getLimits().setDailySpendUsd(new BigDecimal("1.00"));
        var spent = new BigDecimal[] {new BigDecimal("0.40")};
        var queries = new AtomicInteger();
        UsageRepository ledger = (tenant, from, to, groupBy) -> {
            queries.incrementAndGet();
            assertThat(from).isEqualTo(Instant.parse("2026-12-14T00:00:00Z"));
            return List.of(new UsageRepository.UsageRow("all", 1, 0, 0, 0, spent[0],
                    BigDecimal.ZERO, BigDecimal.ZERO, 0, 0));
        };
        var clock = new MutableClock();
        var limiter = new TenantLimiter(properties, Optional.of(ledger), clock);

        assertThat(limiter.spendCapReached("acme")).isEmpty();
        spent[0] = new BigDecimal("1.20");
        assertThat(limiter.spendCapReached("acme")).as("cached within the window").isEmpty();
        clock.advanceMillis(TenantLimiter.SPEND_CACHE_MILLIS + 1);
        assertThat(limiter.spendCapReached("acme")).contains(new BigDecimal("1.00"));
        assertThat(queries.get()).isEqualTo(2);
    }

    @Test
    void spendCapWithoutTheLedgerFailsAtStartup() {
        var properties = new ArbiterProperties();
        properties.getLimits().setDailySpendUsd(new BigDecimal("5"));
        assertThatThrownBy(() -> new TenantLimiter(properties, Optional.empty()))
                .hasMessageContaining("needs the ledger");
    }

    private static ChatCompletionRequest request(Double budget, Integer maxTokens, String prompt) throws Exception {
        var body = JSON.createObjectNode();
        body.put("model", "auto");
        body.putArray("messages").addObject().put("role", "user").put("content", prompt);
        if (maxTokens != null) {
            body.put("max_tokens", maxTokens);
        }
        if (budget != null) {
            body.putObject("x_arbiter").put("max_cost_usd", budget);
        }
        return parse(JSON.writeValueAsString(body));
    }

    private static ChatCompletionRequest parse(String body) throws Exception {
        var raw = (ObjectNode) JSON.readTree(body);
        var typed = JSON.treeToValue(raw, ChatCompletionRequest.class);
        var extras = raw.deepCopy();
        extras.remove(ChatCompletionRequest.TYPED_FIELDS);
        return new ChatCompletionRequest(typed.model(), typed.messages(), typed.stream(), typed.arbiter(),
                typed.temperature(), typed.toolCalls(), typed.maxTokens(), extras);
    }

    private static PricingRate rate(String target, String input, String output) {
        return new PricingRate(target, new BigDecimal(input), new BigDecimal(output), null, "test");
    }

    private static final class MutableClock extends Clock {
        private long millis = Instant.parse("2026-12-14T12:00:00Z").toEpochMilli();

        void advanceMillis(long delta) {
            millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
