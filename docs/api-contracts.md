# HedgeGate AI — Phase 1 API Contracts

All gateway responses echo `X-Request-Id` and `X-Correlation-Id` headers. If omitted by the client, the gateway generates UUIDv4 identifiers automatically.

---

## 1. Execute Inference

- **Endpoint**: `POST /api/v1/inference`
- **Content-Type**: `application/json`

### Request Body

```json
{
  "prompt": "Explain tail latency hedging.",
  "model": "hedgegate-gpt-primary",
  "providerId": "primary-openai-compat",
  "temperature": 0.2,
  "maxTokens": 256,
  "metadata": {
    "tenant": "acme"
  }
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `prompt` | string | Yes | Non-blank, max 32,000 chars |
| `model` | string | No | Max 128 chars; defaults to selected provider's `defaultModel` |
| `providerId` | string | No | Max 128 chars; defaults to `hedgegate.routing.default-provider-id` |
| `temperature` | number | No | `0.0` to `2.0` |
| `maxTokens` | integer | No | `1` to `16384` |
| `metadata` | object | No | String key-value pairs forwarded to provider |

### Response (`200 OK`)

```json
{
  "requestId": "9f6c30f0-5a8b-4a31-a8d7-8ce019098c91",
  "correlationId": "demo-corr-1",
  "providerId": "primary-openai-compat",
  "providerRole": "PRIMARY",
  "model": "hedgegate-gpt-primary",
  "output": "[mock-primary] Processed prompt: Explain tail latency hedging.",
  "usage": {
    "promptTokens": 4,
    "completionTokens": 8,
    "totalTokens": 12
  },
  "providerLatencyMs": 124,
  "totalLatencyMs": 131,
  "completedAt": "2026-12-26T17:30:00Z"
}
```

---

## 2. List Configured Providers

- **Endpoint**: `GET /api/v1/providers`

### Response (`200 OK`)

```json
{
  "defaultProviderId": "primary-openai-compat",
  "totalProviders": 2,
  "providers": [
    {
      "id": "primary-openai-compat",
      "displayName": "Primary Inference Provider",
      "role": "PRIMARY",
      "baseUrl": "http://localhost:8081",
      "defaultModel": "hedgegate-gpt-primary",
      "enabled": true,
      "defaultRoute": true
    },
    {
      "id": "backup-claude-compat",
      "displayName": "Backup Inference Provider",
      "role": "BACKUP",
      "baseUrl": "http://localhost:8082",
      "defaultModel": "hedgegate-claude-backup",
      "enabled": true,
      "defaultRoute": false
    }
  ]
}
```

---

## 3. Aggregated Gateway & Provider Health

- **Endpoint**: `GET /api/v1/health`
- **Status Codes**:
  - `200 OK` when status is `UP` (all enabled providers healthy) or `DEGRADED` (at least one enabled provider healthy)
  - `503 Service Unavailable` when status is `DOWN` (zero enabled providers healthy)

### Response

```json
{
  "status": "UP",
  "healthyProviders": 2,
  "totalEnabledProviders": 2,
  "checkedAt": "2026-12-26T17:30:05Z",
  "providers": [
    {
      "providerId": "primary-openai-compat",
      "displayName": "Primary Inference Provider",
      "role": "PRIMARY",
      "baseUrl": "http://localhost:8081",
      "enabled": true,
      "healthy": true,
      "status": "UP",
      "checkLatencyMs": 4,
      "detail": "Mock provider operational (baseLatencyMs=120)",
      "checkedAt": "2026-12-26T17:30:05Z"
    }
  ]
}
```

---

## 4. Standardized Error Envelope

Returned on `400`, `404`, `502`, `503`, `504`, and `500` responses:

```json
{
  "timestamp": "2026-12-26T17:30:10Z",
  "status": 400,
  "error": "Bad Request",
  "code": "VALIDATION_ERROR",
  "message": "Request validation failed",
  "path": "/api/v1/inference",
  "requestId": "9f6c30f0-5a8b-4a31-a8d7-8ce019098c91",
  "correlationId": "demo-corr-1",
  "fieldErrors": [
    {
      "field": "prompt",
      "message": "prompt must not be blank"
    }
  ]
}
```

---

## 5. Mock Inference Server Admin API (`mock-provider`)

- `POST /v1/infer` — simulated inference endpoint with non-blocking latency & configurable faults
- `GET /health` — returns `200 UP` or `503 DOWN`
- `GET /admin/config` — returns live runtime configuration
- `PUT /admin/config` — dynamically updates `baseLatencyMs`, `jitterMs`, `failureRate`, `forceFailure`, `failureHttpStatus`, `healthy`, and `responseTemplate`
