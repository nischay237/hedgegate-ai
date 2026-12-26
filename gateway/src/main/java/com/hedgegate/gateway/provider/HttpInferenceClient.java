package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderTokenUsage;
import com.hedgegate.gateway.provider.ProviderModels.ProviderWireHealthResponse;
import com.hedgegate.gateway.provider.ProviderModels.ProviderWireRequest;
import com.hedgegate.gateway.provider.ProviderModels.ProviderWireResponse;
import io.netty.channel.ChannelOption;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * Reactive HTTP transport used by inference provider adapters.
 * Never fabricates responses; propagates real upstream failures cleanly.
 */
public class HttpInferenceClient {

    private final WebClient.Builder webClientBuilder;

    public HttpInferenceClient(WebClient.Builder webClientBuilder) {
        this.webClientBuilder = webClientBuilder;
    }

    public WebClient buildClient(ProviderEndpointConfig config) {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(config.getConnectTimeout().toMillis()))
                .responseTimeout(config.getResponseTimeout());

        return webClientBuilder.clone()
                .baseUrl(config.getBaseUrl())
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public Mono<ProviderInferenceResult> invokeInference(
            WebClient webClient,
            ProviderEndpointConfig config,
            ProviderRole role,
            ProviderInferenceCommand command
    ) {
        long startNanos = System.nanoTime();
        String effectiveModel = (command.model() == null || command.model().isBlank())
                ? config.getDefaultModel()
                : command.model().trim();

        ProviderWireRequest wireRequest = new ProviderWireRequest(
                command.requestId(),
                command.correlationId(),
                command.prompt(),
                effectiveModel,
                command.temperature(),
                command.maxTokens(),
                command.metadata()
        );

        return webClient.post()
                .uri(config.getInferencePath())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(CorrelationContext.REQUEST_ID_HEADER, command.requestId())
                .header(CorrelationContext.CORRELATION_ID_HEADER, command.correlationId())
                .bodyValue(wireRequest)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response ->
                        response.bodyToMono(String.class)
                                .defaultIfEmpty("")
                                .flatMap(body -> {
                                    HttpStatus mappedStatus = response.statusCode().value() == 504
                                            ? HttpStatus.GATEWAY_TIMEOUT
                                            : HttpStatus.BAD_GATEWAY;
                                    String msg = String.format(
                                            "Provider '%s' returned HTTP %d%s",
                                            config.getId(),
                                            response.statusCode().value(),
                                            body.isBlank() ? "" : ": " + truncate(body, 250)
                                    );
                                    return Mono.error(new ProviderInvocationException(config.getId(), mappedStatus, msg));
                                }))
                .bodyToMono(ProviderWireResponse.class)
                .timeout(config.getResponseTimeout())
                .switchIfEmpty(Mono.error(new ProviderInvocationException(
                        config.getId(),
                        HttpStatus.BAD_GATEWAY,
                        "Provider '" + config.getId() + "' returned an empty response body"
                )))
                .map(wireResponse -> {
                    long observedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                    int totalTokens = wireResponse.promptTokens() + wireResponse.completionTokens();
                    return new ProviderInferenceResult(
                            config.getId(),
                            role,
                            wireResponse.model() != null && !wireResponse.model().isBlank()
                                    ? wireResponse.model()
                                    : effectiveModel,
                            wireResponse.output(),
                            new ProviderTokenUsage(
                                    wireResponse.promptTokens(),
                                    wireResponse.completionTokens(),
                                    totalTokens
                            ),
                            wireResponse.providerLatencyMs(),
                            observedMs,
                            Instant.now()
                    );
                })
                .onErrorMap(
                        ex -> !(ex instanceof ProviderInvocationException),
                        ex -> mapTransportError(config.getId(), ex)
                );
    }

    public Mono<ProviderHealthResult> probeHealth(
            WebClient webClient,
            ProviderEndpointConfig config,
            ProviderRole role
    ) {
        if (!config.isEnabled()) {
            return Mono.just(new ProviderHealthResult(
                    config.getId(),
                    config.getDisplayName(),
                    role,
                    config.getBaseUrl(),
                    false,
                    false,
                    "DISABLED",
                    0L,
                    "Provider is disabled in configuration",
                    Instant.now()
            ));
        }

        long startNanos = System.nanoTime();
        return webClient.get()
                .uri(config.getHealthPath())
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response ->
                        response.bodyToMono(String.class)
                                .defaultIfEmpty("HTTP " + response.statusCode().value())
                                .flatMap(body -> Mono.error(new ProviderInvocationException(
                                        config.getId(),
                                        HttpStatus.SERVICE_UNAVAILABLE,
                                        "Health check failed with HTTP " + response.statusCode().value() + ": " + truncate(body, 200)
                                ))))
                .bodyToMono(ProviderWireHealthResponse.class)
                .timeout(config.getConnectTimeout().plusSeconds(1))
                .map(resp -> {
                    long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                    boolean up = resp.status() != null && "UP".equalsIgnoreCase(resp.status().trim());
                    return new ProviderHealthResult(
                            config.getId(),
                            config.getDisplayName(),
                            role,
                            config.getBaseUrl(),
                            true,
                            up,
                            up ? "UP" : (resp.status() != null ? resp.status().toUpperCase() : "DOWN"),
                            latencyMs,
                            resp.detail() != null ? resp.detail() : "Health probe succeeded",
                            Instant.now()
                    );
                })
                .onErrorResume(ex -> {
                    long latencyMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                    return Mono.just(new ProviderHealthResult(
                            config.getId(),
                            config.getDisplayName(),
                            role,
                            config.getBaseUrl(),
                            true,
                            false,
                            "DOWN",
                            latencyMs,
                            ex.getMessage() != null ? truncate(ex.getMessage(), 200) : ex.getClass().getSimpleName(),
                            Instant.now()
                    ));
                });
    }

    private ProviderInvocationException mapTransportError(String providerId, Throwable ex) {
        if (ex instanceof TimeoutException || ex.getCause() instanceof TimeoutException) {
            return new ProviderInvocationException(
                    providerId,
                    HttpStatus.GATEWAY_TIMEOUT,
                    "Provider '" + providerId + "' timed out while generating inference",
                    ex
            );
        }
        if (ex instanceof WebClientRequestException) {
            return new ProviderInvocationException(
                    providerId,
                    HttpStatus.BAD_GATEWAY,
                    "Failed to reach provider '" + providerId + "': " + ex.getMessage(),
                    ex
            );
        }
        return new ProviderInvocationException(
                providerId,
                HttpStatus.BAD_GATEWAY,
                "Unexpected error invoking provider '" + providerId + "': " + ex.getMessage(),
                ex
        );
    }

    private String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen) + "...";
    }
}
