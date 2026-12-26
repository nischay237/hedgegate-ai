package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import java.util.List;

public record RoutedInferenceOutcome(
        ProviderInferenceResult result,
        boolean hedged,
        String routingDecision,
        List<RoutingTimelineEvent> timeline
) {
    public RoutedInferenceOutcome(
            ProviderInferenceResult result,
            boolean hedged,
            String routingDecision
    ) {
        this(result, hedged, routingDecision, List.of());
    }
}
