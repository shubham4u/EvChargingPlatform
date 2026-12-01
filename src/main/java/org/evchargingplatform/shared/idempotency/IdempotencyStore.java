package org.evchargingplatform.shared.idempotency;

import java.util.UUID;

/**
 * The claim-and-replay store behind {@code Idempotency-Key}, as the web layer needs it.
 * <p>
 * {@link IdempotencyFilter} depends on this rather than on {@link IdempotencyService} so the HTTP
 * behaviour can be tested against a stub without a database, and so the filter cannot reach the
 * scheduled purge or anything else the service grows later.
 */
public interface IdempotencyStore {

    /**
     * Claims {@code key} for {@code userId}, or reports what the key is already doing.
     *
     * @param fingerprint identifies the request, so reusing a key with different parameters is
     *                    refused instead of replaying an answer to a different question
     */
    Claim claim(String key, UUID userId, String fingerprint);

    /** Stores the response so a retry replays it. */
    void complete(long id, int status, String contentType, String body);

    /**
     * Gives the key back so an honest retry can work, for a failure that says nothing about whether
     * repeating the command is safe.
     */
    void release(long id);

    /** What the caller should do about this key. */
    sealed interface Claim {

        /** This request owns the key; run the command, then {@code complete} or {@code release} it. */
        record Proceed(long id) implements Claim { }

        /** A previous request with the same key and the same parameters already answered. */
        record Replay(int status, String contentType, String body) implements Claim { }

        /** A request with this key is still running, so the outcome is not known yet. */
        record InFlight() implements Claim { }

        /** The key was used before with different parameters. */
        record Mismatch() implements Claim { }
    }
}
