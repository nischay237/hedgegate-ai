package com.hedgegate.gateway.routing;

import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.hedging.HedgingPolicyStore;
import com.hedgegate.gateway.hedging.HedgingPolicyStore.HedgingPolicy;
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
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Reactive hedged request router implementing speculative backup dispatch,
 * token-bucket cost guardrails, immediate error failover, Resilience4j circuit breaking,
 * execution timeline capture, and automatic cancellation of slower in-flight provider calls.
 */
@Component
@Primary
public class HedgedInferenceRouter implements InferenceRouter {

    private static final Logger log = LoggerFactory.getLogger(HedgedInferenceRouter.class);

    private final BasicInferenceRouter basicRouter;
    private final ProviderRegistry providerRegistry;
    private final HedgingPolicyStore policyStore;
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
        this(
                basicRouter,
                providerRegistry,
                new HedgingPolicyStore(properties),
                properties,
                budgetLimiter,
                circuitBreakerRegistry,
                metrics
        );
    }

    @Autowired
    public HedgedInferenceRouter(
            BasicInferenceRouter basicRouter,
            ProviderRegistry providerRegistry,
            HedgingPolicyStore policyStore,
            HedgeGateProperties properties,
            HedgeBudgetLimiter budgetLimiter,
            CircuitBreakerRegistry circuitBreakerRegistry,
            GatewayMetrics metrics
    ) {
        this.basicRouter = basicRouter;
        this.providerRegistry = providerRegistry;
        this.policyStore = policyStore;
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
            long startNanos = System.nanoTime();
            List<RoutingTimelineEvent> timeline = new CopyOnWriteArrayList<>();
            HedgingPolicy policy = policyStore.get();

            metrics.recordRequest();
            budgetLimiter.recordRequest();

            long timeoutMs = policy.timeoutMs();
            Duration hardTimeout = Duration.ofMillis(timeoutMs);

            // Preserve explicit providerId override support
            if (requestedProviderId != null && !requestedProviderId.isBlank()) {
                InferenceProvider explicitProvider = basicRouter.selectProvider(requestedProviderId);
                timeline.add(event(startNanos, "EXPLICIT_ROUTE", explicitProvider.id(),
                        "Direct routing requested by caller"));
                return invokeSingle(explicitProvider, command, hardTimeout, false, "EXPLICIT_PROVIDER", startNanos, timeline);
            }

            InferenceProvider primary = resolvePrimary(policy);
            Optional<InferenceProvider> enabledBackup = resolveBackup(policy, primary.id());

            if (!policy.enabled() || enabledBackup.isEmpty()) {
                timeline.add(event(startNanos, "PRIMARY_STARTED", primary.id(),
                        "Hedging disabled or no enabled backup; direct primary dispatch"));
                return invokePrimaryWithCircuitBreaker(primary, command, hardTimeout, "PRIMARY_DIRECT", startNanos, timeline);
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
                timeline.add(event(startNanos, "CIRCUIT_OPEN_BYPASS", primary.id(),
                        "Primary circuit breaker is OPEN; bypassing directly to " + backup.id()));
                timeline.add(event(startNanos, "BACKUP_STARTED", backup.id(),
                        "Backup dispatched immediately (0ms delay)"));
                return invokeSingle(backup, command, hardTimeout, false, "BACKUP_CIRCUIT_OPEN", startNanos, timeline);
            }

            return executeHedgedRace(primary, backup, command, policy, hardTimeout, startNanos, timeline);
        });
    }

    private Mono<RoutedInferenceOutcome> executeHedgedRace(
            InferenceProvider primary,
            InferenceProvider backup,
            ProviderInferenceCommand command,
            HedgingPolicy policy,
            Duration hardTimeout,
            long startNanos,
            List<RoutingTimelineEvent> timeline
    ) {
        long delayMs = policy.delayMs();
        long timeoutMs = hardTimeout.toMillis();

        AtomicBoolean primaryFailed = new AtomicBoolean(false);
        AtomicBoolean hedgeTriggered = new AtomicBoolean(false);
        AtomicReference<Throwable> primaryError = new AtomicReference<>();
        AtomicReference<Throwable> backupError = new AtomicReference<>();
        Sinks.Empty<Void> primaryFailedSignal = Sinks.empty();

        Mono<ProviderInferenceResult> primaryAttempt = Mono.defer(() -> {
                    timeline.add(event(startNanos, "PRIMARY_STARTED", primary.id(),
                            "Dispatched primary inference request"));
                    return primary.infer(command);
                })
                .doOnCancel(() -> timeline.add(event(startNanos, "LOSING_REQUEST_CANCELLED", primary.id(),
                        "Primary in-flight request cancelled after faster winner")))
                .transformDeferred(CircuitBreakerOperator.of(primaryCircuitBreaker))
                .onErrorResume(ex -> {
                    primaryError.set(ex);
                    primaryFailed.set(true);
                    metrics.recordPrimaryError();
                    timeline.add(event(startNanos, "PRIMARY_ERROR", primary.id(),
                            "Primary failed: " + safeSummary(ex)));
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
                        if (!policy.fallbackOnPrimaryError()) {
                            return Mono.empty();
                        }
                        timeline.add(event(startNanos, "BACKUP_STARTED", backup.id(),
                                "Immediate failover triggered after primary error"));
                        return invokeBackupForRace(backup, command, backupError, startNanos, timeline);
                    }
                    if (!budgetLimiter.tryConsume()) {
                        metrics.recordHedgeSkippedBudget();
                        timeline.add(event(startNanos, "HEDGE_SKIPPED_BUDGET", backup.id(),
                                "Speculative hedge skipped (token budget exhausted)"));
                        log.debug(
                                "Skipping speculative hedge for requestId={} due to exhausted token budget (available={})",
                                command.requestId(),
                                budgetLimiter.availableTokens()
                        );
                        if (!policy.fallbackOnPrimaryError()) {
                            return Mono.empty();
                        }
                        return primaryFailedSignal.asMono()
                                .then(Mono.defer(() -> {
                                    timeline.add(event(startNanos, "BACKUP_STARTED", backup.id(),
                                            "Failover dispatched after slow primary failed"));
                                    return invokeBackupForRace(backup, command, backupError, startNanos, timeline);
                                }));
                    }
                    hedgeTriggered.set(true);
                    metrics.recordHedgeTriggered();
                    timeline.add(event(startNanos, "HEDGE_TRIGGERED", backup.id(),
                            "Hedge timer (" + delayMs + "ms) elapsed; token consumed"));
                    timeline.add(event(startNanos, "BACKUP_STARTED", backup.id(),
                            "Speculative backup request dispatched"));
                    log.info(
                            "Hedge timer ({}ms) elapsed for requestId={}; dispatching backup provider '{}'",
                            delayMs,
                            command.requestId(),
                            backup.id()
                    );
                    return invokeBackupForRace(backup, command, backupError, startNanos, timeline);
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
                                "PROVIDER_TIMEOUT",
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
                    timeline.add(event(startNanos, "WINNER_SELECTED", result.providerId(),
                            "Winning response returned (" + decision + ")"));
                    return new RoutedInferenceOutcome(result, wasHedged, decision, List.copyOf(timeline));
                });
    }

    private Mono<ProviderInferenceResult> invokeBackupForRace(
            InferenceProvider backup,
            ProviderInferenceCommand command,
            AtomicReference<Throwable> backupError,
            long startNanos,
            List<RoutingTimelineEvent> timeline
    ) {
        return Mono.defer(() -> backup.infer(command))
                .doOnCancel(() -> timeline.add(event(startNanos, "LOSING_REQUEST_CANCELLED", backup.id(),
                        "Backup in-flight request cancelled after primary won")))
                .onErrorResume(ex -> {
                    backupError.set(ex);
                    timeline.add(event(startNanos, "BACKUP_ERROR", backup.id(),
                            "Backup failed: " + safeSummary(ex)));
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
            String routingDecision,
            long startNanos,
            List<RoutingTimelineEvent> timeline
    ) {
        return Mono.defer(() -> provider.infer(command))
                .timeout(hardTimeout)
                .onErrorMap(
                        TimeoutException.class,
                        ex -> new ProviderInvocationException(
                                provider.id(),
                                HttpStatus.GATEWAY_TIMEOUT,
                                "PROVIDER_TIMEOUT",
                                "Provider '" + provider.id() + "' exceeded gateway timeout of " + hardTimeout.toMillis() + "ms",
                                ex
                        )
                )
                .map(result -> {
                    metrics.recordWinner(result.providerRole());
                    timeline.add(event(startNanos, "WINNER_SELECTED", result.providerId(),
                            "Response completed (" + routingDecision + ")"));
                    return new RoutedInferenceOutcome(result, hedged, routingDecision, List.copyOf(timeline));
                });
    }

    private Mono<RoutedInferenceOutcome> invokePrimaryWithCircuitBreaker(
            InferenceProvider primary,
            ProviderInferenceCommand command,
            Duration hardTimeout,
            String routingDecision,
            long startNanos,
            List<RoutingTimelineEvent> timeline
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
                                "PROVIDER_TIMEOUT",
                                "Provider '" + primary.id() + "' exceeded gateway timeout of " + hardTimeout.toMillis() + "ms",
                                ex
                        )
                )
                .map(result -> {
                    metrics.recordWinner(result.providerRole());
                    timeline.add(event(startNanos, "WINNER_SELECTED", result.providerId(),
                            "Primary response completed (" + routingDecision + ")"));
                    return new RoutedInferenceOutcome(result, false, routingDecision, List.copyOf(timeline));
                });
    }

    private InferenceProvider resolvePrimary(HedgingPolicy policy) {
        if (policy.primaryProviderId() != null && !policy.primaryProviderId().isBlank()) {
            Optional<InferenceProvider> configured = providerRegistry.findById(policy.primaryProviderId())
                    .filter(InferenceProvider::enabled);
            if (configured.isPresent()) {
                return configured.get();
            }
        }
        return basicRouter.selectProvider(null);
    }

    private Optional<InferenceProvider> resolveBackup(HedgingPolicy policy, String primaryId) {
        if (policy.backupProviderId() != null
                && !policy.backupProviderId().isBlank()
                && !policy.backupProviderId().equals(primaryId)) {
            Optional<InferenceProvider> configured = providerRegistry.findById(policy.backupProviderId())
                    .filter(InferenceProvider::enabled);
            if (configured.isPresent()) {
                return configured;
            }
        }
        return providerRegistry.findByRole(ProviderRole.BACKUP).stream()
                .filter(InferenceProvider::enabled)
                .filter(p -> !p.id().equals(primaryId))
                .findFirst();
    }

    private RoutingTimelineEvent event(long startNanos, String stage, String providerId, String detail) {
        long offsetMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        return new RoutingTimelineEvent(offsetMs, stage, providerId, detail);
    }

    private String safeSummary(Throwable ex) {
        if (ex == null || ex.getMessage() == null) {
            return "upstream error";
        }
        String msg = ex.getMessage();
        return msg.length() > 140 ? msg.substring(0, 140) + "..." : msg;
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
