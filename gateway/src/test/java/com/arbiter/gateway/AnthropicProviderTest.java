package com.arbiter.gateway;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicProviderTest {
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
    void translatesRequestAndResponse() throws Exception {
        server.respond(200, "application/json", """
                {"model":"claude-test","content":[{"type":"text","text":"Hello "},{"type":"text","text":"world"}],
                "stop_reason":"max_tokens","usage":{"input_tokens":20,"output_tokens":7}}""");

        var completion = provider().complete(request(false, null), "claude-test");

        assertThat(completion.content()).isEqualTo("Hello world");
        assertThat(completion.promptTokens()).isEqualTo(20);
        assertThat(completion.completionTokens()).isEqualTo(7);
        assertThat(completion.finishReason()).isEqualTo("length");

        var sent = server.last();
        assertThat(sent.path()).isEqualTo("/v1/messages");
        assertThat(sent.headers().get("x-api-key")).isEqualTo("anthropic-secret");
        assertThat(sent.headers().get("anthropic-version")).isEqualTo(AnthropicProvider.API_VERSION);
        var body = json.readTree(sent.body());
        assertThat(body.path("system").asText()).isEqualTo("Be brief.");
        assertThat(body.path("max_tokens").asInt()).isEqualTo(512);
        assertThat(body.path("messages")).hasSize(2);
        assertThat(body.path("messages").path(0).path("role").asText()).isEqualTo("user");
        assertThat(body.path("messages").path(1).path("role").asText()).isEqualTo("assistant");
    }

    @Test
    void usesRequestMaxTokensWhenProvided() throws Exception {
        server.respond(200, "application/json", "{\"content\":[],\"usage\":{}}");

        provider().complete(request(false, 99), "claude-test");

        assertThat(json.readTree(server.last().body()).path("max_tokens").asInt()).isEqualTo(99);
    }

    @Test
    void streamsTextDeltasAndUsage() {
        server.respond(200, "text/event-stream", """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":11,"output_tokens":1}}}

                event: ping
                data: {"type":"ping"}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"!"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

                event: message_stop
                data: {"type":"message_stop"}

                """);

        var chunks = provider().stream(request(true, null), "claude-test").collectList().block(Duration.ofSeconds(5));

        assertThat(chunks).filteredOn(CompletionProvider.StreamChunk::hasText)
                .extracting(CompletionProvider.StreamChunk::text).containsExactly("Hi", "!");
        assertThat(chunks.get(0).promptTokens()).isEqualTo(11);
        assertThat(chunks.get(chunks.size() - 1).completionTokens()).isEqualTo(2);
    }

    @Test
    void overloadedStreamErrorIsRetryable() {
        server.respond(200, "text/event-stream", """
                event: error
                data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}

                """);

        assertThatThrownBy(() -> provider().stream(request(true, null), "claude-test").blockLast(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(ProviderException.class, error -> assertThat(error.retryable()).isTrue());
    }

    @Test
    void refusesToStartWithoutApiKey() {
        var config = config();
        config.setApiKey(" ");
        assertThatThrownBy(() -> new AnthropicProvider(config, json))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires api-key");
    }

    private AnthropicProvider provider() {
        return new AnthropicProvider(config(), json);
    }

    private ArbiterProperties.Provider config() {
        var config = new ArbiterProperties.Provider();
        config.setName("anthropic");
        config.setType("anthropic");
        config.setBaseUrl(server.baseUrl());
        config.setApiKey("anthropic-secret");
        config.setDefaultMaxTokens(512);
        config.setTimeout(Duration.ofSeconds(5));
        return config;
    }

    private static ChatCompletionRequest request(boolean stream, Integer maxTokens) {
        return new ChatCompletionRequest("auto", List.of(
                new ChatCompletionRequest.Message("system", "Be brief."),
                new ChatCompletionRequest.Message("user", "hello"),
                new ChatCompletionRequest.Message("assistant", "hi")),
                stream, null, null, List.of(), maxTokens);
    }
}
