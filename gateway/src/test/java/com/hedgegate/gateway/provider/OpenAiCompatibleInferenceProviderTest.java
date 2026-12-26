package com.hedgegate.gateway.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.observability.SecretRedactor;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;

class OpenAiCompatibleInferenceProviderTest {

    private static final String TEST_SYNTHETIC_KEY = "sk-test-synthetic-key-9988776655";

    private static OpenAiStubServer stubServer;
    private final OpenAiCompatibleClient client = new OpenAiCompatibleClient(WebClient.builder(), new ObjectMapper());

    @BeforeAll
    static void startStub() throws IOException {
        stubServer = new OpenAiStubServer();
    }

    @AfterAll
    static void stopStub() {
        if (stubServer != null) {
            stubServer.stop();
        }
    }

    @BeforeEach
    void resetStub() {
        stubServer.reset();
    }

    @Test
    void normalizesValidChatCompletionsResponseAndSendsBearerAuth() {
        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .assertNext(result -> {
                    assertThat(result.providerId()).isEqualTo("openai-primary");
                    assertThat(result.providerRole()).isEqualTo(ProviderRole.PRIMARY);
                    assertThat(result.model()).isEqualTo("gpt-4o-mini-2026");
                    assertThat(result.output()).isEqualTo("Hedging reduces tail latency.");
                    assertThat(result.usage().promptTokens()).isEqualTo(11);
                    assertThat(result.usage().completionTokens()).isEqualTo(6);
                    assertThat(result.usage().totalTokens()).isEqualTo(17);
                })
                .verifyComplete();

        assertThat(stubServer.lastAuthHeader.get()).isEqualTo("Bearer " + TEST_SYNTHETIC_KEY);
        assertThat(stubServer.lastRequestId.get()).isEqualTo("req-oa-1");
        assertThat(stubServer.lastCorrelationId.get()).isEqualTo("corr-oa-1");
        assertThat(stubServer.lastBody.get()).contains("\"model\":\"gpt-4o-mini\"");
        assertThat(stubServer.lastBody.get()).contains("\"role\":\"user\"");
        assertThat(stubServer.lastBody.get()).contains("\"max_tokens\":128");
    }

