package com.hedgegate.mockprovider.config;

import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

@Component
public class MockProviderRuntimeConfig {

    public record Snapshot(
            String name,
            String defaultModel,
            long baseLatencyMs,
            long jitterMs,
            double failureRate,
            boolean forceFailure,
            int failureHttpStatus,
            boolean healthy,
            String responseTemplate
    ) {}

    private final AtomicReference<Snapshot> current;

    public MockProviderRuntimeConfig(MockProviderProperties props) {
        this.current = new AtomicReference<>(new Snapshot(
                props.getName(),
                props.getDefaultModel(),
                props.getBaseLatencyMs(),
                props.getJitterMs(),
                props.getFailureRate(),
                props.isForceFailure(),
                props.getFailureHttpStatus(),
                props.isHealthy(),
                props.getResponseTemplate()
        ));
    }

    public Snapshot get() {
        return current.get();
    }

    public Snapshot update(
            Long baseLatencyMs,
            Long jitterMs,
            Double failureRate,
            Boolean forceFailure,
            Integer failureHttpStatus,
            Boolean healthy,
            String responseTemplate
    ) {
        return current.updateAndGet(prev -> new Snapshot(
                prev.name(),
                prev.defaultModel(),
                baseLatencyMs != null ? baseLatencyMs : prev.baseLatencyMs(),
                jitterMs != null ? jitterMs : prev.jitterMs(),
                failureRate != null ? failureRate : prev.failureRate(),
                forceFailure != null ? forceFailure : prev.forceFailure(),
                failureHttpStatus != null ? failureHttpStatus : prev.failureHttpStatus(),
                healthy != null ? healthy : prev.healthy(),
                (responseTemplate != null && !responseTemplate.isBlank()) ? responseTemplate : prev.responseTemplate()
        ));
    }
}
