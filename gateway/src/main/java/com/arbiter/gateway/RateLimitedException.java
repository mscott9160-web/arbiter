package com.arbiter.gateway;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 429 that carries a Retry-After header, as OpenAI SDK retry logic expects. */
public class RateLimitedException extends ResponseStatusException {
    private final long retryAfterSeconds;

    public RateLimitedException(String tenant, long retryAfterSeconds) {
        super(HttpStatus.TOO_MANY_REQUESTS, "rate limit reached for tenant " + tenant);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    @Override
    public HttpHeaders getHeaders() {
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        return headers;
    }
}
