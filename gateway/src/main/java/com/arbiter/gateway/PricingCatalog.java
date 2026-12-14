package com.arbiter.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Human-reviewed per-model pricing, keyed by {@code provider/model}.
 *
 * <p>Only rates with {@code status: verified}, an https {@code source_url}, and a
 * {@code retrieved} date are used. Anything else is skipped so that the ledger records
 * the request as unpriced rather than guessing (fail closed). Prices are read as
 * strings so no value is ever rounded through floating point.
 */
@Component
public class PricingCatalog {
    private static final Logger LOGGER = LoggerFactory.getLogger(PricingCatalog.class);
    private final Map<String, PricingRate> rates;
    private final String version;

    @Autowired
    public PricingCatalog(ArbiterProperties properties) {
        var file = properties.getPricing().getFile();
        if (file == null || file.isBlank()) {
            LOGGER.warn("No pricing file configured (ARBITER_PRICING_FILE): costs will be recorded as unpriced.");
            this.rates = Map.of();
            this.version = null;
            return;
        }
        if (Files.isDirectory(Path.of(file))) {
            // Docker creates an empty directory when a bind-mounted file does not exist.
            throw new IllegalStateException("pricing file " + file + " is a directory: the file it should mount "
                    + "is missing. Create config/pricing/pricing.yml or set ARBITER_PRICING_PATH.");
        }
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            var parsed = parse(root);
            this.rates = parsed.rates();
            this.version = parsed.version();
        } catch (IOException error) {
            throw new IllegalStateException("cannot read pricing file " + file, error);
        }
        LOGGER.info("Pricing {} loaded: {} verified rate(s)", version, rates.size());
    }

    PricingCatalog(Map<String, PricingRate> rates) {
        this.rates = Map.copyOf(rates);
        this.version = "test";
    }

    public Optional<PricingRate> rate(String target) {
        return Optional.ofNullable(rates.get(target));
    }

    public CostCalculator calculator() {
        return new CostCalculator(rates);
    }

    static Parsed parse(Object root) {
        if (!(root instanceof Map<?, ?> document)) {
            throw new IllegalStateException("pricing file must be a mapping with version and rates");
        }
        var version = String.valueOf(document.get("version"));
        if (document.get("version") == null || version.isBlank()) {
            throw new IllegalStateException("pricing file requires a version");
        }
        if (!(document.get("rates") instanceof List<?> entries)) {
            throw new IllegalStateException("pricing file requires a rates list");
        }
        var rates = new HashMap<String, PricingRate>();
        for (var raw : entries) {
            if (!(raw instanceof Map<?, ?> entry)) {
                throw new IllegalStateException("each pricing rate must be a mapping");
            }
            var target = text(entry, "target");
            if (target == null || target.indexOf('/') <= 0) {
                throw new IllegalStateException("pricing rate target must be provider/model: " + target);
            }
            if (!"verified".equals(text(entry, "status"))) {
                LOGGER.warn("Skipping pricing for {}: status is not verified", target);
                continue;
            }
            var source = text(entry, "source_url");
            if (source == null || !source.startsWith("https://")) {
                throw new IllegalStateException("verified rate " + target + " needs an https source_url");
            }
            retrievedDate(entry.get("retrieved"), target);
            if (rates.containsKey(target)) {
                throw new IllegalStateException("duplicate pricing target: " + target);
            }
            rates.put(target, new PricingRate(target,
                    money(entry, "input_per_million_usd", target, true),
                    money(entry, "output_per_million_usd", target, true),
                    money(entry, "cached_input_per_million_usd", target, false),
                    version,
                    longContext(entry.get("long_context"), target)));
        }
        return new Parsed(version, Map.copyOf(rates));
    }

    /**
     * YAML turns an unquoted 2026-12-14 into a java.util.Date at UTC midnight; formatting
     * that with the local zone shifts the day. Read it back in UTC, or parse a string.
     */
    static LocalDate retrievedDate(Object value, String target) {
        if (value instanceof java.util.Date date) {
            return date.toInstant().atZone(java.time.ZoneOffset.UTC).toLocalDate();
        }
        try {
            return LocalDate.parse(String.valueOf(value));
        } catch (DateTimeParseException error) {
            throw new IllegalStateException("verified rate " + target + " needs retrieved: YYYY-MM-DD", error);
        }
    }

    private static PricingRate.LongContext longContext(Object raw, String target) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> tier) || !(tier.get("above_prompt_tokens") instanceof Integer threshold)) {
            throw new IllegalStateException(target + " long_context needs an integer above_prompt_tokens");
        }
        return new PricingRate.LongContext(threshold,
                money(tier, "input_per_million_usd", target + " long_context", true),
                money(tier, "output_per_million_usd", target + " long_context", true),
                money(tier, "cached_input_per_million_usd", target + " long_context", false));
    }

    private static String text(Map<?, ?> entry, String key) {
        var value = entry.get(key);
        return value == null ? null : String.valueOf(value).trim();
    }

    private static BigDecimal money(Map<?, ?> entry, String key, String target, boolean required) {
        var value = entry.get(key);
        if (value == null) {
            if (required) {
                throw new IllegalStateException("verified rate " + target + " is missing " + key);
            }
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalStateException(target + " " + key + " must be a quoted string, e.g. \"2.50\"");
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException error) {
            throw new IllegalStateException(target + " " + key + " is not a decimal: " + text, error);
        }
    }

    record Parsed(String version, Map<String, PricingRate> rates) {
    }
}
