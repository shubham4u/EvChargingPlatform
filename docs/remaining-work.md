# Remaining Platform Work

This checklist tracks the remaining work needed to take the EV charging platform from its current foundation to a hardened, deployable platform with a carefully scoped AI assistant. It reflects the repository as it stands today: core users/authentication, reservations and charging sessions, simulated payments, Kafka event publishing/consumption, Flyway migrations, and unit tests already exist.

## 1. Complete and harden the core platform

- [x] Review the charging and reservation state machines end to end, including retries and terminal states. *(Sprint 12: two bugs fixed in `Reservation.activate`, every refusal now names its rule. See [Sprint 12](sprint-12-hardening.md).)*
- [x] Add request-level idempotency for commands that can create sessions or charge a payment method. *(Sprint 13: `Idempotency-Key` on any mutating method, claimed in `idempotency_keys` so the guarantee holds across replicas. See [Sprint 13](sprint-13-idempotency.md).)*
- [x] Expand integration coverage with Testcontainers for PostgreSQL, Kafka, and Redis; run it in CI. *(Sprint 14: `PlatformJourneyIT`, `IdempotencyIT`, `PostgresConstraintIT` — 10 tests, green against real containers. Their first run found two production bugs the unit suite could not see: a resilience4j version split that stopped the app booting at all, and a poisoned Hibernate session in the idempotency race. See [Sprint 14](sprint-14-integration-tests.md).)*
- [ ] Add OpenAPI/Swagger UI support and keep the published API contract aligned with validation and error responses.
  - **Next up.** `springdoc-openapi-starter-webmvc-ui` is in `pom.xml`; not configured or exposed yet. Plan: a contract test asserting the runtime document's paths and methods match `docs/openapi.yaml`, so the two cannot drift silently.
- [ ] Add pagination and filtering to `GET /stations` where not already supported by the current search endpoints.
- [ ] Add Resilience4j timeouts, retries, and circuit breakers around external or remote calls.
  - `resilience4j-spring-boot3` is in `pom.xml`; nothing decorated yet. The two real external boundaries are `PaymentProvider` and `NotificationSender`.
- [ ] Configure idempotent Kafka consumers with retry and dead-letter topic handling.
- [ ] Keep every schema change in Flyway and review indexes for common searches; add PostGIS-backed nearby search if the current indexed approach is insufficient.

### Status after Sprint 14

Three of the eight items in this section are done. The dependency groundwork for two more (OpenAPI,
Resilience4j) is in `pom.xml` with nothing wired behind it — and Sprint 14 showed why that groundwork
is not free: unused dependencies broke application startup and no test noticed. Nothing in sections 2,
3 or 4 has been started.

## 2. Build the assistant service in a constrained order

> Not started, and deliberately so: this section is a separate service with an LLM provider and a
> `pgvector` store behind it. It needs a provider decision (and an API key) before any of it can be
> validated, and section 1 is the foundation it would sit on.

- [ ] Add a separate `assistant-service`; keep platform business data and authorization in the existing services.
- [ ] Implement retrieval-augmented answers over platform documentation using PostgreSQL `pgvector`.
- [ ] Include citations for supported answers and return an explicit “I don't know” response when retrieval is insufficient.
- [ ] Add read-only `searchStations` and `getStation` tools behind a service port.
- [ ] Enforce per-user authorization on the server for every tool call; never trust model-selected identity or permissions.
- [ ] Add hybrid keyword and vector search so station IDs, API paths, and error codes match exactly.
- [ ] Set model and retrieval timeouts, provide a fallback when the model is unavailable, and apply rate limits.
- [ ] Add booking tools only after an explicit user confirmation step.

## 3. Evaluate and secure AI behavior

- [ ] Create a regression set of 20–50 questions with expected facts and run it in CI.
- [ ] Add prompt-injection tests, including requests to ignore prior instructions or reveal other users' data.
- [ ] Validate every tool argument on the server and apply authorization independently of the model.
- [ ] Audit prompts, responses, and tool calls with sensitive values redacted.

## 4. Deployment and operations

- [ ] Extend GitHub Actions to build and test, scan the container image, and deploy to Kubernetes using the existing workflow/manifests as a starting point.
- [ ] Keep configuration environment-based, secrets in Kubernetes Secrets or a secrets manager, and development and production profiles separate.
- [ ] Add Prometheus metrics, Grafana dashboards, and centralized logs.
- [ ] Trace model calls, retrieval, and tool execution with OpenTelemetry.
- [ ] Add health and readiness probes, resource requests/limits, and autoscaling policies for deployed services.
- [ ] Write a short operations runbook covering deployment, rollback, and common debugging steps.
