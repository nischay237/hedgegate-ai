package com.hedgegate.gateway.observability;

import java.util.regex.Pattern;

/**
 * Defensive redactor preventing API keys or bearer tokens from ever appearing
 * in logs, error envelopes, or health check details.
 */
public final class SecretRedactor {

    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._\\-+=/]{6,}");
    private static final Pattern KEY_PREFIX_PATTERN =
            Pattern.compile("\\b(sk-[A-Za-z0-9_-]{8,}|gsk_[A-Za-z0-9_-]{8,}|xai-[A-Za-z0-9_-]{8,}|or-[A-Za-z0-9_-]{8,})\\b");

    private SecretRedactor() {
    }

    public static String redact(String input, String configuredSecret) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String sanitized = input;
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            sanitized = sanitized.replace(configuredSecret, "[REDACTED]");
        }
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = KEY_PREFIX_PATTERN.matcher(sanitized).replaceAll("[REDACTED]");
        return sanitized;
    }

    public static String redact(String input) {
        return redact(input, null);
    }
}
