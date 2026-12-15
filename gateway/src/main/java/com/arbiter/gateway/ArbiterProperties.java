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
    private Ledger ledger = new Ledger();
    private Pricing pricing = new Pricing();
    private Limits limits = new Limits();
    private Budget budget = new Budget();

    public Limits getLimits() {
        return limits;
    }

    public void setLimits(Limits limits) {
        this.limits = limits;
    }

    public Budget getBudget() {
        return budget;
    }

    public void setBudget(Budget budget) {
        this.budget = budget;
    }

    public Ledger getLedger() {
        return ledger;
    }

    public void setLedger(Ledger ledger) {
        this.ledger = ledger;
    }

    public Pricing getPricing() {
        return pricing;
    }

    public void setPricing(Pricing pricing) {
        this.pricing = pricing;
    }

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

    public static class Ledger {
        private boolean enabled = true;
        private int batchSize = 100;
        private Duration flushInterval = Duration.ofSeconds(1);
        private int maxAttempts = 3;
        private int queueCapacity = 10_000;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public Duration getFlushInterval() {
            return flushInterval;
        }

        public void setFlushInterval(Duration flushInterval) {
            this.flushInterval = flushInterval;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }
    }

    public static class Pricing {
        /** Path to a human-reviewed pricing YAML file; empty means every request is unpriced. */
        private String file = "";

        public String getFile() {
            return file;
        }

        public void setFile(String file) {
            this.file = file;
        }
    }

    /** Per-tenant guardrails. Zero disables a limit. Tenant entries override the defaults. */
    public static class Limits {
        private int requestsPerMinute = 0;
        private java.math.BigDecimal dailySpendUsd = java.math.BigDecimal.ZERO;
        private Map<String, TenantLimits> tenants = new LinkedHashMap<>();
        /** How long a tenant's ledger spend total is reused before it is read again. */
        private Duration spendCheckInterval = Duration.ofSeconds(15);

        public Duration getSpendCheckInterval() {
            return spendCheckInterval;
        }

        public void setSpendCheckInterval(Duration spendCheckInterval) {
            this.spendCheckInterval = spendCheckInterval;
        }

        public int getRequestsPerMinute() {
            return requestsPerMinute;
        }

        public void setRequestsPerMinute(int requestsPerMinute) {
            this.requestsPerMinute = requestsPerMinute;
        }

        public java.math.BigDecimal getDailySpendUsd() {
            return dailySpendUsd;
        }

        public void setDailySpendUsd(java.math.BigDecimal dailySpendUsd) {
            this.dailySpendUsd = dailySpendUsd;
        }

        public Map<String, TenantLimits> getTenants() {
            return tenants;
        }

        public void setTenants(Map<String, TenantLimits> tenants) {
            this.tenants = tenants;
        }

        int requestsPerMinuteFor(String tenant) {
            var override = tenants.get(tenant);
            return override != null && override.getRequestsPerMinute() != null
                    ? override.getRequestsPerMinute() : requestsPerMinute;
        }

        java.math.BigDecimal dailySpendUsdFor(String tenant) {
            var override = tenants.get(tenant);
            return override != null && override.getDailySpendUsd() != null
                    ? override.getDailySpendUsd() : dailySpendUsd;
        }
    }

    public static class TenantLimits {
        private Integer requestsPerMinute;
        private java.math.BigDecimal dailySpendUsd;

        public Integer getRequestsPerMinute() {
            return requestsPerMinute;
        }

        public void setRequestsPerMinute(Integer requestsPerMinute) {
            this.requestsPerMinute = requestsPerMinute;
        }

        public java.math.BigDecimal getDailySpendUsd() {
            return dailySpendUsd;
        }

        public void setDailySpendUsd(java.math.BigDecimal dailySpendUsd) {
            this.dailySpendUsd = dailySpendUsd;
        }
    }

    /** How x_arbiter.max_cost_usd is enforced before a request is sent. */
    public static class Budget {
        /** Output cap used when the client sets none and a budget applies. */
        private int defaultMaxOutputTokens = 4096;
        /** Conservative prompt-token allowance per image part. */
        private int imageTokenAllowance = 2000;

        public int getDefaultMaxOutputTokens() {
            return defaultMaxOutputTokens;
        }

        public void setDefaultMaxOutputTokens(int defaultMaxOutputTokens) {
            this.defaultMaxOutputTokens = defaultMaxOutputTokens;
        }

        public int getImageTokenAllowance() {
            return imageTokenAllowance;
        }

        public void setImageTokenAllowance(int imageTokenAllowance) {
            this.imageTokenAllowance = imageTokenAllowance;
        }
    }
}
