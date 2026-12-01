# Sprint 13 — Request-level idempotency

> Status: **done**. Stacked on Sprint 12 (`feature/sprint-12-hardening`), so merge Sprints 12 and 13
> in order.

## Goal

[Remaining work](remaining-work.md) §1 item 2: "add request-level idempotency for commands that can
create sessions or charge a payment method".

The gap: a driver's app sends `POST /charging/sessions`, the response is lost to a dropped
connection, and the app retries. Sprint 11 made *event delivery* at-least-once with idempotent
consumers, but nothing protected the *command* side. The retry authorized a second hold on the card.
The database guards from Sprint 11 stop a second **open** session on the same connector, so the retry
got a `409` rather than two live sessions — but the payment hold had already been taken by then, and
after the first session stopped, a retry would start a genuinely new one.

## Decisions

| Question | Decision | Why |
|---|---|---|
| How a client opts in | An `Idempotency-Key` request header, on any `POST`/`PUT`/`PATCH`/`DELETE` | The convention payment APIs use. A hardcoded list of paths in the filter would drift out of date as endpoints are added; safe methods ignore the header |
| What makes the guarantee hold | A row in `idempotency_keys` with a unique index on `(idempotency_key, user_id)` | The claim must be visible to other requests **and other replicas**. In-process state would not survive the two k8s replicas, and the database is what decides a true race — the same reasoning as Sprint 11's double-booking guard |
| Transaction boundary | Every store method is `REQUIRES_NEW` | The claim has to commit *before* the command starts work, and survive the command's transaction rolling back. A claim inside the business transaction would vanish on rollback, which is exactly when a retry is coming |
| Key scope | Per caller | One driver's key can never collide with another's, and a key is only ever replayed to the caller who created it |
| Reused key, different body | `422`, not a replay | The client has a bug. Replaying would answer a question it did not ask. The fingerprint is `sha256(method + path + body)` |
| Retry while the first is in flight | `409 Request in progress` | The outcome is not known yet. Replaying nothing would look like success; running the command would double-charge |
| Which responses are stored | Everything below 500, including `4xx` | A declined card or a busy connector is a real, repeatable answer. Replaying it beats letting a retry try the card again |
| `5xx` or an escaped exception | The key is **released** | Those say nothing about whether repeating the command is safe, so the client gets to decide rather than being pinned to an answer nobody chose |
| Where the filter sits | After Spring Security's `AuthorizationFilter` | The caller must be known to scope the key, and an unauthorized request should be refused without ever claiming one |
| Why the filter is not a `@Component` | `IdempotencyConfiguration` creates it and `SecurityConfig` places it | As a bean, Boot would register it in the plain servlet chain, where it runs *before* authentication and cannot scope a key to a user |
| Filter's dependency | The `IdempotencyStore` port, not `IdempotencyService` | Lets the HTTP behaviour be tested without a database. It also sidesteps a real build constraint: Byte Buddy cannot instrument a concrete class on JDK 25, so a Mockito mock of the service class fails outright while a mock of the interface works on every JDK |
| TTL | 24 hours, purged hourly | Long enough for any realistic client retry; the row is only needed until then |

## What was built

- **`shared/idempotency`:** `IdempotencyStore` (the port, carrying the sealed `Claim` outcome type),
  `IdempotencyService` (the `REQUIRES_NEW` implementation plus the scheduled purge),
  `IdempotencyFilter`, `CachedBodyHttpServletRequest`, `IdempotencyConfiguration`,
  `IdempotencyProperties`, the entity, the status enum and the repository.
- **`SecurityConfig`:** installs the filter after `AuthorizationFilter`.
- **Migration:** `V15__create_idempotency_keys` (portable, so it runs on both Postgres and the H2 test
  database).
- **Config:** `app.idempotency.{enabled,ttl,purge-ms,max-key-length}`, all environment-overridable.
- **Docs:** the header's full contract in [API design](api-design.md#reliability-guarantees).

### Why the body has to be cached

The fingerprint needs the body *before* the chain runs, and the controller needs to read it
afterwards. `ContentCachingRequestWrapper` is no use here: it only caches what the chain has already
consumed. `CachedBodyHttpServletRequest` reads the body into a `byte[]` and replays it.

## Tests

**320 tests, 0 failures, 0 errors — BUILD SUCCESS** (290 → 320).

- `IdempotencyFilterTest` (14): what a client actually sees. No header, a `GET` carrying one, and an
  unauthenticated request all pass straight through without claiming anything. An over-long key is a
  `400`. The first request runs and stores. **A replay does not run the command at all** (asserted by
  counting chain invocations, which is the actual guarantee). In-flight is `409`, a changed body is
  `422`, a `4xx` is stored, a `5xx` and a thrown exception both release the key. The command can still
  read the body. The fingerprint changes with the body and is stable across identical requests.
- `IdempotencyServiceTest` (11): the four claim outcomes, mismatch both before and after completion,
  release-then-retry, per-user scoping, the TTL cut-off, completing a vanished claim, and both halves
  of the lost-insert race (resolving to the winner's row, and falling back to in-flight if that row
  has since gone).
- `IdempotencyPersistenceTest` (5): the unique index on H2 — the same key twice for one user is
  refused, two users may share a key, the stored response survives a round trip, a fresh claim is
  `IN_PROGRESS`, and the purge removes only rows past the cut-off.

## Not verified

- **The Docker Compose stack and `scripts/demo-flow.ps1` were not re-run.** The filter is inert
  without the header, and nothing in the demo sends one, so the 82-check flow should be unaffected —
  but that is reasoning, not evidence. A demo step that retries a start with the same key would be
  worth adding.
- **No concurrency test across real connections.** `IdempotencyPersistenceTest` proves the unique
  index refuses a duplicate, and `IdempotencyServiceTest` proves the service handles losing that race,
  but the two-threads-one-key case is not exercised end to end the way
  `DoubleBookingGuardTest` does it for sessions. That belongs with the Testcontainers work in §1 item 3.

## Still open

The rest of [Remaining work](remaining-work.md) §1: items 3–8, and all of §2, §3 and §4.
