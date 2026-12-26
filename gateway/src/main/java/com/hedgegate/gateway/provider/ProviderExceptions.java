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
        public static final String DEFAULT_ERROR_CODE = "PROVIDER_INVOCATION_FAILED";

        private final String providerId;
        private final HttpStatus status;
        private final String errorCode;

        public ProviderInvocationException(
                String providerId,
                HttpStatus status,
                String errorCode,
                String message,
                Throwable cause
        ) {
            super(message, cause);
            this.providerId = providerId;
            this.status = status;
            this.errorCode = (errorCode == null || errorCode.isBlank()) ? DEFAULT_ERROR_CODE : errorCode;
        }

        public ProviderInvocationException(String providerId, HttpStatus status, String errorCode, String message) {
            this(providerId, status, errorCode, message, null);
        }

        public ProviderInvocationException(String providerId, HttpStatus status, String message, Throwable cause) {
            this(providerId, status, DEFAULT_ERROR_CODE, message, cause);
        }

        public ProviderInvocationException(String providerId, HttpStatus status, String message) {
            this(providerId, status, DEFAULT_ERROR_CODE, message, null);
        }

        public String getProviderId() {
            return providerId;
        }

        public HttpStatus getStatus() {
            return status;
        }

        public String getErrorCode() {
            return errorCode;
        }
    }
}
