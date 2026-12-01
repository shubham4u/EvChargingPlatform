package org.evchargingplatform.reservation.domain;

import org.evchargingplatform.reservation.domain.exception.ReservationAlreadyCancelledException;
import org.evchargingplatform.reservation.domain.exception.ReservationAlreadyCompletedException;
import org.evchargingplatform.reservation.domain.exception.ReservationAlreadyConfirmedException;
import org.evchargingplatform.reservation.domain.exception.ReservationAlreadyExpiredException;
import org.evchargingplatform.reservation.domain.exception.ReservationNotActiveException;
import org.evchargingplatform.reservation.domain.exception.ReservationWindowPassedException;

import java.io.Serializable;
import java.time.*;
import java.util.UUID;

/**
 * Reservation aggregate. The whole state machine, with every refusal named:
 *
 * <pre>
 *   CREATED --activate--&gt; ACTIVE --complete--&gt; COMPLETED   (terminal)
 *      |                    |
 *      |--cancel------------|--cancel---------&gt; CANCELLED   (terminal)
 *      |
 *      '--expire-------------------------------&gt; EXPIRED    (terminal)
 * </pre>
 *
 * <b>Sprint 12.</b> Each refused transition now throws the exception that names it
 * ({@code ReservationAlreadyCancelled/Confirmed/Expired/Completed}, {@code ReservationNotActive}),
 * so the 409 a client gets says which rule stopped it. Before this, every refusal was a bare
 * {@code IllegalStateException("Reservation is terminal")}: the specific exceptions existed and were
 * mapped in {@code ApiExceptionHandler}, but nothing ever threw them, so the API could not produce
 * the titles its own documentation advertised.
 * <p>
 * Two rules were missing rather than merely unnamed:
 * <ul>
 *   <li><b>{@code activate} accepted an already-ACTIVE reservation.</b> {@code ensureNotTerminal} only
 *   rejected the three terminal states, so a second start request re-activated a reservation already
 *   in use instead of being refused.</li>
 *   <li><b>{@code activate} accepted a reservation whose window had run out.</b> {@code EXPIRED} is set
 *   by a sweeper polling every 60 s ({@code reservation.expiration.poll-ms}), so for up to a minute an
 *   out-of-time reservation was still {@code CREATED} and could be activated. {@link #activate} now
 *   applies the same clock test as {@link #isExpired}, which closes that window.</li>
 * </ul>
 * {@code expire} stays idempotent (returning {@code this} on a terminal reservation): the sweeper
 * handles batches and must not fail the whole batch over a row someone cancelled a moment ago.
 */
public record Reservation(UUID id, String reservationNumber, UUID stationId, UUID chargerId,
        UUID userId, UUID vehicleId, Instant startTime, Instant expirationTime,
        ReservationStatus status, Instant createdAt, Instant updatedAt) implements Serializable {
    public static Reservation create(UUID stationId, UUID chargerId, UUID userId, UUID vehicleId, Instant start,
            Clock clock) {
        Instant now = Instant.now(clock);
        if (start.isBefore(now))
            throw new IllegalArgumentException("startTime must be in the future");
        return new Reservation(UUID.randomUUID(), "RSV-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
                stationId, chargerId, userId, vehicleId, start, start.plus(Duration.ofMinutes(10)),
                ReservationStatus.CREATED, now, now);
    }

    /** Taken up by a charging session. Only from {@code CREATED}, and only inside the hold window. */
    public Reservation activate(Clock c) {
        ensureNotTerminal();
        if (status == ReservationStatus.ACTIVE)
            throw new ReservationAlreadyConfirmedException();
        if (expirationTime.isBefore(Instant.now(c)))
            throw new ReservationWindowPassedException();
        return copy(ReservationStatus.ACTIVE, c);
    }

    /** Given up by the driver. Allowed from {@code CREATED} and from {@code ACTIVE}. */
    public Reservation cancel(Clock c) {
        ensureNotTerminal();
        return copy(ReservationStatus.CANCELLED, c);
    }

    public Reservation complete(Clock c) {
        ensureNotTerminal();
        if (status != ReservationStatus.ACTIVE)
            throw new ReservationNotActiveException(status);
        return copy(ReservationStatus.COMPLETED, c);
    }

    /** Nobody turned up. Idempotent on a terminal reservation so one row cannot fail a whole sweep. */
    public Reservation expire(Clock c) {
        if (isTerminal())
            return this;
        return copy(ReservationStatus.EXPIRED, c);
    }

    public boolean isExpired(Instant now) {
        return expirationTime.isBefore(now)
                && (status == ReservationStatus.CREATED || status == ReservationStatus.ACTIVE);
    }

    public boolean isTerminal() {
        return status == ReservationStatus.CANCELLED || status == ReservationStatus.COMPLETED
                || status == ReservationStatus.EXPIRED;
    }

    private void ensureNotTerminal() {
        switch (status) {
            case CANCELLED -> throw new ReservationAlreadyCancelledException();
            case COMPLETED -> throw new ReservationAlreadyCompletedException();
            case EXPIRED -> throw new ReservationAlreadyExpiredException();
            default -> {
            }
        }
    }

    private Reservation copy(ReservationStatus s, Clock c) {
        return new Reservation(id, reservationNumber, stationId, chargerId, userId, vehicleId, startTime,
                expirationTime, s, createdAt, Instant.now(c));
    }
}
