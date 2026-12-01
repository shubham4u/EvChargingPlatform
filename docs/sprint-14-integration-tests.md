# Sprint 14 — Integration coverage with Testcontainers

> Status: **done, and they earned their keep.** Stacked on Sprint 13
> (`feature/sprint-13-idempotency`), so merge Sprints 12, 13 and 14 in order.
>
> **319 unit tests + 10 integration tests, 0 failures — BUILD SUCCESS**, against real PostgreSQL,
> Kafka and Redis. Their first run found two production bugs that the 320 unit tests could not see;
> see [What the first run found](#what-the-first-run-found).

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
- **Two production fixes** the tests forced out, in `pom.xml` and `shared/idempotency` — see below.

## What the first run found

Two real defects, both invisible to the unit suite. This is the justification for the whole sprint.

### 1. The application could not start at all

```
NoClassDefFoundError: io/github/resilience4j/spring6/micrometer/configure/RxJava2TimerAspectExt
  while Spring introspected AbstractTimerConfigurationOnMissingBean
```

Sprint 12 pinned `resilience4j-spring-boot3` and `resilience4j-micrometer` to 2.2.0. That overrode only
those two modules: `spring-boot-starter-parent` kept `resilience4j-spring6` at its managed 2.1.0, and
the 2.2.0 micrometer autoconfiguration references a class that does not exist in spring6 2.1.0.

**Nothing in the 320 unit tests boots the full application context** — the controller tests are
`@WebMvcTest`, the persistence tests are `@DataJpaTest`, the service tests are plain Mockito. So a
dependency change that breaks startup outright passed a fully green build, and was merged to `main`.

Fixed by dropping the explicit versions and letting the Boot parent pick one consistent set.

### 2. The idempotency race poisoned its own Hibernate session

```
AssertionFailure: null id in IdempotencyKeyEntity entry
  (don't flush the Session after an exception occurs)
```

Sprint 13's `claim` caught the unique-index violation and then did the recovery read **on the same
session**. A Hibernate session is unusable after a constraint violation: the follow-up query
auto-flushed the failed entity and threw. So the very case the mechanism exists for — two requests
racing for one key — failed with a 500 instead of refusing the loser cleanly.

The unit tests could not reach it: a mocked repository has no session for a violation to poison. The
bug lived entirely in the interaction between a constraint violation and the persistence context.

Fixed by splitting the transactional boundary. `IdempotencyRecords` (interface) +
`JpaIdempotencyRecords` now own the table with one `REQUIRES_NEW` transaction per method, and
`IdempotencyService` orchestrates without a transaction of its own, so the recovery `find` runs on a
fresh session. The unit test now asserts the recovery takes **two** `find` calls, which is what makes
the fix possible; `IdempotencyIT` proves it works against the real index.

## Honest note on local verification

Docker Desktop initially failed to start on the development machine and only came up later, so an
earlier revision of this sprint was committed with the integration tests unexecuted. They have now run.
The machine is memory-starved (16 GB total, ~1.9 GB free), so the run needs
`-DargLine="-Xmx768m -XX:MaxMetaspaceSize=320m"`; without it, forked JVMs die with
`insufficient memory`. That is an environment problem, not a project one.

## Still open

The rest of [Remaining work](remaining-work.md) §1: items 4–8, and all of §2, §3 and §4.
