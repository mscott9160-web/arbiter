package com.arbiter.gateway;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Builds and validates the configured providers once at startup. */
@Component
public class ProviderRegistry {
    static final String FAKE_PROVIDER = "fake";
    private static final Logger LOGGER = LoggerFactory.getLogger(ProviderRegistry.class);
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

    private final Map<String, CompletionProvider> providers;

    public ProviderRegistry(ArbiterProperties properties, ObjectMapper json) {
        var built = new LinkedHashMap<String, CompletionProvider>();
        for (var config : properties.getProviders()) {
            var name = config.getName();
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalStateException("provider name must match " + NAME.pattern() + ": " + name);
            }
            if (built.containsKey(name)) {
                throw new IllegalStateException("duplicate provider name: " + name);
            }
            built.put(name, create(config, json));
        }
        if (built.isEmpty()) {
            LOGGER.warn("No providers configured: using the offline fake provider. "
                    + "Responses are synthetic. Configure arbiter.providers for real inference.");
            built.put(FAKE_PROVIDER, new FakeCompletionProvider(FAKE_PROVIDER));
        }
        this.providers = Map.copyOf(built);
        LOGGER.info("Providers ready: {}", built.keySet());
    }

    private static CompletionProvider create(ArbiterProperties.Provider config, ObjectMapper json) {
        var type = config.getType() == null ? "" : config.getType();
        return switch (type) {
            case "openai-compatible", "openai" -> new OpenAiCompatibleProvider(config, json);
            case "anthropic" -> new AnthropicProvider(config, json);
            case "fake" -> new FakeCompletionProvider(config.getName());
            default -> throw new IllegalStateException("provider '" + config.getName()
                    + "' has unknown type '" + type + "' (expected openai-compatible, anthropic, or fake)");
        };
    }

    public CompletionProvider get(String name) {
        return providers.get(name);
    }

    public boolean contains(String name) {
        return providers.containsKey(name);
    }

    public Collection<String> names() {
        return providers.keySet();
    }
}
