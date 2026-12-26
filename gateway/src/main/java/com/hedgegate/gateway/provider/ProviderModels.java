package com.hedgegate.gateway.provider;

import java.time.Instant;
import java.util.Map;

public final class ProviderModels {

    private ProviderModels() {
    }

    public record ProviderInferenceCommand(
            String requestId,
            String correlationId,
            String prompt,
            String model,
            Double temperature,
            Integer maxTokens,
            Map<String, String> metadata
    ) {}

    public record ProviderTokenUsage(
            int promptTokens,
            int completionTokens,
            int totalTokens
    ) {}

    public record ProviderInferenceResult(
            String providerId,
            ProviderRole providerRole,
            String model,
            String output,
            ProviderTokenUsage usage,
            long providerLatencyMs,
            long gatewayObservedLatencyMs,
            Instant completedAt
    ) {}

    public record ProviderHealthResult(
            String providerId,
            String displayName,
            ProviderRole role,
            String baseUrl,
            boolean enabled,
            boolean healthy,
            String status,
            long checkLatencyMs,
            String detail,
            Instant checkedAt
    ) {}

    public record ProviderWireRequest(
            String requestId,
            String correlationId,
            String prompt,
            String model,
            Double temperature,
            Integer maxTokens,
            Map<String, String> metadata
    ) {}

    public record ProviderWireResponse(
            String providerName,
            String model,
            String output,
            int promptTokens,
            int completionTokens,
            long providerLatencyMs
    ) {}

    public record ProviderWireHealthResponse(
            String status,
            String providerName,
            String detail
    ) {}
}
