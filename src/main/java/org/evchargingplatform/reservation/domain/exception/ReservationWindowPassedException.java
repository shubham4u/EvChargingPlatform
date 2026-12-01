package org.evchargingplatform.reservation.domain.exception;

/**
 * The reservation's hold window has run out, but the sweeper has not marked it {@code EXPIRED} yet.
 * Treated exactly like an expired reservation so the gap between the two is not exploitable.
 */
public class ReservationWindowPassedException extends IllegalStateException {
    public ReservationWindowPassedException() {
        super("Reservation's hold window has passed");
    }
}
