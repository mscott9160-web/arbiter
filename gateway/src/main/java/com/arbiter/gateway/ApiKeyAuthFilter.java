package com.arbiter.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * Requires {@code Authorization: Bearer <key>} on every {@code /v1/**} route. Each key
 * is bound to one tenant, and that tenant (not anything in the request body) scopes
 * caching and attribution, so one client cannot read another tenant's cache.
 *
 * <p>Keys are configured as {@code ARBITER_API_KEYS=tenant-a:key-a,tenant-b:key-b} and
 * held only as SHA-256 digests in memory. Health and actuator routes stay open.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiKeyAuthFilter implements WebFilter {
    public static final String TENANT_ATTRIBUTE = "arbiter.tenant";
    static final int MIN_KEY_LENGTH = 24;
    private static final Logger LOGGER = LoggerFactory.getLogger(ApiKeyAuthFilter.class);
    private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final byte[] UNAUTHORIZED_BODY = """
            {"error":{"message":"Missing or invalid API key. Send Authorization: Bearer <key>.",\
            "type":"invalid_request_error","code":"invalid_api_key"}}"""
            .getBytes(StandardCharsets.UTF_8);

    private final boolean enabled;
    private final List<KeyEntry> keys;

    public ApiKeyAuthFilter(ArbiterProperties properties) {
        this.enabled = properties.getAuth().isEnabled();
        this.keys = parse(properties.getAuth().getApiKeys());
        if (enabled && keys.isEmpty()) {
            throw new IllegalStateException("Gateway auth is enabled but ARBITER_API_KEYS is empty. "
                    + "Set ARBITER_API_KEYS=tenant:key (keys of " + MIN_KEY_LENGTH + "+ characters), "
                    + "or set ARBITER_AUTH_ENABLED=false for local development only.");
        }
        if (!enabled) {
            LOGGER.warn("Gateway auth is DISABLED. Do not expose this instance beyond localhost.");
        }
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!enabled || !exchange.getRequest().getPath().value().startsWith("/v1/")) {
            return chain.filter(exchange);
        }
        var tenant = authenticate(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (tenant.isEmpty()) {
            var response = exchange.getResponse();
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return response.writeWith(Mono.just(response.bufferFactory().wrap(UNAUTHORIZED_BODY)));
        }
        exchange.getAttributes().put(TENANT_ATTRIBUTE, tenant.get());
        return chain.filter(exchange);
    }

    Optional<String> authenticate(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        var digest = sha256(authorization.substring(7).trim());
        String match = null;
        // Compare against every key so timing does not reveal which entry matched.
        for (var entry : keys) {
            if (MessageDigest.isEqual(entry.digest(), digest)) {
                match = entry.tenant();
            }
        }
        return Optional.ofNullable(match);
    }

    private static List<KeyEntry> parse(String spec) {
        var entries = new ArrayList<KeyEntry>();
        if (spec == null || spec.isBlank()) {
            return entries;
        }
        var seen = new HashSet<String>();
        for (var raw : spec.split(",")) {
            var pair = raw.trim();
            if (pair.isEmpty()) {
                continue;
            }
            var colon = pair.indexOf(':');
            if (colon <= 0) {
                throw new IllegalStateException("ARBITER_API_KEYS entries must be tenant:key");
            }
            var tenant = pair.substring(0, colon);
            var key = pair.substring(colon + 1);
            if (!TENANT.matcher(tenant).matches()) {
                throw new IllegalStateException("invalid tenant id in ARBITER_API_KEYS: " + tenant);
            }
            if (key.length() < MIN_KEY_LENGTH) {
                throw new IllegalStateException("API key for tenant " + tenant + " is shorter than "
                        + MIN_KEY_LENGTH + " characters");
            }
            if (!seen.add(key)) {
                throw new IllegalStateException("duplicate API key in ARBITER_API_KEYS");
            }
            entries.add(new KeyEntry(tenant, sha256(key)));
        }
        return List.copyOf(entries);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private record KeyEntry(String tenant, byte[] digest) {
    }
}
