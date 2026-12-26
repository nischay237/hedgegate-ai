package com.hedgegate.mockprovider.api;

import com.hedgegate.mockprovider.api.MockInferenceDtos.MockConfigUpdateRequest;
import com.hedgegate.mockprovider.api.MockInferenceDtos.MockHealthResponse;
import com.hedgegate.mockprovider.api.MockInferenceDtos.MockInferenceRequest;
import com.hedgegate.mockprovider.api.MockInferenceDtos.MockInferenceResponse;
import com.hedgegate.mockprovider.config.MockProviderRuntimeConfig;
import com.hedgegate.mockprovider.config.MockProviderRuntimeConfig.Snapshot;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class MockInferenceController {

    private final MockProviderRuntimeConfig runtimeConfig;

    public MockInferenceController(MockProviderRuntimeConfig runtimeConfig) {
        this.runtimeConfig = runtimeConfig;
    }

    @PostMapping("/v1/infer")
    public Mono<ResponseEntity<?>> infer(@Valid @RequestBody MockInferenceRequest request) {
        Snapshot cfg = runtimeConfig.get();
        long delayMs = computeDelayMs(cfg);

        return Mono.delay(Duration.ofMillis(delayMs))
                .map(tick -> {
                    boolean shouldFail = cfg.forceFailure()
                            || (cfg.failureRate() > 0.0 && ThreadLocalRandom.current().nextDouble() < cfg.failureRate());
                    if (shouldFail) {
                        HttpStatus status = HttpStatus.resolve(cfg.failureHttpStatus());
                        if (status == null) {
                            status = HttpStatus.SERVICE_UNAVAILABLE;
                        }
                        return ResponseEntity.status(status).body(Map.of(
                                "providerName", cfg.name(),
                                "error", "Simulated upstream inference failure",
                                "status", status.value()
                        ));
                    }

                    String effectiveModel = (request.model() == null || request.model().isBlank())
                            ? cfg.defaultModel()
                            : request.model().trim();
                    String renderedOutput = cfg.responseTemplate()
                            .replace("{provider}", cfg.name())
                            .replace("{model}", effectiveModel)
                            .replace("{prompt}", request.prompt());

                    int promptTokens = estimateTokens(request.prompt());
                    int completionTokens = estimateTokens(renderedOutput);
                    if (request.maxTokens() != null && completionTokens > request.maxTokens()) {
                        completionTokens = request.maxTokens();
                    }

                    return ResponseEntity.ok(new MockInferenceResponse(
                            cfg.name(),
                            effectiveModel,
                            renderedOutput,
                            promptTokens,
                            completionTokens,
                            delayMs
                    ));
                });
    }

    @GetMapping("/health")
    public Mono<ResponseEntity<MockHealthResponse>> health() {
        Snapshot cfg = runtimeConfig.get();
        if (cfg.healthy()) {
            return Mono.just(ResponseEntity.ok(new MockHealthResponse(
                    "UP",
                    cfg.name(),
                    "Mock provider operational (baseLatencyMs=" + cfg.baseLatencyMs() + ")"
            )));
        }
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(new MockHealthResponse(
                "DOWN",
                cfg.name(),
                "Mock provider marked unhealthy via configuration"
        )));
    }

    @GetMapping("/admin/config")
    public Mono<Snapshot> getConfig() {
        return Mono.just(runtimeConfig.get());
    }

    @PutMapping("/admin/config")
    public Mono<Snapshot> updateConfig(@Valid @RequestBody MockConfigUpdateRequest update) {
        return Mono.just(runtimeConfig.update(
                update.baseLatencyMs(),
                update.jitterMs(),
                update.failureRate(),
                update.forceFailure(),
                update.failureHttpStatus(),
                update.healthy(),
                update.responseTemplate()
        ));
    }

    private long computeDelayMs(Snapshot cfg) {
        long jitter = cfg.jitterMs() > 0 ? ThreadLocalRandom.current().nextLong(cfg.jitterMs() + 1) : 0;
        return cfg.baseLatencyMs() + jitter;
    }

    private int estimateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        return Math.max(1, text.trim().split("\\s+").length);
    }
}
