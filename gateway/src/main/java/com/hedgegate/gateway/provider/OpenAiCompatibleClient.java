package com.hedgegate.gateway.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.observability.SecretRedactor;
import com.hedgegate.gateway.provider.OpenAiWireDtos.ChatCompletionRequest;
import com.hedgegate.gateway.provider.OpenAiWireDtos.ChatCompletionResponse;
import com.hedgegate.gateway.provider.OpenAiWireDtos.ChatMessage;
import com.hedgegate.gateway.provider.OpenAiWireDtos.Choice;
import com.hedgegate.gateway.provider.OpenAiWireDtos.ErrorEnvelope;
import com.hedgegate.gateway.provider.OpenAiWireDtos.Usage;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderTokenUsage;
import io.netty.channel.ChannelOption;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * Purely non-blocking reactive WebClient adapter for OpenAI-compatible
 * inference providers (/v1/chat/completions). Normalizes upstream responses
 * into {@link ProviderInferenceResult} and redacts secrets from all errors.
 */
public class OpenAiCompatibleClient {

    private static final String DEFAULT_CHAT_PATH = "/v1/chat/completions";
    private static final String DEFAULT_MODELS_PATH = "/v1/models";

    private final WebClient.Builder webClientBuilder;
    private final ObjectMapper objectMapper;

