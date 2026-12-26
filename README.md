# HedgeGate AI — Production-Ready Reactive AI Inference Gateway

HedgeGate AI is a non-blocking **Java 21 + Spring WebFlux** AI inference gateway engineered to eliminate tail-latency spikes using speculative request hedging while bounding extra inference spend with a lock-free token bucket guardrail, Resilience4j circuit breaking, and Prometheus observability.

---

## Architecture & Hedged Request Flow

```text
Client  (POST /api/v1/inference)
  │
  ▼
CorrelationIdWebFilter  (X-Request-Id, X-Correlation-Id)
  │
  ▼
InferenceGatewayController  (@Valid · sets X-HedgeGate-Provider & X-HedgeGate-Hedged)
  │
  ▼
HedgedInferenceRouter  (purely non-blocking Reactor composition)
  ├── Explicit providerId? ──► Direct dispatch to requested provider (hard timeout)
  │
  ├── Primary CircuitBreaker OPEN? ──► Bypass primary at 0ms ──► BackupProvider
  │
  └── Hedged Race (Mono.firstWithValue + hard timeout)
        ├── Branch A: PrimaryProvider (wrapped in Resilience4j CircuitBreakerOperator)
        │      └─ on 5xx / error ──► emits immediate failover signal (0ms wait)
        │
        └── Branch B: waits for min(delay-ms [150ms], primary-error-signal)
               ├─ if primary failed ──► immediate failover to BackupProvider
               └─ if delay elapsed ──► HedgeBudgetLimiter.tryConsume() (max 10% traffic)
                     ├─ token granted ──► dispatch BackupProvider (races Branch A)
                     │                    first valid response wins; slower call cancelled
                     └─ budget empty  ──► skip speculative hedge (metric incremented)
```

---

## Roadmap (Phases 1–4)

| Phase | Scope | Status |
|---|---|---|
| **Phase 1** | Core Reactive Gateway, SOLID `InferenceProvider` Abstraction (`PrimaryProvider`, `BackupProvider`, `ProviderRegistry`), Correlation IDs, Validation, Mock Inference Server | **COMPLETE** |
| **Phase 2** | Reactive Hedged Request Engine (`HedgedInferenceRouter`), `Mono.firstWithValue` Winner Race, Automatic In-Flight Cancellation, Immediate Primary Error Failover, Hard Timeouts, Metadata Headers | **COMPLETE** |
| **Phase 3** | Cost Guardrail (`HedgeBudgetLimiter` Lock-Free `AtomicInteger` Token Bucket, Configurable `max-budget-percent` & `max-tokens`) | **COMPLETE** |
| **Phase 4** | Fault Tolerance & Observability (Resilience4j Reactive Circuit Breaker on Primary, Micrometer Custom Metrics, `/actuator/prometheus` Histograms, Docker Compose + Prometheus, k6 Load Benchmark) | **COMPLETE** |

---

## Documentation

- [Architecture Overview](docs/architecture.md)
- [API Contracts & Metrics](docs/api-contracts.md)

---

## Quick Start

### 1. Run Automated Tests (Unit, VirtualTime `StepVerifier` & Integration)

```bash
./mvnw test
```

### 2. Run Locally with Docker Compose (Gateway + 2 Mock Providers + Prometheus)

```bash
docker compose up --build
```

- **Gateway API:** `http://localhost:8080`
- **Prometheus Metrics:** `http://localhost:8080/actuator/prometheus`
- **Prometheus UI:** `http://localhost:9090`
- **Mock Primary Admin:** `http://localhost:8081/admin/config`
- **Mock Backup Admin:** `http://localhost:8082/admin/config`

### 3. Run Locally without Docker (3 Terminals)

```bash
# Terminal 1 — Mock Primary (8081)
./mvnw -pl mock-provider spring-boot:run

# Terminal 2 — Mock Backup (8082)
SERVER_PORT=8082 MOCK_PROVIDER_NAME=mock-backup MOCK_BASE_LATENCY_MS=80 ./mvnw -pl mock-provider spring-boot:run

# Terminal 3 — HedgeGate Gateway (8080)
./mvnw -pl gateway spring-boot:run
```

### 4. Sample Requests

```bash
# Default hedged inference (inspect X-HedgeGate-Provider & X-HedgeGate-Hedged headers)
curl -i -X POST http://localhost:8080/api/v1/inference \
  -H "Content-Type: application/json" \
  -H "X-Correlation-Id: demo-corr-1" \
  -d '{"prompt":"Explain speculative request hedging"}'

# Explicit provider override (bypasses hedging)
curl -i -X POST http://localhost:8080/api/v1/inference \
  -H "Content-Type: application/json" \
  -d '{"prompt":"Direct backup call","providerId":"backup-claude-compat"}'

# Inspect Prometheus metrics
curl -s http://localhost:8080/actuator/prometheus | grep hedgegate_
```

---

## k6 Tail-Latency Benchmark

Run [benchmarks/k6-hedge-test.js](benchmarks/k6-hedge-test.js) against a running stack to compare **Direct Single-Provider** vs **Hedged Gateway** under simulated tail-latency spikes on `mock-primary`:

```bash
# 1. Baseline (no hedging — direct to primary)
k6 run -e MODE=direct benchmarks/k6-hedge-test.js

# 2. Hedged Gateway (150ms hedge delay, 10% token-bucket cost cap)
k6 run -e MODE=hedged benchmarks/k6-hedge-test.js
```

### Benchmark Results Template (Before vs. After)

| Policy | p50 Latency | p95 Latency | p99 Latency | Error Rate | Extra Inference Cost Ratio |
|---|---:|---:|---:|---:|---:|
| Direct Primary (`MODE=direct`) | _TBD_ | _TBD_ | _TBD_ | _TBD_ | `0.0%` |
| Hedged Gateway (`MODE=hedged`, `delay=150ms`, `budget=10%`) | _TBD_ | _TBD_ | _TBD_ | _TBD_ | `<= 10.0%` |

*(Record actual measured k6 output here after running both modes against your target host.)*
