package com.arbiter.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

// Spring Boot disables metrics export in tests unless observability is opted in.
@AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MetricsTest {
    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @MockBean
    private ClassifierClient classifierClient;

    @Test
    void exposesRoutingMetricsWithoutPromptsOrTenants() {
        when(classifierClient.classify(anyString()))
                .thenReturn(new ClassificationResult(0.1, "general", "test", false, false));
        var headers = new HttpHeaders();
        headers.set("Content-Type", "application/json");
        var body = """
                {"model":"auto","messages":[{"role":"user","content":"secret-prompt-text"}],
                 "x_arbiter":{"tenant_id":"tenant-should-not-appear"}}""";
        var reply = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
        assertThat(reply.getStatusCode()).isEqualTo(HttpStatus.OK);

        var metrics = rest.getForObject("http://localhost:" + port + "/actuator/prometheus", String.class);

        assertThat(metrics).contains("arbiter_requests_total{");
        assertThat(metrics).contains("tier=\"small\"").contains("provider=\"fake\"");
        assertThat(metrics).contains("arbiter_request_duration_seconds");
        assertThat(metrics).contains("arbiter_unpriced_requests_total");
        assertThat(metrics).doesNotContain("secret-prompt-text").doesNotContain("tenant-should-not-appear");
    }

    @Test
    void healthProbesAreAvailable() {
        var liveness = rest.getForEntity("http://localhost:" + port + "/actuator/health/liveness", String.class);
        assertThat(liveness.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(liveness.getBody()).contains("UP");
    }
}
