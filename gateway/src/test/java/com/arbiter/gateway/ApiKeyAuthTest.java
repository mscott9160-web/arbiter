package com.arbiter.gateway;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "arbiter.auth.enabled=true",
        "arbiter.auth.api-keys=acme:acme-key-0123456789abcdefghij,globex:globex-key-0123456789abcdefgh"
})
class ApiKeyAuthTest {
    private static final String ACME = "acme-key-0123456789abcdefghij";
    private static final String GLOBEX = "globex-key-0123456789abcdefgh";
    private static final String BODY = """
            {"model":"auto","messages":[{"role":"user","content":"shared prompt"}],
             "x_arbiter":{"tenant_id":"acme"}}""";

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ExactCache exactCache;

    @MockBean
    private ClassifierClient classifierClient;

    @BeforeEach
    void setUp() {
        exactCache.invalidateTenant("acme");
        exactCache.invalidateTenant("globex");
        when(classifierClient.classify(anyString()))
                .thenReturn(new ClassificationResult(0.2, "general", "test", false, false));
    }

    @Test
    void rejectsMissingAndWrongKeys() {
        var missing = post(null);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(missing.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(missing.getBody()).contains("invalid_api_key");

        assertThat(post("not-a-real-key-0123456789abcdef").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void acceptsValidKeyAndLeavesHealthOpen() {
        assertThat(post(ACME).getStatusCode()).isEqualTo(HttpStatus.OK);
        var health = rest.getForEntity("http://localhost:" + port + "/health", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void tenantComesFromKeySoBodyCannotReadAnotherTenantsCache() {
        var acmeFirst = post(ACME);
        var acmeSecond = post(ACME);
        // globex claims tenant "acme" in the body; the key decides, so this must miss.
        var globex = post(GLOBEX);

        assertThat(acmeFirst.getHeaders().getFirst("x-arbiter-cache")).isEqualTo("miss");
        assertThat(acmeSecond.getHeaders().getFirst("x-arbiter-cache")).isEqualTo("hit-exact");
        assertThat(globex.getHeaders().getFirst("x-arbiter-cache")).isEqualTo("miss");
    }

    @Test
    void refusesToStartWithAuthEnabledAndNoKeys() {
        var properties = new ArbiterProperties();
        assertThatThrownBy(() -> new ApiKeyAuthFilter(properties)).hasMessageContaining("ARBITER_API_KEYS");

        properties.getAuth().setApiKeys("acme:short");
        assertThatThrownBy(() -> new ApiKeyAuthFilter(properties)).hasMessageContaining("shorter than");
    }

    private ResponseEntity<String> post(String key) {
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        if (key != null) {
            headers.setBearerAuth(key);
        }
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(BODY, headers), String.class);
    }
}
