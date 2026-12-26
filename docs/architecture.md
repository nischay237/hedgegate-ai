# HedgeGate AI — Phase 1 Architecture

## Design Goals

Phase 1 establishes a clean modular monolith inside `gateway/` with strict package boundaries so upcoming phases (Phase 2 Hedging Engine, Phase 3 Adaptive Latency, Phase 4 Cost Budgeting, Phase 5 Fault Tolerance, Phase 6 Redis/Kafka Coordination) can plug into existing abstractions without controller or contract rewrites.

## Module Layout

```text
hedgegate-ai/
├── pom.xml                           # Multi-module Maven parent (Java 21, Spring Boot 3.5.16)
├── docker-compose.yml                # Local containerized topology (gateway + 2 mock providers)
├── gateway/                          # Core reactive inference gateway (Spring WebFlux)
│   └── com.hedgegate.gateway
│       ├── api/                      # REST controllers, DTOs, GlobalExceptionHandler
│       ├── config/                   # @ConfigurationProperties & provider bean wiring
│       ├── observability/            # CorrelationIdWebFilter & Reactor Context propagation
│       ├── provider/                 # InferenceProvider, PrimaryProvider, BackupProvider,
│       │                             # ProviderRegistry, HttpInferenceClient, exceptions
│       └── routing/                  # InferenceRouter, BasicInferenceRouter, InferenceGatewayService
└── mock-provider/                    # Standalone configurable HTTP mock inference server
```

## Request Lifecycle (Phase 1)

```text
Client
  │  POST /api/v1/inference (optional X-Request-Id, X-Correlation-Id)
  ▼
CorrelationIdWebFilter
  │  Generates/propagates X-Request-Id & X-Correlation-Id into headers + Reactor Context
  ▼
InferenceGatewayController
  │  Bean Validation (@Valid); zero provider-specific logic
  ▼
InferenceGatewayService
  │  Delegates provider selection to InferenceRouter (BasicInferenceRouter in Phase 1)
  ▼
InferenceProvider (PrimaryProvider / BackupProvider)
  │  Non-blocking WebClient POST via HttpInferenceClient (timeouts + header forwarding)
  ▼
Upstream Inference Provider (Mock Provider or Real HTTP Adapter)
```

## SOLID & Extension Seams

- **Single Responsibility**: Controllers handle HTTP binding; `BasicInferenceRouter` selects providers; `HttpInferenceClient` handles WebClient I/O and error translation; `GlobalExceptionHandler` formats error envelopes.
- **Open/Closed & Dependency Inversion**: `InferenceGatewayService` depends only on `InferenceRouter`, `ProviderRegistry`, and `InferenceProvider`. Phase 2 introduces `HedgeCoordinator` behind the routing/execution boundary without altering controllers or provider contracts.
- **Zero Fake Responses in Production Adapters**: `PrimaryProvider` and `BackupProvider` always execute real HTTP calls to configured URLs and propagate upstream failures (`502`/`504`) instead of fabricating payloads.
