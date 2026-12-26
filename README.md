# HedgeGate AI — Intelligent AI Inference Gateway

HedgeGate AI is an incremental, production-minded Java 21 + Spring WebFlux inference gateway built to minimize tail latency while controlling redundant inference costs.

## Current Status: Phase 1 Complete (Core Gateway & Provider Abstraction)

- **Gateway (`gateway/`)**: Reactive Spring WebFlux application with SOLID provider abstraction (`InferenceProvider`, `PrimaryProvider`, `BackupProvider`, `ProviderRegistry`), basic routing (`BasicInferenceRouter`), request/correlation ID propagation (`CorrelationIdWebFilter`), Bean Validation, centralized error handling (`GlobalExceptionHandler`), and live provider health aggregation.
- **Configurable Mock Inference Server (`mock-provider/`)**: Independent Spring WebFlux HTTP service simulating upstream AI providers with runtime-configurable latency, jitter, failure rates, forced HTTP error codes, health status, and response templates.
- **Container Setup**: Multi-stage Dockerfiles and `docker-compose.yml` running `mock-primary` (8081), `mock-backup` (8082), and `gateway` (8080).

## Documentation

- [Architecture Overview](docs/architecture.md)
- [API Contracts](docs/api-contracts.md)

## Quick Start

### Run Automated Tests

```bash
./mvnw test
```

### Run Locally (3 Terminals)

1. Start mock primary provider (`8081`):
   ```bash
   ./mvnw -pl mock-provider spring-boot:run
   ```
2. Start mock backup provider (`8082`):
   ```bash
   SERVER_PORT=8082 MOCK_PROVIDER_NAME=mock-backup MOCK_BASE_LATENCY_MS=90 ./mvnw -pl mock-provider spring-boot:run
   ```
3. Start gateway (`8080`):
   ```bash
   ./mvnw -pl gateway spring-boot:run
   ```

### Run with Docker Compose

```bash
docker compose up --build
```

### Sample Requests

```bash
# List registered providers
curl -s http://localhost:8080/api/v1/providers

# Check aggregated gateway & provider health
curl -s http://localhost:8080/api/v1/health

# Send inference request (default primary route)
curl -s -X POST http://localhost:8080/api/v1/inference \
  -H "Content-Type: application/json" \
  -H "X-Correlation-Id: demo-corr-1" \
  -d '{"prompt":"Explain hedged requests in distributed systems"}'

# Send inference request explicitly to backup provider
curl -s -X POST http://localhost:8080/api/v1/inference \
  -H "Content-Type: application/json" \
  -d '{"prompt":"Summarize reactive non-blocking I/O","providerId":"backup-claude-compat"}'
```
