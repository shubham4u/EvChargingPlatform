package org.evchargingplatform.reservation.domain.exception;

public class ReservationAlreadyCompletedException extends IllegalStateException {
    public ReservationAlreadyCompletedException() {
        super("Reservation is already completed");
    }
}
