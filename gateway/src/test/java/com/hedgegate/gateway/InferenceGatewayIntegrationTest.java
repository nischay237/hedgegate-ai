package com.hedgegate.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedgegate.gateway.api.GatewayDtos.ApiErrorResponse;
import com.hedgegate.gateway.api.GatewayDtos.GatewayHealthResponse;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProvidersResponse;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.provider.ProviderRole;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
class InferenceGatewayIntegrationTest {

    private static StubUpstreamServer primaryServer;
    private static StubUpstreamServer backupServer;

    @Autowired
    private WebTestClient webTestClient;

    @BeforeAll
    static void startStubServers() throws IOException {
        primaryServer = new StubUpstreamServer("stub-primary");
        backupServer = new StubUpstreamServer("stub-backup");
    }

    @AfterAll
    static void stopStubServers() {
        if (primaryServer != null) {
            primaryServer.stop();
        }
        if (backupServer != null) {
            backupServer.stop();
        }
    }

    @BeforeEach
    void resetStubs() {
        primaryServer.reset();
        backupServer.reset();
    }

    @DynamicPropertySource
    static void registerProviderUrls(DynamicPropertyRegistry registry) {
        registry.add("hedgegate.providers.primary.base-url", () -> primaryServer.baseUrl());
        registry.add("hedgegate.providers.backup.base-url", () -> backupServer.baseUrl());
        registry.add("hedgegate.providers.primary.response-timeout", () -> "2s");
        registry.add("hedgegate.providers.backup.response-timeout", () -> "2s");
    }

