package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.api.GatewayDtos.GatewayHealthResponse;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProviderHealthDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderInfoDto;
import com.hedgegate.gateway.api.GatewayDtos.ProvidersResponse;
import com.hedgegate.gateway.api.GatewayDtos.TokenUsageDto;
import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class InferenceGatewayService {

    private static final Logger log = LoggerFactory.getLogger(InferenceGatewayService.class);

    private final HedgedInferenceRouter hedgedRouter;
    private final ProviderRegistry providerRegistry;
    private final HedgeGateProperties properties;

    public InferenceGatewayService(
            HedgedInferenceRouter hedgedRouter,
            ProviderRegistry providerRegistry,
            HedgeGateProperties properties
    ) {
        this.hedgedRouter = hedgedRouter;
        this.providerRegistry = providerRegistry;
        this.properties = properties;
    }

    public Mono<InferenceResponse> executeInference(InferenceRequest request) {
        return Mono.deferContextual(ctx -> {
            String requestId = CorrelationContext.requestIdFrom(ctx);
            String correlationId = CorrelationContext.correlationIdFrom(ctx);
            long startedNanos = System.nanoTime();

            ProviderInferenceCommand command = new ProviderInferenceCommand(
                    requestId,
                    correlationId,
                    request.prompt(),
                    request.model(),
                    request.temperature(),
                    request.maxTokens(),
                    request.metadata() == null ? Map.of() : Map.copyOf(request.metadata())
            );

            return hedgedRouter.execute(request.providerId(), command)
                    .map(outcome -> {
                        ProviderInferenceResult result = outcome.result();
                        long totalLatencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                        log.info(
                                "Completed inference requestId={} correlationId={} providerId={} hedged={} decision={} totalLatencyMs={}",
                                requestId,
                                correlationId,
                                result.providerId(),
                                outcome.hedged(),
                                outcome.routingDecision(),
                                totalLatencyMs
                        );
                        return new InferenceResponse(
                                requestId,
                                correlationId,
                                result.providerId(),
                                result.providerRole(),
                                result.model(),
                                result.output(),
                                new TokenUsageDto(
                                        result.usage().promptTokens(),
                                        result.usage().completionTokens(),
                                        result.usage().totalTokens()
                                ),
                                result.providerLatencyMs(),
                                totalLatencyMs,
                                result.completedAt(),
                                outcome.hedged(),
                                outcome.routingDecision()
                        );
                    });
        });
    }

    public Mono<ProvidersResponse> listProviders() {
        String defaultId = properties.getRouting().getDefaultProviderId();
        List<ProviderInfoDto> list = providerRegistry.findAll().stream()
                .map(p -> new ProviderInfoDto(
                        p.id(),
                        p.displayName(),
                        p.role(),
                        p.protocol(),
                        p.baseUrl(),
                        p.defaultModel(),
                        p.enabled(),
                        p.id().equals(defaultId)
                ))
                .toList();
        return Mono.just(new ProvidersResponse(defaultId, list.size(), list));
    }

    public Mono<GatewayHealthResponse> checkGatewayHealth() {
        return Flux.fromIterable(providerRegistry.findAll())
                .flatMapSequential(InferenceProvider::checkHealth)
                .map(this::toHealthDto)
                .collectList()
                .map(providerHealths -> {
                    int totalEnabled = (int) providerHealths.stream().filter(ProviderHealthDto::enabled).count();
                    int healthyCount = (int) providerHealths.stream()
                            .filter(p -> p.enabled() && p.healthy())
                            .count();

                    String overallStatus;
                    if (totalEnabled == 0 || healthyCount == 0) {
                        overallStatus = "DOWN";
                    } else if (healthyCount < totalEnabled) {
                        overallStatus = "DEGRADED";
                    } else {
                        overallStatus = "UP";
                    }

                    return new GatewayHealthResponse(
                            overallStatus,
                            healthyCount,
                            totalEnabled,
                            Instant.now(),
                            providerHealths
                    );
                });
    }

    private ProviderHealthDto toHealthDto(ProviderHealthResult result) {
        return new ProviderHealthDto(
                result.providerId(),
                result.displayName(),
                result.role(),
                result.baseUrl(),
                result.enabled(),
                result.healthy(),
                result.status(),
                result.checkLatencyMs(),
                result.detail(),
                result.checkedAt()
        );
    }
}
