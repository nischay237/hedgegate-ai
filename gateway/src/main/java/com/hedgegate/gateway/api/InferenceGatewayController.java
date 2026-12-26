package com.hedgegate.gateway.api;

import com.hedgegate.gateway.api.GatewayDtos.GatewayHealthResponse;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProvidersResponse;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.routing.InferenceGatewayService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/v1")
public class InferenceGatewayController {

    private final InferenceGatewayService gatewayService;

    public InferenceGatewayController(InferenceGatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    @PostMapping("/inference")
    public Mono<ResponseEntity<InferenceResponse>> infer(
            @Valid @RequestBody InferenceRequest request,
            @RequestHeader(value = "X-API-Key", required = false) String apiKey
    ) {
        return gatewayService.executeInference(request, apiKey)
                .map(response -> ResponseEntity.ok()
                        .header(CorrelationContext.HEDGEGATE_PROVIDER_HEADER, response.providerId())
                        .header(CorrelationContext.HEDGEGATE_HEDGED_HEADER, String.valueOf(response.hedged()))
                        .body(response));
    }

    @GetMapping("/providers")
    public Mono<ResponseEntity<ProvidersResponse>> providers() {
        return gatewayService.listProviders()
                .map(ResponseEntity::ok);
    }

    @GetMapping("/health")
    public Mono<ResponseEntity<GatewayHealthResponse>> health() {
        return gatewayService.checkGatewayHealth()
                .map(healthResponse -> {
                    HttpStatus status = "DOWN".equals(healthResponse.status())
                            ? HttpStatus.SERVICE_UNAVAILABLE
                            : HttpStatus.OK;
                    return ResponseEntity.status(status).body(healthResponse);
                });
    }
}
