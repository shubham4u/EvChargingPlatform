package org.evchargingplatform;

import org.evchargingplatform.reservation.domain.Reservation;
import org.evchargingplatform.reservation.domain.exception.ConnectorAlreadyReservedException;
import org.evchargingplatform.reservation.domain.repository.ReservationRepository;
import org.evchargingplatform.support.AbstractPlatformIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The PostgreSQL-only half of the Sprint 11 double-booking guard.
 * <p>
 * {@code DoubleBookingGuardTest} covers the session rules on H2, because H2 can express them with
 * generated columns and unique indexes. The reservation rule cannot be expressed on H2 at all: it is a
 * {@code btree_gist} exclusion constraint over a {@code tstzrange}, and the H2 variant of {@code V14}
 * simply omits it. So until now <b>nothing executed it</b> — the Sprint 11 notes record it being
 * checked by hand against a running stack, which is not a regression test.
 * <p>
 * These go through {@link ReservationRepository} rather than the API on purpose. The application's own
 * {@code existsOverlapping} check would reject the second reservation first, and then the constraint —
 * the thing that actually decides a lost race — would never be reached.
 */
class PostgresConstraintIT extends AbstractPlatformIT {

    private static final Clock CLOCK = Clock.systemUTC();

    @Autowired
    private ReservationRepository reservations;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("the migrations that only exist for PostgreSQL actually applied")
    void shouldHaveAppliedThePostgresOnlyMigration() {
        Long exclusion = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ex_reservations_charger_window'", Long.class);
        Long sessionIndexes = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname IN "
                        + "('ux_charging_sessions_open_connector', 'ux_charging_sessions_open_vehicle')", Long.class);

        assertEquals(1L, exclusion, "V14's exclusion constraint should exist on Postgres");
        assertEquals(2L, sessionIndexes, "V14's partial unique indexes should exist on Postgres");
    }

    @Test
    @DisplayName("the database refuses a second open reservation overlapping the first on one connector")
    void shouldRefuseOverlappingReservations() {
        UUID charger = UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofMinutes(5));

        reservations.save(reservation(charger, start));

        // Overlaps the first window ([start, start+10m)) by five minutes. The application check is
        // bypassed here, so this is the exclusion constraint's decision alone.
        assertThrows(ConnectorAlreadyReservedException.class,
                () -> reservations.save(reservation(charger, start.plus(Duration.ofMinutes(5)))));
    }

    @Test
    @DisplayName("a reservation after the first window has closed is allowed")
    void shouldAllowBackToBackReservations() {
        UUID charger = UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofMinutes(5));

        reservations.save(reservation(charger, start));

        // The window is half-open, '[)', so a reservation starting exactly when the first ends fits.
        assertDoesNotThrow(() -> reservations.save(reservation(charger, start.plus(Duration.ofMinutes(10)))));
    }

    @Test
    @DisplayName("a cancelled reservation stops blocking the connector")
    void shouldFreeTheConnectorOnceCancelled() {
        UUID charger = UUID.randomUUID();
        Instant start = Instant.now().plus(Duration.ofMinutes(5));
        Reservation first = reservations.save(reservation(charger, start));

        reservations.save(first.cancel(CLOCK));

        // The constraint only covers CREATED and ACTIVE, so the window is free again.
        assertDoesNotThrow(() -> reservations.save(reservation(charger, start)));
    }

    @Test
    @DisplayName("two different connectors may hold reservations over the same window")
    void shouldAllowTheSameWindowOnAnotherConnector() {
        Instant start = Instant.now().plus(Duration.ofMinutes(5));

        reservations.save(reservation(UUID.randomUUID(), start));

        assertDoesNotThrow(() -> reservations.save(reservation(UUID.randomUUID(), start)));
    }

    private static Reservation reservation(UUID charger, Instant start) {
        return Reservation.create(UUID.randomUUID(), charger, UUID.randomUUID(), UUID.randomUUID(), start, CLOCK);
    }
}
