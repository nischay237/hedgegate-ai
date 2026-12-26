package com.hedgegate.gateway.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderNotFoundException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

class ProviderRegistryTest {

    private final HttpInferenceClient httpClient = new HttpInferenceClient(WebClient.builder());

    @Test
    void registersAndResolvesPrimaryAndBackupProviders() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-a", "http://127.0.0.1:9001", true), httpClient);
        BackupProvider backup = new BackupProvider(endpoint("backup-b", "http://127.0.0.1:9002", true), httpClient);

        ProviderRegistry registry = new ProviderRegistry(List.of(primary, backup));

        assertThat(registry.findAll()).hasSize(2);
        assertThat(registry.getRequired("primary-a")).isSameAs(primary);
        assertThat(registry.getRequired("backup-b")).isSameAs(backup);
        assertThat(registry.findByRole(ProviderRole.PRIMARY)).containsExactly(primary);
        assertThat(registry.findByRole(ProviderRole.BACKUP)).containsExactly(backup);
    }

    @Test
    void rejectsDuplicateProviderIds() {
        PrimaryProvider p1 = new PrimaryProvider(endpoint("dup-id", "http://127.0.0.1:9001", true), httpClient);
        BackupProvider p2 = new BackupProvider(endpoint("dup-id", "http://127.0.0.1:9002", true), httpClient);

        assertThatThrownBy(() -> new ProviderRegistry(List.of(p1, p2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dup-id");
    }

    @Test
    void throwsProviderNotFoundForUnknownId() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-a", "http://127.0.0.1:9001", true), httpClient);
        ProviderRegistry registry = new ProviderRegistry(List.of(primary));

        assertThatThrownBy(() -> registry.getRequired("missing-provider"))
                .isInstanceOf(ProviderNotFoundException.class)
                .hasMessageContaining("missing-provider");
    }

    private ProviderEndpointConfig endpoint(String id, String baseUrl, boolean enabled) {
        ProviderEndpointConfig cfg = new ProviderEndpointConfig();
        cfg.setId(id);
        cfg.setDisplayName(id);
        cfg.setBaseUrl(baseUrl);
        cfg.setDefaultModel("test-model");
        cfg.setEnabled(enabled);
        return cfg;
    }
}
