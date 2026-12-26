package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;

public class BackupProvider extends AbstractHttpInferenceProvider {

    public BackupProvider(ProviderEndpointConfig config, HttpInferenceClient httpClient) {
        super(config, ProviderRole.BACKUP, httpClient);
    }
}
