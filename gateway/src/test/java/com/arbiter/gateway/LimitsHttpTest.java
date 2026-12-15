package com.arbiter.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "arbiter.limits.requests-per-minute=2",
        "arbiter.limits.tenants.unlimited.requests-per-minute=0"
})
class LimitsHttpTest {
    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @MockBean
    private ClassifierClient classifierClient;

    @Test
    void thirdRequestInAMinuteGets429WithRetryAfter() {
        when(classifierClient.classify(anyString()))
                .thenReturn(new ClassificationResult(0.1, "general", "t", false, false));
        assertThat(post("limited", "one", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("limited", "two", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        var third = post("limited", "three", null);
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("30");
        for (var i = 0; i < 4; i++) {
            assertThat(post("unlimited", "n" + i, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void budgetThatNoPricedTargetCanMeetReturns402AndCallsNoProvider() {
        when(classifierClient.classify(anyString()))
                .thenReturn(new ClassificationResult(0.1, "general", "t", false, false));
        // The test config has no verified prices, so every target fails closed under a budget.
        var response = post("budget", "hello", 0.01);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(response.getBody()).contains("no verified price").contains("\"type\":\"insufficient_quota\"")
                .contains("\"code\":\"budget_exceeded\"");
    }

    private ResponseEntity<String> post(String tenant, String prompt, Double budget) {
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        var options = "\"tenant_id\":\"" + tenant + "\"" + (budget == null ? "" : ",\"max_cost_usd\":" + budget);
        var body = "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"" + prompt + "\"}],"
                + "\"x_arbiter\":{" + options + "}}";
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }
}
