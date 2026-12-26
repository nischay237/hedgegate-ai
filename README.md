# HedgeGate AI — Multi-Provider Reactive AI Inference Gateway

HedgeGate AI is a non-blocking **Java 21 + Spring WebFlux** AI inference gateway supporting both **real OpenAI-compatible AI providers** (OpenAI, Groq, Together, OpenRouter, vLLM, Ollama `/v1`, LiteLLM) and **configurable local mock inference servers**. It minimizes tail latency via speculative request hedging while bounding extra inference spend with a lock-free token bucket guardrail, Resilience4j circuit breaking, and Prometheus observability.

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
        ├── Branch A: Primary InferenceProvider (MOCK or OPENAI_COMPATIBLE)
        │      └─ wrapped in Resilience4j CircuitBreakerOperator
        │      └─ on 401/403/429/5xx/timeout/malformed JSON ──► immediate failover (0ms wait)
        │
        └── Branch B: waits for min(delay-ms [150ms], primary-error-signal)
               ├─ if primary failed ──► immediate failover to Backup InferenceProvider
               └─ if delay elapsed ──► HedgeBudgetLimiter.tryConsume() (max 10% traffic)
                     ├─ token granted ──► dispatch Backup InferenceProvider
                     │                    first valid response wins; slower call cancelled
                     └─ budget empty  ──► skip speculative hedge (metric incremented)
```

---

## Provider Adapters & Secret Hygiene

Each configured provider (`primary` and `backup`) implements `InferenceProvider` and selects its protocol via configuration:

- **`MOCK`** (default): Calls `POST /v1/infer` & `GET /health` on `mock-provider` for deterministic local testing, chaos injection, and benchmarking.
- **`OPENAI_COMPATIBLE`**: Calls `POST /v1/chat/completions` & `GET /v1/models` using `OpenAiCompatibleInferenceProvider` and `OpenAiCompatibleClient`, normalizing responses (`choices[0].message.content`, `model`, `usage`) into the same internal `ProviderInferenceResult` and external `InferenceResponse` contract.
- **Secret Protection**: API keys are supplied only through environment variables (see [.env.example](.env.example)), omitted from `GET /api/v1/providers` and `ProviderEndpointConfig.toString()`, and scrubbed from upstream error payloads and health details by `SecretRedactor`.

### Provider Environment Variables

| Variable | Description | Default (`MOCK`) | Example (`OPENAI_COMPATIBLE`) |
|---|---|---|---|
| `HEDGEGATE_PRIMARY_PROTOCOL` | Adapter protocol (`MOCK` or `OPENAI_COMPATIBLE`) | `MOCK` | `OPENAI_COMPATIBLE` |
| `HEDGEGATE_PRIMARY_BASE_URL` | Upstream provider base URL | `http://localhost:8081` | `https://api.openai.com` |
| `HEDGEGATE_PRIMARY_API_KEY` | Bearer API key (never logged or returned) | _(empty)_ | `replace-with-your-key` |
| `HEDGEGATE_PRIMARY_MODEL` | Default model name | `hedgegate-gpt-primary` | `gpt-4o-mini` |
| `HEDGEGATE_PRIMARY_INFER_PATH` | Inference endpoint path | `/v1/infer` | `/v1/chat/completions` |
| `HEDGEGATE_PRIMARY_HEALTH_PATH` | Health probe endpoint path | `/health` | `/v1/models` |
| `HEDGEGATE_PRIMARY_CONNECT_TIMEOUT` | TCP connect timeout | `2s` | `5s` |
| `HEDGEGATE_PRIMARY_RESPONSE_TIMEOUT` | Upstream response timeout | `10s` | `20s` |
| `HEDGEGATE_PRIMARY_ENABLED` | Enable/disable provider | `true` | `true` |

Equivalent `HEDGEGATE_BACKUP_*` variables configure the backup provider.

---

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| **Phase 1** | Core Reactive Gateway, SOLID `InferenceProvider` Abstraction, Correlation IDs, Validation, Mock Inference Server | **COMPLETE** |
| **Phase 2** | Reactive Hedged Request Engine (`HedgedInferenceRouter`), `Mono.firstWithValue` Winner Race, Automatic Cancellation, Immediate Error Failover, Hard Timeouts, Metadata Headers | **COMPLETE** |
| **Phase 3** | Cost Guardrail (`HedgeBudgetLimiter` Lock-Free `AtomicInteger` Token Bucket, Configurable `max-budget-percent` & `max-tokens`) | **COMPLETE** |
| **Phase 4** | Resilience4j Reactive Circuit Breaker, Micrometer + Prometheus Histograms & Custom Counters, Docker Compose + Prometheus, k6 Load Benchmark | **COMPLETE** |
| **Phase 5** | Real OpenAI-Compatible Reactive Provider Adapter (`OPENAI_COMPATIBLE`), Full Upstream Error Classification (401/403/429/5xx/Timeout/Malformed/Empty), Secret Redaction, Optional `openai` Smoke-Test Profile | **COMPLETE** |

---

## Documentation

- [Architecture Overview](docs/architecture.md)
- [API Contracts, Error Codes & Metrics](docs/api-contracts.md)
- [Example Environment Configuration](.env.example)

---

## Quick Start

### 1. Run Automated Tests (No Real API Keys Required)

```bash
./mvnw test
```

### 2. Local Mock Stack with Docker Compose (Gateway + 2 Mock Providers + Prometheus)

```bash
docker compose up --build
```

- **Gateway API:** `http://localhost:8080`
- **Prometheus Metrics:** `http://localhost:8080/actuator/prometheus`
- **Prometheus UI:** `http://localhost:9090`
- **Mock Primary Admin:** `http://localhost:8081/admin/config`
- **Mock Backup Admin:** `http://localhost:8082/admin/config`

### 3. Optional Manual Smoke Test with Real OpenAI-Compatible Providers

Activate the `openai` Spring profile (`gateway/src/main/resources/application-openai.yml`) with your own environment credentials (never commit keys):

```bash
export SPRING_PROFILES_ACTIVE=openai
export HEDGEGATE_PRIMARY_BASE_URL=https://api.openai.com
export HEDGEGATE_PRIMARY_MODEL=gpt-4o-mini
export HEDGEGATE_PRIMARY_API_KEY="your-primary-api-key"

# Optional: enable a second OpenAI-compatible provider (e.g. Groq / OpenRouter / vLLM) for live hedging
export HEDGEGATE_BACKUP_ENABLED=true
export HEDGEGATE_BACKUP_BASE_URL=https://api.groq.com/openai
export HEDGEGATE_BACKUP_MODEL=llama-3.1-8b-instant
export HEDGEGATE_BACKUP_API_KEY="your-backup-api-key"

./mvnw -pl gateway spring-boot:run
```

Then send a real inference request:

```bash
curl -i -X POST http://localhost:8080/api/v1/inference \
  -H "Content-Type: application/json" \
  -H "X-Correlation-Id: smoke-openai-001" \
  -d '{"prompt":"Explain speculative request hedging in two sentences.","temperature":0.2,"maxTokens":120}'
```

---

## k6 Tail-Latency Benchmark

Run [benchmarks/k6-hedge-test.js](benchmarks/k6-hedge-test.js) against the local mock stack:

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
