package com.hedgegate.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedgegate.gateway.api.GatewayDtos.ApiErrorResponse;
import com.hedgegate.gateway.api.GatewayDtos.GatewayHealthResponse;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProvidersResponse;
import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRole;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
class OpenAiGatewayIntegrationTest {

    private static final String PRIMARY_TEST_KEY = "sk-primary-secret-value-111111";
    private static final String BACKUP_TEST_KEY = "sk-backup-secret-value-222222";

    private static MockOpenAiHttpServer primaryOpenAi;
    private static MockOpenAiHttpServer backupOpenAi;

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private HedgeBudgetLimiter budgetLimiter;

    @BeforeAll
    static void startServers() throws IOException {
        primaryOpenAi = new MockOpenAiHttpServer("openai-primary-stub", "gpt-4o-mini");
        backupOpenAi = new MockOpenAiHttpServer("openai-backup-stub", "llama-3.1-8b-instant");
    }

    @AfterAll
    static void stopServers() {
        if (primaryOpenAi != null) {
            primaryOpenAi.stop();
        }
        if (backupOpenAi != null) {
            backupOpenAi.stop();
        }
    }

    @BeforeEach
    void resetState() {
        primaryOpenAi.reset();
        backupOpenAi.reset();
        circuitBreakerRegistry.circuitBreaker("primaryProvider").reset();
        budgetLimiter.resetTokens(5);
    }

    @DynamicPropertySource
    static void registerOpenAiProperties(DynamicPropertyRegistry registry) {
        registry.add("hedgegate.providers.primary.protocol", () -> "OPENAI_COMPATIBLE");
        registry.add("hedgegate.providers.primary.base-url", () -> primaryOpenAi.baseUrl());
        registry.add("hedgegate.providers.primary.api-key", () -> PRIMARY_TEST_KEY);
        registry.add("hedgegate.providers.primary.inference-path", () -> "/v1/chat/completions");
        registry.add("hedgegate.providers.primary.health-path", () -> "/v1/models");
        registry.add("hedgegate.providers.primary.default-model", () -> "gpt-4o-mini");

        registry.add("hedgegate.providers.backup.protocol", () -> "OPENAI_COMPATIBLE");
        registry.add("hedgegate.providers.backup.base-url", () -> backupOpenAi.baseUrl());
        registry.add("hedgegate.providers.backup.api-key", () -> BACKUP_TEST_KEY);
        registry.add("hedgegate.providers.backup.inference-path", () -> "/v1/chat/completions");
        registry.add("hedgegate.providers.backup.health-path", () -> "/v1/models");
        registry.add("hedgegate.providers.backup.default-model", () -> "llama-3.1-8b-instant");

        registry.add("hedgegate.hedging.delay-ms", () -> "300");
        registry.add("hedgegate.hedging.timeout-ms", () -> "2500");
    }

    @Test
    void listsOpenAiCompatibleProvidersWithoutExposingApiKeys() {
        String rawJson = webTestClient.get()
                .uri("/api/v1/providers")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(rawJson).isNotNull();
        assertThat(rawJson).doesNotContain(PRIMARY_TEST_KEY);
        assertThat(rawJson).doesNotContain(BACKUP_TEST_KEY);

        ProvidersResponse providers = webTestClient.get()
                .uri("/api/v1/providers")
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProvidersResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(providers).isNotNull();
        assertThat(providers.providers())
                .extracting("protocol")
                .containsOnly(ProviderProtocol.OPENAI_COMPATIBLE);
    }

    @Test
    void probesOpenAiCompatibleHealthEndpoints() {
        GatewayHealthResponse health = webTestClient.get()
                .uri("/api/v1/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody(GatewayHealthResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(health).isNotNull();
        assertThat(health.status()).isEqualTo("UP");
        assertThat(health.healthyProviders()).isEqualTo(2);
    }

    @Test
    void hedgesSlowOpenAiPrimaryToOpenAiBackupWithNormalizedResponse() {
        primaryOpenAi.delayMs.set(850);
        backupOpenAi.delayMs.set(15);

        InferenceResponse response = webTestClient.post()
                .uri("/api/v1/inference")
                .header(CorrelationContext.CORRELATION_ID_HEADER, "corr-oa-hedge")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InferenceRequest("Explain hedged inference.", null, null, 0.2, 64, null))
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(CorrelationContext.HEDGEGATE_PROVIDER_HEADER, "backup-claude-compat")
                .expectHeader().valueEquals(CorrelationContext.HEDGEGATE_HEDGED_HEADER, "true")
                .expectBody(InferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(response).isNotNull();
        assertThat(response.providerRole()).isEqualTo(ProviderRole.BACKUP);
        assertThat(response.model()).isEqualTo("llama-3.1-8b-instant");
        assertThat(response.output()).contains("openai-backup-stub");
        assertThat(response.usage().totalTokens()).isEqualTo(24);
    }

    @Test
    void failsOverImmediatelyWhenPrimaryReturns429RateLimit() {
        primaryOpenAi.statusCode.set(429);

        InferenceResponse response = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InferenceRequest("Handle 429 failover", null, null, null, null, null))
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(CorrelationContext.HEDGEGATE_PROVIDER_HEADER, "backup-claude-compat")
                .expectBody(InferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(response).isNotNull();
        assertThat(response.providerRole()).isEqualTo(ProviderRole.BACKUP);
        assertThat(response.routingDecision()).isEqualTo("BACKUP_FAILOVER_ON_ERROR");
    }

    @Test
    void returns429AndRedactsSecretsOnExplicitProviderRateLimit() {
        primaryOpenAi.statusCode.set(429);

        ApiErrorResponse error = webTestClient.post()
                .uri("/api/v1/inference")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InferenceRequest(
                        "Direct 429 test", null, "primary-openai-compat", null, null, null))
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectBody(ApiErrorResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(error).isNotNull();
        assertThat(error.code()).isEqualTo("PROVIDER_RATE_LIMITED");
        assertThat(error.message()).doesNotContain(PRIMARY_TEST_KEY);
    }

    private static final class MockOpenAiHttpServer {
        private final HttpServer server;
        private final String name;
        private final String model;
        final AtomicInteger statusCode = new AtomicInteger(200);
        final AtomicLong delayMs = new AtomicLong(5);

        MockOpenAiHttpServer(String name, String model) throws IOException {
            this.name = name;
            this.model = model;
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
            delayMs.set(5);
        }

        void stop() {
            server.stop(0);
        }

        private void handleChat(HttpExchange exchange) throws IOException {
            exchange.getRequestBody().readAllBytes();
            long delay = delayMs.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int code = statusCode.get();
            if (code != 200) {
                write(exchange, code, """
                        {"error":{"message":"Rate limit hit for key %s","type":"tokens","code":"rate_limit_exceeded"}}
                        """.formatted(PRIMARY_TEST_KEY));
                return;
            }
            String payload = """
                    {
                      "id": "chatcmpl-%s",
                      "model": "%s",
                      "choices": [
                        {"index": 0, "message": {"role": "assistant", "content": "[%s] Real OpenAI-compatible reply"}, "finish_reason": "stop"}
                      ],
                      "usage": {"prompt_tokens": 9, "completion_tokens": 15, "total_tokens": 24}
                    }
                    """.formatted(name, model, name);
            write(exchange, 200, payload);
        }

        private void handleModels(HttpExchange exchange) throws IOException {
            write(exchange, 200, "{\"object\":\"list\",\"data\":[{\"id\":\"" + model + "\"}]}");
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
