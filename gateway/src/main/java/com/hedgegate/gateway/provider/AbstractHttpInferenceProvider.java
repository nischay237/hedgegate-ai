package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

public abstract class AbstractHttpInferenceProvider implements InferenceProvider {

    private final ProviderEndpointConfig config;
    private final ProviderRole role;
    private final HttpInferenceClient httpClient;
    private final WebClient webClient;

    protected AbstractHttpInferenceProvider(
            ProviderEndpointConfig config,
            ProviderRole role,
            HttpInferenceClient httpClient
    ) {
        this.config = config;
        this.role = role;
        this.httpClient = httpClient;
        this.webClient = httpClient.buildClient(config);
    }

    @Override
    public String id() {
        return config.getId();
    }

    @Override
    public String displayName() {
        return config.getDisplayName();
    }

    @Override
    public ProviderRole role() {
        return role;
    }

    @Override
    public String baseUrl() {
        return config.getBaseUrl();
    }

    @Override
    public String defaultModel() {
        return config.getDefaultModel();
    }

    @Override
    public boolean enabled() {
        return config.isEnabled();
    }

    @Override
    public Mono<ProviderInferenceResult> infer(ProviderInferenceCommand command) {
        if (!config.isEnabled()) {
            return Mono.error(new ProviderUnavailableException(
                    config.getId(),
                    "Provider '" + config.getId() + "' is disabled"
            ));
        }
        return httpClient.invokeInference(webClient, config, role, command);
    }

    @Override
    public Mono<ProviderHealthResult> checkHealth() {
        return httpClient.probeHealth(webClient, config, role);
    }
}
