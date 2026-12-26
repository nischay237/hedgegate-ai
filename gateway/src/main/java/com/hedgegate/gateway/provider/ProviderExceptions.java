package com.hedgegate.gateway.provider;

import org.springframework.http.HttpStatus;

public final class ProviderExceptions {

    private ProviderExceptions() {
    }

    public static class ProviderNotFoundException extends RuntimeException {
        private final String providerId;

        public ProviderNotFoundException(String providerId) {
            super("Inference provider not found: " + providerId);
            this.providerId = providerId;
        }

        public String getProviderId() {
            return providerId;
        }
    }

    public static class ProviderUnavailableException extends RuntimeException {
        private final String providerId;

        public ProviderUnavailableException(String providerId, String message) {
            super(message);
            this.providerId = providerId;
        }

        public String getProviderId() {
            return providerId;
        }
    }

    public static class ProviderInvocationException extends RuntimeException {
        private final String providerId;
        private final HttpStatus status;

        public ProviderInvocationException(String providerId, HttpStatus status, String message, Throwable cause) {
            super(message, cause);
            this.providerId = providerId;
            this.status = status;
        }

        public ProviderInvocationException(String providerId, HttpStatus status, String message) {
            super(message);
            this.providerId = providerId;
            this.status = status;
        }

        public String getProviderId() {
            return providerId;
        }

        public HttpStatus getStatus() {
            return status;
        }
    }
}
