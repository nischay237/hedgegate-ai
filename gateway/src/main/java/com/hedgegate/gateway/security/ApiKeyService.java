package com.hedgegate.gateway.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;

/**
 * Manages gateway client API keys with SHA-256 hashing at rest.
 * The raw key secret is returned exactly once upon creation and never persisted.
 */
@Service
public class ApiKeyService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public record ApiKeySummary(
            String id,
            String name,
            String keyPrefix,
            Set<String> permissions,
            Instant createdAt,
            Instant expiresAt,
            Instant lastUsedAt,
            boolean revoked,
            boolean expired,
            long requestCount,
            double estimatedCostUsd
    ) {}

    public record CreatedApiKey(
            ApiKeySummary summary,
            String rawKey
    ) {}

    private static final class StoredKey {
        final String id;
        final String name;
        final String keyPrefix;
        final String sha256Hash;
        final Set<String> permissions;
        final Instant createdAt;
        final Instant expiresAt;
        final AtomicReference<Instant> lastUsedAt = new AtomicReference<>();
        volatile boolean revoked;
        final AtomicLong requestCount = new AtomicLong();
        final AtomicLong costMicros = new AtomicLong();

        StoredKey(
                String id,
                String name,
                String keyPrefix,
                String sha256Hash,
                Set<String> permissions,
                Instant createdAt,
                Instant expiresAt
        ) {
            this.id = id;
            this.name = name;
            this.keyPrefix = keyPrefix;
            this.sha256Hash = sha256Hash;
            this.permissions = Set.copyOf(permissions);
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        boolean isExpired() {
            return expiresAt != null && Instant.now().isAfter(expiresAt);
        }

        ApiKeySummary toSummary() {
            return new ApiKeySummary(
                    id,
                    name,
                    keyPrefix,
                    permissions,
                    createdAt,
                    expiresAt,
                    lastUsedAt.get(),
                    revoked,
                    isExpired(),
                    requestCount.get(),
                    costMicros.get() / 1_000_000.0
            );
        }
    }

    private final Map<String, StoredKey> keysById = new ConcurrentHashMap<>();
    private final Map<String, StoredKey> keysByHash = new ConcurrentHashMap<>();

    public CreatedApiKey createKey(String name, Set<String> permissions, Integer expiresInDays) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("API key name must not be blank");
        }
        Set<String> effectivePerms = (permissions == null || permissions.isEmpty())
                ? Set.of("inference:execute")
                : permissions;

        byte[] randomBytes = new byte[24];
        SECURE_RANDOM.nextBytes(randomBytes);
        String tokenBody = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String rawKey = "hg_live_" + tokenBody;
        String prefix = rawKey.substring(0, 14) + "…" + rawKey.substring(rawKey.length() - 4);
        String hash = sha256(rawKey);
        Instant now = Instant.now();
        Instant expiresAt = (expiresInDays != null && expiresInDays > 0)
                ? now.plusSeconds(expiresInDays * 86400L)
                : null;

        String id = "key_" + UUID.randomUUID().toString().substring(0, 8);
        StoredKey stored = new StoredKey(id, name.trim(), prefix, hash, effectivePerms, now, expiresAt);
        keysById.put(id, stored);
        keysByHash.put(hash, stored);

        return new CreatedApiKey(stored.toSummary(), rawKey);
    }

    public List<ApiKeySummary> listKeys() {
        return keysById.values().stream()
                .sorted(Comparator.comparing((StoredKey k) -> k.createdAt).reversed())
                .map(StoredKey::toSummary)
                .toList();
    }

    public Optional<ApiKeySummary> revokeKey(String id) {
        StoredKey stored = keysById.get(id);
        if (stored == null) {
            return Optional.empty();
        }
        stored.revoked = true;
        return Optional.of(stored.toSummary());
    }

    public Optional<String> validateActiveKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        StoredKey stored = keysByHash.get(sha256(rawKey.trim()));
        if (stored == null || stored.revoked || stored.isExpired()) {
            return Optional.empty();
        }
        return Optional.of(stored.id);
    }

    public void recordUsage(String keyId, double estimatedCostUsd) {
        if (keyId == null || keyId.isBlank()) {
            return;
        }
        StoredKey stored = keysById.get(keyId);
        if (stored != null) {
            stored.requestCount.incrementAndGet();
            stored.costMicros.addAndGet(Math.round(Math.max(0.0, estimatedCostUsd) * 1_000_000.0));
            stored.lastUsedAt.set(Instant.now());
        }
    }

    public void clearAllForTest() {
        keysById.clear();
        keysByHash.clear();
    }

    private String sha256(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
