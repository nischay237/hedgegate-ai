package com.hedgegate.gateway.observability;

import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.provider.ProviderRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class GatewayMetrics {

    public static final String REQUESTS_TOTAL = "hedgegate.requests.total";
    public static final String HEDGE_TRIGGERED = "hedgegate.hedge.triggered";
    public static final String HEDGE_SKIPPED_BUDGET = "hedgegate.hedge.skipped.budget";
    public static final String WINNER = "hedgegate.winner";
    public static final String PRIMARY_ERRORS = "hedgegate.primary.errors";
    public static final String BUDGET_TOKENS_AVAILABLE = "hedgegate.budget.tokens.available";

    private final Counter requestsTotal;
    private final Counter hedgeTriggered;
    private final Counter hedgeSkippedBudget;
    private final Counter primaryWinner;
    private final Counter backupWinner;
    private final Counter primaryErrors;

    public GatewayMetrics(MeterRegistry meterRegistry, HedgeBudgetLimiter budgetLimiter) {
        this.requestsTotal = Counter.builder(REQUESTS_TOTAL)
                .description("Total inference requests received by HedgeGate")
                .register(meterRegistry);

        this.hedgeTriggered = Counter.builder(HEDGE_TRIGGERED)
                .description("Total speculative hedged backup requests dispatched")
                .register(meterRegistry);

        this.hedgeSkippedBudget = Counter.builder(HEDGE_SKIPPED_BUDGET)
                .description("Total hedged backup requests skipped due to exhausted token budget")
                .register(meterRegistry);

        this.primaryWinner = Counter.builder(WINNER)
                .description("Winning inference provider count")
                .tag("provider", "primary")
                .register(meterRegistry);

        this.backupWinner = Counter.builder(WINNER)
                .description("Winning inference provider count")
                .tag("provider", "backup")
                .register(meterRegistry);

        this.primaryErrors = Counter.builder(PRIMARY_ERRORS)
                .description("Total primary inference provider errors triggering failover")
                .register(meterRegistry);

        Gauge.builder(BUDGET_TOKENS_AVAILABLE, budgetLimiter, HedgeBudgetLimiter::availableTokens)
                .description("Current available speculative hedge tokens")
                .register(meterRegistry);
    }

    public void recordRequest() {
        requestsTotal.increment();
    }

    public void recordHedgeTriggered() {
        hedgeTriggered.increment();
    }

    public void recordHedgeSkippedBudget() {
        hedgeSkippedBudget.increment();
    }

    public void recordWinner(ProviderRole role) {
        if (role == ProviderRole.BACKUP) {
            backupWinner.increment();
        } else {
            primaryWinner.increment();
        }
    }

    public void recordPrimaryError() {
        primaryErrors.increment();
    }
}
