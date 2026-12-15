package com.arbiter.gateway;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PassthroughTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEATHER_TOOL = """
            [{"type":"function","function":{"name":"get_weather","description":"Weather for a city",
              "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]""";

    private StubHttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = new StubHttpServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    // ---- exact cache key ----------------------------------------------------------

    @Test
    void cacheKeyChangesWithEveryAnswerShapingParameter() throws Exception {
        var base = key("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(key("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"  hi \\r\\n\"}],"
                + "\"x_arbiter\":{\"cache\":\"refresh\",\"tenant_id\":\"x\"}}"))
                .as("whitespace, cache directive and tenant field do not change the key").isEqualTo(base);
        for (var variant : List.of(
                "\"temperature\":0.9", "\"max_tokens\":5", "\"tools\":" + WEATHER_TOOL,
                "\"tool_choice\":\"required\"", "\"response_format\":{\"type\":\"json_object\"}",
                "\"stop\":[\"\\n\"]", "\"top_p\":0.1", "\"seed\":7")) {
            assertThat(key("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]," + variant + "}"))
                    .as(variant).isNotEqualTo(base);
        }
        var imageA = key("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\","
                + "\"text\":\"what is this\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://a/1.png\"}}]}]}");
        var imageB = key("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\","
                + "\"text\":\"what is this\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://a/2.png\"}}]}]}");
        assertThat(imageA).isNotEqualTo(imageB);
    }

    @Test
    void semanticCacheIsDeniedForToolsImagesAndOutputShaping() throws Exception {
        var policy = new SemanticCachePolicy();
        var general = new ClassificationResult(0.1, "general", "t", false, false);
        assertThat(policy.evaluate(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tools\":" + WEATHER_TOOL + "}"), general).reason()).isEqualTo("tool-calls-present");
        assertThat(policy.evaluate(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":"
                + "\"image_url\",\"image_url\":{\"url\":\"https://a/1.png\"}}]}]}"), general).reason())
                .isEqualTo("image-content-present");
        assertThat(policy.evaluate(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"response_format\":{\"type\":\"json_object\"}}"), general).reason())
                .isEqualTo("output-shaping-parameters-present");
    }

    // ---- OpenAI-compatible --------------------------------------------------------

    @Test
    void openAiForwardsExtrasAndToolMessagesAndReturnsToolCalls() throws Exception {
        server.respond(200, "application/json", """
                {"model":"m","choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Plano\\"}"}}]},
                 "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":9}}""");
        var request = request("""
                {"model":"auto","tools":%s,"tool_choice":"auto","response_format":{"type":"json_object"},
                 "stop":["END"],"seed":3,"messages":[
                  {"role":"user","content":"weather?"},
                  {"role":"assistant","content":null,"tool_calls":[{"id":"call_0","type":"function",
                    "function":{"name":"get_weather","arguments":"{\\"city\\":\\"Dallas\\"}"}}]},
                  {"role":"tool","tool_call_id":"call_0","content":"72F"}]}""".formatted(WEATHER_TOOL));

        var completion = openAi().complete(request, "m");

        assertThat(completion.content()).isNull();
        assertThat(completion.finishReason()).isEqualTo("tool_calls");
        assertThat(completion.toolCalls().path(0).path("function").path("name").asText()).isEqualTo("get_weather");
        var sent = JSON.readTree(server.last().body());
        assertThat(sent.path("tools").path(0).path("function").path("name").asText()).isEqualTo("get_weather");
        assertThat(sent.path("response_format").path("type").asText()).isEqualTo("json_object");
        assertThat(sent.path("stop").path(0).asText()).isEqualTo("END");
        assertThat(sent.path("seed").asInt()).isEqualTo(3);
        assertThat(sent.path("messages").path(1).path("content").isNull()).isTrue();
        assertThat(sent.path("messages").path(1).path("tool_calls").path(0).path("id").asText()).isEqualTo("call_0");
        assertThat(sent.path("messages").path(2).path("tool_call_id").asText()).isEqualTo("call_0");
        assertThat(sent.has("x_arbiter")).isFalse();
    }

    @Test
    void openAiStreamsToolCallDeltasAndFinishReason() throws Exception {
        server.respond(200, "text/event-stream", """
                data: {"choices":[{"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_weather","arguments":""}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"city\\":"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        var chunks = openAi().stream(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"w\"}],"
                + "\"tools\":" + WEATHER_TOOL + "}"), "m").collectList().block(Duration.ofSeconds(5));

        assertThat(chunks).filteredOn(CompletionProvider.StreamChunk::hasToolCalls).hasSize(2);
        assertThat(chunks.get(chunks.size() - 1).finishReason()).isEqualTo("tool_calls");
    }

    // ---- Anthropic ----------------------------------------------------------------

    @Test
    void anthropicTranslatesToolsToolTurnsImagesAndStop() throws Exception {
        server.respond(200, "application/json", """
                {"model":"claude","content":[{"type":"text","text":"Checking."},
                  {"type":"tool_use","id":"toolu_1","name":"get_weather","input":{"city":"Plano"}}],
                 "stop_reason":"tool_use","usage":{"input_tokens":30,"output_tokens":12}}""");
        var request = request("""
                {"model":"auto","tools":%s,"tool_choice":{"type":"function","function":{"name":"get_weather"}},
                 "parallel_tool_calls":false,"stop":"END","top_p":0.5,"user":"u-1","messages":[
                  {"role":"system","content":"Be brief."},
                  {"role":"user","content":[{"type":"text","text":"Where is this?"},
                    {"type":"image_url","image_url":{"url":"data:image/png;base64,iVBORw0KGgo="}},
                    {"type":"image_url","image_url":{"url":"https://example.com/a.jpg"}}]},
                  {"role":"assistant","content":null,"tool_calls":[
                    {"id":"toolu_0","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Dallas\\"}"}},
                    {"id":"toolu_9","type":"function","function":{"name":"get_weather","arguments":"{\\"city\\":\\"Austin\\"}"}}]},
                  {"role":"tool","tool_call_id":"toolu_0","content":"72F"},
                  {"role":"tool","tool_call_id":"toolu_9","content":"80F"}]}""".formatted(WEATHER_TOOL));

        var completion = anthropic().complete(request, "claude");

        assertThat(completion.content()).isEqualTo("Checking.");
        assertThat(completion.finishReason()).isEqualTo("tool_calls");
        var call = completion.toolCalls().path(0);
        assertThat(call.path("id").asText()).isEqualTo("toolu_1");
        assertThat(JSON.readTree(call.path("function").path("arguments").asText()).path("city").asText())
                .isEqualTo("Plano");

        var sent = JSON.readTree(server.last().body());
        assertThat(sent.path("system").asText()).isEqualTo("Be brief.");
        assertThat(sent.path("tools").path(0).path("input_schema").path("required").path(0).asText()).isEqualTo("city");
        assertThat(sent.path("tool_choice")).isEqualTo(JSON.readTree(
                "{\"type\":\"tool\",\"name\":\"get_weather\",\"disable_parallel_tool_use\":true}"));
        assertThat(sent.path("stop_sequences").path(0).asText()).isEqualTo("END");
        assertThat(sent.path("top_p").asDouble()).isEqualTo(0.5);
        assertThat(sent.path("metadata").path("user_id").asText()).isEqualTo("u-1");
        var messages = sent.path("messages");
        assertThat(messages).hasSize(3);
        var images = messages.path(0).path("content");
        assertThat(images.path(1).path("source").path("type").asText()).isEqualTo("base64");
        assertThat(images.path(1).path("source").path("media_type").asText()).isEqualTo("image/png");
        assertThat(images.path(2).path("source").path("url").asText()).isEqualTo("https://example.com/a.jpg");
        assertThat(messages.path(1).path("content").path(1).path("input").path("city").asText()).isEqualTo("Austin");
        // Both tool results land in one user turn, as Anthropic requires.
        assertThat(messages.path(2).path("role").asText()).isEqualTo("user");
        assertThat(messages.path(2).path("content")).hasSize(2);
        assertThat(messages.path(2).path("content").path(1).path("tool_use_id").asText()).isEqualTo("toolu_9");
    }

    @Test
    void anthropicStreamsToolUseAsOpenAiToolCallDeltas() throws Exception {
        server.respond(200, "text/event-stream", """
                data: {"type":"message_start","message":{"usage":{"input_tokens":10}}}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Let me check."}}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"get_weather","input":{}}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"city\\":"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\\"Plano\\"}"}}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}

                data: {"type":"message_stop"}

                """);
        var chunks = anthropic().stream(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"w\"}],"
                + "\"tools\":" + WEATHER_TOOL + "}"), "claude").collectList().block(Duration.ofSeconds(5));

        var toolDeltas = chunks.stream().filter(CompletionProvider.StreamChunk::hasToolCalls)
                .map(chunk -> chunk.toolCalls().path(0)).toList();
        assertThat(toolDeltas).hasSize(3);
        assertThat(toolDeltas.get(0).path("index").asInt()).isZero();
        assertThat(toolDeltas.get(0).path("id").asText()).isEqualTo("toolu_1");
        var arguments = toolDeltas.stream().skip(1).map(d -> d.path("function").path("arguments").asText())
                .reduce("", String::concat);
        assertThat(arguments).isEqualTo("{\"city\":\"Plano\"}");
        assertThat(chunks).anyMatch(chunk -> "tool_calls".equals(chunk.finishReason()));
    }

    @Test
    void anthropicDeclinesFeaturesItCannotHonor() throws Exception {
        var reason = anthropic().unsupported(request("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"hi\"}],\"response_format\":{\"type\":\"json_object\"},\"logprobs\":true}"));
        assertThat(reason).hasValueSatisfying(text -> assertThat(text).contains("logprobs", "response_format"));
    }

    // ---- capability-aware routing --------------------------------------------------

    @Test
    void routingSkipsTargetsThatCannotServeTheRequest() throws Exception {
        var properties = new ArbiterProperties();
        properties.getProviders().add(provider("claude", "anthropic", "k"));
        properties.getProviders().add(provider("gpt", "openai-compatible", null));
        properties.setTiers(Map.of(
                "small", List.of("claude/haiku", "gpt/mini"),
                "medium", List.of("claude/sonnet"),
                "large", List.of("claude/opus")));
        var registry = new ProviderRegistry(properties, JSON);
        var router = new ModelRouter(properties, registry);
        var simple = new ClassificationResult(0.1, "general", "t", false, false);
        var json = request("{\"model\":\"small\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"response_format\":{\"type\":\"json_object\"}}");

        assertThat(router.plan(json, simple).targets()).containsExactly(new ModelRouter.Target("gpt", "mini"));
        var mediumJson = request("{\"model\":\"medium\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"response_format\":{\"type\":\"json_object\"}}");
        assertThatThrownBy(() -> router.plan(mediumJson, simple))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("response_format");
    }

    // ---- helpers ---------------------------------------------------------------------

    private static ChatCompletionRequest request(String body) throws Exception {
        var raw = (ObjectNode) JSON.readTree(body);
        var typed = JSON.treeToValue(raw, ChatCompletionRequest.class);
        var extras = raw.deepCopy();
        extras.remove(ChatCompletionRequest.TYPED_FIELDS);
        return new ChatCompletionRequest(typed.model(), typed.messages(), typed.stream(), typed.arbiter(),
                typed.temperature(), typed.toolCalls(), typed.maxTokens(), extras);
    }

    private static String key(String body) throws Exception {
        return ExactCacheKey.key("acme", request(body));
    }

    private OpenAiCompatibleProvider openAi() {
        var config = provider("openai", "openai-compatible", "k");
        config.setBaseUrl(server.baseUrl() + "/v1");
        return new OpenAiCompatibleProvider(config, JSON);
    }

    private AnthropicProvider anthropic() {
        var config = provider("anthropic", "anthropic", "k");
        config.setBaseUrl(server.baseUrl());
        return new AnthropicProvider(config, JSON);
    }

    private static ArbiterProperties.Provider provider(String name, String type, String key) {
        var config = new ArbiterProperties.Provider();
        config.setName(name);
        config.setType(type);
        config.setApiKey(key);
        config.setTimeout(Duration.ofSeconds(5));
        return config;
    }

    @SuppressWarnings("unused")
    private static JsonNode node(String text) throws Exception {
        return JSON.readTree(text);
    }
}
