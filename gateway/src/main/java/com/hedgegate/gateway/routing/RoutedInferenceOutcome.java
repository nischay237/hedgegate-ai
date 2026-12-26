package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;

public record RoutedInferenceOutcome(
        ProviderInferenceResult result,
        boolean hedged,
        String routingDecision
) {}
