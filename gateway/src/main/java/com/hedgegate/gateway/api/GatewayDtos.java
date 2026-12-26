package com.hedgegate.gateway.api;

import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRole;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class GatewayDtos {

    private GatewayDtos() {
    }

    public record InferenceRequest(
            @NotBlank(message = "prompt must not be blank")
            @Size(max = 32000, message = "prompt must not exceed 32000 characters")
            String prompt,

            @Size(max = 128, message = "model must not exceed 128 characters")
            String model,

            @Size(max = 128, message = "providerId must not exceed 128 characters")
            String providerId,

            @DecimalMin(value = "0.0", message = "temperature must be >= 0.0")
            @DecimalMax(value = "2.0", message = "temperature must be <= 2.0")
            Double temperature,

            @Min(value = 1, message = "maxTokens must be >= 1")
            @Max(value = 16384, message = "maxTokens must be <= 16384")
            Integer maxTokens,

            Map<String, String> metadata
    ) {}

    public record TokenUsageDto(
            int promptTokens,
            int completionTokens,
            int totalTokens
    ) {}

    public record InferenceResponse(
            String requestId,
            String correlationId,
            String providerId,
            ProviderRole providerRole,
            String model,
            String output,
            TokenUsageDto usage,
            long providerLatencyMs,
            long totalLatencyMs,
            Instant completedAt,
            boolean hedged,
            String routingDecision
    ) {}

    public record ProviderInfoDto(
            String id,
            String displayName,
            ProviderRole role,
            ProviderProtocol protocol,
            String baseUrl,
            String defaultModel,
            boolean enabled,
            boolean defaultRoute
    ) {}

    public record ProvidersResponse(
            String defaultProviderId,
            int totalProviders,
            List<ProviderInfoDto> providers
    ) {}

    public record ProviderHealthDto(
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

    public record GatewayHealthResponse(
            String status,
            int healthyProviders,
            int totalEnabledProviders,
            Instant checkedAt,
            List<ProviderHealthDto> providers
    ) {}

    public record FieldValidationError(
            String field,
            String message
    ) {}

    public record ApiErrorResponse(
            Instant timestamp,
            int status,
            String error,
            String code,
            String message,
            String path,
            String requestId,
            String correlationId,
            List<FieldValidationError> fieldErrors
    ) {}
}
