package com.arbiter.gateway;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Per-1M-token USD rates for one provider/model. Providers can charge a higher rate
 * for the whole request once the prompt exceeds a threshold (for example OpenAI above
 * 272K input tokens, Claude Haiku 5.5 above 100K); that is {@link LongContext}.
 */
public record PricingRate(
        String model,
        BigDecimal inputPerMillionTokens,
        BigDecimal outputPerMillionTokens,
        BigDecimal cachedInputPerMillionTokens,
        String pricingVersion,
        LongContext longContext) {
    public PricingRate {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("model is required");
        }
        requireNonNegative(inputPerMillionTokens, "input price");
        requireNonNegative(outputPerMillionTokens, "output price");
        if (cachedInputPerMillionTokens != null) {
            requireNonNegative(cachedInputPerMillionTokens, "cached input price");
        }
        if (pricingVersion == null || pricingVersion.isBlank()) {
            throw new IllegalArgumentException("pricing version is required");
        }
    }

    public PricingRate(String model, BigDecimal inputPerMillionTokens, BigDecimal outputPerMillionTokens,
            BigDecimal cachedInputPerMillionTokens, String pricingVersion) {
        this(model, inputPerMillionTokens, outputPerMillionTokens, cachedInputPerMillionTokens, pricingVersion, null);
    }

    /** The rate that applies to a request with this many prompt tokens. */
    PricingRate forPromptTokens(int promptTokens) {
        if (longContext == null || promptTokens <= longContext.abovePromptTokens()) {
            return this;
        }
        return new PricingRate(model, longContext.inputPerMillionTokens(), longContext.outputPerMillionTokens(),
                longContext.cachedInputPerMillionTokens(), pricingVersion, null);
    }

    private static void requireNonNegative(BigDecimal value, String field) {
        Objects.requireNonNull(value, field + " is required");
        if (value.signum() < 0) {
            throw new IllegalArgumentException(field + " must be non-negative");
        }
    }

    public record LongContext(
            int abovePromptTokens,
            BigDecimal inputPerMillionTokens,
            BigDecimal outputPerMillionTokens,
            BigDecimal cachedInputPerMillionTokens) {
        public LongContext {
            if (abovePromptTokens < 1) {
                throw new IllegalArgumentException("long context threshold must be positive");
            }
            requireNonNegative(inputPerMillionTokens, "long context input price");
            requireNonNegative(outputPerMillionTokens, "long context output price");
            if (cachedInputPerMillionTokens != null) {
                requireNonNegative(cachedInputPerMillionTokens, "long context cached input price");
            }
        }
    }
}
