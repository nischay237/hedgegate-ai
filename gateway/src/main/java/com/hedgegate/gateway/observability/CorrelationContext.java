package com.hedgegate.gateway.observability;

import java.util.UUID;
import reactor.util.context.ContextView;

public final class CorrelationContext {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    public static final String HEDGEGATE_PROVIDER_HEADER = "X-HedgeGate-Provider";
    public static final String HEDGEGATE_HEDGED_HEADER = "X-HedgeGate-Hedged";

    public static final String REQUEST_ID_ATTR = "hedgegate.requestId";
    public static final String CORRELATION_ID_ATTR = "hedgegate.correlationId";

    private CorrelationContext() {
    }

    public static String resolveOrGenerate(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String sanitized = headerValue.trim();
        return sanitized.length() > 128 ? sanitized.substring(0, 128) : sanitized;
    }

    public static String requestIdFrom(ContextView contextView) {
        return contextView.getOrDefault(REQUEST_ID_ATTR, UUID.randomUUID().toString());
    }

    public static String correlationIdFrom(ContextView contextView) {
        return contextView.getOrDefault(CORRELATION_ID_ATTR, UUID.randomUUID().toString());
    }
}
