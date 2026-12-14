package com.arbiter.gateway;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * Returns errors in the OpenAI shape ({@code {"error":{"message","type","code"}}}) so
 * SDKs surface the reason, and keeps exception headers such as Retry-After.
 */
@RestControllerAdvice
public class ApiErrorHandler {
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException error) {
        var status = error.getStatusCode();
        var body = new LinkedHashMap<String, Object>();
        body.put("message", error.getReason() == null ? "request failed" : error.getReason());
        body.put("type", type(status));
        var code = code(status);
        if (code != null) {
            body.put("code", code);
        }
        return ResponseEntity.status(status).headers(error.getHeaders()).body(Map.of("error", body));
    }

    private static String type(HttpStatusCode status) {
        return switch (status.value()) {
            case 401 -> "authentication_error";
            case 402 -> "insufficient_quota";
            case 429 -> "rate_limit_error";
            case 502, 503, 504 -> "upstream_error";
            default -> status.is4xxClientError() ? "invalid_request_error" : "api_error";
        };
    }

    private static String code(HttpStatusCode status) {
        return switch (status.value()) {
            case 402 -> "budget_exceeded";
            case 422 -> "unprocessable_request";
            case 429 -> "rate_limit_exceeded";
            default -> null;
        };
    }
}
