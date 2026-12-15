package com.arbiter.gateway;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * End-to-end ledger test against a real Postgres (with pgvector), using Flyway to
 * build the schema. Runs when ARBITER_TEST_POSTGRES_URL is set, e.g.
 * jdbc:postgresql://127.0.0.1:15432/arbiter (user/password via
 * ARBITER_TEST_POSTGRES_USER / ARBITER_TEST_POSTGRES_PASSWORD).
 */
@EnabledIfEnvironmentVariable(named = "ARBITER_TEST_POSTGRES_URL", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "arbiter.ledger.enabled=true",
        "arbiter.ledger.flush-interval=1h",
        "arbiter.auth.enabled=true",
        "arbiter.auth.api-keys=acme:acme-key-0123456789abcdefghij,globex:globex-key-0123456789abcdefgh,"
                + "capped:capped-key-0123456789abcdefgh",
        "arbiter.limits.tenants.capped.daily-spend-usd=0.000001",
        "arbiter.limits.spend-check-interval=0s"
})
class LedgerPostgresTest {
    private static final String ACME = "acme-key-0123456789abcdefghij";
    private static final String GLOBEX = "globex-key-0123456789abcdefgh";
    private static final String CAPPED = "capped-key-0123456789abcdefgh";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws IOException {
        registry.add("spring.datasource.url", () -> System.getenv("ARBITER_TEST_POSTGRES_URL"));
        registry.add("spring.datasource.username", () -> env("ARBITER_TEST_POSTGRES_USER", "arbiter"));
        registry.add("spring.datasource.password", () -> env("ARBITER_TEST_POSTGRES_PASSWORD", "arbiter_dev_only"));
        var pricing = Files.createTempFile("arbiter-pricing", ".yml");
        Files.writeString(pricing, """
                version: "it-fixture"
                rates:
                  - target: fake/fake-small
                    status: verified
                    input_per_million_usd: "1.00"
                    output_per_million_usd: "2.00"
                    source_url: https://example.invalid/test-fixture
                    retrieved: 2026-12-14
                  - target: fake/fake-large
                    status: verified
                    input_per_million_usd: "10.00"
                    output_per_million_usd: "30.00"
                    source_url: https://example.invalid/test-fixture
                    retrieved: 2026-12-14
                """);
        pricing.toFile().deleteOnExit();
        registry.add("arbiter.pricing.file", pricing::toString);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AsyncLedgerWriter writer;

    @Autowired
    private ExactCache exactCache;

    @MockBean
    private ClassifierClient classifierClient;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM request_events WHERE tenant_id IN ('acme', 'globex', 'capped')");
        exactCache.invalidateTenant("acme");
        exactCache.invalidateTenant("globex");
        exactCache.invalidateTenant("capped");
        when(classifierClient.classify(anyString()))
                .thenReturn(new ClassificationResult(0.1, "general", "it", false, false));
    }

    @Test
    void flywayAppliedTheLedgerSchema() {
        var applied = jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class);
        assertThat(applied).contains("1", "2");
    }

    @Test
    void recordsRequestsAndReportsCostSavingsPerTenant() throws Exception {
        var first = UUID.randomUUID().toString();
        assertThat(chat(ACME, "hello there", first).getStatusCode()).isEqualTo(HttpStatus.OK);
        // Same prompt again: an exact-cache hit, which costs nothing.
        assertThat(chat(ACME, "hello there", UUID.randomUUID().toString()).getHeaders()
                .getFirst("x-arbiter-cache")).isEqualTo("hit-exact");
        // Replaying a request id must not double count.
        chat(ACME, "a different prompt", first);
        chat(GLOBEX, "globex only", UUID.randomUUID().toString());
        writer.flushNow();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM request_events WHERE tenant_id = 'acme'", Integer.class)).isEqualTo(2);

        var report = usage(ACME, "tier");
        var totals = report.path("totals");
        assertThat(report.path("tenant_id").asText()).isEqualTo("acme");
        assertThat(totals.path("requests").asLong()).isEqualTo(2);
        assertThat(totals.path("cache_hits").asLong()).isEqualTo(1);
        assertThat(totals.path("unpriced_requests").asLong()).isZero();
        assertThat(new java.math.BigDecimal(totals.path("savings_usd").asText())).isPositive();
        assertThat(totals.path("savings_pct").decimalValue()).isGreaterThan(java.math.BigDecimal.valueOf(80));
        assertThat(report.path("groups")).hasSize(1);
        assertThat(report.path("groups").path(0).path("key").asText()).isEqualTo("small");

        assertThat(usage(GLOBEX, "none").path("totals").path("requests").asLong()).isEqualTo(1);
    }

    @Test
    void dailySpendCapStopsATenantOnceTheLedgerShowsItWasReached() {
        assertThat(chat(CAPPED, "first paid request", UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        writer.flushNow();
        var blocked = chat(CAPPED, "second paid request", UUID.randomUUID().toString());
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(blocked.getBody()).contains("daily spend cap");
        // A cache hit costs nothing, so it is still served.
        assertThat(chat(CAPPED, "first paid request", UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        // Other tenants are unaffected.
        assertThat(chat(ACME, "acme is fine", UUID.randomUUID().toString()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void rejectsNonUuidRequestIds() {
        assertThat(chat(ACME, "hi", "not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private ResponseEntity<String> chat(String key, String prompt, String requestId) {
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        headers.set("x-arbiter-request-id", requestId);
        headers.setBearerAuth(key);
        var body = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"" + prompt + "\"}]}";
        return rest.exchange(url("/v1/chat/completions"), HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode usage(String key, String groupBy) throws Exception {
        var headers = new HttpHeaders();
        headers.setBearerAuth(key);
        var response = rest.exchange(url("/v1/usage?group_by=" + groupBy), HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return json.readTree(response.getBody());
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private static String env(String name, String fallback) {
        var value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
