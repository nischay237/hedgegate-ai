package com.hedgegate.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.BackupProvider;
import com.hedgegate.gateway.provider.HttpInferenceClient;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.OpenAiCompatibleClient;
import com.hedgegate.gateway.provider.OpenAiCompatibleInferenceProvider;
import com.hedgegate.gateway.provider.PrimaryProvider;
import com.hedgegate.gateway.provider.ProviderProtocol;
import com.hedgegate.gateway.provider.ProviderRegistry;
import com.hedgegate.gateway.provider.ProviderRole;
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
    public OpenAiCompatibleClient openAiCompatibleClient(
            WebClient.Builder webClientBuilder,
            ObjectMapper objectMapper
    ) {
        return new OpenAiCompatibleClient(webClientBuilder, objectMapper);
    }

    @Bean("primaryInferenceProvider")
    public InferenceProvider primaryInferenceProvider(
            HedgeGateProperties properties,
            HttpInferenceClient httpClient,
            OpenAiCompatibleClient openAiClient
    ) {
        ProviderEndpointConfig cfg = properties.getProviders().getPrimary();
        if (cfg.getProtocol() == ProviderProtocol.OPENAI_COMPATIBLE) {
            return new OpenAiCompatibleInferenceProvider(cfg, ProviderRole.PRIMARY, openAiClient);
        }
        return new PrimaryProvider(cfg, httpClient);
    }

    @Bean("backupInferenceProvider")
    public InferenceProvider backupInferenceProvider(
            HedgeGateProperties properties,
            HttpInferenceClient httpClient,
            OpenAiCompatibleClient openAiClient
    ) {
        ProviderEndpointConfig cfg = properties.getProviders().getBackup();
        if (cfg.getProtocol() == ProviderProtocol.OPENAI_COMPATIBLE) {
            return new OpenAiCompatibleInferenceProvider(cfg, ProviderRole.BACKUP, openAiClient);
        }
        return new BackupProvider(cfg, httpClient);
    }

    @Bean
    public ProviderRegistry providerRegistry(List<InferenceProvider> providers, HedgeGateProperties properties) {
        ProviderRegistry registry = new ProviderRegistry(providers);
        registry.attachInitialConfig(properties.getProviders().getPrimary(), ProviderRole.PRIMARY, 1);
        registry.attachInitialConfig(properties.getProviders().getBackup(), ProviderRole.BACKUP, 2);
        return registry;
    }
}
