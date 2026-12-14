package com.arbiter.gateway;

/**
 * An upstream provider failure. {@code retryable} is true when another target may
 * succeed (timeouts, connection errors, 408, 409, 429, 5xx); false when the request
 * itself is the problem or the provider is misconfigured.
 */
public class ProviderException extends RuntimeException {
    private final String provider;
    private final int status;
    private final boolean retryable;

    public ProviderException(String provider, int status, boolean retryable, String message, Throwable cause) {
        super(message, cause);
        this.provider = provider;
        this.status = status;
        this.retryable = retryable;
    }

    public static ProviderException fromStatus(String provider, int status, String bodySnippet) {
        var retryable = status == 408 || status == 409 || status == 429 || status >= 500;
        return new ProviderException(provider, status, retryable,
                provider + " returned HTTP " + status + ": " + bodySnippet, null);
    }

    public static ProviderException transport(String provider, Throwable cause) {
        return new ProviderException(provider, 0, true,
                provider + " could not be reached: " + cause.getClass().getSimpleName(), cause);
    }

    public String provider() {
        return provider;
    }

    /** Upstream HTTP status, or 0 for transport failures. */
    public int status() {
        return status;
    }

    public boolean retryable() {
        return retryable;
    }

    /** True for a provider-side auth or permission failure, which is an operator config problem. */
    public boolean isAuthFailure() {
        return status == 401 || status == 403;
    }
}
