package com.hedgegate.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedgegate.gateway.api.GatewayDtos.CreateApiKeyRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceRequest;
import com.hedgegate.gateway.api.GatewayDtos.InferenceResponse;
import com.hedgegate.gateway.api.GatewayDtos.ProviderHealthDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderInfoDto;
import com.hedgegate.gateway.api.GatewayDtos.ProviderUpsertRequest;
import com.hedgegate.gateway.hedging.HedgingPolicyStore.HedgingPolicy;
import com.hedgegate.gateway.observability.RequestTelemetryStore;
import com.hedgegate.gateway.observability.RequestTelemetryStore.GatewaySettings;
import com.hedgegate.gateway.observability.RequestTelemetryStore.OverviewSnapshot;
import com.hedgegate.gateway.observability.RequestTelemetryStore.RequestLogRecord;
import com.hedgegate.gateway.observability.RequestTelemetryStore.UsageSnapshot;
import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRole;
import com.hedgegate.gateway.security.ApiKeyService;
import com.hedgegate.gateway.security.ApiKeyService.CreatedApiKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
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
class ControlPlaneIntegrationTest {

    private static HttpServer mockServer;
    private static String mockBaseUrl;

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private RequestTelemetryStore telemetryStore;

    @Autowired
    private ApiKeyService apiKeyService;

