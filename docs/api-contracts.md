# HedgeGate AI — API Contracts, Error Codes & Metrics

All gateway responses echo `X-Request-Id` and `X-Correlation-Id`. Successful `POST /api/v1/inference` responses additionally include:

- `X-HedgeGate-Provider`: winning provider ID (`primary-openai-compat` or `backup-claude-compat`)
- `X-HedgeGate-Hedged`: `"true"` if a speculative backup request was dispatched, `"false"` otherwise

---

## 1. Execute Inference (`POST /api/v1/inference`)

### Request Body

```json
{
  "prompt": "Explain tail latency hedging.",
  "model": "gpt-4o-mini",
  "providerId": null,
  "temperature": 0.2,
  "maxTokens": 256,
  "metadata": {
    "tenant": "acme"
  }
}
```

### Normalized Response (`200 OK`)

Identical schema regardless of whether the winning provider uses `MOCK` or `OPENAI_COMPATIBLE`:

```json
{
  "requestId": "9f6c30f0-5a8b-4a31-a8d7-8ce019098c91",
  "correlationId": "smoke-openai-001",
  "providerId": "primary-openai-compat",
  "providerRole": "PRIMARY",
  "model": "gpt-4o-mini",
  "output": "Speculative request hedging dispatches a backup request when the primary exceeds a latency threshold...",
  "usage": {
    "promptTokens": 12,
    "completionTokens": 31,
    "totalTokens": 43
  },
  "providerLatencyMs": 412,
  "totalLatencyMs": 418,
  "completedAt": "2026-12-26T19:15:00Z",
  "hedged": false,
  "routingDecision": "PRIMARY_WIN_BEFORE_HEDGE"
}
```

---

## 2. List Configured Providers (`GET /api/v1/providers`)

Returns provider metadata including `protocol` (`MOCK` or `OPENAI_COMPATIBLE`), `baseUrl`, `defaultModel`, `enabled`, and `defaultRoute`. API keys are **never** included.

## 3. Aggregated Gateway & Provider Health (`GET /api/v1/health`)

Probes `GET /health` for `MOCK` providers and `GET /v1/models` (with Bearer auth when configured) for `OPENAI_COMPATIBLE` providers. Returns `200 UP`, `200 DEGRADED`, or `503 DOWN`.

---

## 4. Standardized Error Codes (`ApiErrorResponse`)

All upstream error messages are passed through `SecretRedactor` before logging or serialization.

| HTTP Status | Error `code` | Trigger |
|---|---|---|
| `400` | `VALIDATION_ERROR` | Blank prompt, invalid temperature/maxTokens |
| `404` | `PROVIDER_NOT_FOUND` | Unknown `providerId` |
| `429` | `PROVIDER_RATE_LIMITED` | Upstream HTTP 429 (includes `retryAfter` and sanitized provider detail) |
| `502` | `PROVIDER_UNAUTHORIZED` | Upstream HTTP 401 (credentials rejected) |
| `502` | `PROVIDER_FORBIDDEN` | Upstream HTTP 403 (access denied) |
| `502` | `PROVIDER_UPSTREAM_ERROR` | Upstream HTTP 5xx failure |
| `502` | `PROVIDER_CONNECTION_FAILED` | Connection refused / DNS / network transport failure |
| `502` | `PROVIDER_MALFORMED_RESPONSE` | Upstream returned invalid JSON |
| `502` | `PROVIDER_EMPTY_RESPONSE` | Empty HTTP body or missing completion content |
| `503` | `PROVIDER_UNAVAILABLE` | Requested provider is disabled |
| `504` | `PROVIDER_TIMEOUT` | Upstream 504 or gateway hard timeout exceeded |

---

## 5. Control-Plane Dashboard Endpoints

| Method | Endpoint | Purpose |
|---|---|---|
| `POST` | `/api/v1/providers` | Register a new `MOCK` or `OPENAI_COMPATIBLE` provider (API keys stored masked) |
| `PUT` | `/api/v1/providers/{id}` | Update provider settings (blank `apiKey` preserves stored key) |
| `DELETE` | `/api/v1/providers/{id}` | Remove a provider (requires >= 1 provider remaining) |
| `POST` | `/api/v1/providers/{id}/test` | Execute live connectivity health check |
| `GET` / `PUT` | `/api/v1/hedging/policy` | Read or update Simple & Advanced hedging policies and live token bucket |
| `GET` / `POST` / `DELETE` | `/api/v1/api-keys` | List, create (raw key returned once, SHA-256 hashed), or revoke client API keys |
| `GET` | `/api/v1/analytics/overview?range=1h\|24h\|7d\|30d` | Real KPI metrics, latency percentiles, provider comparison & recent errors |
| `GET` | `/api/v1/analytics/usage?range=...&providerId=...` | Token volume, estimated USD cost breakdown, hedge overhead & budget progress |
| `GET` | `/api/v1/logs` & `/api/v1/logs/{requestId}` | Searchable request logs and execution timelines (no raw prompts stored) |
| `GET` / `PUT` | `/api/v1/settings` | Monthly cost limit, alert threshold, and prompt privacy preference |

---

## 6. Prometheus Metrics (`GET /actuator/prometheus`)

| Metric Name | Type | Tags | Description |
|---|---|---|---|
| `hedgegate_requests_total` | Counter | — | Total inference requests received |
| `hedgegate_hedge_triggered_total` | Counter | — | Speculative backup hedges dispatched |
| `hedgegate_hedge_skipped_budget_total` | Counter | — | Hedges skipped due to exhausted token budget |
| `hedgegate_winner_total` | Counter | `provider=primary\|backup` | Winning provider counts |
| `hedgegate_primary_errors_total` | Counter | — | Primary failures triggering immediate failover |
| `hedgegate_budget_tokens_available` | Gauge | — | Available speculative hedge tokens |
| `http_server_requests_seconds` | Histogram | Spring WebFlux | p50, p95, p99 HTTP server latency histograms |
