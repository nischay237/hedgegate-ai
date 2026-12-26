package com.hedgegate.gateway.hedging;

import com.hedgegate.gateway.config.HedgeGateProperties;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Lock-free Token Bucket cost guardrail capping speculative hedged requests
 * to a configurable percentage of total incoming inference traffic.
 *
 * <p>Uses fixed-point integer scaling ({@value #UNITS_PER_TOKEN} units = 1 hedge token)
 * so every incoming request accrues {@code maxBudgetPercent} units atomically via
 * {@link AtomicInteger} with zero locking.
 */
@Component
public class HedgeBudgetLimiter {

    public static final int UNITS_PER_TOKEN = 100;

    private final int maxBudgetPercent;
    private final int maxUnits;
    private final AtomicInteger scaledUnits;

    @Autowired
    public HedgeBudgetLimiter(HedgeGateProperties properties) {
        this(
                properties.getHedging().getMaxBudgetPercent(),
                properties.getHedging().getMaxTokens(),
                properties.getHedging().getInitialTokens()
        );
    }

    public HedgeBudgetLimiter(int maxBudgetPercent, int maxTokens, int initialTokens) {
        if (maxBudgetPercent < 0 || maxBudgetPercent > 100) {
            throw new IllegalArgumentException("maxBudgetPercent must be between 0 and 100");
        }
        if (maxTokens < 0) {
            throw new IllegalArgumentException("maxTokens must be >= 0");
        }
        if (initialTokens < 0) {
            throw new IllegalArgumentException("initialTokens must be >= 0");
        }
        this.maxBudgetPercent = maxBudgetPercent;
        this.maxUnits = Math.multiplyExact(maxTokens, UNITS_PER_TOKEN);
        int clampedInitial = maxBudgetPercent == 0
                ? 0
                : Math.min(this.maxUnits, Math.multiplyExact(initialTokens, UNITS_PER_TOKEN));
        this.scaledUnits = new AtomicInteger(clampedInitial);
    }

    /**
     * Accrues fractional hedge budget for one incoming inference request.
     */
    public void recordRequest() {
        if (maxBudgetPercent == 0 || maxUnits == 0) {
            return;
        }
        scaledUnits.accumulateAndGet(maxBudgetPercent, (current, delta) -> {
            int next = current + delta;
            return Math.min(maxUnits, next);
        });
    }

    /**
     * Attempts to consume one full hedge token without blocking.
     *
     * @return {@code true} if a token was available and consumed, {@code false} otherwise
     */
    public boolean tryConsume() {
        if (maxBudgetPercent == 0 || maxUnits == 0) {
            return false;
        }
        while (true) {
            int current = scaledUnits.get();
            if (current < UNITS_PER_TOKEN) {
                return false;
            }
            if (scaledUnits.compareAndSet(current, current - UNITS_PER_TOKEN)) {
                return true;
            }
        }
    }

    public double availableTokens() {
        return scaledUnits.get() / (double) UNITS_PER_TOKEN;
    }

    public int availableWholeTokens() {
        return scaledUnits.get() / UNITS_PER_TOKEN;
    }

    public int maxBudgetPercent() {
        return maxBudgetPercent;
    }

    public int maxTokens() {
        return maxUnits / UNITS_PER_TOKEN;
    }

    public void resetTokens(int tokens) {
        int clamped = maxBudgetPercent == 0
                ? 0
                : Math.max(0, Math.min(maxUnits, Math.multiplyExact(tokens, UNITS_PER_TOKEN)));
        scaledUnits.set(clamped);
    }
}
