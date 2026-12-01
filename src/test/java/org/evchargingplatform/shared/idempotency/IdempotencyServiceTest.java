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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * The four outcomes {@link IdempotencyService#claim} has to get right. The records mock is backed by a
 * map keyed the way the unique index is, so claiming the same key twice fails here as it does in the
 * database.
 * <p>
 * These cannot see the session-level bug {@code IdempotencyIT} found: a mock has no Hibernate session
 * for a constraint violation to poison. What they do pin down is that losing the race is recovered
 * through a <em>second</em> {@code find} call, which is what makes the fresh-session fix possible.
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
    private IdempotencyRecords records;

    private final Map<String, IdempotencyRecords.Claimed> rows = new HashMap<>();
    private long nextId;
    private IdempotencyService service;

    @BeforeEach
    void setUp() {
        rows.clear();
        nextId = 0;
        service = new IdempotencyService(records,
                new IdempotencyProperties(true, Duration.ofHours(24), 3_600_000L, 255), CLOCK);

        when(records.find(any(), any()))
                .thenAnswer(call -> Optional.ofNullable(rows.get(rowKey(call.getArgument(0), call.getArgument(1)))));

        when(records.insert(any(), any(), any(), any())).thenAnswer(call -> {
            String id = rowKey(call.getArgument(0), call.getArgument(1));
            if (rows.containsKey(id)) {
                throw new DataIntegrityViolationException("ux_idempotency_keys_key_user");
            }
            long rowId = ++nextId;
            rows.put(id, new IdempotencyRecords.Claimed(rowId, call.getArgument(2),
                    IdempotencyStatus.IN_PROGRESS, null, null, null));
            return rowId;
        });

        doAnswer(call -> {
            long id = call.getArgument(0);
            rows.replaceAll((k, row) -> row.id() == id
                    ? new IdempotencyRecords.Claimed(row.id(), row.fingerprint(), IdempotencyStatus.COMPLETED,
                            call.getArgument(1), call.getArgument(2), call.getArgument(3))
                    : row);
            return null;
        }).when(records).complete(anyLong(), anyInt(), any(), any(), any());

        doAnswer(call -> {
            long id = call.getArgument(0);
            rows.values().removeIf(row -> row.id() == id);
            return null;
        }).when(records).release(anyLong());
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
    @DisplayName("losing the insert race is recovered by reading the winner's row again")
    void shouldResolveToTheWinnerWhenTheInsertRaceIsLost() {
        // The window between the read and the insert: another request claimed the key in between, so
        // the unique index rejects this insert. The loser must read the winner's row rather than
        // propagate the violation to the client as a 500.
        when(records.find(KEY, USER))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new IdempotencyRecords.Claimed(9L, FINGERPRINT,
                        IdempotencyStatus.COMPLETED, 201, "application/json", "{}")));
        when(records.insert(any(), any(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("ux_idempotency_keys_key_user"));

        IdempotencyStore.Claim.Replay replay = assertInstanceOf(IdempotencyStore.Claim.Replay.class,
                service.claim(KEY, USER, FINGERPRINT));

        assertEquals(201, replay.status());
        // Two separate reads: the second must run on a session the violation has not poisoned.
        // Collapsing them into one transaction is the bug IdempotencyIT caught.
        verify(records, times(2)).find(KEY, USER);
    }

    @Test
    @DisplayName("losing the race to a row that has vanished is reported as in flight, not a crash")
    void shouldFallBackToInFlightIfTheWinnerDisappears() {
        when(records.find(KEY, USER)).thenReturn(Optional.empty());
        when(records.insert(any(), any(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("ux_idempotency_keys_key_user"));

        assertInstanceOf(IdempotencyStore.Claim.InFlight.class, service.claim(KEY, USER, FINGERPRINT));
    }

    @Test
    @DisplayName("the purge cut-off is now minus the configured TTL")
    void shouldPurgeUsingTheTtl() {
        service.purge();

        verify(records).purgeCreatedBefore(FIXED_NOW.minus(Duration.ofHours(24)));
    }

    private static String rowKey(String key, UUID user) {
        return key + "|" + user;
    }

    private static long proceedId(IdempotencyStore.Claim claim) {
        return assertInstanceOf(IdempotencyStore.Claim.Proceed.class, claim).id();
    }
}
