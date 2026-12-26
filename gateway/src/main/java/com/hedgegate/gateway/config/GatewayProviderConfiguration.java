package com.hedgegate.gateway.config;

import com.hedgegate.gateway.provider.BackupProvider;
import com.hedgegate.gateway.provider.HttpInferenceClient;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.PrimaryProvider;
import com.hedgegate.gateway.provider.ProviderRegistry;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class GatewayProviderConfiguration {

    @Bean
    public HttpInferenceClient httpInferenceClient(WebClient.Builder webClientBuilder) {
        return new HttpInferenceClient(webClientBuilder);
    }

    @Bean
    public PrimaryProvider primaryProvider(HedgeGateProperties properties, HttpInferenceClient httpClient) {
        return new PrimaryProvider(properties.getProviders().getPrimary(), httpClient);
    }

    @Bean
    public BackupProvider backupProvider(HedgeGateProperties properties, HttpInferenceClient httpClient) {
        return new BackupProvider(properties.getProviders().getBackup(), httpClient);
    }

    @Bean
    public ProviderRegistry providerRegistry(List<InferenceProvider> providers) {
        return new ProviderRegistry(providers);
    }
}
