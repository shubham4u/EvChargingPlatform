package org.evchargingplatform.shared.idempotency;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * The four outcomes {@link IdempotencyService#claim} has to get right. The repository mock is backed
 * by a map keyed the way the unique index is, so claiming the same key twice fails here exactly as it
 * does in the database. {@link IdempotencyPersistenceTest} proves the database really enforces that.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IdempotencyServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final UUID USER = UUID.randomUUID();
    private static final String KEY = "key-1";
    private static final String FINGERPRINT = "fingerprint-of-the-first-request";

    @Mock
    private IdempotencyKeyJpaRepository repository;

    private final Map<String, IdempotencyKeyEntity> rows = new HashMap<>();
    private long nextId;
    private IdempotencyService service;

    @BeforeEach
    void setUp() {
        rows.clear();
        nextId = 0;
        service = new IdempotencyService(repository,
                new IdempotencyProperties(true, Duration.ofHours(24), 3_600_000L, 255), CLOCK);

        when(repository.findByIdempotencyKeyAndUserId(any(), any()))
                .thenAnswer(call -> Optional.ofNullable(rows.get(rowKey(call.getArgument(0), call.getArgument(1)))));

        when(repository.saveAndFlush(any(IdempotencyKeyEntity.class))).thenAnswer(call -> {
            IdempotencyKeyEntity entity = call.getArgument(0);
            String id = rowKey(entity.idempotencyKey(), entity.userId());
            if (rows.containsKey(id)) {
                throw new DataIntegrityViolationException("ux_idempotency_keys_key_user");
            }
            setId(entity, ++nextId);
            rows.put(id, entity);
            return entity;
        });

        when(repository.findById(anyLong())).thenAnswer(call -> rows.values().stream()
                .filter(row -> call.getArgument(0).equals(row.id())).findFirst());

        doAnswer(call -> {
            rows.values().removeIf(row -> call.getArgument(0).equals(row.id()));
            return null;
        }).when(repository).deleteById(anyLong());
    }

    @Test
    @DisplayName("an unseen key is claimed, and the caller is told to proceed")
    void shouldClaimAnUnseenKey() {
        IdempotencyStore.Claim claim = service.claim(KEY, USER, FINGERPRINT);

        assertInstanceOf(IdempotencyStore.Claim.Proceed.class, claim);
        assertEquals(1, rows.size());
        assertEquals(IdempotencyStatus.IN_PROGRESS, rows.values().iterator().next().status());
    }

    @Test
    @DisplayName("a retry while the first request is still running is told it is in flight")
    void shouldReportInFlight() {
        service.claim(KEY, USER, FINGERPRINT);

        assertInstanceOf(IdempotencyStore.Claim.InFlight.class, service.claim(KEY, USER, FINGERPRINT));
    }

    @Test
    @DisplayName("a retry after the first request finished replays its stored response")
    void shouldReplayACompletedResponse() {
        long id = proceedId(service.claim(KEY, USER, FINGERPRINT));
        service.complete(id, 201, "application/json", "{\"sessionId\":\"abc\"}");

        IdempotencyStore.Claim.Replay replay = assertInstanceOf(IdempotencyStore.Claim.Replay.class,
                service.claim(KEY, USER, FINGERPRINT));

        assertEquals(201, replay.status());
        assertEquals("application/json", replay.contentType());
        assertEquals("{\"sessionId\":\"abc\"}", replay.body());
    }

    @Test
    @DisplayName("the same key with a different request is a mismatch, not a replay")
    void shouldRefuseAKeyReusedWithDifferentParameters() {
        long id = proceedId(service.claim(KEY, USER, FINGERPRINT));
        service.complete(id, 201, "application/json", "{}");

        assertInstanceOf(IdempotencyStore.Claim.Mismatch.class,
                service.claim(KEY, USER, "a-completely-different-request"));
    }

    @Test
    @DisplayName("a mismatch is reported even while the first request is still running")
    void shouldRefuseMismatchBeforeCompletion() {
        service.claim(KEY, USER, FINGERPRINT);

        assertInstanceOf(IdempotencyStore.Claim.Mismatch.class, service.claim(KEY, USER, "different"));
    }

    @Test
    @DisplayName("releasing a key lets an honest retry claim it again")
    void shouldAllowRetryAfterRelease() {
        long id = proceedId(service.claim(KEY, USER, FINGERPRINT));

        service.release(id);

        assertInstanceOf(IdempotencyStore.Claim.Proceed.class, service.claim(KEY, USER, FINGERPRINT));
    }

    @Test
    @DisplayName("one caller's key never collides with another's")
    void shouldScopeKeysPerUser() {
        service.claim(KEY, USER, FINGERPRINT);

        assertInstanceOf(IdempotencyStore.Claim.Proceed.class,
                service.claim(KEY, UUID.randomUUID(), FINGERPRINT));
    }

    @Test
    @DisplayName("losing the insert race resolves to the winner's row rather than failing")
    void shouldResolveToTheWinnerWhenTheInsertRaceIsLost() {
        // The window between the read and the insert: another request claimed the key in between, so
        // the unique index rejects this insert. The loser must read the winner's row, not propagate
        // the constraint violation to the client as a 500.
        when(repository.findByIdempotencyKeyAndUserId(KEY, USER))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(completedRow()));
        when(repository.saveAndFlush(any(IdempotencyKeyEntity.class)))
                .thenThrow(new DataIntegrityViolationException("ux_idempotency_keys_key_user"));

        IdempotencyStore.Claim.Replay replay = assertInstanceOf(IdempotencyStore.Claim.Replay.class,
                service.claim(KEY, USER, FINGERPRINT));

        assertEquals(201, replay.status());
    }

    @Test
    @DisplayName("losing the race to a row that has vanished is reported as in flight, not a crash")
    void shouldFallBackToInFlightIfTheWinnerDisappears() {
        when(repository.findByIdempotencyKeyAndUserId(KEY, USER)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(IdempotencyKeyEntity.class)))
                .thenThrow(new DataIntegrityViolationException("ux_idempotency_keys_key_user"));

        assertInstanceOf(IdempotencyStore.Claim.InFlight.class, service.claim(KEY, USER, FINGERPRINT));
    }

    @Test
    @DisplayName("the purge cut-off is now minus the configured TTL")
    void shouldPurgeUsingTheTtl() {
        service.purge();

        verify(repository).deleteCreatedBefore(FIXED_NOW.minus(Duration.ofHours(24)));
    }

    @Test
    @DisplayName("completing a claim that is no longer there is a no-op, not a failure")
    void shouldIgnoreCompletionOfAMissingClaim() {
        assertDoesNotThrow(() -> service.complete(404L, 200, "application/json", "{}"));
    }

    private IdempotencyKeyEntity completedRow() {
        IdempotencyKeyEntity winner = new IdempotencyKeyEntity(KEY, USER, FINGERPRINT, FIXED_NOW);
        winner.completed(201, "application/json", "{}", FIXED_NOW);
        return winner;
    }

    private static String rowKey(String key, UUID user) {
        return key + "|" + user;
    }

    private static long proceedId(IdempotencyStore.Claim claim) {
        return assertInstanceOf(IdempotencyStore.Claim.Proceed.class, claim).id();
    }

    private static void setId(IdempotencyKeyEntity entity, long value) {
        try {
            Field field = IdempotencyKeyEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
