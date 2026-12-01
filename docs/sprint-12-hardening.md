# Sprint 12 — Hardening (in progress)

> Status: **partial**. Item 1 of [Remaining work](remaining-work.md) §1 is done and tested; the
> dependency groundwork for three more items is in `pom.xml` with nothing wired behind it yet.
> Branched off `main` after Sprint 11.

## Goal

[Remaining work](remaining-work.md) §1, "complete and harden the core platform". This document covers
only what has actually landed. The checklist in `remaining-work.md` is the source of truth for the rest.

## What was built

### State machine review (§1, item 1) — done

Reading the reservation and charging aggregates end to end turned up three things, two of them bugs
rather than naming problems.

| Finding | Was | Now |
|---|---|---|
| **`activate` accepted an already-`ACTIVE` reservation** | `ensureNotTerminal` only rejected the three terminal states, so a second start request re-activated a reservation already in use | `ReservationAlreadyConfirmedException` (409) |
| **`activate` accepted a reservation past its hold window** | `EXPIRED` is set by a sweeper polling every 60 s (`reservation.expiration.poll-ms`), so for up to a minute an out-of-time reservation was still `CREATED` and could be activated. The walk-up branch of `ChargingSessionApplicationService.start` already ignored holds past expiry; the reservation branch did not | `Reservation.activate` applies the same clock test as `isExpired` → `ReservationWindowPassedException` (409). The charging service also checks the projection's `expiresAt`, so the caller is told the hold ran out rather than that the reservation is in the wrong state |
| **Three declared exceptions were never thrown** | `ReservationAlreadyCancelled/Confirmed/Expired` existed and were mapped in `ApiExceptionHandler`, but every refusal was a bare `IllegalStateException("Reservation is terminal")`. `docs/api-design.md` advertised error titles the API could not produce | Each refused transition throws the exception that names it. Added `ReservationAlreadyCompletedException`, `ReservationNotActiveException`, `ReservationWindowPassedException` |

The whole machine, with every refusal named:

```
  CREATED --activate--> ACTIVE --complete--> COMPLETED   (terminal)
     |                    |
     |--cancel------------|--cancel--------> CANCELLED   (terminal)
     |
     '--expire------------------------------> EXPIRED    (terminal)
```

## Decisions

| Question | Decision | Why |
|---|---|---|
| Base class for the five state exceptions | All extend `IllegalStateException` | They *are* illegal state transitions, just named. Spring picks the most specific `@ExceptionHandler`, so the named 409s win while the generic `IllegalStateException` → 409 mapping still catches anything unnamed. No existing test or client contract changed |
| `expire` on a terminal reservation | Stays idempotent, returning `this` | The sweeper handles batches; one row someone cancelled a moment ago must not fail the whole sweep |
| `cancel` from `ACTIVE` | Still allowed | A driver can give up a reservation they have already started against |
| Where to close the expired-window hole | Both in the aggregate (`activate`) and in the charging service (projection `expiresAt`) | The aggregate is the rule; the service check exists only so the 409 says the hold ran out instead of naming a state the caller never set |
| Charging session statuses | Left as `IllegalStateException` | Unlike reservations, charging has no declared-but-unthrown exceptions, so there was no contract gap to close. Churning it would have rewritten passing tests for no gain |

## Tests

**290 tests, 0 failures, 0 errors — BUILD SUCCESS** (281 → 290).

- `ReservationTest`: re-activating an `ACTIVE` reservation; activating past the window; activating at
  the last moment *inside* the window (so the new guard is not off by one); and one test per named
  refusal, plus one asserting they are all still `IllegalStateException`.
- `ChargingSessionApplicationServiceTest`: a start against a reservation whose hold has run out is
  refused and saves and publishes nothing.

## Not verified here

Nothing in this sprint needs Docker, so `mvn verify` covers all of it. The Testcontainers work still
to come will not be runnable on a machine without a Docker daemon.

## Still open

Everything else in [Remaining work](remaining-work.md): §1 items 2–8, and all of §2, §3 and §4.

Two pieces of dead code found while reading, left alone deliberately rather than widening this change:

1. `reservation/domain/events/` (four event records) has no importers anywhere — superseded by
   `events/reservations/v1/`. `charging/domain/events/` is an empty directory, as are
   `api/common/`, `api/stations/dto/` and `domain/stations/`.
2. Reservation activation is not published as an event. Nothing consumes one today: the station
   projection keeps a reservation `RESERVED` through activation, which is what charging's start check
   relies on, so adding the event would mean changing that projection too.
