package org.evchargingplatform.reservation.domain.exception;

public class ReservationAlreadyExpiredException extends IllegalStateException {
    public ReservationAlreadyExpiredException() {
        super("Reservation is already expired");
    }
}
