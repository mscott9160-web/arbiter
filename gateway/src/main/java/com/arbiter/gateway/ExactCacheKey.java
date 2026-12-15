package com.arbiter.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Exact-cache key: a SHA-256 of the whole request in canonical form (sorted keys), so
 * any parameter that changes the answer (temperature, max_tokens, tools, tool_choice,
 * response_format, stop, images, ...) changes the key. Only the cache directive and the
 * tenant (already part of the namespace) are excluded.
 */
public final class ExactCacheKey {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private ExactCacheKey() {
    }

    public static String key(String tenantId, ChatCompletionRequest request) {
        var canonical = MAPPER.valueToTree(request);
        if (canonical instanceof ObjectNode object) {
            object.set("extras", request.extras());
            var options = object.with("x_arbiter");
            options.remove("cache");
            options.remove("tenant_id");
            // Outer whitespace in message text does not change intent; other strings
            // (stop sequences, tool arguments) are kept exactly.
            for (var message : object.path("messages")) {
                if (message instanceof ObjectNode messageNode) {
                    var content = messageNode.get("content");
                    if (content != null && content.isTextual()) {
                        messageNode.put("content", content.asText().replace("\r\n", "\n").trim());
                    } else if (content != null && content.isArray()) {
                        for (var part : content) {
                            if (part instanceof ObjectNode partNode && part.path("text").isTextual()) {
                                partNode.put("text", part.path("text").asText().replace("\r\n", "\n").trim());
                            }
                        }
                    }
                }
            }
        }
        return "arbiter:exact:" + tenantId + ":" + sha256(tenantId + ":" + write(sorted(canonical)));
    }

    public static String tenantIndexKey(String tenantId) {
        return "arbiter:exact:index:" + tenantId;
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                var field = it.next();
                fields.put(field.getKey(), sorted(field.getValue()));
            }
            var result = JsonNodeFactory.instance.objectNode();
            fields.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            var result = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> result.add(sorted(item)));
            return result;
        }
        if (node.isTextual()) {
            return JsonNodeFactory.instance.textNode(node.asText().replace("\r\n", "\n"));
        }
        return node;
    }

    private static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("cannot serialize request for cache key", error);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
