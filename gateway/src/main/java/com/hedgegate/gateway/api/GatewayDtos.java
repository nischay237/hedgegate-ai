package com.hedgegate.gateway.api;

import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRole;
import com.hedgegate.gateway.routing.RoutingTimelineEvent;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
            String routingDecision,
            double estimatedCostUsd,
            List<RoutingTimelineEvent> timeline
    ) {}

    public record ProviderInfoDto(
            String id,
            String displayName,
            ProviderRole role,
            ProviderProtocol protocol,
            String baseUrl,
            String inferencePath,
            String healthPath,
            String defaultModel,
            long connectTimeoutMs,
            long responseTimeoutMs,
            int priority,
            boolean enabled,
            boolean defaultRoute,
            boolean apiKeyConfigured,
            String apiKeyMasked
    ) {}

    public record ProvidersResponse(
            String defaultProviderId,
            int totalProviders,
            List<ProviderInfoDto> providers
    ) {}

    public record ProviderUpsertRequest(
            @NotBlank(message = "Provider ID is required")
            @Size(max = 64, message = "Provider ID must not exceed 64 characters")
            String id,

            @NotBlank(message = "Display name is required")
            @Size(max = 100)
            String displayName,

            @NotNull(message = "Role is required")
            ProviderRole role,

            @NotNull(message = "Protocol is required")
            ProviderProtocol protocol,

            @NotBlank(message = "Base URL is required")
            String baseUrl,

            String inferencePath,
            String healthPath,

            @NotBlank(message = "Default model is required")
            String defaultModel,

            String apiKey,

            @Min(value = 100, message = "connectTimeoutMs must be >= 100")
            @Max(value = 30000, message = "connectTimeoutMs must be <= 30000")
            Long connectTimeoutMs,

            @Min(value = 200, message = "responseTimeoutMs must be >= 200")
            @Max(value = 120000, message = "responseTimeoutMs must be <= 120000")
            Long responseTimeoutMs,

            @Min(value = 1, message = "priority must be >= 1")
            @Max(value = 100, message = "priority must be <= 100")
            Integer priority,

            Boolean enabled
    ) {}

    public record CreateApiKeyRequest(
            @NotBlank(message = "Key name is required")
            @Size(max = 80, message = "Key name must not exceed 80 characters")
            String name,

            Set<String> permissions,

            @Min(value = 1, message = "expiresInDays must be >= 1")
            @Max(value = 3650, message = "expiresInDays must be <= 3650")
            Integer expiresInDays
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
