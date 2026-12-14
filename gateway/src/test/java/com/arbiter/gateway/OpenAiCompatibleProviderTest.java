package com.arbiter.gateway;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiCompatibleProviderTest {
    private final ObjectMapper json = new ObjectMapper();
    private StubHttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = new StubHttpServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void completesAndReportsUsage() throws Exception {
        server.respond(200, "application/json", """
                {"model":"small-model-2026","choices":[{"message":{"role":"assistant","content":"hi there"},
                "finish_reason":"stop"}],"usage":{"prompt_tokens":12,"completion_tokens":3}}""");

        var completion = provider("secret-key").complete(request(false), "small-model");

        assertThat(completion.content()).isEqualTo("hi there");
        assertThat(completion.model()).isEqualTo("small-model-2026");
        assertThat(completion.promptTokens()).isEqualTo(12);
        assertThat(completion.completionTokens()).isEqualTo(3);
        assertThat(server.last().path()).isEqualTo("/v1/chat/completions");
        assertThat(server.last().headers().get("authorization")).isEqualTo("Bearer secret-key");
        var sent = json.readTree(server.last().body());
        assertThat(sent.path("model").asText()).isEqualTo("small-model");
        assertThat(sent.path("max_tokens").asInt()).isEqualTo(64);
        assertThat(sent.path("stream").asBoolean()).isFalse();
    }

    @Test
    void omitsAuthorizationWhenNoKeyIsConfigured() {
        server.respond(200, "application/json", """
                {"choices":[{"message":{"content":"local"}}]}""");

        var completion = provider(null).complete(request(false), "llama3.2");

        assertThat(completion.content()).isEqualTo("local");
        assertThat(completion.model()).isEqualTo("llama3.2");
        assertThat(server.last().headers()).doesNotContainKey("authorization");
    }

    @Test
    void classifiesServerErrorsAsRetryableAndClientErrorsAsFinal() {
        server.respond(503, "application/json", "{\"error\":{\"message\":\"overloaded\"}}");
        assertThatThrownBy(() -> provider("k").complete(request(false), "m"))
                .isInstanceOfSatisfying(ProviderException.class, error -> {
                    assertThat(error.retryable()).isTrue();
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.getMessage()).contains("overloaded").doesNotContain("Bearer");
                });

        server.respond(400, "application/json", "{\"error\":{\"message\":\"context too long\"}}");
        assertThatThrownBy(() -> provider("k").complete(request(false), "m"))
                .isInstanceOfSatisfying(ProviderException.class, error -> assertThat(error.retryable()).isFalse());
    }

    @Test
    void reportsConnectionFailuresAsRetryable() {
        var config = config(null);
        config.setBaseUrl("http://127.0.0.1:1/v1");
        assertThatThrownBy(() -> new OpenAiCompatibleProvider(config, json).complete(request(false), "m"))
                .isInstanceOfSatisfying(ProviderException.class, error -> {
                    assertThat(error.retryable()).isTrue();
                    assertThat(error.status()).isZero();
                });
    }

    @Test
    void streamsDeltasAndFinalUsage() throws Exception {
        server.respond(200, "text/event-stream", """
                data: {"choices":[{"delta":{"role":"assistant","content":""}}]}

                data: {"choices":[{"delta":{"content":"Hel"}}]}

                data: {"choices":[{"delta":{"content":"lo"}}]}

                data: {"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":2}}

                data: [DONE]

                """);

        var chunks = provider("k").stream(request(true), "m").collectList().block(Duration.ofSeconds(5));

        assertThat(chunks).extracting(CompletionProvider.StreamChunk::text).containsExactly("Hel", "lo", null);
        assertThat(chunks.get(2).promptTokens()).isEqualTo(5);
        assertThat(chunks.get(2).completionTokens()).isEqualTo(2);
        var sent = json.readTree(server.last().body());
        assertThat(sent.path("stream").asBoolean()).isTrue();
        assertThat(sent.path("stream_options").path("include_usage").asBoolean()).isTrue();
    }

    @Test
    void streamErrorStatusSurfacesAsProviderException() {
        server.respond(429, "application/json", "{\"error\":{\"message\":\"rate limited\"}}");

        assertThatThrownBy(() -> provider("k").stream(request(true), "m").blockLast(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(ProviderException.class, error -> {
                    assertThat(error.status()).isEqualTo(429);
                    assertThat(error.retryable()).isTrue();
                });
    }

    private OpenAiCompatibleProvider provider(String key) {
        return new OpenAiCompatibleProvider(config(key), json);
    }

    private ArbiterProperties.Provider config(String key) {
        var config = new ArbiterProperties.Provider();
        config.setName("openai");
        config.setType("openai-compatible");
        config.setBaseUrl(server.baseUrl() + "/v1/");
        config.setApiKey(key);
        config.setTimeout(Duration.ofSeconds(5));
        return config;
    }

    private static ChatCompletionRequest request(boolean stream) {
        return new ChatCompletionRequest("auto",
                List.of(new ChatCompletionRequest.Message("user", "hello")),
                stream, null, 0.2, List.of(), 64);
    }
}
