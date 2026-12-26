package com.hedgegate.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.BackupProvider;
import com.hedgegate.gateway.provider.HttpInferenceClient;
import com.hedgegate.gateway.provider.PrimaryProvider;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderNotFoundException;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import com.hedgegate.gateway.provider.ProviderRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

class BasicInferenceRouterTest {

    private final HttpInferenceClient httpClient = new HttpInferenceClient(WebClient.builder());

    @Test
    void routesToDefaultProviderWhenNoneSpecified() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-1", true), httpClient);
        BackupProvider backup = new BackupProvider(endpoint("backup-1", true), httpClient);
        BasicInferenceRouter router = new BasicInferenceRouter(
                new ProviderRegistry(List.of(primary, backup)),
                properties("primary-1")
        );

        assertThat(router.selectProvider(null)).isSameAs(primary);
        assertThat(router.selectProvider("   ")).isSameAs(primary);
    }

    @Test
    void routesToExplicitBackupProviderWhenRequested() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-1", true), httpClient);
        BackupProvider backup = new BackupProvider(endpoint("backup-1", true), httpClient);
        BasicInferenceRouter router = new BasicInferenceRouter(
                new ProviderRegistry(List.of(primary, backup)),
                properties("primary-1")
        );

        assertThat(router.selectProvider("backup-1")).isSameAs(backup);
    }

    @Test
    void rejectsDisabledProvider() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-1", true), httpClient);
        BackupProvider backup = new BackupProvider(endpoint("backup-1", false), httpClient);
        BasicInferenceRouter router = new BasicInferenceRouter(
                new ProviderRegistry(List.of(primary, backup)),
                properties("primary-1")
        );

        assertThatThrownBy(() -> router.selectProvider("backup-1"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("backup-1");
    }

    @Test
    void rejectsUnknownProvider() {
        PrimaryProvider primary = new PrimaryProvider(endpoint("primary-1", true), httpClient);
        BasicInferenceRouter router = new BasicInferenceRouter(
                new ProviderRegistry(List.of(primary)),
                properties("primary-1")
        );

        assertThatThrownBy(() -> router.selectProvider("does-not-exist"))
                .isInstanceOf(ProviderNotFoundException.class);
    }

    private HedgeGateProperties properties(String defaultProviderId) {
        HedgeGateProperties props = new HedgeGateProperties();
        props.getRouting().setDefaultProviderId(defaultProviderId);
        return props;
    }

    private ProviderEndpointConfig endpoint(String id, boolean enabled) {
        ProviderEndpointConfig cfg = new ProviderEndpointConfig();
        cfg.setId(id);
        cfg.setDisplayName(id);
        cfg.setBaseUrl("http://127.0.0.1:9000");
        cfg.setDefaultModel("model-1");
        cfg.setEnabled(enabled);
        return cfg;
    }
}