    public OpenAiCompatibleClient(WebClient.Builder webClientBuilder, ObjectMapper objectMapper) {
        this.webClientBuilder = webClientBuilder;
        this.objectMapper = objectMapper;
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
        String inferencePath = resolveInferencePath(config);

        ChatCompletionRequest wireRequest = new ChatCompletionRequest(
                effectiveModel,
                List.of(new ChatMessage("user", command.prompt())),
                command.temperature(),
                command.maxTokens()
        );

        WebClient.RequestBodySpec reqSpec = webClient.post()
                .uri(inferencePath)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(CorrelationContext.REQUEST_ID_HEADER, command.requestId())
                .header(CorrelationContext.CORRELATION_ID_HEADER, command.correlationId());

        if (hasApiKey(config)) {
            reqSpec = reqSpec.header(HttpHeaders.AUTHORIZATION, "Bearer " + config.getApiKey().trim());
        }

        return reqSpec.bodyValue(wireRequest)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response ->
                        response.bodyToMono(String.class)
                                .defaultIfEmpty("")
                                .flatMap(body -> Mono.error(mapUpstreamHttpError(
                                        config,
                                        response.statusCode().value(),
                                        response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER),
                                        body
                                ))))
                .bodyToMono(String.class)
                .timeout(config.getResponseTimeout())
                .switchIfEmpty(Mono.error(new ProviderInvocationException(
                        config.getId(),
                        HttpStatus.BAD_GATEWAY,
                        "PROVIDER_EMPTY_RESPONSE",
                        "Provider '" + config.getId() + "' returned an empty response body"
                )))
                .flatMap(rawBody -> parseAndNormalize(config, role, effectiveModel, rawBody, startNanos))
                .onErrorMap(
                        ex -> !(ex instanceof ProviderInvocationException),
                        ex -> mapTransportError(config, ex)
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
        String healthPath = resolveHealthPath(config);

        WebClient.RequestHeadersSpec<?> reqSpec = webClient.get()
                .uri(healthPath)
                .accept(MediaType.APPLICATION_JSON);

        if (hasApiKey(config)) {
            reqSpec = reqSpec.header(HttpHeaders.AUTHORIZATION, "Bearer " + config.getApiKey().trim());
        }

        return reqSpec.retrieve()
                .onStatus(HttpStatusCode::isError, response ->
                        response.bodyToMono(String.class)
                                .defaultIfEmpty("")
                                .flatMap(body -> Mono.error(mapUpstreamHttpError(
                                        config,
                                        response.statusCode().value(),
                                        response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER),
                                        body
                                ))))
                .bodyToMono(String.class)
                .defaultIfEmpty("")
                .timeout(config.getConnectTimeout().plusSeconds(1))
                .map(body -> {
                    long latencyMs = elapsedMs(startNanos);
                    return new ProviderHealthResult(
                            config.getId(),
                            config.getDisplayName(),
                            role,
                            config.getBaseUrl(),
                            true,
                            true,
                            "UP",
                            latencyMs,
                            "OpenAI-compatible health probe succeeded (" + healthPath + ")",
                            Instant.now()
                    );
                })
                .onErrorResume(ex -> {
                    long latencyMs = elapsedMs(startNanos);
                    String safeDetail = truncate(
                            SecretRedactor.redact(
                                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(),
                                    config.getApiKey()
                            ),
                            220
                    );
                    return Mono.just(new ProviderHealthResult(
                            config.getId(),
                            config.getDisplayName(),
                            role,
                            config.getBaseUrl(),
                            true,
                            false,
                            "DOWN",
                            latencyMs,
                            safeDetail,
                            Instant.now()
                    ));
                });
    }

    private Mono<ProviderInferenceResult> parseAndNormalize(
            ProviderEndpointConfig config,
            ProviderRole role,
            String requestedModel,
            String rawBody,
            long startNanos
    ) {
        if (rawBody == null || rawBody.isBlank()) {
            return Mono.error(new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_EMPTY_RESPONSE",
                    "Provider '" + config.getId() + "' returned a blank response body"
            ));
        }

        ChatCompletionResponse parsed;
        try {
            parsed = objectMapper.readValue(rawBody, ChatCompletionResponse.class);
        } catch (JsonProcessingException ex) {
            return Mono.error(new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_MALFORMED_RESPONSE",
                    "Provider '" + config.getId() + "' returned malformed JSON",
                    ex
            ));
        }

        String content = extractOutputText(parsed);
        if (content == null || content.isBlank()) {
            return Mono.error(new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_EMPTY_RESPONSE",
                    "Provider '" + config.getId() + "' returned no completion content"
            ));
        }

        Usage usage = parsed.usage();
        int promptTokens = usage != null && usage.promptTokens() != null ? Math.max(0, usage.promptTokens()) : 0;
        int completionTokens = usage != null && usage.completionTokens() != null ? Math.max(0, usage.completionTokens()) : 0;
        int totalTokens = (usage != null && usage.totalTokens() != null)
                ? Math.max(0, usage.totalTokens())
                : promptTokens + completionTokens;

        String resolvedModel = (parsed.model() != null && !parsed.model().isBlank())
                ? parsed.model()
                : requestedModel;
        long observedMs = elapsedMs(startNanos);

        return Mono.just(new ProviderInferenceResult(
                config.getId(),
                role,
                resolvedModel,
                content,
                new ProviderTokenUsage(promptTokens, completionTokens, totalTokens),
                observedMs,
                observedMs,
                Instant.now()
        ));
    }

    private String extractOutputText(ChatCompletionResponse response) {
        if (response == null || response.choices() == null || response.choices().isEmpty()) {
            return null;
        }
        Choice first = response.choices().getFirst();
        if (first == null) {
            return null;
        }
        if (first.message() != null && first.message().content() != null && !first.message().content().isBlank()) {
            return first.message().content();
        }
        if (first.text() != null && !first.text().isBlank()) {
            return first.text();
        }
        return null;
    }

    private ProviderInvocationException mapUpstreamHttpError(
            ProviderEndpointConfig config,
            int statusCode,
            String retryAfter,
            String rawBody
    ) {
        String providerDetail = extractProviderErrorDetail(rawBody, config.getApiKey());
        String retrySuffix = (retryAfter != null && !retryAfter.isBlank())
                ? " (retryAfter=" + retryAfter.trim() + "s)"
                : "";
        String detailSuffix = providerDetail.isBlank() ? "" : ": " + providerDetail;

        if (statusCode == 401) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_UNAUTHORIZED",
                    "Provider '" + config.getId() + "' rejected credentials (HTTP 401)" + detailSuffix
            );
        }
        if (statusCode == 403) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_FORBIDDEN",
                    "Provider '" + config.getId() + "' denied access (HTTP 403)" + detailSuffix
            );
        }
        if (statusCode == 429) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.TOO_MANY_REQUESTS,
                    "PROVIDER_RATE_LIMITED",
                    "Provider '" + config.getId() + "' rate-limited request (HTTP 429)" + retrySuffix + detailSuffix
            );
        }
        if (statusCode == 504) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.GATEWAY_TIMEOUT,
                    "PROVIDER_TIMEOUT",
                    "Provider '" + config.getId() + "' timed out (HTTP 504)" + detailSuffix
            );
        }
        if (statusCode >= 500) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_UPSTREAM_ERROR",
                    "Provider '" + config.getId() + "' failed with HTTP " + statusCode + detailSuffix
            );
        }
        return new ProviderInvocationException(
                config.getId(),
                HttpStatus.BAD_GATEWAY,
                "PROVIDER_CLIENT_ERROR",
                "Provider '" + config.getId() + "' returned HTTP " + statusCode + detailSuffix
        );
    }

    private String extractProviderErrorDetail(String rawBody, String secret) {
        if (rawBody == null || rawBody.isBlank()) {
            return "";
        }
        try {
            ErrorEnvelope envelope = objectMapper.readValue(rawBody, ErrorEnvelope.class);
            if (envelope != null && envelope.error() != null) {
                StringBuilder sb = new StringBuilder();
                if (envelope.error().type() != null && !envelope.error().type().isBlank()) {
                    sb.append('[').append(envelope.error().type()).append("] ");
                }
                if (envelope.error().code() != null && !envelope.error().code().isBlank()) {
                    sb.append('(').append(envelope.error().code()).append(") ");
                }
                if (envelope.error().message() != null && !envelope.error().message().isBlank()) {
                    sb.append(envelope.error().message());
                }
                String formatted = sb.toString().trim();
                if (!formatted.isEmpty()) {
                    return truncate(SecretRedactor.redact(formatted, secret), 250);
                }
            }
            if (envelope != null && envelope.message() != null && !envelope.message().isBlank()) {
                return truncate(SecretRedactor.redact(envelope.message(), secret), 250);
            }
        } catch (JsonProcessingException ignored) {
            // Fall back to sanitized raw body snippet below
        }
        return truncate(SecretRedactor.redact(rawBody.trim(), secret), 200);
    }

    private ProviderInvocationException mapTransportError(ProviderEndpointConfig config, Throwable ex) {
        String safeCause = truncate(SecretRedactor.redact(ex.getMessage(), config.getApiKey()), 220);
        if (ex instanceof TimeoutException || ex.getCause() instanceof TimeoutException) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.GATEWAY_TIMEOUT,
                    "PROVIDER_TIMEOUT",
                    "Provider '" + config.getId() + "' timed out while generating inference",
                    ex
            );
        }
        if (ex instanceof WebClientRequestException) {
            return new ProviderInvocationException(
                    config.getId(),
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_CONNECTION_FAILED",
                    "Failed to connect to provider '" + config.getId() + "': " + safeCause,
                    ex
            );
        }
        return new ProviderInvocationException(
                config.getId(),
                HttpStatus.BAD_GATEWAY,
                "PROVIDER_INVOCATION_FAILED",
                "Unexpected error invoking provider '" + config.getId() + "': " + safeCause,
                ex
        );
    }

    private String resolveInferencePath(ProviderEndpointConfig config) {
        String configured = config.getInferencePath();
        if (configured == null || configured.isBlank() || "/v1/infer".equals(configured.trim())) {
            return DEFAULT_CHAT_PATH;
        }
        return configured.trim();
    }

    private String resolveHealthPath(ProviderEndpointConfig config) {
        String configured = config.getHealthPath();
        if (configured == null || configured.isBlank() || "/health".equals(configured.trim())) {
            return DEFAULT_MODELS_PATH;
        }
        return configured.trim();
    }

    private boolean hasApiKey(ProviderEndpointConfig config) {
        return config.getApiKey() != null && !config.getApiKey().isBlank();
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen) + "...";
    }
}
