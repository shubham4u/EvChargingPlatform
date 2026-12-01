package org.evchargingplatform.shared.idempotency;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * JPA implementation of {@link IdempotencyRecords}. Every method is {@code REQUIRES_NEW}: the claim has
 * to commit before the command it guards starts work, survive that command's transaction rolling back,
 * and — for {@link #find} after a failed {@link #insert} — run on a session the violation has not
 * poisoned.
 */
@Component
class JpaIdempotencyRecords implements IdempotencyRecords {

    private final IdempotencyKeyJpaRepository repository;

    JpaIdempotencyRecords(IdempotencyKeyJpaRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<Claimed> find(String key, UUID userId) {
        return repository.findByIdempotencyKeyAndUserId(key, userId).map(JpaIdempotencyRecords::toClaimed);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public long insert(String key, UUID userId, String fingerprint, Instant now) {
        // Flush inside this transaction so a lost race surfaces here, where the rollback is this
        // method's own, instead of at commit time somewhere up the stack.
        return repository.saveAndFlush(new IdempotencyKeyEntity(key, userId, fingerprint, now)).id();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(long id, int status, String contentType, String body, Instant now) {
        repository.findById(id).ifPresent(row -> row.completed(status, contentType, body, now));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(long id) {
        repository.deleteById(id);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int purgeCreatedBefore(Instant before) {
        return repository.deleteCreatedBefore(before);
    }

    private static Claimed toClaimed(IdempotencyKeyEntity row) {
        return new Claimed(row.id(), row.requestFingerprint(), row.status(), row.responseStatus(),
                row.responseContentType(), row.responseBody());
    }
}
