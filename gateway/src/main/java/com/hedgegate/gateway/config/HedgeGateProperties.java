package com.hedgegate.gateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "hedgegate")
public class HedgeGateProperties {

    @Valid
    @NotNull
    private RoutingProperties routing = new RoutingProperties();

    @Valid
    @NotNull
    private ProvidersProperties providers = new ProvidersProperties();

    public RoutingProperties getRouting() {
        return routing;
    }

    public void setRouting(RoutingProperties routing) {
        this.routing = routing;
    }

    public ProvidersProperties getProviders() {
        return providers;
    }

    public void setProviders(ProvidersProperties providers) {
        this.providers = providers;
    }

    public static class RoutingProperties {
        @NotBlank
        private String defaultProviderId;

        public String getDefaultProviderId() {
            return defaultProviderId;
        }

        public void setDefaultProviderId(String defaultProviderId) {
            this.defaultProviderId = defaultProviderId;
        }
    }

    public static class ProvidersProperties {
        @Valid
        @NotNull
        private ProviderEndpointConfig primary = new ProviderEndpointConfig();

        @Valid
        @NotNull
        private ProviderEndpointConfig backup = new ProviderEndpointConfig();

        public ProviderEndpointConfig getPrimary() {
            return primary;
        }

        public void setPrimary(ProviderEndpointConfig primary) {
            this.primary = primary;
        }

        public ProviderEndpointConfig getBackup() {
            return backup;
        }

        public void setBackup(ProviderEndpointConfig backup) {
            this.backup = backup;
        }
    }

    public static class ProviderEndpointConfig {
        @NotBlank
        private String id;

        @NotBlank
        private String displayName;

        @NotBlank
        private String baseUrl;

        @NotBlank
        private String inferencePath = "/v1/infer";

        @NotBlank
        private String healthPath = "/health";

        @NotBlank
        private String defaultModel;

        @NotNull
        private Duration connectTimeout = Duration.ofSeconds(2);

        @NotNull
        private Duration responseTimeout = Duration.ofSeconds(10);

        private boolean enabled = true;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getDisplayName() {
            return displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getInferencePath() {
            return inferencePath;
        }

        public void setInferencePath(String inferencePath) {
            this.inferencePath = inferencePath;
        }

        public String getHealthPath() {
            return healthPath;
        }

        public void setHealthPath(String healthPath) {
            this.healthPath = healthPath;
        }

        public String getDefaultModel() {
            return defaultModel;
        }

        public void setDefaultModel(String defaultModel) {
            this.defaultModel = defaultModel;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getResponseTimeout() {
            return responseTimeout;
        }

        public void setResponseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
