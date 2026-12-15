package com.arbiter.gateway;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Flux;

/**
 * Adapter for the Anthropic Messages API, translating from and to the OpenAI wire format:
 * system messages become {@code system}; tools, tool_choice, tool calls and tool results,
 * image parts, stop sequences, top_p and user map to their Anthropic equivalents; and
 * tool_use output comes back as OpenAI tool_calls (including streamed argument deltas).
 * Requests that need a feature with no Anthropic equivalent are declined in
 * {@link #unsupported} so the router can pick another target instead of silently
 * dropping it.
 */
final class AnthropicProvider extends HttpProviderSupport {
    static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    static final String API_VERSION = "2023-06-01";
    private static final Set<String> UNSUPPORTED = Set.of(
            "response_format", "logprobs", "top_logprobs", "logit_bias", "audio", "modalities", "prediction",
            "functions", "function_call");
    private final String apiKey;
    private final int defaultMaxTokens;

    AnthropicProvider(ArbiterProperties.Provider config, ObjectMapper json) {
        super(config, DEFAULT_BASE_URL, json);
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalStateException("provider '" + config.getName() + "' (anthropic) requires api-key");
        }
        this.apiKey = config.getApiKey();
        this.defaultMaxTokens = config.getDefaultMaxTokens();
    }

    @Override
    protected Map<String, String> headers() {
        return Map.of("x-api-key", apiKey, "anthropic-version", API_VERSION);
    }

    @Override
    public Optional<String> unsupported(ChatCompletionRequest request) {
        var missing = UNSUPPORTED.stream().filter(request::hasExtra).sorted().toList();
        return missing.isEmpty() ? Optional.empty()
                : Optional.of(name + " (anthropic) does not support " + String.join(", ", missing));
    }

    @Override
    public ProviderCompletion complete(ChatCompletionRequest request, String model) {
        var response = postJson("/v1/messages", body(request, model, false));
        var text = new StringBuilder();
        var toolCalls = json.createArrayNode();
        for (var block : response.path("content")) {
            switch (block.path("type").asText()) {
                case "text" -> text.append(block.path("text").asText());
                case "tool_use" -> toolCalls.add(toolCall(block.path("id").asText(), block.path("name").asText(),
                        writeJson(block.path("input"))));
                default -> {
                    // thinking and other block types are not part of the OpenAI reply
                }
            }
        }
        var usage = response.path("usage");
        return new ProviderCompletion(
                response.path("model").asText(model),
                text.isEmpty() && !toolCalls.isEmpty() ? null : text.toString(),
                intOrZero(usage.path("input_tokens")),
                intOrZero(usage.path("output_tokens")),
                finishReason(response.path("stop_reason").asText("end_turn")),
                toolCalls.isEmpty() ? null : toolCalls);
    }

    @Override
    public Flux<StreamChunk> stream(ChatCompletionRequest request, String model) {
        // Anthropic numbers every content block; OpenAI numbers only tool calls.
        Map<Integer, Integer> toolIndexByBlock = new HashMap<>();
        return postForLines("/v1/messages", body(request, model, true))
                .filter(line -> line.startsWith("data:"))
                .map(line -> line.substring(5).trim())
                .filter(data -> !data.isEmpty())
                .<StreamChunk>handle((data, sink) -> {
                    var node = parse(data);
                    switch (node.path("type").asText()) {
                        case "message_start" -> sink.next(StreamChunk.usage(
                                intOrZero(node.path("message").path("usage").path("input_tokens")), null));
                        case "content_block_start" -> {
                            var block = node.path("content_block");
                            if ("tool_use".equals(block.path("type").asText())) {
                                var toolIndex = toolIndexByBlock.size();
                                toolIndexByBlock.put(node.path("index").asInt(), toolIndex);
                                var call = toolCall(block.path("id").asText(), block.path("name").asText(), "");
                                call.put("index", toolIndex);
                                sink.next(StreamChunk.tools(json.createArrayNode().add(call)));
                            }
                        }
                        case "content_block_delta" -> {
                            var delta = node.path("delta");
                            switch (delta.path("type").asText()) {
                                case "text_delta" -> sink.next(StreamChunk.text(delta.path("text").asText()));
                                case "input_json_delta" -> {
                                    var toolIndex = toolIndexByBlock.get(node.path("index").asInt());
                                    if (toolIndex != null) {
                                        var call = json.createObjectNode();
                                        call.put("index", toolIndex);
                                        call.putObject("function").put("arguments",
                                                delta.path("partial_json").asText());
                                        sink.next(StreamChunk.tools(json.createArrayNode().add(call)));
                                    }
                                }
                                default -> {
                                    // thinking deltas are not forwarded
                                }
                            }
                        }
                        case "message_delta" -> sink.next(new StreamChunk(null, null,
                                intOrZero(node.path("usage").path("output_tokens")), null,
                                node.path("delta").path("stop_reason").isTextual()
                                        ? finishReason(node.path("delta").path("stop_reason").asText()) : null));
                        case "message_stop" -> sink.complete();
                        case "error" -> {
                            var type = node.path("error").path("type").asText();
                            var retryable = "overloaded_error".equals(type) || "api_error".equals(type);
                            sink.error(new ProviderException(name, 0, retryable,
                                    name + " stream error: " + type, null));
                        }
                        default -> {
                            // ping, content_block_stop: nothing to forward
                        }
                    }
                });
    }

    ObjectNode body(ChatCompletionRequest request, String model, boolean stream) {
        var system = request.messages().stream()
                .filter(message -> "system".equals(message.role()) || "developer".equals(message.role()))
                .map(ChatCompletionRequest.Message::text)
                .collect(Collectors.joining("\n\n"));

        var body = json.createObjectNode();
        body.put("model", model);
        var limit = request.outputTokenLimit();
        body.put("max_tokens", limit != null ? limit : defaultMaxTokens);
        if (!system.isEmpty()) {
            body.put("system", system);
        }
        body.set("messages", messages(request.messages()));
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        var extras = request.extras();
        if (request.hasExtra("top_p")) {
            body.set("top_p", extras.get("top_p"));
        }
        if (request.hasExtra("stop")) {
            var stop = extras.get("stop");
            var sequences = body.putArray("stop_sequences");
            if (stop.isArray()) {
                stop.forEach(sequences::add);
            } else {
                sequences.add(stop.asText());
            }
        }
        if (request.hasExtra("user")) {
            body.putObject("metadata").put("user_id", extras.get("user").asText());
        }
        if (request.hasExtra("tools")) {
            var tools = body.putArray("tools");
            for (var tool : extras.get("tools")) {
                var function = tool.path("function");
                var converted = tools.addObject();
                converted.put("name", function.path("name").asText());
                if (function.has("description")) {
                    converted.put("description", function.path("description").asText());
                }
                converted.set("input_schema", function.has("parameters") ? function.get("parameters")
                        : json.createObjectNode().put("type", "object"));
            }
        }
        var toolChoice = toolChoice(request);
        if (toolChoice != null) {
            body.set("tool_choice", toolChoice);
        }
        if (stream) {
            body.put("stream", true);
        }
        return body;
    }

    private ObjectNode toolChoice(ChatCompletionRequest request) {
        var extras = request.extras();
        ObjectNode choice = null;
        if (request.hasExtra("tool_choice")) {
            var value = extras.get("tool_choice");
            choice = json.createObjectNode();
            if (value.isTextual()) {
                switch (value.asText()) {
                    case "none" -> choice.put("type", "none");
                    case "required" -> choice.put("type", "any");
                    default -> choice.put("type", "auto");
                }
            } else {
                choice.put("type", "tool").put("name", value.path("function").path("name").asText());
            }
        }
        if (request.hasExtra("parallel_tool_calls") && !extras.get("parallel_tool_calls").asBoolean(true)
                && request.hasExtra("tools")) {
            if (choice == null) {
                choice = json.createObjectNode().put("type", "auto");
            }
            if (!"none".equals(choice.path("type").asText())) {
                choice.put("disable_parallel_tool_use", true);
            }
        }
        return choice;
    }

    /** Converts non-system messages, merging consecutive same-role turns as Anthropic expects. */
    private ArrayNode messages(List<ChatCompletionRequest.Message> source) {
        var turns = new ArrayList<ObjectNode>();
        for (var message : source) {
            if ("system".equals(message.role()) || "developer".equals(message.role())) {
                continue;
            }
            var role = "assistant".equals(message.role()) ? "assistant" : "user";
            var blocks = json.createArrayNode();
            if ("tool".equals(message.role())) {
                var result = blocks.addObject();
                result.put("type", "tool_result");
                result.put("tool_use_id", message.toolCallId());
                result.put("content", message.text());
            } else {
                contentBlocks(message, blocks);
                if (message.toolCalls() != null) {
                    for (var call : message.toolCalls()) {
                        var use = blocks.addObject();
                        use.put("type", "tool_use");
                        use.put("id", call.path("id").asText());
                        use.put("name", call.path("function").path("name").asText());
                        use.set("input", parseArguments(call.path("function").path("arguments").asText("{}")));
                    }
                }
            }
            if (blocks.isEmpty()) {
                continue;
            }
            var last = turns.isEmpty() ? null : turns.get(turns.size() - 1);
            if (last != null && role.equals(last.path("role").asText())) {
                ((ArrayNode) last.get("content")).addAll(blocks);
            } else {
                var turn = json.createObjectNode();
                turn.put("role", role);
                turn.set("content", blocks);
                turns.add(turn);
            }
        }
        var array = json.createArrayNode();
        turns.forEach(array::add);
        return array;
    }

    private void contentBlocks(ChatCompletionRequest.Message message, ArrayNode blocks) {
        var content = message.content();
        if (content == null) {
            return;
        }
        if (content.isTextual()) {
            if (!content.asText().isEmpty()) {
                blocks.addObject().put("type", "text").put("text", content.asText());
            }
            return;
        }
        for (var part : content) {
            switch (part.path("type").asText()) {
                case "text" -> blocks.addObject().put("type", "text").put("text", part.path("text").asText());
                case "image_url" -> blocks.add(image(part.path("image_url").path("url").asText()));
                default -> throw new ProviderException(name, 400, false,
                        name + " (anthropic) cannot send content part type " + part.path("type").asText(), null);
            }
        }
    }

    private ObjectNode image(String url) {
        var image = json.createObjectNode();
        image.put("type", "image");
        var source = image.putObject("source");
        if (url.startsWith("data:")) {
            var comma = url.indexOf(',');
            var header = url.substring(5, Math.max(5, comma));
            if (comma < 0 || !header.endsWith(";base64")) {
                throw new ProviderException(name, 400, false, "image data URLs must be base64 encoded", null);
            }
            source.put("type", "base64");
            source.put("media_type", header.substring(0, header.length() - ";base64".length()));
            source.put("data", url.substring(comma + 1));
        } else {
            source.put("type", "url");
            source.put("url", url);
        }
        return image;
    }

    private JsonNode parseArguments(String arguments) {
        try {
            var parsed = json.readTree(arguments.isBlank() ? "{}" : arguments);
            if (!parsed.isObject()) {
                throw new IOException("not an object");
            }
            return parsed;
        } catch (IOException error) {
            throw new ProviderException(name, 400, false, "tool call arguments must be a JSON object", error);
        }
    }

    private ObjectNode toolCall(String id, String functionName, String arguments) {
        var call = json.createObjectNode();
        call.put("id", id);
        call.put("type", "function");
        var function = call.putObject("function");
        function.put("name", functionName);
        function.put("arguments", arguments);
        return call;
    }

    private String writeJson(JsonNode node) {
        try {
            return json.writeValueAsString(node.isMissingNode() ? json.createObjectNode() : node);
        } catch (IOException error) {
            throw new ProviderException(name, 0, false, "could not encode tool input", error);
        }
    }

    private static String finishReason(String stopReason) {
        return switch (stopReason) {
            case "max_tokens" -> "length";
            case "tool_use" -> "tool_calls";
            case "refusal" -> "content_filter";
            default -> "stop";
        };
    }
}
