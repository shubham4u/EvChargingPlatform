package org.evchargingplatform.shared.idempotency;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Persistence tests for the idempotency table (V15) on H2. The unique index is the whole guarantee:
 * if two simultaneous requests could both insert the same (key, user), the mechanism would not stop a
 * double charge, so it is tested against a real database rather than assumed.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("jpa-test")
class IdempotencyPersistenceTest {

    private static final UUID USER = UUID.randomUUID();

    @Autowired
    private IdempotencyKeyJpaRepository repository;
    @Autowired
    private TestEntityManager entityManager;

    @Test
    @DisplayName("the same key cannot be claimed twice for the same user")
    void shouldRejectDuplicateKeyForSameUser() {
        repository.saveAndFlush(new IdempotencyKeyEntity("key-1", USER, "fp", Instant.now()));

        assertThrows(DataIntegrityViolationException.class, () -> repository
                .saveAndFlush(new IdempotencyKeyEntity("key-1", USER, "fp", Instant.now())));
    }

    @Test
    @DisplayName("two users may each use the same key, because keys are scoped per caller")
    void shouldAllowSameKeyForDifferentUsers() {
        repository.saveAndFlush(new IdempotencyKeyEntity("shared-key", USER, "fp", Instant.now()));
        repository.saveAndFlush(new IdempotencyKeyEntity("shared-key", UUID.randomUUID(), "fp", Instant.now()));

        assertEquals(2, repository.count());
    }

    @Test
    @DisplayName("a claim is found by key and user, and carries the stored response once completed")
    void shouldStoreAndReadBackTheResponse() {
        IdempotencyKeyEntity claimed = repository
                .saveAndFlush(new IdempotencyKeyEntity("key-2", USER, "fp", Instant.now()));
        claimed.completed(201, "application/json", "{\"id\":\"abc\"}", Instant.now());
        entityManager.flush();
        entityManager.clear();

        IdempotencyKeyEntity found = repository.findByIdempotencyKeyAndUserId("key-2", USER).orElseThrow();

        assertEquals(IdempotencyStatus.COMPLETED, found.status());
        assertEquals(201, found.responseStatus());
        assertEquals("application/json", found.responseContentType());
        assertEquals("{\"id\":\"abc\"}", found.responseBody());
        assertNotNull(found.completedAt());
    }

    @Test
    @DisplayName("a fresh claim is IN_PROGRESS with no response yet")
    void shouldStartInProgress() {
        repository.saveAndFlush(new IdempotencyKeyEntity("key-3", USER, "fp", Instant.now()));
        entityManager.clear();

        IdempotencyKeyEntity found = repository.findByIdempotencyKeyAndUserId("key-3", USER).orElseThrow();

        assertEquals(IdempotencyStatus.IN_PROGRESS, found.status());
        assertNull(found.responseStatus());
        assertNull(found.completedAt());
    }

    @Test
    @DisplayName("the purge removes keys older than the cut-off and keeps newer ones")
    void shouldPurgeOldKeysOnly() {
        Instant now = Instant.parse("2026-01-02T00:00:00Z");
        repository.saveAndFlush(new IdempotencyKeyEntity("old", USER, "fp", now.minusSeconds(90_000)));
        repository.saveAndFlush(new IdempotencyKeyEntity("new", USER, "fp", now.minusSeconds(60)));

        int purged = repository.deleteCreatedBefore(now.minusSeconds(86_400));

        assertEquals(1, purged);
        assertTrue(repository.findByIdempotencyKeyAndUserId("old", USER).isEmpty());
        assertTrue(repository.findByIdempotencyKeyAndUserId("new", USER).isPresent());
    }
}
