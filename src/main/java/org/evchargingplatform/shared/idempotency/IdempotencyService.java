package org.evchargingplatform.shared.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Owns the {@code idempotency_keys} table. Every method runs in its own committed transaction
 * ({@code REQUIRES_NEW}), which is the whole point: the claim has to be visible to other requests
 * and other replicas <em>before</em> the command it guards starts work, and it has to survive that
 * command's transaction rolling back.
 * <p>
 * The outcomes a caller has to handle are {@link Claim}: either this request owns the key and should
 * proceed, or a previous one does and its stored response should be replayed, or one is still in
 * flight, or the key was reused with a different request.
 */
@Component
public class IdempotencyService implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final IdempotencyKeyJpaRepository repository;
    private final IdempotencyProperties properties;
    private final Clock clock;

    IdempotencyService(IdempotencyKeyJpaRepository repository, IdempotencyProperties properties, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(String key, UUID userId, String fingerprint) {
        Optional<IdempotencyKeyEntity> existing = repository.findByIdempotencyKeyAndUserId(key, userId);
        if (existing.isPresent()) {
            return decide(existing.get(), fingerprint);
        }
        try {
            IdempotencyKeyEntity claimed = repository.saveAndFlush(
                    new IdempotencyKeyEntity(key, userId, fingerprint, Instant.now(clock)));
            return new Claim.Proceed(claimed.id());
        } catch (DataIntegrityViolationException raceLost) {
            // Another request inserted the same (key, user) between the read above and this insert.
            // The unique index is what decides a true race; whoever lost reads the winner's row.
            log.debug("Lost the race to claim idempotency key for user {}", userId);
            return repository.findByIdempotencyKeyAndUserId(key, userId)
                    .map(winner -> decide(winner, fingerprint))
                    .orElseGet(Claim.InFlight::new);
        }
    }

    private Claim decide(IdempotencyKeyEntity row, String fingerprint) {
        if (!row.requestFingerprint().equals(fingerprint)) {
            return new Claim.Mismatch();
        }
        if (row.status() != IdempotencyStatus.COMPLETED) {
            return new Claim.InFlight();
        }
        return new Claim.Replay(row.responseStatus(), row.responseContentType(), row.responseBody());
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(long id, int status, String contentType, String body) {
        repository.findById(id).ifPresent(row -> row.completed(status, contentType, body, Instant.now(clock)));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(long id) {
        repository.deleteById(id);
    }

    /** Keys stop being replayable after the TTL; the row is only needed until then. */
    @Scheduled(fixedDelayString = "${app.idempotency.purge-ms:3600000}")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int purge() {
        return repository.deleteCreatedBefore(Instant.now(clock).minus(properties.ttl()));
    }
}
