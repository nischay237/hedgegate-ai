package com.hedgegate.gateway.routing;

public record RoutingTimelineEvent(
        long offsetMs,
        String stage,
        String providerId,
        String detail
) {}
