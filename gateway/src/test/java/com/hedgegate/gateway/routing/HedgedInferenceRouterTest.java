package com.hedgegate.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedgegate.gateway.config.HedgeGateProperties;
import com.hedgegate.gateway.hedging.HedgeBudgetLimiter;
import com.hedgegate.gateway.observability.GatewayMetrics;
import com.hedgegate.gateway.provider.InferenceProvider;
import com.hedgegate.gateway.provider.ProviderExceptions.ProviderInvocationException;
import com.hedgegate.gateway.provider.ProviderModels.ProviderHealthResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceCommand;
import com.hedgegate.gateway.provider.ProviderModels.ProviderInferenceResult;
import com.hedgegate.gateway.provider.ProviderModels.ProviderTokenUsage;
import com.hedgegate.gateway.provider.ProviderRegistry;
import com.hedgegate.gateway.provider.ProviderRole;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class HedgedInferenceRouterTest {

    @Test
    void fastPrimaryWinsBeforeHedgeDelayWithoutCallingBackup() {
        AtomicInteger backupCalls = new AtomicInteger();
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.delay(Duration.ofMillis(40))
                        .map(t -> sampleResult("primary-openai-compat", ProviderRole.PRIMARY, "primary-fast", 40))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.defer(() -> {
                    backupCalls.incrementAndGet();
                    return Mono.just(sampleResult("backup-claude-compat", ProviderRole.BACKUP, "backup-resp", 20));
                })
        );

        Fixture f = buildFixture(primary, backup, 150, 3000, 10, 5, 2);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-fast")))
                .thenAwait(Duration.ofMillis(50))
                .assertNext(outcome -> {
                    assertThat(outcome.result().providerId()).isEqualTo("primary-openai-compat");
                    assertThat(outcome.hedged()).isFalse();
                    assertThat(outcome.routingDecision()).isEqualTo("PRIMARY_WIN_BEFORE_HEDGE");
                })
                .verifyComplete();

        assertThat(backupCalls.get()).isZero();
        assertThat(f.meterRegistry.counter(GatewayMetrics.REQUESTS_TOTAL).count()).isEqualTo(1.0);
        assertThat(f.meterRegistry.counter(GatewayMetrics.HEDGE_TRIGGERED).count()).isZero();
        assertThat(f.meterRegistry.counter(GatewayMetrics.WINNER, "provider", "primary").count()).isEqualTo(1.0);
    }

    @Test
    void slowPrimaryTriggersHedgeBackupWinsAndCancelsPrimary() {
        AtomicBoolean primaryCancelled = new AtomicBoolean(false);
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.delay(Duration.ofMillis(800))
                        .map(t -> sampleResult("primary-openai-compat", ProviderRole.PRIMARY, "primary-slow", 800))
                        .doOnCancel(() -> primaryCancelled.set(true))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.delay(Duration.ofMillis(50))
                        .map(t -> sampleResult("backup-claude-compat", ProviderRole.BACKUP, "backup-fast", 50))
        );

        Fixture f = buildFixture(primary, backup, 150, 3000, 10, 5, 2);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-hedge")))
                .thenAwait(Duration.ofMillis(210))
                .assertNext(outcome -> {
                    assertThat(outcome.result().providerId()).isEqualTo("backup-claude-compat");
                    assertThat(outcome.hedged()).isTrue();
                    assertThat(outcome.routingDecision()).isEqualTo("BACKUP_HEDGE_WIN");
                })
                .verifyComplete();

        assertThat(primaryCancelled.get()).isTrue();
        assertThat(f.meterRegistry.counter(GatewayMetrics.HEDGE_TRIGGERED).count()).isEqualTo(1.0);
        assertThat(f.meterRegistry.counter(GatewayMetrics.WINNER, "provider", "backup").count()).isEqualTo(1.0);
    }

    @Test
    void exhaustedBudgetSkipsHedgingAndWaitsForPrimary() {
        AtomicInteger backupCalls = new AtomicInteger();
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.delay(Duration.ofMillis(400))
                        .map(t -> sampleResult("primary-openai-compat", ProviderRole.PRIMARY, "primary-slow-ok", 400))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.defer(() -> {
                    backupCalls.incrementAndGet();
                    return Mono.just(sampleResult("backup-claude-compat", ProviderRole.BACKUP, "backup-unused", 20));
                })
        );

        // initialTokens = 0 and maxBudgetPercent = 10 -> 1 request accrues 0.10 token (< 1.0)
        Fixture f = buildFixture(primary, backup, 150, 3000, 10, 5, 0);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-no-budget")))
                .thenAwait(Duration.ofMillis(450))
                .assertNext(outcome -> {
                    assertThat(outcome.result().providerId()).isEqualTo("primary-openai-compat");
                    assertThat(outcome.hedged()).isFalse();
                    assertThat(outcome.routingDecision()).isEqualTo("PRIMARY_WIN_BEFORE_HEDGE");
                })
                .verifyComplete();

        assertThat(backupCalls.get()).isZero();
        assertThat(f.meterRegistry.counter(GatewayMetrics.HEDGE_TRIGGERED).count()).isZero();
        assertThat(f.meterRegistry.counter(GatewayMetrics.HEDGE_SKIPPED_BUDGET).count()).isEqualTo(1.0);
    }

    @Test
    void immediatePrimaryFailureFailsOverToBackupWithoutWaitingForHedgeDelay() {
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.error(new ProviderInvocationException(
                        "primary-openai-compat", HttpStatus.BAD_GATEWAY, "Primary 503"))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.delay(Duration.ofMillis(20))
                        .map(t -> sampleResult("backup-claude-compat", ProviderRole.BACKUP, "backup-failover", 20))
        );

        // Even with 5000ms hedge delay and 0 budget, error failover runs immediately!
        Fixture f = buildFixture(primary, backup, 5000, 10000, 10, 5, 0);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-failover")))
                .thenAwait(Duration.ofMillis(30))
                .assertNext(outcome -> {
                    assertThat(outcome.result().providerId()).isEqualTo("backup-claude-compat");
                    assertThat(outcome.hedged()).isFalse();
                    assertThat(outcome.routingDecision()).isEqualTo("BACKUP_FAILOVER_ON_ERROR");
                })
                .verifyComplete();

        assertThat(f.meterRegistry.counter(GatewayMetrics.PRIMARY_ERRORS).count()).isEqualTo(1.0);
        assertThat(f.meterRegistry.counter(GatewayMetrics.WINNER, "provider", "backup").count()).isEqualTo(1.0);
    }

    @Test
    void openCircuitBreakerBypassesPrimaryAndRoutesDirectlyToBackupWithZeroDelay() {
        AtomicInteger primaryCalls = new AtomicInteger();
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.defer(() -> {
                    primaryCalls.incrementAndGet();
                    return Mono.just(sampleResult("primary-openai-compat", ProviderRole.PRIMARY, "should-not-run", 10));
                })
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.just(sampleResult("backup-claude-compat", ProviderRole.BACKUP, "backup-direct", 10))
        );

        Fixture f = buildFixture(primary, backup, 150, 3000, 10, 5, 2);
        f.circuitBreaker.transitionToOpenState();

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-cb-open")))
                .assertNext(outcome -> {
                    assertThat(outcome.result().providerId()).isEqualTo("backup-claude-compat");
                    assertThat(outcome.hedged()).isFalse();
                    assertThat(outcome.routingDecision()).isEqualTo("BACKUP_CIRCUIT_OPEN");
                })
                .verifyComplete();

        assertThat(primaryCalls.get()).isZero();
        assertThat(f.meterRegistry.counter(GatewayMetrics.WINNER, "provider", "backup").count()).isEqualTo(1.0);
    }

    @Test
    void returnsGatewayErrorWhenBothProvidersFail() {
        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.error(new ProviderInvocationException(
                        "primary-openai-compat", HttpStatus.BAD_GATEWAY, "Primary down"))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.error(new ProviderInvocationException(
                        "backup-claude-compat", HttpStatus.BAD_GATEWAY, "Backup down"))
        );

        Fixture f = buildFixture(primary, backup, 150, 3000, 10, 5, 2);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-both-fail")))
                .expectErrorSatisfies(ex -> {
                    assertThat(ex).isInstanceOf(ProviderInvocationException.class);
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(pie.getMessage()).contains("Primary down").contains("Backup down");
                })
                .verify();
    }

    @Test
    void enforcesHardTimeoutAndCancelsInFlightProviders() {
        AtomicBoolean primaryCancelled = new AtomicBoolean(false);
        AtomicBoolean backupCancelled = new AtomicBoolean(false);

        FakeProvider primary = new FakeProvider(
                "primary-openai-compat",
                ProviderRole.PRIMARY,
                cmd -> Mono.<ProviderInferenceResult>never().doOnCancel(() -> primaryCancelled.set(true))
        );
        FakeProvider backup = new FakeProvider(
                "backup-claude-compat",
                ProviderRole.BACKUP,
                cmd -> Mono.<ProviderInferenceResult>never().doOnCancel(() -> backupCancelled.set(true))
        );

        Fixture f = buildFixture(primary, backup, 150, 500, 10, 5, 2);

        StepVerifier.withVirtualTime(() -> f.router.execute(null, sampleCommand("req-timeout")))
                .thenAwait(Duration.ofMillis(600))
                .expectErrorSatisfies(ex -> {
                    assertThat(ex).isInstanceOf(ProviderInvocationException.class);
                    ProviderInvocationException pie = (ProviderInvocationException) ex;
                    assertThat(pie.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                })
                .verify();

        assertThat(primaryCancelled.get()).isTrue();
        assertThat(backupCancelled.get()).isTrue();
    }

    private Fixture buildFixture(
            InferenceProvider primary,
            InferenceProvider backup,
            long delayMs,
            long timeoutMs,
            int maxBudgetPercent,
            int maxTokens,
            int initialTokens
    ) {
        HedgeGateProperties props = new HedgeGateProperties();
        props.getRouting().setDefaultProviderId(primary.id());
        props.getHedging().setEnabled(true);
        props.getHedging().setDelayMs(delayMs);
        props.getHedging().setTimeoutMs(timeoutMs);
        props.getHedging().setMaxBudgetPercent(maxBudgetPercent);
        props.getHedging().setMaxTokens(maxTokens);
        props.getHedging().setInitialTokens(initialTokens);
        props.getHedging().setCircuitBreakerName("primaryProvider");

        ProviderRegistry registry = new ProviderRegistry(List.of(primary, backup));
        BasicInferenceRouter basicRouter = new BasicInferenceRouter(registry, props);
        HedgeBudgetLimiter budgetLimiter = new HedgeBudgetLimiter(maxBudgetPercent, maxTokens, initialTokens);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(meterRegistry, budgetLimiter);

        CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                .slidingWindowSize(20)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .build();
        CircuitBreakerRegistry cbRegistry = CircuitBreakerRegistry.of(cbConfig);
        CircuitBreaker cb = cbRegistry.circuitBreaker("primaryProvider");

        HedgedInferenceRouter router = new HedgedInferenceRouter(
                basicRouter, registry, props, budgetLimiter, cbRegistry, metrics
        );
        return new Fixture(router, cb, meterRegistry, budgetLimiter);
    }

    private ProviderInferenceCommand sampleCommand(String reqId) {
        return new ProviderInferenceCommand(reqId, "corr-" + reqId, "Test prompt", null, 0.2, 64, Map.of());
    }

    private ProviderInferenceResult sampleResult(String id, ProviderRole role, String out, long latencyMs) {
        return new ProviderInferenceResult(
                id,
                role,
                "test-model",
                out,
                new ProviderTokenUsage(5, 10, 15),
                latencyMs,
                latencyMs,
                Instant.now()
        );
    }

    private record Fixture(
            HedgedInferenceRouter router,
            CircuitBreaker circuitBreaker,
            SimpleMeterRegistry meterRegistry,
            HedgeBudgetLimiter budgetLimiter
    ) {}

    private static final class FakeProvider implements InferenceProvider {
        private final String id;
        private final ProviderRole role;
        private final Function<ProviderInferenceCommand, Mono<ProviderInferenceResult>> handler;

        FakeProvider(
                String id,
                ProviderRole role,
                Function<ProviderInferenceCommand, Mono<ProviderInferenceResult>> handler
        ) {
            this.id = id;
            this.role = role;
            this.handler = handler;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String displayName() {
            return id;
        }

        @Override
        public ProviderRole role() {
            return role;
        }

        @Override
        public String baseUrl() {
            return "http://fake.local";
        }

        @Override
        public String defaultModel() {
            return "fake-model";
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public Mono<ProviderInferenceResult> infer(ProviderInferenceCommand command) {
            return handler.apply(command);
        }

        @Override
        public Mono<ProviderHealthResult> checkHealth() {
            return Mono.just(new ProviderHealthResult(
                    id, id, role, baseUrl(), true, true, "UP", 1, "ok", Instant.now()
            ));
        }
    }
}
