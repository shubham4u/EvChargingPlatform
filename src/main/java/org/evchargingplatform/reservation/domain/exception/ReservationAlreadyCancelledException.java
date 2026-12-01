package org.evchargingplatform.reservation.domain.exception;

public class ReservationAlreadyCancelledException extends IllegalStateException {
    public ReservationAlreadyCancelledException() {
        super("Reservation is already cancelled");
    }
}
