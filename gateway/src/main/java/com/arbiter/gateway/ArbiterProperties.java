package com.arbiter.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Operator configuration for providers, routing tiers, and gateway auth.
 *
 * <p>Self-hosters normally supply these values in {@code arbiter.yml} (see
 * {@code config/arbiter.example.yml}); secrets come from environment variables.
 */
@ConfigurationProperties(prefix = "arbiter")
public class ArbiterProperties {
    private List<Provider> providers = new ArrayList<>();
    private Map<String, List<String>> tiers = new LinkedHashMap<>();
    private Routing routing = new Routing();
    private Auth auth = new Auth();

    public List<Provider> getProviders() {
        return providers;
    }

    public void setProviders(List<Provider> providers) {
        this.providers = providers;
    }

    public Map<String, List<String>> getTiers() {
        return tiers;
    }

    public void setTiers(Map<String, List<String>> tiers) {
        this.tiers = tiers;
    }

    public Routing getRouting() {
        return routing;
    }

    public void setRouting(Routing routing) {
        this.routing = routing;
    }

    public Auth getAuth() {
        return auth;
    }

    public void setAuth(Auth auth) {
        this.auth = auth;
    }

    public static class Provider {
        private String name;
        private String type;
        private String baseUrl;
        private String apiKey;
        private Duration timeout = Duration.ofSeconds(60);
        private Duration streamIdleTimeout = Duration.ofSeconds(60);
        private int defaultMaxTokens = 1024;
        private boolean streamUsage = true;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public Duration getStreamIdleTimeout() {
            return streamIdleTimeout;
        }

        public void setStreamIdleTimeout(Duration streamIdleTimeout) {
            this.streamIdleTimeout = streamIdleTimeout;
        }

        public int getDefaultMaxTokens() {
            return defaultMaxTokens;
        }

        public void setDefaultMaxTokens(int defaultMaxTokens) {
            this.defaultMaxTokens = defaultMaxTokens;
        }

        public boolean isStreamUsage() {
            return streamUsage;
        }

        public void setStreamUsage(boolean streamUsage) {
            this.streamUsage = streamUsage;
        }
    }

    public static class Routing {
        /** Complexity at or above this routes to the medium tier. */
        private double mediumThreshold = 0.35;
        /** Complexity at or above this routes to the large tier. */
        private double largeThreshold = 0.60;

        public double getMediumThreshold() {
            return mediumThreshold;
        }

        public void setMediumThreshold(double mediumThreshold) {
            this.mediumThreshold = mediumThreshold;
        }

        public double getLargeThreshold() {
            return largeThreshold;
        }

        public void setLargeThreshold(double largeThreshold) {
            this.largeThreshold = largeThreshold;
        }
    }

    public static class Auth {
        private boolean enabled = true;
        /** Comma-separated {@code tenant:key} pairs. */
        private String apiKeys = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getApiKeys() {
            return apiKeys;
        }

        public void setApiKeys(String apiKeys) {
            this.apiKeys = apiKeys;
        }
    }
}
