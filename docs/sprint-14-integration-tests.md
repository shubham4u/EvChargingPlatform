# Sprint 14 — Integration coverage with Testcontainers

> Status: **written, not yet executed.** Stacked on Sprint 13
> (`feature/sprint-13-idempotency`), so merge Sprints 12, 13 and 14 in order.
>
> The tests compile and skip correctly without Docker, but **no run has ever executed them** — see
> [Not verified](#not-verified). CI is their first real run.

## Goal

[Remaining work](remaining-work.md) §1 item 3: "expand integration coverage with Testcontainers for
PostgreSQL, Kafka, and Redis; run it in CI".

## What these cover that nothing else could

The existing 320 tests are unit tests and `@DataJpaTest` slices on H2. Three things were structurally
out of their reach:

| Gap | Why the existing suite cannot reach it |
|---|---|
| **The PostgreSQL-only migration** | `V14` on Postgres uses a `btree_gist` exclusion constraint over a `tstzrange`. H2 cannot express that, so the H2 variant of `V14` omits the reservation rule entirely. Nothing had ever executed it — the Sprint 11 notes record it being checked by hand against a running stack, which is not a regression test |
| **The round trip through Kafka** | The unit tests stub `OutboxSender`. Serialisation, topic names and `@KafkaHandler` dispatch were only ever exercised by hand |
| **Concurrency across real connections** | `DoubleBookingGuardTest` commits sequentially to simulate a lost race. Sprint 13's idempotency tests fake the unique constraint. Neither runs two threads against one row |

## Decisions

| Question | Decision | Why |
|---|---|---|
| Container lifecycle | Started once per JVM, shared by every `*IT` (singleton-container pattern) | Per-class `@Container` would restart three containers for each test class |
| How they are skipped | `@Testcontainers(disabledWithoutDocker = true)` on the base class | `mvn verify` still passes on a machine without Docker, and CI runs them. Verified: failsafe reports `Tests run: 10, Skipped: 10` locally |
| Container config binding | `@DynamicPropertySource`, not `@ServiceConnection` | Spring Boot 3.3's Kafka connection-details factory recognises the older `org.testcontainers.containers.KafkaContainer`, not the `apache/kafka` one used here. Setting properties works on any version of either library |
| Images | The same tags as `docker-compose.yml` (`postgres:16-alpine`, `apache/kafka:3.9.2`, `redis:7-alpine`) | Tests run against the versions a local stack uses, and CI does not pull a second set |
| Token validation | **Not real.** `TestJwt` post-processors plus a stub `JwtDecoder` | A fourth container running Keycloak would add a slow dependency to test what Keycloak already guarantees. `scripts/demo-flow.ps1` covers real tokens end to end, including a forged signature |
| Where to race for an idempotency key | At the `IdempotencyStore` port, in two real threads | MockMvc is not thread-safe. The port is a Spring bean and each `claim` is `REQUIRES_NEW`, so two threads get two connections and two transactions — the real race |
| Where to test the exclusion constraint | Through `ReservationRepository`, bypassing the API | The application's own `existsOverlapping` check rejects the second reservation first, so going through the API would never reach the constraint |
| Consumer group per run | `app.messaging.consumer-group = it-<nanos>` | A reused container must not replay a previous run's offsets into this run's read models |

## What was built

- **`support/AbstractPlatformIT`** — `@SpringBootTest` + MockMvc, the stub `JwtDecoder`, and a small
  JSON-over-MockMvc client so the tests read like `demo-flow.ps1`.
- **`support/PlatformContainers`** — the three containers and their property bindings.
- **`PlatformJourneyIT`** (1 test) — the full journey: operator creates a station, connector and
  tariff; driver signs up, adds a card and a car; finds the station by location; reserves; starts;
  stops; is billed. Then the event-driven side, with Awaitility: the outbox drains, the audit holds
  the start and stop events *read back off the topic*, the driver's inbox is populated, the occupancy
  read model frees the connector, and the operator's report adds up.
- **`IdempotencyIT`** (4 tests) — two threads claiming one key (exactly one proceeds, the other is
  refused); a retried start replaying the first session; no replay without a key; a changed body
  giving 422.
- **`PostgresConstraintIT`** (5 tests) — the Postgres-only migration really applied (queried from
  `pg_constraint` and `pg_indexes`); overlapping reservations refused; back-to-back allowed (the
  window is half-open `[)`); a cancelled reservation frees the window; two connectors may share one.
- **CI** — an explicit `docker version` step, `TESTCONTAINERS_RYUK_DISABLED` for the throwaway runner,
  and surefire/failsafe reports uploaded as an artifact on both success and failure.

## Not verified

**These tests have never run.** Docker Desktop will not start on the development machine, so the
integration tests have only ever been compiled and skipped. CI is their first real execution, and the
first run should be expected to need fixes — most likely in the Awaitility timeouts, the Kafka
consumer-group handling, or the exact JSON field names asserted.

What *was* verified locally:

- `mvn verify` — **320 unit tests, 0 failures, BUILD SUCCESS**, with failsafe reporting
  `Tests run: 10, Skipped: 10`. So the ITs are discovered, and they skip cleanly rather than failing
  when no Docker daemon is reachable, which is the behaviour that keeps the build usable locally.
- No production code is touched by this sprint — only test sources and `ci.yml`.

The development machine is also memory-starved (16 GB total, ~340 MB free), which crashed forked JVMs
repeatedly; this run needed `-DargLine="-Xmx640m -XX:MaxMetaspaceSize=256m"` to complete. That is an
environment problem, not a project one, but it is why the local evidence here is thinner than usual.

## Still open

The rest of [Remaining work](remaining-work.md) §1: items 4–8, and all of §2, §3 and §4.
