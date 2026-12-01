package org.evchargingplatform.shared.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Decides what a request carrying an {@code Idempotency-Key} should do, over
 * {@link IdempotencyRecords}. The outcomes a caller has to handle are {@link IdempotencyStore.Claim}.
 * <p>
 * <b>This class is deliberately not transactional.</b> Each step runs in {@link IdempotencyRecords}'s
 * own {@code REQUIRES_NEW} transaction, for two reasons:
 * <ul>
 *   <li>the claim must commit <em>before</em> the command it guards starts work, be visible to the
 *   other app replica, and survive that command's transaction rolling back — which is exactly when a
 *   retry is coming;</li>
 *   <li>once {@link IdempotencyRecords#insert} loses the unique-index race, its Hibernate session is
 *   unusable. The recovery {@code find} has to run on a new one. Holding one transaction open across
 *   both calls fails with {@code AssertionFailure: null id ... (don't flush the Session after an
 *   exception occurs)}.</li>
 * </ul>
 * The second point was found by {@code IdempotencyIT}'s two-thread race on real PostgreSQL. The unit
 * tests could not reproduce it, because a mocked repository has no session to poison — the bug lived
 * entirely in the interaction between a constraint violation and the persistence context.
 */
@Component
public class IdempotencyService implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final IdempotencyRecords records;
    private final IdempotencyProperties properties;
    private final Clock clock;

    IdempotencyService(IdempotencyRecords records, IdempotencyProperties properties, Clock clock) {
        this.records = records;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public Claim claim(String key, UUID userId, String fingerprint) {
        Optional<IdempotencyRecords.Claimed> existing = records.find(key, userId);
        if (existing.isPresent()) {
            return decide(existing.get(), fingerprint);
        }
        try {
            return new Claim.Proceed(records.insert(key, userId, fingerprint, Instant.now(clock)));
        } catch (DataIntegrityViolationException raceLost) {
            // Another request claimed the key between the read above and this insert. The unique index
            // decided it; the loser reads the winner's row on a fresh session.
            log.debug("Lost the race to claim an idempotency key for user {}", userId);
            return records.find(key, userId)
                    .map(winner -> decide(winner, fingerprint))
                    .orElseGet(Claim.InFlight::new);
        }
    }

    private Claim decide(IdempotencyRecords.Claimed row, String fingerprint) {
        if (!row.fingerprint().equals(fingerprint)) {
            return new Claim.Mismatch();
        }
        if (row.status() != IdempotencyStatus.COMPLETED) {
            return new Claim.InFlight();
        }
        return new Claim.Replay(row.responseStatus(), row.responseContentType(), row.responseBody());
    }

    @Override
    public void complete(long id, int status, String contentType, String body) {
        records.complete(id, status, contentType, body, Instant.now(clock));
    }

    @Override
    public void release(long id) {
        records.release(id);
    }

    /** Keys stop being replayable after the TTL; the row is only needed until then. */
    @Scheduled(fixedDelayString = "${app.idempotency.purge-ms:3600000}")
    public int purge() {
        return records.purgeCreatedBefore(Instant.now(clock).minus(properties.ttl()));
    }
}