    @BeforeAll
    static void startMock() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mockServer.createContext("/v1/infer", ex -> writeJson(ex, 200, """
                {"providerName":"cp-mock","model":"gpt-4o-mini","output":"Control plane ok","promptTokens":10,"completionTokens":12,"providerLatencyMs":8}
                """));
        mockServer.createContext("/health", ex -> writeJson(ex, 200, """
                {"status":"UP","providerName":"cp-mock","detail":"ok"}
                """));
        mockServer.createContext("/v1/models", ex -> writeJson(ex, 200, """
                {"object":"list","data":[{"id":"gpt-4o-mini"}]}
                """));
        mockServer.start();
        mockBaseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
    }

    @AfterAll
    static void stopMock() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @BeforeEach
    void resetStores() {
        telemetryStore.clearAllForTest();
        apiKeyService.clearAllForTest();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("hedgegate.providers.primary.base-url", () -> mockBaseUrl);
        registry.add("hedgegate.providers.backup.base-url", () -> mockBaseUrl);
    }

    @Test
    void overviewStartsEmptyWithZeroFabricatedMetrics() {
        OverviewSnapshot overview = webTestClient.get()
                .uri("/api/v1/analytics/overview?range=24h")
                .exchange()
                .expectStatus().isOk()
                .expectBody(OverviewSnapshot.class)
                .returnResult()
                .getResponseBody();

        assertThat(overview).isNotNull();
        assertThat(overview.totalRequests()).isZero();
        assertThat(overview.recentRequests()).isEmpty();
    }

    @Test
    void managesProvidersWithMaskedCredentialsAndConnectionTest() {
        String syntheticSecret = "sk-test-cp-secret-9999";
        ProviderUpsertRequest create = new ProviderUpsertRequest(
                "custom-openai-test",
                "Custom OpenAI Test",
                ProviderRole.BACKUP,
                ProviderProtocol.OPENAI_COMPATIBLE,
                mockBaseUrl,
                "/v1/chat/completions",
                "/v1/models",
                "gpt-4o-mini",
                syntheticSecret,
                1500L,
                8000L,
                3,
                true
        );

        ProviderInfoDto created = webTestClient.post()
                .uri("/api/v1/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(create)
                .exchange()
                .expectStatus().isCreated()
                .expectBody(ProviderInfoDto.class)
                .returnResult()
                .getResponseBody();

        assertThat(created).isNotNull();
        assertThat(created.apiKeyConfigured()).isTrue();
        assertThat(created.apiKeyMasked()).startsWith("sk-t").endsWith("9999");
        assertThat(created.apiKeyMasked()).doesNotContain(syntheticSecret);

        ProviderHealthDto testResult = webTestClient.post()
                .uri("/api/v1/providers/custom-openai-test/test")
                .exchange()
                .expectStatus().isOk()
                .expectBody(ProviderHealthDto.class)
                .returnResult()
                .getResponseBody();

        assertThat(testResult).isNotNull();
        assertThat(testResult.healthy()).isTrue();
        assertThat(testResult.status()).isEqualTo("UP");

        webTestClient.delete()
                .uri("/api/v1/providers/custom-openai-test")
                .exchange()
                .expectStatus().isNoContent();
    }

    @Test
    void validatesAndUpdatesHedgingPolicy() {
        HedgingPolicy invalid = new HedgingPolicy(
                true, "primary-openai-compat", "backup-claude-compat",
                3000, 1000, 10, 10, false, 400, 100, 0, 50, 20, 10, true
        );
        webTestClient.put()
                .uri("/api/v1/hedging/policy")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(invalid)
                .exchange()
                .expectStatus().isBadRequest();

        HedgingPolicy valid = new HedgingPolicy(
                true, "primary-openai-compat", "backup-claude-compat",
                200, 3500, 15, 12, true, 350, 80, 1, 50, 20, 10, true
        );
        HedgingPolicy updated = webTestClient.put()
                .uri("/api/v1/hedging/policy")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(valid)
                .exchange()
                .expectStatus().isOk()
                .expectBody(HedgingPolicy.class)
                .returnResult()
                .getResponseBody();

        assertThat(updated).isNotNull();
        assertThat(updated.delayMs()).isEqualTo(200);
        assertThat(updated.adaptiveEnabled()).isTrue();
    }

    @Test
    void enforcesApiKeyLifecycleAndRecordsRealAnalyticsAndLogs() {
        CreatedApiKey created = webTestClient.post()
                .uri("/api/v1/api-keys")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new CreateApiKeyRequest("Production App Key", Set.of("inference:execute"), 30))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(CreatedApiKey.class)
                .returnResult()
                .getResponseBody();

        assertThat(created).isNotNull();
        assertThat(created.rawKey()).startsWith("hg_live_");

        // Inference with valid X-API-Key succeeds and records timeline + cost + log
        InferenceResponse inferRes = webTestClient.post()
                .uri("/api/v1/inference")
                .header("X-API-Key", created.rawKey())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InferenceRequest("Private user prompt must not leak in logs", null, null, 0.2, 64, null))
                .exchange()
                .expectStatus().isOk()
                .expectBody(InferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(inferRes).isNotNull();
        assertThat(inferRes.timeline()).isNotEmpty();
        assertThat(inferRes.estimatedCostUsd()).isGreaterThan(0.0);

        // Overview & Usage reflect real executed request
        OverviewSnapshot overview = webTestClient.get()
                .uri("/api/v1/analytics/overview?range=24h")
                .exchange()
                .expectStatus().isOk()
                .expectBody(OverviewSnapshot.class)
                .returnResult()
                .getResponseBody();

        assertThat(overview).isNotNull();
        assertThat(overview.totalRequests()).isEqualTo(1);
        assertThat(overview.successRatePercent()).isEqualTo(100.0);

        UsageSnapshot usage = webTestClient.get()
                .uri("/api/v1/analytics/usage?range=30d")
                .exchange()
                .expectStatus().isOk()
                .expectBody(UsageSnapshot.class)
                .returnResult()
                .getResponseBody();

        assertThat(usage).isNotNull();
        assertThat(usage.inputTokens()).isEqualTo(10);
        assertThat(usage.outputTokens()).isEqualTo(12);
        assertThat(usage.byApiKey()).extracting("label").contains(created.summary().id());

        // Request log detail exists and does NOT store raw prompt
        String logJson = webTestClient.get()
                .uri("/api/v1/logs/" + inferRes.requestId())
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(logJson).isNotNull();
        assertThat(logJson).contains(inferRes.requestId());
        assertThat(logJson).doesNotContain("Private user prompt must not leak in logs");

        // Revoking key immediately rejects subsequent inference with 401
        webTestClient.delete()
                .uri("/api/v1/api-keys/" + created.summary().id())
                .exchange()
                .expectStatus().isOk();

        webTestClient.post()
                .uri("/api/v1/inference")
                .header("X-API-Key", created.rawKey())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InferenceRequest("Should be rejected", null, null, null, null, null))
                .exchange()
                .expectStatus().isUnauthorized();

        // Settings update works
        GatewaySettings updatedSettings = webTestClient.put()
                .uri("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new GatewaySettings(125.0, 85, false))
                .exchange()
                .expectStatus().isOk()
                .expectBody(GatewaySettings.class)
                .returnResult()
                .getResponseBody();

        assertThat(updatedSettings).isNotNull();
        assertThat(updatedSettings.monthlyCostLimitUsd()).isEqualTo(125.0);
    }

    private static void writeJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
