package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import com.hedgegate.gateway.provider.ProviderRegistry;
import org.springframework.stereotype.Component;

@Component
public class BasicInferenceRouter implements InferenceRouter {

    private final ProviderRegistry providerRegistry;
    private final HedgeGateProperties properties;

    public BasicInferenceRouter(ProviderRegistry providerRegistry, HedgeGateProperties properties) {
        this.providerRegistry = providerRegistry;
        this.properties = properties;
    }

    @Override
    public InferenceProvider selectProvider(String requestedProviderId) {
        String targetProviderId = (requestedProviderId == null || requestedProviderId.isBlank())
                ? properties.getRouting().getDefaultProviderId()
                : requestedProviderId.trim();

        InferenceProvider provider = providerRegistry.getRequired(targetProviderId);
        if (!provider.enabled()) {
            throw new ProviderUnavailableException(
                    provider.id(),
                    "Inference provider '" + provider.id() + "' is currently disabled"
            );
        }
        return provider;
    }
}
