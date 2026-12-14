package com.arbiter.gateway;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record LedgerEvent(String requestId, Map<String, Object> payload) {
    public LedgerEvent {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId is required");
        }
        if (payload == null) {
            throw new IllegalArgumentException("payload is required");
        }
        // Schema fields such as "gpu" are legitimately null, which Map.copyOf rejects.
        payload = Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }
}
