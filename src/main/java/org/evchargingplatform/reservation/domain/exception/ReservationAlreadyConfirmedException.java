package org.evchargingplatform.reservation.domain.exception;

public class ReservationAlreadyConfirmedException extends IllegalStateException {
    public ReservationAlreadyConfirmedException() {
        super("Reservation is already confirmed");
    }
}
