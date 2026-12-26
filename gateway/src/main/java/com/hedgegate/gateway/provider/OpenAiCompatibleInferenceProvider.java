package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Production reactive {@link InferenceProvider} adapter for any OpenAI-compatible
 * inference API (OpenAI, Groq, Together, OpenRouter, vLLM, Ollama /v1, etc.).
 */
public class OpenAiCompatibleInferenceProvider implements InferenceProvider {

    private final ProviderEndpointConfig config;
    private final ProviderRole role;
    private final OpenAiCompatibleClient client;
    private final WebClient webClient;

    public OpenAiCompatibleInferenceProvider(
            ProviderEndpointConfig config,
            ProviderRole role,
            OpenAiCompatibleClient client
    ) {
        this.config = config;
        this.role = role;
        this.client = client;
        this.webClient = client.buildClient(config);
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
    public ProviderProtocol protocol() {
        return ProviderProtocol.OPENAI_COMPATIBLE;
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
        return client.invokeInference(webClient, config, role, command);
    }

    @Override
    public Mono<ProviderHealthResult> checkHealth() {
        return client.probeHealth(webClient, config, role);
    }
}