    @Test
    void handles401UnauthorizedAndRedactsLeakedKeyFromErrorMessage() {
        stubServer.statusCode.set(401);
        stubServer.responseBody.set("""
                {"error":{"message":"Incorrect API key provided: %s","type":"invalid_request_error","code":"invalid_api_key"}}
                """.formatted(TEST_SYNTHETIC_KEY));

        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    assertThat(ex).isInstanceOf(ProviderInvocationException.class);
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_UNAUTHORIZED");
                    assertThat(pie.getMessage()).contains("HTTP 401").contains("[REDACTED]");
                    assertThat(pie.getMessage()).doesNotContain(TEST_SYNTHETIC_KEY);
                })
                .verify();
    }

    @Test
    void handles403Forbidden() {
        stubServer.statusCode.set(403);
        stubServer.responseBody.set("{\"error\":{\"message\":\"Organization forbidden\",\"type\":\"permission_error\"}}");

        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_FORBIDDEN");
                    assertThat(pie.getMessage()).contains("HTTP 403").contains("Organization forbidden");
                })
                .verify();
    }

    @Test
    void handles429RateLimitingWithRetryAfterAndProviderErrorPayload() {
        stubServer.statusCode.set(429);
        stubServer.retryAfter.set("12");
        stubServer.responseBody.set("""
                {"error":{"message":"Rate limit reached for gpt-4o-mini","type":"tokens","code":"rate_limit_exceeded"}}
                """);

        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_RATE_LIMITED");
                    assertThat(pie.getMessage()).contains("HTTP 429").contains("retryAfter=12s").contains("rate_limit_exceeded");
                })
                .verify();
    }

    @Test
    void handles5xxUpstreamErrors() {
        stubServer.statusCode.set(503);
        stubServer.responseBody.set("{\"error\":{\"message\":\"Engine overloaded\",\"type\":\"server_error\"}}");

        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_UPSTREAM_ERROR");
                    assertThat(pie.getMessage()).contains("HTTP 503").contains("Engine overloaded");
                })
                .verify();
    }

    @Test
    void handlesTimeoutCleanly() {
        stubServer.delayMs.set(600);
        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofMillis(150), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_TIMEOUT");
                })
                .verify();
    }

    @Test
    void handlesConnectionFailureCleanly() throws IOException {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        OpenAiCompatibleInferenceProvider provider = buildProvider(
                "http://127.0.0.1:" + unusedPort,
                Duration.ofSeconds(1),
                true
        );

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_CONNECTION_FAILED");
                })
                .verify();
    }

    @Test
    void handlesMalformedJsonResponse() {
        stubServer.responseBody.set("{not-valid-json");
        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_MALFORMED_RESPONSE");
                })
                .verify();
    }

    @Test
    void handlesEmptyBodyAndEmptyChoicesResponses() {
        stubServer.responseBody.set("");
        OpenAiCompatibleInferenceProvider provider = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);

        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_EMPTY_RESPONSE");
                })
                .verify();

        stubServer.responseBody.set("{\"id\":\"chatcmpl-1\",\"model\":\"gpt-4o-mini\",\"choices\":[]}");
        StepVerifier.create(provider.infer(sampleCommand()))
                .expectErrorSatisfies(ex -> {
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getErrorCode()).isEqualTo("PROVIDER_EMPTY_RESPONSE");
                })
                .verify();
    }

    @Test
    void rejectsRequestsWhenDisabledAndProbesHealthSafely() {
        OpenAiCompatibleInferenceProvider disabled = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), false);
        StepVerifier.create(disabled.infer(sampleCommand()))
                .expectError(ProviderUnavailableException.class)
                .verify();

        StepVerifier.create(disabled.checkHealth())
                .assertNext(health -> {
                    assertThat(health.enabled()).isFalse();
                    assertThat(health.status()).isEqualTo("DISABLED");
                })
                .verifyComplete();

        OpenAiCompatibleInferenceProvider enabled = buildProvider(stubServer.baseUrl(), Duration.ofSeconds(2), true);
        StepVerifier.create(enabled.checkHealth())
                .assertNext(health -> {
                    assertThat(health.healthy()).isTrue();
                    assertThat(health.status()).isEqualTo("UP");
                })
                .verifyComplete();

        stubServer.healthStatusCode.set(401);
        StepVerifier.create(enabled.checkHealth())
                .assertNext((ProviderHealthResult health) -> {
                    assertThat(health.healthy()).isFalse();
                    assertThat(health.status()).isEqualTo("DOWN");
                    assertThat(health.detail()).doesNotContain(TEST_SYNTHETIC_KEY);
                })
                .verifyComplete();
    }

    @Test
    void configToStringAndRedactorNeverExposeApiKeys() {
        ProviderEndpointConfig cfg = endpointConfig(stubServer.baseUrl(), Duration.ofSeconds(2), true);
        assertThat(cfg.toString()).doesNotContain(TEST_SYNTHETIC_KEY);
        assertThat(SecretRedactor.redact("Authorization: Bearer " + TEST_SYNTHETIC_KEY, TEST_SYNTHETIC_KEY))
                .doesNotContain(TEST_SYNTHETIC_KEY);
    }

    private OpenAiCompatibleInferenceProvider buildProvider(String baseUrl, Duration timeout, boolean enabled) {
        return new OpenAiCompatibleInferenceProvider(
                endpointConfig(baseUrl, timeout, enabled),
                ProviderRole.PRIMARY,
                client
        );
    }

    private ProviderEndpointConfig endpointConfig(String baseUrl, Duration timeout, boolean enabled) {
        ProviderEndpointConfig cfg = new ProviderEndpointConfig();
        cfg.setId("openai-primary");
        cfg.setDisplayName("OpenAI Primary");
        cfg.setProtocol(ProviderProtocol.OPENAI_COMPATIBLE);
        cfg.setBaseUrl(baseUrl);
        cfg.setApiKey(TEST_SYNTHETIC_KEY);
        cfg.setInferencePath("/v1/chat/completions");
        cfg.setHealthPath("/v1/models");
        cfg.setDefaultModel("gpt-4o-mini");
        cfg.setConnectTimeout(Duration.ofSeconds(1));
        cfg.setResponseTimeout(timeout);
        cfg.setEnabled(enabled);
        return cfg;
    }

    private ProviderInferenceCommand sampleCommand() {
        return new ProviderInferenceCommand("req-oa-1", "corr-oa-1", "Explain hedging", null, 0.2, 128, Map.of());
    }

    private static final class OpenAiStubServer {
        private static final String DEFAULT_SUCCESS = """
                {
                  "id": "chatcmpl-test-1",
                  "object": "chat.completion",
                  "model": "gpt-4o-mini-2026",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "content": "Hedging reduces tail latency."
                      },
                      "finish_reason": "stop"
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 11,
                    "completion_tokens": 6,
                    "total_tokens": 17
                  }
                }
                """;

        private final HttpServer server;
        final AtomicInteger statusCode = new AtomicInteger(200);
        final AtomicInteger healthStatusCode = new AtomicInteger(200);
        final AtomicLong delayMs = new AtomicLong(0);
        final AtomicReference<String> retryAfter = new AtomicReference<>(null);
        final AtomicReference<String> responseBody = new AtomicReference<>(DEFAULT_SUCCESS);
        final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        final AtomicReference<String> lastRequestId = new AtomicReference<>();
        final AtomicReference<String> lastCorrelationId = new AtomicReference<>();
        final AtomicReference<String> lastBody = new AtomicReference<>();

        OpenAiStubServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/v1/chat/completions", this::handleChat);
            this.server.createContext("/v1/models", this::handleModels);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            statusCode.set(200);
            healthStatusCode.set(200);
            delayMs.set(0);
            retryAfter.set(null);
            responseBody.set(DEFAULT_SUCCESS);
            lastAuthHeader.set(null);
            lastRequestId.set(null);
            lastCorrelationId.set(null);
            lastBody.set(null);
        }

        void stop() {
            server.stop(0);
        }

        private void handleChat(HttpExchange exchange) throws IOException {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            lastRequestId.set(exchange.getRequestHeaders().getFirst(CorrelationContext.REQUEST_ID_HEADER));
            lastCorrelationId.set(exchange.getRequestHeaders().getFirst(CorrelationContext.CORRELATION_ID_HEADER));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            long delay = delayMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            if (retryAfter.get() != null) {
                exchange.getResponseHeaders().set(HttpHeaders.RETRY_AFTER, retryAfter.get());
            }
            write(exchange, statusCode.get(), responseBody.get());
        }

        private void handleModels(HttpExchange exchange) throws IOException {
            int status = healthStatusCode.get();
            if (status == 200) {
                write(exchange, 200, "{\"object\":\"list\",\"data\":[{\"id\":\"gpt-4o-mini\"}]}");
            } else {
                write(exchange, status, "{\"error\":{\"message\":\"Invalid key " + TEST_SYNTHETIC_KEY + "\"}}");
            }
        }

        private void write(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
    }
}
