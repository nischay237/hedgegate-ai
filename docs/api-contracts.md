# HedgeGate AI — API Contracts & Observability

All gateway responses echo `X-Request-Id` and `X-Correlation-Id`. Successful `POST /api/v1/inference` responses additionally include:

- `X-HedgeGate-Provider`: winning provider ID (`primary-openai-compat` or `backup-claude-compat`)
- `X-HedgeGate-Hedged`: `"true"` if a speculative backup request was dispatched, `"false"` otherwise

---

## 1. Execute Inference

- **Endpoint**: `POST /api/v1/inference`
- **Content-Type**: `application/json`

### Request Body

```json
{
  "prompt": "Explain tail latency hedging.",
  "model": "hedgegate-gpt-primary",
  "providerId": null,
  "temperature": 0.2,
  "maxTokens": 256,
  "metadata": {
    "tenant": "acme"
  }
}
```

### Response (`200 OK`)

```json
{
  "requestId": "9f6c30f0-5a8b-4a31-a8d7-8ce019098c91",
  "correlationId": "demo-corr-1",
  "providerId": "backup-claude-compat",
  "providerRole": "BACKUP",
  "model": "hedgegate-claude-backup",
  "output": "[mock-backup] Processed prompt: Explain tail latency hedging.",
  "usage": {
    "promptTokens": 4,
    "completionTokens": 8,
    "totalTokens": 12
  },
  "providerLatencyMs": 78,
  "totalLatencyMs": 233,
  "completedAt": "2026-12-26T18:45:00Z",
  "hedged": true,
  "routingDecision": "BACKUP_HEDGE_WIN"
}
```

Possible `routingDecision` values:
- `PRIMARY_WIN_BEFORE_HEDGE`
- `PRIMARY_WIN_AFTER_HEDGE`
- `BACKUP_HEDGE_WIN`
- `BACKUP_FAILOVER_ON_ERROR`
- `BACKUP_CIRCUIT_OPEN`
- `EXPLICIT_PROVIDER`
- `PRIMARY_DIRECT`

---

## 2. List Configured Providers

- **Endpoint**: `GET /api/v1/providers`

## 3. Aggregated Gateway & Provider Health

- **Endpoint**: `GET /api/v1/health` (`200 UP`, `200 DEGRADED`, or `503 DOWN`)

## 4. Prometheus Metrics

- **Endpoint**: `GET /actuator/prometheus`

| Metric Name | Type | Tags | Description |
|---|---|---|---|
| `hedgegate_requests_total` | Counter | — | Total inference requests received |
| `hedgegate_hedge_triggered_total` | Counter | — | Speculative backup hedges dispatched |
| `hedgegate_hedge_skipped_budget_total` | Counter | — | Hedges skipped due to exhausted token budget |
| `hedgegate_winner_total` | Counter | `provider=primary\|backup` | Winning provider counts |
| `hedgegate_primary_errors_total` | Counter | — | Primary failures triggering immediate failover |
| `hedgegate_budget_tokens_available` | Gauge | — | Available speculative hedge tokens |
| `http_server_requests_seconds` | Histogram | Spring WebFlux | p50, p95, p99 HTTP server latency histograms |