    @Test
    void routesDefaultInferenceToPrimaryAndPropagatesCorrelationIds() {
        InferenceRequest request = new InferenceRequest(
                "Explain tail latency hedging in one sentence.",
                null,
                null,
                0.2,
                128,
                Map.of("tenant", "acme")
        );

        InferenceResponse response = webTestClient.post()
                .uri("/api/v1/inference")
                .header(CorrelationContext.CORRELATION_ID_HEADER, "corr-phase1-001")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(CorrelationContext.CORRELATION_ID_HEADER, "corr-phase1-001")
                .expectHeader().exists(CorrelationContext.REQUEST_ID_HEADER)
                .expectBody(InferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(response).isNotNull();
        assertThat(response.correlationId()).isEqualTo("corr-phase1-001");
        assertThat(response.requestId()).isNotBlank();
        assertThat(response.providerId()).isEqualTo("primary-openai-compat");
        assertThat(response.providerRole()).isEqualTo(ProviderRole.PRIMARY);
        assertThat(response.output()).contains("stub-primary");
        assertThat(response.usage().totalTokens()).isGreaterThan(0);

        assertThat(primaryServer.lastCorrelationId.get()).isEqualTo("corr-phase1-001");
        assertThat(primaryServer.lastRequestId.get()).isEqualTo(response.requestId());
    }

    @Test
    void routesExplicitProviderRequestToBackupProvider() {
        InferenceRequest request = new InferenceRequest(
                "Summarize distributed consensus.",
                "custom-backup-model",
                "backup-claude-compat",
                0.5,
                256,
                null
        );

        InferenceResponse response = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectBody(InferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(response).isNotNull();
        assertThat(response.providerId()).isEqualTo("backup-claude-compat");
        assertThat(response.providerRole()).isEqualTo(ProviderRole.BACKUP);
        assertThat(response.model()).isEqualTo("custom-backup-model");
        assertThat(response.output()).contains("stub-backup");
    }

    @Test
    void returnsValidationErrorForBlankPromptAndInvalidTemperature() {
        InferenceRequest invalid = new InferenceRequest("   ", null, null, 3.5, 0, null);

        ApiErrorResponse error = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(invalid)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(ApiErrorResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).isNotNull();
        assertThat(error.code()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.requestId()).isNotBlank();
        assertThat(error.correlationId()).isNotBlank();
        assertThat(error.fieldErrors()).extracting("field")
                .contains("prompt", "temperature", "maxTokens");
    }

    @Test
    void returnsNotFoundForUnknownProviderId() {
        InferenceRequest request = new InferenceRequest("Hello", null, "non-existent-provider", null, null, null);

        ApiErrorResponse error = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody(ApiErrorResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).isNotNull();
        assertThat(error.code()).isEqualTo("PROVIDER_NOT_FOUND");
    }

    @Test
    void propagatesUpstreamFailureWithoutFakingResponse() {
        primaryServer.inferStatusCode.set(503);

        InferenceRequest request = new InferenceRequest("Trigger failure", null, null, null, null, null);

        ApiErrorResponse error = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(502)
                .expectBody(ApiErrorResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).isNotNull();
        assertThat(error.code()).isEqualTo("PROVIDER_INVOCATION_FAILED");
        assertThat(error.message()).contains("HTTP 503");
    }

    @Test
    void listsConfiguredProviders() {
        ProvidersResponse providers = webTestClient.get()
                .uri("/api/v1/providers")
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProvidersResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(providers).isNotNull();
        assertThat(providers.totalProviders()).isEqualTo(2);
        assertThat(providers.defaultProviderId()).isEqualTo("primary-openai-compat");
        assertThat(providers.providers())
                .extracting("id")
                .containsExactly("primary-openai-compat", "backup-claude-compat");
    }

    @Test
    void reportsGatewayHealthAcrossUpDegradedAndDownStates() {
        GatewayHealthResponse up = webTestClient.get()
                .uri("/api/v1/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody(GatewayHealthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(up).isNotNull();
        assertThat(up.status()).isEqualTo("UP");
        assertThat(up.healthyProviders()).isEqualTo(2);

        backupServer.healthy.set(false);
        GatewayHealthResponse degraded = webTestClient.get()
                .uri("/api/v1/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody(GatewayHealthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(degraded).isNotNull();
        assertThat(degraded.status()).isEqualTo("DEGRADED");
        assertThat(degraded.healthyProviders()).isEqualTo(1);

        primaryServer.healthy.set(false);
        GatewayHealthResponse down = webTestClient.get()
                .uri("/api/v1/health")
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody(GatewayHealthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(down).isNotNull();
        assertThat(down.status()).isEqualTo("DOWN");
        assertThat(down.healthyProviders()).isEqualTo(0);
    }

    private static final class StubUpstreamServer {
        private final HttpServer server;
        private final String name;
        final AtomicBoolean healthy = new AtomicBoolean(true);
        final AtomicInteger inferStatusCode = new AtomicInteger(200);
        final AtomicReference<String> lastRequestId = new AtomicReference<>();
        final AtomicReference<String> lastCorrelationId = new AtomicReference<>();

        StubUpstreamServer(String name) throws IOException {
            this.name = name;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/v1/infer", this::handleInfer);
            this.server.createContext("/health", this::handleHealth);
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            healthy.set(true);
            inferStatusCode.set(200);
            lastRequestId.set(null);
            lastCorrelationId.set(null);
        }

        void stop() {
            server.stop(0);
        }

        private void handleInfer(HttpExchange exchange) throws IOException {
            lastRequestId.set(exchange.getRequestHeaders().getFirst(CorrelationContext.REQUEST_ID_HEADER));
            lastCorrelationId.set(exchange.getRequestHeaders().getFirst(CorrelationContext.CORRELATION_ID_HEADER));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            int status = inferStatusCode.get();
            if (status != 200) {
                writeJson(exchange, status, "{\"error\":\"simulated upstream failure\"}");
                return;
            }

            String model = extractJsonField(body, "model", "stub-model");
            String payload = """
                    {
                      "providerName": "%s",
                      "model": "%s",
                      "output": "[%s] completed inference",
                      "promptTokens": 12,
                      "completionTokens": 18,
                      "providerLatencyMs": 15
                    }
                    """.formatted(name, model, name);
            writeJson(exchange, 200, payload);
        }

        private void handleHealth(HttpExchange exchange) throws IOException {
            if (healthy.get()) {
                writeJson(exchange, 200, """
                        {"status":"UP","providerName":"%s","detail":"healthy"}
                        """.formatted(name));
            } else {
                writeJson(exchange, 503, """
                        {"status":"DOWN","providerName":"%s","detail":"simulated outage"}
                        """.formatted(name));
            }
        }

        private void writeJson(HttpExchange exchange, int status, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        private String extractJsonField(String json, String field, String fallback) {
            String token = "\"" + field + "\":\"";
            int start = json.indexOf(token);
            if (start < 0) {
                return fallback;
            }
            int valueStart = start + token.length();
            int end = json.indexOf('"', valueStart);
            return end > valueStart ? json.substring(valueStart, end) : fallback;
        }
    }
}
