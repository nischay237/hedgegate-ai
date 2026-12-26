package com.hedgegate.mockprovider;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedgegate.mockprovider.api.MockInferenceDtos.MockConfigUpdateRequest;
import com.hedgegate.mockprovider.api.MockInferenceDtos.MockInferenceRequest;
import com.hedgegate.mockprovider.api.MockInferenceDtos.MockInferenceResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mock.provider.name=test-mock-primary",
                "mock.provider.base-latency-ms=5",
                "mock.provider.jitter-ms=0"
        }
)
@AutoConfigureWebTestClient
class MockInferenceControllerTest {

    @Autowired
    private WebTestClient webTestClient;

    @Test
    void servesInferenceAndSupportsDynamicFaultAndPayloadReconfiguration() {
        MockInferenceRequest request = new MockInferenceRequest(
                "req-1", "corr-1", "Hello HedgeGate", "test-model", 0.3, 64, null
        );

        MockInferenceResponse ok = webTestClient.post()
                .uri("/v1/infer")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectBody(MockInferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(ok).isNotNull();
        assertThat(ok.providerName()).isEqualTo("test-mock-primary");
        assertThat(ok.model()).isEqualTo("test-model");
        assertThat(ok.output()).contains("Hello HedgeGate");

        // Reconfigure to force 503 failure and mark unhealthy
        webTestClient.put()
                .uri("/admin/config")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new MockConfigUpdateRequest(0L, 0L, 0.0, true, 503, false, "CUSTOM: {prompt}"))
                .exchange()
                .expectStatus().isOk();

        webTestClient.post()
                .uri("/v1/infer")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(503);

        webTestClient.get()
                .uri("/health")
                .exchange()
                .expectStatus().isEqualTo(503);

        // Restore healthy with custom payload
        webTestClient.put()
                .uri("/admin/config")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new MockConfigUpdateRequest(0L, 0L, 0.0, false, 503, true, "CUSTOM: {prompt}"))
                .exchange()
                .expectStatus().isOk();

        MockInferenceResponse custom = webTestClient.post()
                .uri("/v1/infer")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectBody(MockInferenceResponse.class)
                .returnResult()
                .getResponseBody();

        assertThat(custom).isNotNull();
        assertThat(custom.output()).isEqualTo("CUSTOM: Hello HedgeGate");
    }
}
