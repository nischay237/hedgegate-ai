package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;

public class PrimaryProvider extends AbstractHttpInferenceProvider {

    public PrimaryProvider(ProviderEndpointConfig config, HttpInferenceClient httpClient) {
        super(config, ProviderRole.PRIMARY, httpClient);
    }
}
