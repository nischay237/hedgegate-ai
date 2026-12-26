# HedgeGate AI — Architecture

## Module Layout

```text
hedgegate-ai/
├── pom.xml                                # Multi-module Maven parent (Java 21, Spring Boot 3.5.16)
├── .env.example                           # Safe template for MOCK and OPENAI_COMPATIBLE env config
├── docker-compose.yml                     # gateway (8080) + mock-primary (8081) + mock-backup (8082) + prometheus (9090)
├── prometheus/prometheus.yml              # Prometheus scrape configuration for /actuator/prometheus
├── benchmarks/k6-hedge-test.js            # k6 load benchmark comparing direct vs hedged modes
├── gateway/                               # Core reactive inference gateway (Spring WebFlux)
│   └── com.hedgegate.gateway
│       ├── api/                           # InferenceGatewayController, GatewayDtos, GlobalExceptionHandler
│       ├── config/                        # HedgeGateProperties, GatewayProviderConfiguration
│       ├── hedging/                       # HedgeBudgetLimiter (lock-free AtomicInteger token bucket)
│       ├── observability/                 # CorrelationIdWebFilter, CorrelationContext, SecretRedactor, GatewayMetrics
│       ├── provider/                      # InferenceProvider, ProviderProtocol, PrimaryProvider, BackupProvider,
│       │                                  # OpenAiCompatibleInferenceProvider, OpenAiCompatibleClient, OpenAiWireDtos,
│       │                                  # ProviderRegistry, HttpInferenceClient, ProviderExceptions
│       └── routing/                       # InferenceRouter, BasicInferenceRouter, HedgedInferenceRouter,
│                                          # RoutedInferenceOutcome, InferenceGatewayService
└── mock-provider/                         # Standalone configurable HTTP mock inference server
```

## Core Components

1. **Multi-Protocol `InferenceProvider` Layer:**
   - `GatewayProviderConfiguration` wires each configured provider (`primary`, `backup`) to either `PrimaryProvider`/`BackupProvider` (`ProviderProtocol.MOCK`) or `OpenAiCompatibleInferenceProvider` (`ProviderProtocol.OPENAI_COMPATIBLE`) based solely on `HedgeGateProperties`.
   - Both adapters normalize responses into the identical internal `ProviderInferenceResult` record so routing, hedging, circuit breaking, and metrics remain completely vendor-agnostic.
   - `OpenAiCompatibleClient` uses non-blocking Reactor Netty `WebClient`, sends `Authorization: Bearer <apiKey>` when configured, parses provider-specific error JSON, explicitly classifies `401`, `403`, `429`, `5xx`, timeouts, connection errors, malformed JSON, and empty responses, and redacts secrets via `SecretRedactor`.
2. **`HedgedInferenceRouter` (Non-Blocking Reactor Composition):**
   - Preserves explicit `providerId` override support without speculative calls.
   - Bypasses `primary` at `0ms` when Resilience4j circuit breaker `primaryProvider` is `OPEN`.
   - Races `primary` against a delayed `backup` call via `Mono.firstWithValue`, automatically cancelling the losing in-flight `WebClient` subscription once a valid response arrives.
   - Connects primary failure events (including `429` rate limits, `5xx`, timeouts, and malformed payloads) to a `Sinks.Empty<Void>` signal so upstream failures trigger immediate failover to `backup` at `0ms`.
3. **`HedgeBudgetLimiter` (Lock-Free Cost Guardrail):**
   - Uses fixed-point `AtomicInteger` scaling (`100` units = `1` token) so every incoming request atomically accrues `max-budget-percent` units up to `max-tokens * 100`.
4. **Resilience4j Reactive Circuit Breaker (`primaryProvider`):**
   - Configured in `application.yml` (`slidingWindowSize: 20`, `failureRateThreshold: 50`, `waitDurationInOpenState: 10s`).
5. **Micrometer + Prometheus Observability (`GatewayMetrics`):**
   - Exports `http.server.requests` latency histograms (`p50`, `p95`, `p99`) and custom counters/gauges at `/actuator/prometheus`.
