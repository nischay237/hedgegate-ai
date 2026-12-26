package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.observability.GatewayMetrics;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderRegistry;
import com.hedgegate.gateway.provider.ProviderRole;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Reactive hedged request router implementing speculative backup dispatch,
 * token-bucket cost guardrails, immediate error failover, Resilience4j circuit breaking,
 * and automatic cancellation of slower in-flight provider calls via {@link Mono#firstWithValue}.
 */
@Component
@Primary
public class HedgedInferenceRouter implements InferenceRouter {

    private static final Logger log = LoggerFactory.getLogger(HedgedInferenceRouter.class);

    private final BasicInferenceRouter basicRouter;
    private final ProviderRegistry providerRegistry;
    private final HedgeGateProperties properties;
    private final HedgeBudgetLimiter budgetLimiter;
    private final CircuitBreaker primaryCircuitBreaker;
    private final GatewayMetrics metrics;

    public HedgedInferenceRouter(
            BasicInferenceRouter basicRouter,
            ProviderRegistry providerRegistry,
            HedgeGateProperties properties,
            HedgeBudgetLimiter budgetLimiter,
            CircuitBreakerRegistry circuitBreakerRegistry,
            GatewayMetrics metrics
    ) {
        this.basicRouter = basicRouter;
        this.providerRegistry = providerRegistry;
        this.properties = properties;
        this.budgetLimiter = budgetLimiter;
        this.primaryCircuitBreaker = circuitBreakerRegistry.circuitBreaker(
                properties.getHedging().getCircuitBreakerName()
        );
        this.metrics = metrics;
    }

    @Override
    public InferenceProvider selectProvider(String requestedProviderId) {
        return basicRouter.selectProvider(requestedProviderId);
    }

    public Mono<RoutedInferenceOutcome> execute(String requestedProviderId, ProviderInferenceCommand command) {
        return Mono.defer(() -> {
            metrics.recordRequest();
            budgetLimiter.recordRequest();

            long timeoutMs = properties.getHedging().getTimeoutMs();
            Duration hardTimeout = Duration.ofMillis(timeoutMs);

            // Preserve explicit providerId override support
            if (requestedProviderId != null && !requestedProviderId.isBlank()) {
                InferenceProvider explicitProvider = basicRouter.selectProvider(requestedProviderId);
                return invokeSingle(explicitProvider, command, hardTimeout, false, "EXPLICIT_PROVIDER");
            }

            InferenceProvider primary = basicRouter.selectProvider(null);
            Optional<InferenceProvider> enabledBackup = findEnabledBackup(primary.id());

            if (!properties.getHedging().isEnabled() || enabledBackup.isEmpty()) {
                return invokePrimaryWithCircuitBreaker(primary, command, hardTimeout, "PRIMARY_DIRECT");
            }

            InferenceProvider backup = enabledBackup.get();

            // Bypass primary immediately with 0ms delay when primary circuit breaker is OPEN
            if (primaryCircuitBreaker.getState() == CircuitBreaker.State.OPEN) {
                log.warn(
                        "Primary circuit breaker OPEN for requestId={} correlationId={}; bypassing primary to backup={}",
                        command.requestId(),
                        command.correlationId(),
                        backup.id()
                );
                return invokeSingle(backup, command, hardTimeout, false, "BACKUP_CIRCUIT_OPEN");
            }

            return executeHedgedRace(primary, backup, command, hardTimeout);
        });
    }

    private Mono<RoutedInferenceOutcome> executeHedgedRace(
            InferenceProvider primary,
            InferenceProvider backup,
            ProviderInferenceCommand command,
            Duration hardTimeout
    ) {
        long delayMs = properties.getHedging().getDelayMs();
        long timeoutMs = hardTimeout.toMillis();

        AtomicBoolean primaryFailed = new AtomicBoolean(false);
        AtomicBoolean hedgeTriggered = new AtomicBoolean(false);
        AtomicReference<Throwable> primaryError = new AtomicReference<>();
        AtomicReference<Throwable> backupError = new AtomicReference<>();
        Sinks.Empty<Void> primaryFailedSignal = Sinks.empty();

        Mono<ProviderInferenceResult> primaryAttempt = Mono.defer(() -> primary.infer(command))
                .transformDeferred(CircuitBreakerOperator.of(primaryCircuitBreaker))
                .onErrorResume(ex -> {
                    primaryError.set(ex);
                    primaryFailed.set(true);
                    metrics.recordPrimaryError();
                    log.warn(
                            "Primary provider '{}' failed for requestId={}; signalling immediate backup failover: {}",
                            primary.id(),
                            command.requestId(),
                            ex.getMessage()
                    );
                    primaryFailedSignal.tryEmitEmpty();
                    return Mono.empty();
                });

        Mono<Void> hedgeDelayTrigger = Mono.delay(Duration.ofMillis(delayMs)).then();

        Mono<ProviderInferenceResult> backupAttempt = Mono.firstWithSignal(
                        hedgeDelayTrigger,
                        primaryFailedSignal.asMono()
                )
                .then(Mono.defer(() -> {
                    if (primaryFailed.get()) {
                        return invokeBackupForRace(backup, command, backupError);
                    }
                    if (!budgetLimiter.tryConsume()) {
                        metrics.recordHedgeSkippedBudget();
                        log.debug(
                                "Skipping speculative hedge for requestId={} due to exhausted token budget (available={})",
                                command.requestId(),
                                budgetLimiter.availableTokens()
                        );
                        // Still allow failover if the slow primary later fails before timeout
                        return primaryFailedSignal.asMono()
                                .then(Mono.defer(() -> invokeBackupForRace(backup, command, backupError)));
                    }
                    hedgeTriggered.set(true);
                    metrics.recordHedgeTriggered();
                    log.info(
                            "Hedge timer ({}ms) elapsed for requestId={}; dispatching backup provider '{}'",
                            delayMs,
                            command.requestId(),
                            backup.id()
                    );
                    return invokeBackupForRace(backup, command, backupError);
                }));

        return Mono.firstWithValue(primaryAttempt, backupAttempt)
                .onErrorMap(
                        NoSuchElementException.class,
                        ex -> buildCombinedFailure(
                                primary.id(),
                                backup.id(),
                                primaryError.get(),
                                backupError.get()
                        )
                )
                .switchIfEmpty(Mono.defer(() -> Mono.error(buildCombinedFailure(
                        primary.id(),
                        backup.id(),
                        primaryError.get(),
                        backupError.get()
                ))))
                .timeout(hardTimeout)
                .onErrorMap(
                        TimeoutException.class,
                        ex -> new ProviderInvocationException(
                                primary.id(),
                                HttpStatus.GATEWAY_TIMEOUT,
                                "Inference request exceeded gateway hard timeout of " + timeoutMs + "ms",
                                ex
                        )
                )
                .map(result -> {
                    metrics.recordWinner(result.providerRole());
                    boolean wasHedged = hedgeTriggered.get();
                    String decision;
                    if (result.providerRole() == ProviderRole.PRIMARY) {
                        decision = wasHedged ? "PRIMARY_WIN_AFTER_HEDGE" : "PRIMARY_WIN_BEFORE_HEDGE";
                    } else {
                        decision = (primaryFailed.get() && !wasHedged)
                                ? "BACKUP_FAILOVER_ON_ERROR"
                                : "BACKUP_HEDGE_WIN";
                    }
                    return new RoutedInferenceOutcome(result, wasHedged, decision);
                });
    }

    private Mono<ProviderInferenceResult> invokeBackupForRace(
            InferenceProvider backup,
            ProviderInferenceCommand command,
            AtomicReference<Throwable> backupError
    ) {
        return Mono.defer(() -> backup.infer(command))
                .onErrorResume(ex -> {
                    backupError.set(ex);
                    log.warn(
                            "Backup provider '{}' failed for requestId={}: {}",
                            backup.id(),
                            command.requestId(),
                            ex.getMessage()
                    );
                    return Mono.empty();
                });
    }

    private Mono<RoutedInferenceOutcome> invokeSingle(
            InferenceProvider provider,
            ProviderInferenceCommand command,
            Duration hardTimeout,
            boolean hedged,
            String routingDecision
    ) {
        return Mono.defer(() -> provider.infer(command))
                .timeout(hardTimeout)
                .onErrorMap(
                        TimeoutException.class,
                        ex -> new ProviderInvocationException(
                                provider.id(),
                                HttpStatus.GATEWAY_TIMEOUT,
                                "Provider '" + provider.id() + "' exceeded gateway timeout of " + hardTimeout.toMillis() + "ms",
                                ex
                        )
                )
                .map(result -> {
                    metrics.recordWinner(result.providerRole());
                    return new RoutedInferenceOutcome(result, hedged, routingDecision);
                });
    }

    private Mono<RoutedInferenceOutcome> invokePrimaryWithCircuitBreaker(
            InferenceProvider primary,
            ProviderInferenceCommand command,
            Duration hardTimeout,
            String routingDecision
    ) {
        return Mono.defer(() -> primary.infer(command))
                .transformDeferred(CircuitBreakerOperator.of(primaryCircuitBreaker))
                .doOnError(ex -> metrics.recordPrimaryError())
                .timeout(hardTimeout)
                .onErrorMap(
                        TimeoutException.class,
                        ex -> new ProviderInvocationException(
                                primary.id(),
                                HttpStatus.GATEWAY_TIMEOUT,
                                "Provider '" + primary.id() + "' exceeded gateway timeout of " + hardTimeout.toMillis() + "ms",
                                ex
                        )
                )
                .map(result -> {
                    metrics.recordWinner(result.providerRole());
                    return new RoutedInferenceOutcome(result, false, routingDecision);
                });
    }

    private Optional<InferenceProvider> findEnabledBackup(String primaryId) {
        return providerRegistry.findByRole(ProviderRole.BACKUP).stream()
                .filter(InferenceProvider::enabled)
                .filter(p -> !p.id().equals(primaryId))
                .findFirst();
    }

    private ProviderInvocationException buildCombinedFailure(
            String primaryId,
            String backupId,
            Throwable primaryErr,
            Throwable backupErr
    ) {
        String primaryMsg = primaryErr != null ? primaryErr.getMessage() : "no response";
        String backupMsg = backupErr != null ? backupErr.getMessage() : "no response";
        HttpStatus status = isTimeout(primaryErr) && isTimeout(backupErr)
                ? HttpStatus.GATEWAY_TIMEOUT
                : HttpStatus.BAD_GATEWAY;
        String detail = String.format(
                "All inference providers failed (primary '%s': %s; backup '%s': %s)",
                primaryId,
                primaryMsg,
                backupId,
                backupMsg
        );
        return new ProviderInvocationException(primaryId, status, detail, backupErr != null ? backupErr : primaryErr);
    }

    private boolean isTimeout(Throwable ex) {
        if (ex instanceof ProviderInvocationException pie) {
            return pie.getStatus() == HttpStatus.GATEWAY_TIMEOUT;
        }
        return ex instanceof TimeoutException;
    }
}
