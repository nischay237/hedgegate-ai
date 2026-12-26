package com.hedgegate.gateway.provider;

import com.hedgegate.gateway.provider.ProviderExceptions.ProviderNotFoundException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class ProviderRegistry {

    private final Map<String, InferenceProvider> providersById;

    public ProviderRegistry(List<InferenceProvider> providers) {
        Map<String, InferenceProvider> map = new LinkedHashMap<>();
        for (InferenceProvider provider : providers) {
            if (map.containsKey(provider.id())) {
                throw new IllegalStateException("Duplicate inference provider id configured: " + provider.id());
            }
            map.put(provider.id(), provider);
        }
        this.providersById = Collections.unmodifiableMap(map);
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

    public List<InferenceProvider> findByRole(ProviderRole role) {
        return providersById.values().stream()
                .filter(p -> p.role() == role)
                .toList();
    }

    public Collection<InferenceProvider> findAll() {
        return providersById.values();
    }
}
