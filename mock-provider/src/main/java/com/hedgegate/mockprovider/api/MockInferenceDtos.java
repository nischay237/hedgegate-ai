package com.hedgegate.mockprovider.api;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;

public final class MockInferenceDtos {

    private MockInferenceDtos() {
    }

    public record MockInferenceRequest(
            String requestId,
            String correlationId,
            @NotBlank String prompt,
            String model,
            Double temperature,
            Integer maxTokens,
            Map<String, String> metadata
    ) {}

    public record MockInferenceResponse(
            String providerName,
            String model,
            String output,
            int promptTokens,
            int completionTokens,
            long providerLatencyMs
    ) {}

    public record MockHealthResponse(
            String status,
            String providerName,
            String detail
    ) {}

    public record MockConfigUpdateRequest(
            @Min(0) @Max(60000) Long baseLatencyMs,
            @Min(0) @Max(30000) Long jitterMs,
            @DecimalMin("0.0") @DecimalMax("1.0") Double failureRate,
            Boolean forceFailure,
            @Min(400) @Max(599) Integer failureHttpStatus,
            Boolean healthy,
            String responseTemplate
    ) {}
}
