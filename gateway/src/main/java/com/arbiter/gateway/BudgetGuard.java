package com.arbiter.gateway;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Enforces {@code x_arbiter.max_cost_usd} before any provider is called.
 *
 * <p>For each target the worst-case cost is an over-estimate of prompt tokens plus the
 * output cap, priced at the target's verified rate. Targets that could exceed the
 * budget, or that have no verified price, are skipped. When the client sets no output
 * cap, the gateway sets the largest one that fits, so the provider cannot run past the
 * budget. If no target fits, the request fails with 402 and nothing is spent.
 *
 * <p>The prompt estimate is ceil(UTF-8 bytes / 3 * 1.1) plus a per-message overhead and a
 * fixed allowance per image. That over-counts typical English and code (about four
 * characters per token), so the budget is conservative rather than exact.
 */
@Component
public class BudgetGuard {
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    private static final int MESSAGE_OVERHEAD_TOKENS = 16;

    private final PricingCatalog pricing;
    private final ArbiterProperties.Budget settings;
    private final ObjectMapper json;

    public BudgetGuard(PricingCatalog pricing, ArbiterProperties properties, ObjectMapper json) {
        this.pricing = pricing;
        this.settings = properties.getBudget();
        this.json = json;
    }

    public ModelRouter.RoutePlan apply(ChatCompletionRequest request, ModelRouter.RoutePlan plan) {
        var budgetValue = request.arbiter().maxCostUsd();
        if (budgetValue == null) {
            return plan;
        }
        if (budgetValue <= 0 || budgetValue.isNaN() || budgetValue.isInfinite()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "max_cost_usd must be positive");
        }
        var budget = BigDecimal.valueOf(budgetValue);
        var promptTokens = estimatePromptTokens(request);
        var requestedOutput = request.outputTokenLimit();

        var affordable = new ArrayList<ModelRouter.Target>();
        var caps = new HashMap<ModelRouter.Target, Integer>();
        var reasons = new ArrayList<String>();
        for (var target : plan.targets()) {
            var configured = pricing.rate(target.toString());
            if (configured.isEmpty()) {
                reasons.add(target + ": no verified price");
                continue;
            }
            var rate = configured.get().forPromptTokens(promptTokens);
            var inputCost = perToken(rate.inputPerMillionTokens()).multiply(BigDecimal.valueOf(promptTokens));
            var outputPerToken = perToken(rate.outputPerMillionTokens());
            if (requestedOutput != null) {
                var worst = inputCost.add(outputPerToken.multiply(BigDecimal.valueOf(requestedOutput)));
                if (worst.compareTo(budget) <= 0) {
                    affordable.add(target);
                } else {
                    reasons.add(target + ": up to $" + worst.setScale(6, RoundingMode.UP).toPlainString());
                }
                continue;
            }
            var remaining = budget.subtract(inputCost);
            int cap = settings.getDefaultMaxOutputTokens();
            if (outputPerToken.signum() > 0) {
                var fits = remaining.signum() <= 0 ? 0
                        : remaining.divide(outputPerToken, 0, RoundingMode.FLOOR).min(BigDecimal.valueOf(cap)).intValue();
                cap = fits;
            }
            if (cap < 1) {
                reasons.add(target + ": the prompt alone may cost about $"
                        + inputCost.setScale(6, RoundingMode.UP).toPlainString());
                continue;
            }
            affordable.add(target);
            caps.put(target, cap);
        }
        if (affordable.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED,
                    "no target in tier " + plan.tier() + " fits max_cost_usd " + budget.toPlainString()
                            + " (estimated " + promptTokens + " prompt tokens): " + String.join("; ", reasons));
        }
        return new ModelRouter.RoutePlan(plan.tier(), List.copyOf(affordable), plan.escalated(), caps);
    }

    int estimatePromptTokens(ChatCompletionRequest request) {
        var images = 0;
        var messages = json.createArrayNode();
        for (var message : request.messages()) {
            var node = json.valueToTree(message);
            if (node instanceof ObjectNode object && object.get("content") instanceof ArrayNode parts) {
                var kept = json.createArrayNode();
                for (var part : parts) {
                    if ("image_url".equals(part.path("type").asText())) {
                        images++;
                    } else {
                        kept.add(part);
                    }
                }
                object.set("content", kept);
            }
            messages.add(node);
        }
        var payload = json.createObjectNode();
        payload.set("messages", messages);
        if (request.hasExtra("tools")) {
            payload.set("tools", request.extras().get("tools"));
        }
        long bytes;
        try {
            bytes = json.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8).length;
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot estimate prompt size", error);
        }
        var textTokens = (long) Math.ceil(bytes / 3.0 * 1.1);
        var total = textTokens + (long) MESSAGE_OVERHEAD_TOKENS * request.messages().size()
                + (long) images * settings.getImageTokenAllowance();
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static BigDecimal perToken(BigDecimal perMillion) {
        return perMillion.divide(MILLION, 18, RoundingMode.UP);
    }
}
