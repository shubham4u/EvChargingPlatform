package org.evchargingplatform.shared.idempotency;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code idempotency_keys} table, one committed transaction per method.
 * <p>
 * This exists as its own bean so that each call gets its own transaction <em>and its own Hibernate
 * session</em>. That is not a style choice: a session is unusable after a constraint violation, so the
 * read that recovers from a lost insert race has to happen on a different one. Doing both in a single
 * {@code @Transactional} method fails with
 * {@code AssertionFailure: null id in IdempotencyKeyEntity entry (don't flush the Session after an
 * exception occurs)} — found by {@code IdempotencyIT}'s two-thread race, which the unit tests could not
 * reproduce because a mocked repository has no session to poison.
 * <p>
 * It is an interface so {@link IdempotencyService} can be unit-tested against a mock. (Mockito cannot
 * mock a concrete class on every JDK the build runs on — see {@code IdempotencyFilterTest}.)
 */
interface IdempotencyRecords {

    Optional<Claimed> find(String key, UUID userId);

    /**
     * @return the new row's id
     * @throws org.springframework.dao.DataIntegrityViolationException if another request already
     *         claimed this key, which is how a true race is decided. The caller must not reuse this
     *         call's session afterwards; {@link #find} opens a new one.
     */
    long insert(String key, UUID userId, String fingerprint, Instant now);

    void complete(long id, int status, String contentType, String body, Instant now);

    void release(long id);

    int purgeCreatedBefore(Instant before);

    /** A claimed key, read out of its session so the caller never touches a detached entity. */
    record Claimed(long id, String fingerprint, IdempotencyStatus status, Integer responseStatus,
                   String responseContentType, String responseBody) {
    }
}
