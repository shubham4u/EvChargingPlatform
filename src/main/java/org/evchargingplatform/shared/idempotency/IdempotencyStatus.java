package org.evchargingplatform.shared.idempotency;

public enum IdempotencyStatus {
    /** Claimed by a request that has not finished yet. A concurrent retry is refused with 409. */
    IN_PROGRESS,
    /** The response is stored and will be replayed to any retry carrying the same key. */
    COMPLETED
}
