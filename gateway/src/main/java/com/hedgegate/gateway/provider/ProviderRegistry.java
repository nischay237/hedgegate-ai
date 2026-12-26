package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.config.HedgeGateProperties.ProviderEndpointConfig;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderNotFoundException;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public class ProviderRegistry {

    public record ProviderMetadata(
            String id,
            String displayName,
            ProviderRole role,
            ProviderProtocol protocol,
            String baseUrl,
            String inferencePath,
            String healthPath,
            String defaultModel,
            long connectTimeoutMs,
            long responseTimeoutMs,
            int priority,
            boolean enabled,
            boolean apiKeyConfigured,
            String apiKeyMasked
    ) {}

    private final Map<String, InferenceProvider> providersById = new ConcurrentHashMap<>();
    private final Map<String, ProviderMetadata> metadataById = new ConcurrentHashMap<>();
    private final Map<String, String> storedSecretsById = new ConcurrentHashMap<>();

    public ProviderRegistry(List<InferenceProvider> providers) {
        int idx = 1;
        for (InferenceProvider provider : providers) {
            if (providersById.containsKey(provider.id())) {
                throw new IllegalStateException("Duplicate inference provider id configured: " + provider.id());
            }
            providersById.put(provider.id(), provider);
            metadataById.put(provider.id(), defaultMetadata(provider, idx++));
        }
    }

    public void attachInitialConfig(ProviderEndpointConfig cfg, ProviderRole role, int priority) {
        if (cfg == null || cfg.getId() == null) {
            return;
        }
        String key = cfg.getApiKey() == null ? "" : cfg.getApiKey().trim();
        if (!key.isEmpty()) {
            storedSecretsById.put(cfg.getId(), key);
        }
        metadataById.put(cfg.getId(), new ProviderMetadata(
                cfg.getId(),
                cfg.getDisplayName(),
                role,
                cfg.getProtocol(),
                cfg.getBaseUrl(),
                cfg.getInferencePath(),
                cfg.getHealthPath(),
                cfg.getDefaultModel(),
                cfg.getConnectTimeout().toMillis(),
                cfg.getResponseTimeout().toMillis(),
                priority,
                cfg.isEnabled(),
                !key.isEmpty(),
                maskApiKey(key)
        ));
    }

    public ProviderMetadata upsert(
            InferenceProvider provider,
            ProviderEndpointConfig cfg,
            ProviderRole role,
            int priority,
            boolean preserveExistingSecretIfBlank
    ) {
        String providedKey = cfg.getApiKey() == null ? "" : cfg.getApiKey().trim();
        String effectiveKey = providedKey;
        if (effectiveKey.isEmpty() && preserveExistingSecretIfBlank) {
            effectiveKey = storedSecretsById.getOrDefault(cfg.getId(), "");
        }
        if (!effectiveKey.isEmpty()) {
            storedSecretsById.put(cfg.getId(), effectiveKey);
        } else {
            storedSecretsById.remove(cfg.getId());
        }

        providersById.put(provider.id(), provider);
        ProviderMetadata meta = new ProviderMetadata(
                cfg.getId(),
                cfg.getDisplayName(),
                role,
                cfg.getProtocol(),
                cfg.getBaseUrl(),
                cfg.getInferencePath(),
                cfg.getHealthPath(),
                cfg.getDefaultModel(),
                cfg.getConnectTimeout().toMillis(),
                cfg.getResponseTimeout().toMillis(),
                priority,
                cfg.isEnabled(),
                !effectiveKey.isEmpty(),
                maskApiKey(effectiveKey)
        );
        metadataById.put(provider.id(), meta);
        return meta;
    }

    public String getStoredSecretOrEmpty(String providerId) {
        return storedSecretsById.getOrDefault(providerId, "");
    }

    public boolean remove(String providerId) {
        InferenceProvider removed = providersById.remove(providerId);
        metadataById.remove(providerId);
        storedSecretsById.remove(providerId);
        return removed != null;
    }

    public InferenceProvider getRequired(String providerId) {
        InferenceProvider provider = providersById.get(providerId);
        if (provider == null) {
            throw new ProviderNotFoundException(providerId);
        }
        return provider;
    }

    public Optional<InferenceProvider> findById(String providerId) {
        return Optional.ofNullable(providersById.get(providerId));
    }

    public Optional<ProviderMetadata> findMetadata(String providerId) {
        return Optional.ofNullable(metadataById.get(providerId));
    }

    public List<InferenceProvider> findByRole(ProviderRole role) {
        return providersById.values().stream()
                .filter(p -> p.role() == role)
                .sorted(Comparator.comparingInt(p -> metadataById.getOrDefault(p.id(), defaultMetadata(p, 99)).priority()))
                .toList();
    }

    public Collection<InferenceProvider> findAll() {
        return providersById.values().stream()
                .sorted(Comparator.comparingInt(p -> metadataById.getOrDefault(p.id(), defaultMetadata(p, 99)).priority()))
                .toList();
    }

    public static String maskApiKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return "";
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() <= 8) {
            return "••••••••";
        }
        return trimmed.substring(0, 4) + "••••••••" + trimmed.substring(trimmed.length() - 4);
    }

    private ProviderMetadata defaultMetadata(InferenceProvider p, int priority) {
        return new ProviderMetadata(
                p.id(),
                p.displayName(),
                p.role(),
                p.protocol(),
                p.baseUrl(),
                p.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/chat/completions" : "/v1/infer",
                p.protocol() == ProviderProtocol.OPENAI_COMPATIBLE ? "/v1/models" : "/health",
                p.defaultModel(),
                Duration.ofSeconds(2).toMillis(),
                Duration.ofSeconds(10).toMillis(),
                priority,
                p.enabled(),
                false,
                ""
        );
    }
}
