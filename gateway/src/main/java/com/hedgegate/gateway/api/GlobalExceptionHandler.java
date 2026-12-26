package com.hedgegate.gateway.api;

import com.hedgegate.gateway.api.GatewayDtos.ApiErrorResponse;
import com.hedgegate.gateway.api.GatewayDtos.FieldValidationError;
import com.hedgegate.gateway.observability.CorrelationContext;
import com.hedgegate.gateway.observability.SecretRedactor;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderNotFoundException;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderUnavailableException;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(WebExchangeBindException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleValidation(
            WebExchangeBindException ex,
            ServerWebExchange exchange
    ) {
        List<FieldValidationError> errors = ex.getFieldErrors().stream()
                .map(fe -> new FieldValidationError(fe.getField(), fe.getDefaultMessage()))
                .toList();
        return Mono.just(buildResponse(
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR",
                "Request validation failed",
                exchange,
                errors
        ));
    }

    @ExceptionHandler(ServerWebInputException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleMalformedInput(
            ServerWebInputException ex,
            ServerWebExchange exchange
    ) {
        return Mono.just(buildResponse(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST_PAYLOAD",
                ex.getReason() != null ? ex.getReason() : "Malformed request payload",
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(ProviderNotFoundException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleProviderNotFound(
            ProviderNotFoundException ex,
            ServerWebExchange exchange
    ) {
        return Mono.just(buildResponse(
                HttpStatus.NOT_FOUND,
                "PROVIDER_NOT_FOUND",
                ex.getMessage(),
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(ProviderUnavailableException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleProviderUnavailable(
            ProviderUnavailableException ex,
            ServerWebExchange exchange
    ) {
        return Mono.just(buildResponse(
                HttpStatus.SERVICE_UNAVAILABLE,
                "PROVIDER_UNAVAILABLE",
                ex.getMessage(),
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(ProviderInvocationException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleProviderInvocation(
            ProviderInvocationException ex,
            ServerWebExchange exchange
    ) {
        String safeMessage = SecretRedactor.redact(ex.getMessage());
        log.warn(
                "Upstream provider invocation failed providerId={} status={} code={} message={}",
                ex.getProviderId(),
                ex.getStatus(),
                ex.getErrorCode(),
                safeMessage
        );
        return Mono.just(buildResponse(
                ex.getStatus(),
                ex.getErrorCode(),
                safeMessage,
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleIllegalArgument(
            IllegalArgumentException ex,
            ServerWebExchange exchange
    ) {
        return Mono.just(buildResponse(
                HttpStatus.BAD_REQUEST,
                "INVALID_CONFIGURATION",
                SecretRedactor.redact(ex.getMessage()),
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleResponseStatus(
            ResponseStatusException ex,
            ServerWebExchange exchange
    ) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        return Mono.just(buildResponse(
                status,
                "HTTP_" + status.value(),
                ex.getReason() != null ? ex.getReason() : status.getReasonPhrase(),
                exchange,
                List.of()
        ));
    }

    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<ApiErrorResponse>> handleGeneric(
            Exception ex,
            ServerWebExchange exchange
    ) {
        log.error("Unhandled gateway exception on path={}", exchange.getRequest().getPath().value(), ex);
        return Mono.just(buildResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_GATEWAY_ERROR",
                "An unexpected internal error occurred",
                exchange,
                List.of()
        ));
    }

    private ResponseEntity<ApiErrorResponse> buildResponse(
            HttpStatus status,
            String code,
            String message,
            ServerWebExchange exchange,
            List<FieldValidationError> fieldErrors
    ) {
        String requestId = (String) exchange.getAttributes().get(CorrelationContext.REQUEST_ID_ATTR);
        String correlationId = (String) exchange.getAttributes().get(CorrelationContext.CORRELATION_ID_ATTR);

        ApiErrorResponse body = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                code,
                message,
                exchange.getRequest().getPath().value(),
                requestId,
                correlationId,
                fieldErrors
        );
        return ResponseEntity.status(status).body(body);
    }
}
