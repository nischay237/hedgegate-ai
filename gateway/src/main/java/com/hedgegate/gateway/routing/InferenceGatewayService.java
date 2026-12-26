package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.api.GatewayDtos.GatewayHealthResponse;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProviderHealthDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderInfoDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderUpsertRequest;
import com.hedgegate.gateway.api.GatewayDtos.ProvidersResponse;
import com.hedgegate.gateway.api.GatewayDtos.TokenUsageDto;
import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.hedging.HedgingPolicyStore;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.observability.CostEstimator;
import com.hedgegate.gateway.observability.RequestTelemetryStore;
import com.hedgegate.gateway.observability.RequestTelemetryStore.RequestLogRecord;
import com.hedgegate.gateway.observability.SecretRedactor;
import com.hedgegate.gateway.provider.BackupProvider;
import com.hedgegate.gateway.provider.HttpInferenceClient;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.OpenAiCompatibleClient;
import com.hedgegate.gateway.provider.OpenAiCompatibleInferenceProvider;
import com.hedgegate.gateway.provider.PrimaryProvider;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRegistry;
import com.hedgegate.gateway.provider.ProviderRegistry.ProviderMetadata;
import com.hedgegate.gateway.provider.ProviderRole;
import com.hedgegate.gateway.security.ApiKeyService;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class InferenceGatewayService {

    private static final Logger log = LoggerFactory.getLogger(InferenceGatewayService.class);

    private final HedgedInferenceRouter hedgedRouter;
    private final ProviderRegistry providerRegistry;
    private final HedgeGateProperties properties;
    private final HedgingPolicyStore policyStore;
    private final HttpInferenceClient httpInferenceClient;
    private final OpenAiCompatibleClient openAiCompatibleClient;
    private final CostEstimator costEstimator;
    private final RequestTelemetryStore telemetryStore;
    private final ApiKeyService apiKeyService;

    public InferenceGatewayService(
            HedgedInferenceRouter hedgedRouter,
            ProviderRegistry providerRegistry,
            HedgeGateProperties properties,
            HedgingPolicyStore policyStore,
            HttpInferenceClient httpInferenceClient,
            OpenAiCompatibleClient openAiCompatibleClient,
            CostEstimator costEstimator,
            RequestTelemetryStore telemetryStore,
            ApiKeyService apiKeyService
    ) {
        this.hedgedRouter = hedgedRouter;
        this.providerRegistry = providerRegistry;
        this.properties = properties;
        this.policyStore = policyStore;
        this.httpInferenceClient = httpInferenceClient;
        this.openAiCompatibleClient = openAiCompatibleClient;
        this.costEstimator = costEstimator;
        this.telemetryStore = telemetryStore;
        this.apiKeyService = apiKeyService;
    }

    public Mono<InferenceResponse> executeInference(InferenceRequest request) {
        return executeInference(request, null);
    }

    public Mono<InferenceResponse> executeInference(InferenceRequest request, String rawApiKeyHeader) {
        return Mono.deferContextual(ctx -> {
            String requestId = CorrelationContext.requestIdFrom(ctx);
            String correlationId = CorrelationContext.correlationIdFrom(ctx);
            long startedNanos = System.nanoTime();

            String authenticatedKeyId = null;
            if (rawApiKeyHeader != null && !rawApiKeyHeader.isBlank()) {
                Optional<String> validKey = apiKeyService.validateActiveKey(rawApiKeyHeader);
                if (validKey.isEmpty()) {
                    return Mono.error(new ResponseStatusException(
                            HttpStatus.UNAUTHORIZED,
                            "Invalid, expired, or revoked X-API-Key"
                    ));
                }
                authenticatedKeyId = validKey.get();
            }
            final String resolvedApiKeyId = authenticatedKeyId;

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
                        double estimatedCost = costEstimator.estimateUsd(
                                result.model(),
                                result.usage().promptTokens(),
                                result.usage().completionTokens()
                        );

                        telemetryStore.record(new RequestLogRecord(
                                requestId,
                                correlationId,
                                result.completedAt(),
                                "SUCCESS",
                                200,
                                result.providerId(),
                                result.providerRole().name(),
                                result.model(),
                                totalLatencyMs,
                                result.usage().promptTokens(),
                                result.usage().completionTokens(),
                                result.usage().totalTokens(),
                                estimatedCost,
                                outcome.hedged(),
                                outcome.routingDecision(),
                                resolvedApiKeyId,
                                null,
                                null,
                                outcome.timeline()
                        ));
                        apiKeyService.recordUsage(resolvedApiKeyId, estimatedCost);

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
                                outcome.routingDecision(),
                                estimatedCost,
                                outcome.timeline()
                        );
                    })
                    .doOnError(ex -> {
                        long totalLatencyMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                        int httpStatus = 500;
                        String errorCode = "INTERNAL_GATEWAY_ERROR";
                        String providerId = request.providerId() != null ? request.providerId() : policyStore.get().primaryProviderId();
                        if (ex instanceof ProviderInvocationException pie) {
                            httpStatus = pie.getStatus().value();
                            errorCode = pie.getErrorCode();
                            providerId = pie.getProviderId();
                        }
                        telemetryStore.record(new RequestLogRecord(
                                requestId,
                                correlationId,
                                Instant.now(),
                                "ERROR",
                                httpStatus,
                                providerId,
                                "UNKNOWN",
                                request.model() != null ? request.model() : "default",
                                totalLatencyMs,
                                0,
                                0,
                                0,
                                0.0,
                                false,
                                "FAILED",
                                resolvedApiKeyId,
                                errorCode,
                                SecretRedactor.redact(ex.getMessage()),
                                List.of(new RoutingTimelineEvent(totalLatencyMs, "REQUEST_FAILED", providerId, errorCode))
                        ));
                    });
        });
    }

    public Mono<ProvidersResponse> listProviders() {
        String defaultId = policyStore.get().primaryProviderId();
        if (defaultId == null || defaultId.isBlank()) {
            defaultId = properties.getRouting().getDefaultProviderId();
        }
        final String effectiveDefaultId = defaultId;
        List<ProviderInfoDto> list = providerRegistry.findAll().stream()
                .map(p -> toProviderInfoDto(p, effectiveDefaultId))
                .toList();
        return Mono.just(new ProvidersResponse(effectiveDefaultId, list.size(), list));
    }

    public Mono<ProviderInfoDto> upsertProvider(ProviderUpsertRequest req, boolean preserveSecretIfBlank) {
        validateBaseUrl(req.baseUrl());
        String id = req.id().trim();

        ProviderEndpointConfig cfg = new ProviderEndpointConfig();
        cfg.setId(id);
        cfg.setDisplayName(req.displayName().trim());
        cfg.setProtocol(req.protocol());
        cfg.setBaseUrl(req.baseUrl().trim());
        cfg.setDefaultModel(req.defaultModel().trim());

        String defaultInferPath = req.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/chat/completions" : "/v1/infer";
        String defaultHealthPath = req.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/models" : "/health";
        cfg.setInferencePath(req.inferencePath() == null || req.inferencePath().isBlank() ? defaultInferPath : req.inferencePath().trim());
        cfg.setHealthPath(req.healthPath() == null || req.healthPath().isBlank() ? defaultHealthPath : req.healthPath().trim());

        String incomingKey = req.apiKey() == null ? "" : req.apiKey().trim();
        if (incomingKey.isEmpty() && preserveSecretIfBlank) {
            cfg.setApiKey(providerRegistry.getStoredSecretOrEmpty(id));
        } else {
            cfg.setApiKey(incomingKey);
        }

        cfg.setConnectTimeout(Duration.ofMillis(req.connectTimeoutMs() != null ? req.connectTimeoutMs() : 2000L));
        cfg.setResponseTimeout(Duration.ofMillis(req.responseTimeoutMs() != null ? req.responseTimeoutMs() : 10000L));
        cfg.setEnabled(req.enabled() == null || req.enabled());

        InferenceProvider provider;
        if (req.protocol() == ProviderProtocol.OPENAI_COMPATIBLE) {
            provider = new OpenAiCompatibleInferenceProvider(cfg, req.role(), openAiCompatibleClient);
        } else if (req.role() == ProviderRole.BACKUP) {
            provider = new BackupProvider(cfg, httpInferenceClient);
        } else {
            provider = new PrimaryProvider(cfg, httpInferenceClient);
        }

        int priority = req.priority() != null ? req.priority() : (req.role() == ProviderRole.PRIMARY ? 1 : 2);
        providerRegistry.upsert(provider, cfg, req.role(), priority, preserveSecretIfBlank);
        return Mono.just(toProviderInfoDto(provider, policyStore.get().primaryProviderId()));
    }

    public Mono<Void> deleteProvider(String providerId) {
        if (providerRegistry.findAll().size() <= 1) {
            return Mono.error(new IllegalArgumentException("At least one inference provider must remain configured"));
        }
        boolean removed = providerRegistry.remove(providerId);
        if (!removed) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider not found: " + providerId));
        }
        return Mono.empty();
    }

    public Mono<ProviderHealthDto> testProviderConnection(String providerId) {
        InferenceProvider provider = providerRegistry.getRequired(providerId);
        return provider.checkHealth().map(this::toHealthDto);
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

    private void validateBaseUrl(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
                throw new IllegalArgumentException("Base URL must be a valid http:// or https:// URL with host");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid baseUrl: " + ex.getMessage());
        }
    }

    private ProviderInfoDto toProviderInfoDto(InferenceProvider p, String defaultId) {
        Optional<ProviderMetadata> metaOpt = providerRegistry.findMetadata(p.id());
        if (metaOpt.isPresent()) {
            ProviderMetadata m = metaOpt.get();
            return new ProviderInfoDto(
                    m.id(),
                    m.displayName(),
                    m.role(),
                    m.protocol(),
                    m.baseUrl(),
                    m.inferencePath(),
                    m.healthPath(),
                    m.defaultModel(),
                    m.connectTimeoutMs(),
                    m.responseTimeoutMs(),
                    m.priority(),
                    m.enabled(),
                    m.id().equals(defaultId),
                    m.apiKeyConfigured(),
                    m.apiKeyMasked()
            );
        }
        return new ProviderInfoDto(
                p.id(),
                p.displayName(),
                p.role(),
                p.protocol(),
                p.baseUrl(),
                p.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/chat/completions" : "/v1/infer",
                p.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/models" : "/health",
                p.defaultModel(),
                2000L,
                10000L,
                p.role() == ProviderRole.PRIMARY ? 1 : 2,
                p.enabled(),
                p.id().equals(defaultId),
                false,
                ""
        );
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
