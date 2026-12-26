package com.hedgegate.gateway.api;

import com.hedgegate.gateway.api.GatewayDtos.CreateApiKeyRequest;
import com.hedgegate.gateway.api.GatewayDtos.ProviderHealthDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderInfoDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderUpsertRequest;
import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.hedging.HedgingPolicyStore;
import com.hedgegate.gateway.hedging.HedgingPolicyStore.HedgingPolicy;
import com.hedgegate.gateway.observability.RequestTelemetryStore;
import com.hedgegate.gateway.observability.RequestTelemetryStore.GatewaySettings;
import com.hedgegate.gateway.observability.RequestTelemetryStore.OverviewSnapshot;
import com.hedgegate.gateway.observability.RequestTelemetryStore.RequestLogRecord;
import com.hedgegate.gateway.observability.RequestTelemetryStore.UsageSnapshot;
import com.hedgegate.gateway.routing.InferenceGatewayService;
import com.hedgegate.gateway.security.ApiKeyService;
import com.hedgegate.gateway.security.ApiKeyService.ApiKeySummary;
import com.hedgegate.gateway.security.ApiKeyService.CreatedApiKey;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/**
 * Control-plane REST API backing the HedgeGate AI developer dashboard:
 * Provider CRUD & connectivity tests, Hedging policy management, API Keys,
 * Overview/Usage analytics, Request logs, and Gateway settings.
 */
@RestController
@RequestMapping("/api/v1")
public class ControlPlaneController {

    private final InferenceGatewayService gatewayService;
    private final HedgingPolicyStore hedgingPolicyStore;
    private final HedgeBudgetLimiter budgetLimiter;
    private final ApiKeyService apiKeyService;
    private final RequestTelemetryStore telemetryStore;

    public ControlPlaneController(
            InferenceGatewayService gatewayService,
            HedgingPolicyStore hedgingPolicyStore,
            HedgeBudgetLimiter budgetLimiter,
            ApiKeyService apiKeyService,
            RequestTelemetryStore telemetryStore
    ) {
        this.gatewayService = gatewayService;
        this.hedgingPolicyStore = hedgingPolicyStore;
        this.budgetLimiter = budgetLimiter;
        this.apiKeyService = apiKeyService;
        this.telemetryStore = telemetryStore;
    }

    // --- Providers ---

    @PostMapping("/providers")
    public Mono<ResponseEntity<ProviderInfoDto>> createProvider(@Valid @RequestBody ProviderUpsertRequest request) {
        return gatewayService.upsertProvider(request, false)
                .map(dto -> ResponseEntity.status(HttpStatus.CREATED).body(dto));
    }

    @PutMapping("/providers/{id}")
    public Mono<ResponseEntity<ProviderInfoDto>> updateProvider(
            @PathVariable String id,
            @Valid @RequestBody ProviderUpsertRequest request
    ) {
        ProviderUpsertRequest normalized = new ProviderUpsertRequest(
                id,
                request.displayName(),
                request.role(),
                request.protocol(),
                request.baseUrl(),
                request.inferencePath(),
                request.healthPath(),
                request.defaultModel(),
                request.apiKey(),
                request.connectTimeoutMs(),
                request.responseTimeoutMs(),
                request.priority(),
                request.enabled()
        );
        return gatewayService.upsertProvider(normalized, true)
                .map(ResponseEntity::ok);
    }

    @DeleteMapping("/providers/{id}")
    public Mono<ResponseEntity<Void>> deleteProvider(@PathVariable String id) {
        return gatewayService.deleteProvider(id)
                .thenReturn(ResponseEntity.noContent().build());
    }

    @PostMapping("/providers/{id}/test")
    public Mono<ResponseEntity<ProviderHealthDto>> testProvider(@PathVariable String id) {
        return gatewayService.testProviderConnection(id)
                .map(ResponseEntity::ok);
    }

    // --- Hedging Policy ---

    @GetMapping("/hedging/policy")
    public Mono<ResponseEntity<HedgingPolicy>> getHedgingPolicy() {
        return Mono.just(ResponseEntity.ok(hedgingPolicyStore.get()));
    }

    @PutMapping("/hedging/policy")
    public Mono<ResponseEntity<HedgingPolicy>> updateHedgingPolicy(@RequestBody HedgingPolicy policy) {
        HedgingPolicy saved = hedgingPolicyStore.update(policy);
        budgetLimiter.reconfigure(saved.maxBudgetPercent(), saved.maxTokens());
        return Mono.just(ResponseEntity.ok(saved));
    }

    // --- API Keys ---

    @GetMapping("/api-keys")
    public Mono<ResponseEntity<List<ApiKeySummary>>> listApiKeys() {
        return Mono.just(ResponseEntity.ok(apiKeyService.listKeys()));
    }

    @PostMapping("/api-keys")
    public Mono<ResponseEntity<CreatedApiKey>> createApiKey(@Valid @RequestBody CreateApiKeyRequest request) {
        CreatedApiKey created = apiKeyService.createKey(
                request.name(),
                request.permissions(),
                request.expiresInDays()
        );
        return Mono.just(ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    @DeleteMapping("/api-keys/{id}")
    public Mono<ResponseEntity<ApiKeySummary>> revokeApiKey(@PathVariable String id) {
        return apiKeyService.revokeKey(id)
                .map(ResponseEntity::ok)
                .map(Mono::just)
                .orElseGet(() -> Mono.error(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "API key not found: " + id)));
    }

    // --- Analytics & Logs ---

    @GetMapping("/analytics/overview")
    public Mono<ResponseEntity<OverviewSnapshot>> getOverview(
            @RequestParam(defaultValue = "24h") String range
    ) {
        return Mono.just(ResponseEntity.ok(telemetryStore.getOverview(range)));
    }

    @GetMapping("/analytics/usage")
    public Mono<ResponseEntity<UsageSnapshot>> getUsage(
            @RequestParam(defaultValue = "30d") String range,
            @RequestParam(required = false) String providerId,
            @RequestParam(required = false) String model
    ) {
        return Mono.just(ResponseEntity.ok(telemetryStore.getUsage(range, providerId, model)));
    }

    @GetMapping("/logs")
    public Mono<ResponseEntity<List<RequestLogRecord>>> listLogs(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String providerId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "24h") String range,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return Mono.just(ResponseEntity.ok(telemetryStore.queryLogs(search, providerId, status, range, limit)));
    }

    @GetMapping("/logs/{requestId}")
    public Mono<ResponseEntity<RequestLogRecord>> getLog(@PathVariable String requestId) {
        return telemetryStore.findByRequestId(requestId)
                .map(ResponseEntity::ok)
                .map(Mono::just)
                .orElseGet(() -> Mono.error(new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Request log not found: " + requestId)));
    }

    // --- Settings ---

    @GetMapping("/settings")
    public Mono<ResponseEntity<GatewaySettings>> getSettings() {
        return Mono.just(ResponseEntity.ok(telemetryStore.getSettings()));
    }

    @PutMapping("/settings")
    public Mono<ResponseEntity<GatewaySettings>> updateSettings(@RequestBody GatewaySettings next) {
        return Mono.just(ResponseEntity.ok(telemetryStore.updateSettings(next)));
    }
}
