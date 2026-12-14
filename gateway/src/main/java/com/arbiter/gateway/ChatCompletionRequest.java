package com.arbiter.gateway;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ChatCompletionRequest(
        String model,
        List<Message> messages,
        boolean stream,
        @JsonProperty("x_arbiter") ArbiterOptions arbiter,
        Double temperature,
        @JsonProperty("tool_calls") List<ToolCall> toolCalls,
        @JsonProperty("max_tokens") Integer maxTokens) {
    public ChatCompletionRequest {
        if (arbiter == null) {
            arbiter = new ArbiterOptions(null, null, null, null);
        }
    }

    public ChatCompletionRequest(
            String model, List<Message> messages, boolean stream, ArbiterOptions arbiter,
            Double temperature, List<ToolCall> toolCalls) {
        this(model, messages, stream, arbiter, temperature, toolCalls, null);
    }

    /** Copy with a tenant id fixed by the gateway (from the API key), overriding any client value. */
    public ChatCompletionRequest withTenant(String tenantId) {
        var options = new ArbiterOptions(arbiter.maxCostUsd(), arbiter.minQualityTier(), arbiter.cache(), tenantId);
        return new ChatCompletionRequest(model, messages, stream, options, temperature, toolCalls, maxTokens);
    }

    public record Message(String role, String content) {
    }

    public record ToolCall(String id) {
    }

    public record ArbiterOptions(
            @JsonProperty("max_cost_usd") Double maxCostUsd,
            @JsonProperty("min_quality_tier") String minQualityTier,
            String cache,
            @JsonProperty("tenant_id") String tenantId) {
    }
}
