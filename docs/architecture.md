# HedgeGate AI — Architecture

## Module Layout

```text
hedgegate-ai/
├── pom.xml                                # Multi-module Maven parent (Java 21, Spring Boot 3.5.16)
├── docker-compose.yml                     # gateway (8080) + mock-primary (8081) + mock-backup (8082) + prometheus (9090)
├── prometheus/prometheus.yml              # Prometheus scrape configuration for /actuator/prometheus
├── benchmarks/k6-hedge-test.js            # k6 load benchmark comparing direct vs hedged modes
├── gateway/                               # Core reactive inference gateway (Spring WebFlux)
│   └── com.hedgegate.gateway
│       ├── api/                           # InferenceGatewayController, GatewayDtos, GlobalExceptionHandler
│       ├── config/                        # HedgeGateProperties, GatewayProviderConfiguration
│       ├── hedging/                       # HedgeBudgetLimiter (lock-free AtomicInteger token bucket)
│       ├── observability/                 # CorrelationIdWebFilter, CorrelationContext, GatewayMetrics
│       ├── provider/                      # InferenceProvider, PrimaryProvider, BackupProvider,
│       │                                  # ProviderRegistry, HttpInferenceClient, ProviderExceptions
│       └── routing/                       # InferenceRouter, BasicInferenceRouter, HedgedInferenceRouter,
│                                          # RoutedInferenceOutcome, InferenceGatewayService
└── mock-provider/                         # Standalone configurable HTTP mock inference server
```

## Core Components

1. **`HedgedInferenceRouter` (Non-Blocking Reactor Composition):**
   - Preserves explicit `providerId` override support without speculative calls.
   - Bypasses `primary` at `0ms` when Resilience4j circuit breaker `primaryProvider` is `OPEN`.
   - Races `primary` against a delayed `backup` call via `Mono.firstWithValue`, automatically cancelling the losing in-flight `WebClient` subscription once a valid response arrives.
   - Connects primary failure events to a `Sinks.Empty<Void>` signal so upstream primary failures trigger immediate failover to `backup` at `0ms` without waiting for `delay-ms`.
   - Enforces hard timeout (`hedgegate.hedging.timeout-ms`) and surfaces standardized `502`/`504` errors via `GlobalExceptionHandler`.
2. **`HedgeBudgetLimiter` (Lock-Free Cost Guardrail):**
   - Uses fixed-point `AtomicInteger` scaling (`100` units = `1` token) so every incoming request atomically accrues `max-budget-percent` units up to `max-tokens * 100`.
   - Prevents tail-latency spikes from doubling total inference bills by bounding speculative hedges to `<= max-budget-percent` of total traffic.
3. **Resilience4j Reactive Circuit Breaker (`primaryProvider`):**
   - Configured in `application.yml` (`slidingWindowSize: 20`, `failureRateThreshold: 50`, `waitDurationInOpenState: 10s`).
   - Wraps primary invocations with `CircuitBreakerOperator.of(primaryCircuitBreaker)`. Reactive cancellation when backup wins does not count as a primary failure.
4. **Micrometer + Prometheus Observability (`GatewayMetrics`):**
   - Exports `http.server.requests` latency histograms (`p50`, `p95`, `p99`) and custom counters (`hedgegate.requests.total`, `hedgegate.hedge.triggered`, `hedgegate.hedge.skipped.budget`, `hedgegate.winner`, `hedgegate.primary.errors`) plus `hedgegate.budget.tokens.available` gauge at `/actuator/prometheus`.
