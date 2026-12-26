package com.hedgegate.gateway.hedging;

import com.hedgegate.gateway.config.HedgeGateProperties;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Thread-safe runtime store for Simple & Advanced hedging policies.
 * Initialized from {@link HedgeGateProperties} and dynamically read on every request.
 */
@Component
public class HedgingPolicyStore {

    public record HedgingPolicy(
            boolean enabled,
            String primaryProviderId,
            String backupProviderId,
            long delayMs,
            long timeoutMs,
            int maxBudgetPercent,
            int maxTokens,
            boolean adaptiveEnabled,
            long adaptiveP95ThresholdMs,
            int providerConcurrencyLimit,
            int maxRetries,
            int circuitBreakerFailureRateThreshold,
            int circuitBreakerSlidingWindowSize,
            int circuitBreakerOpenWaitSeconds,
            boolean fallbackOnPrimaryError
    ) {}

    private final AtomicReference<HedgingPolicy> current;

    public HedgingPolicyStore(HedgeGateProperties properties) {
        HedgeGateProperties.HedgingProperties h = properties.getHedging();
        this.current = new AtomicReference<>(new HedgingPolicy(
                h.isEnabled(),
                properties.getRouting().getDefaultProviderId(),
                properties.getProviders().getBackup().getId(),
                h.getDelayMs(),
                h.getTimeoutMs(),
                h.getMaxBudgetPercent(),
                h.getMaxTokens(),
                false,
                400L,
                100,
                0,
                50,
                20,
                10,
                true
        ));
    }

    public HedgingPolicy get() {
        return current.get();
    }

    public HedgingPolicy update(HedgingPolicy next) {
        validate(next);
        current.set(next);
        return next;
    }

    public void validate(HedgingPolicy policy) {
        if (policy.delayMs() < 10 || policy.delayMs() > 30000) {
            throw new IllegalArgumentException("Hedge delay must be between 10ms and 30000ms");
        }
        if (policy.timeoutMs() < 50 || policy.timeoutMs() > 120000) {
            throw new IllegalArgumentException("Overall timeout must be between 50ms and 120000ms");
        }
        if (policy.enabled() && policy.delayMs() >= policy.timeoutMs()) {
            throw new IllegalArgumentException("Hedge delay must be strictly less than overall timeout");
        }
        if (policy.maxBudgetPercent() < 0 || policy.maxBudgetPercent() > 100) {
            throw new IllegalArgumentException("Max hedge budget percentage must be between 0 and 100");
        }
        if (policy.maxTokens() < 0 || policy.maxTokens() > 10000) {
            throw new IllegalArgumentException("Max budget tokens must be between 0 and 10000");
        }
        if (policy.enabled()
                && policy.primaryProviderId() != null
                && policy.backupProviderId() != null
                && !policy.primaryProviderId().isBlank()
                && policy.primaryProviderId().equals(policy.backupProviderId())) {
            throw new IllegalArgumentException("Primary and backup providers must be distinct when hedging is enabled");
        }
        if (policy.circuitBreakerFailureRateThreshold() < 1 || policy.circuitBreakerFailureRateThreshold() > 100) {
            throw new IllegalArgumentException("Circuit breaker failure threshold must be between 1% and 100%");
        }
        if (policy.circuitBreakerSlidingWindowSize() < 2 || policy.circuitBreakerSlidingWindowSize() > 500) {
            throw new IllegalArgumentException("Circuit breaker sliding window size must be between 2 and 500");
        }
    }
}
