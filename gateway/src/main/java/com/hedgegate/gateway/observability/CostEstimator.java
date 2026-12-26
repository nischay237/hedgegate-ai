package com.hedgegate.gateway.observability;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Deterministic token-based cost estimator.
 * Produces estimated USD figures for budgeting and analytics; never represents
 * confirmed upstream vendor billing.
 */
@Component
public class CostEstimator {

    public record ModelRate(double inputPerMillionUsd, double outputPerMillionUsd) {}

    private static final ModelRate DEFAULT_RATE = new ModelRate(0.25, 1.00);

    private static final Map<String, ModelRate> MODEL_RATES = Map.ofEntries(
            Map.entry("gpt-4o-mini", new ModelRate(0.15, 0.60)),
            Map.entry("gpt-4o", new ModelRate(2.50, 10.00)),
            Map.entry("gpt-4.1-mini", new ModelRate(0.40, 1.60)),
            Map.entry("gpt-4.1", new ModelRate(2.00, 8.00)),
            Map.entry("llama-3.1-8b-instant", new ModelRate(0.05, 0.08)),
            Map.entry("llama-3.3-70b-versatile", new ModelRate(0.59, 0.79)),
            Map.entry("claude-3-5-haiku", new ModelRate(0.80, 4.00)),
            Map.entry("hedgegate-gpt-primary", new ModelRate(0.15, 0.60)),
            Map.entry("hedgegate-claude-backup", new ModelRate(0.20, 0.80))
    );

    public double estimateUsd(String model, int promptTokens, int completionTokens) {
        ModelRate rate = resolveRate(model);
        double inputCost = (Math.max(0, promptTokens) / 1_000_000.0) * rate.inputPerMillionUsd();
        double outputCost = (Math.max(0, completionTokens) / 1_000_000.0) * rate.outputPerMillionUsd();
        return BigDecimal.valueOf(inputCost + outputCost)
                .setScale(6, RoundingMode.HALF_UP)
                .doubleValue();
    }

    public ModelRate resolveRate(String model) {
        if (model == null || model.isBlank()) {
            return DEFAULT_RATE;
        }
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, ModelRate> entry : MODEL_RATES.entrySet()) {
            if (normalized.equals(entry.getKey()) || normalized.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return DEFAULT_RATE;
    }
}
