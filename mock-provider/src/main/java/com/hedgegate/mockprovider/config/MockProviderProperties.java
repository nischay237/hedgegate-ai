package com.hedgegate.mockprovider.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "mock.provider")
public class MockProviderProperties {

    @NotBlank
    private String name = "mock-primary";

    @NotBlank
    private String defaultModel = "hedgegate-mock-v1";

    @Min(0)
    @Max(60000)
    private long baseLatencyMs = 80;

    @Min(0)
    @Max(30000)
    private long jitterMs = 20;

    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double failureRate = 0.0;

    private boolean forceFailure = false;

    @Min(400)
    @Max(599)
    private int failureHttpStatus = 503;

    private boolean healthy = true;

    @NotBlank
    private String responseTemplate = "[{provider}] Processed prompt: {prompt}";

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDefaultModel() {
        return defaultModel;
    }

    public void setDefaultModel(String defaultModel) {
        this.defaultModel = defaultModel;
    }

    public long getBaseLatencyMs() {
        return baseLatencyMs;
    }

    public void setBaseLatencyMs(long baseLatencyMs) {
        this.baseLatencyMs = baseLatencyMs;
    }

    public long getJitterMs() {
        return jitterMs;
    }

    public void setJitterMs(long jitterMs) {
        this.jitterMs = jitterMs;
    }

    public double getFailureRate() {
        return failureRate;
    }

    public void setFailureRate(double failureRate) {
        this.failureRate = failureRate;
    }

    public boolean isForceFailure() {
        return forceFailure;
    }

    public void setForceFailure(boolean forceFailure) {
        this.forceFailure = forceFailure;
    }

    public int getFailureHttpStatus() {
        return failureHttpStatus;
    }

    public void setFailureHttpStatus(int failureHttpStatus) {
        this.failureHttpStatus = failureHttpStatus;
    }

    public boolean isHealthy() {
        return healthy;
    }

    public void setHealthy(boolean healthy) {
        this.healthy = healthy;
    }

    public String getResponseTemplate() {
        return responseTemplate;
    }

    public void setResponseTemplate(String responseTemplate) {
        this.responseTemplate = responseTemplate;
    }
}
