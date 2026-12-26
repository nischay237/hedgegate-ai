package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import reactor.core.publisher.Mono;

/**
 * Core provider contract decoupling gateway routing from specific inference backends.
 */
public interface InferenceProvider {

    String id();

    String displayName();

    ProviderRole role();

    default ProviderProtocol protocol() {
        return ProviderProtocol.MOCK;
    }

    String baseUrl();

    String defaultModel();

    boolean enabled();

    Mono<ProviderInferenceResult> infer(ProviderInferenceCommand command);

    Mono<ProviderHealthResult> checkHealth();
}
