package org.evchargingplatform.reservation.domain.exception;

import org.evchargingplatform.reservation.domain.ReservationStatus;

public class ReservationNotActiveException extends IllegalStateException {
    public ReservationNotActiveException(ReservationStatus status) {
        super("Only active reservations can complete; this one is " + status);
    }
}
