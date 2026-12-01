package org.evchargingplatform;

import com.fasterxml.jackson.databind.JsonNode;
import org.evchargingplatform.shared.outbox.OutboxEventJpaRepository;
import org.evchargingplatform.support.AbstractPlatformIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.evchargingplatform.support.TestJwt.driver;
import static org.evchargingplatform.support.TestJwt.operator;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The driver's journey against real PostgreSQL, Kafka and Redis: sign up, add a car and a card, find a
 * charger, reserve it, charge, stop, pay.
 * <p>
 * The unit suites already cover each step's rules. What is only reachable here is everything that
 * happens <em>after</em> the request returns: the outbox relay publishing to a real broker, the
 * listeners deserialising those records, and the read models, audit and inbox that result. All of that
 * is stubbed out everywhere else.
 */
class PlatformJourneyIT extends AbstractPlatformIT {

    @Autowired
    private OutboxEventJpaRepository outbox;

    @Test
    @DisplayName("a driver reserves, charges, stops and is billed, and the event-driven side catches up")
    void shouldRunTheJourney() throws Exception {
        UUID oliviaId = UUID.randomUUID();
        UUID aliceId = UUID.randomUUID();
        JwtRequestPostProcessor olivia = operator(oliviaId);
        JwtRequestPostProcessor alice = driver(aliceId);
        String suffix = Long.toString(System.nanoTime()).substring(9);

        // --- the operator sets up a station ---
        postJson("/users/me", olivia, "{}");
        JsonNode station = postJson("/stations", olivia, """
                {"externalReference":"ST-%s","name":"Kings Cross Hub %s","countryCode":"GB",
                 "latitude":51.5308,"longitude":-0.1238}""".formatted(suffix, suffix));
        String stationId = station.get("id").asText();

        JsonNode connector = postJson("/stations/" + stationId + "/connectors", olivia,
                """
                {"connectorType":"CCS2","maxPowerKw":150}""");
        String connectorId = connector.get("id").asText();

        JsonNode tariff = putJson("/stations/" + stationId + "/tariff", olivia, """
                {"currency":"GBP","pricePerKwh":0.45,"pricePerMinute":0.05,"sessionFee":0.50}""");
        assertEquals("GBP", tariff.get("currency").asText());

        // --- the driver signs up ---
        postJson("/users/me", alice, """
                {"phoneNumber":"+44 7700 900123"}""");
        putJson("/payments/methods/me", alice, """
                {"token":"tok_visa"}""");
        JsonNode car = postJson("/vehicles", alice, """
                {"vin":"5YJ3E1EA7KF%s","make":"Tesla","model":"Model 3"}"""
                .formatted(suffix.substring(0, 6)));
        String vehicleId = car.get("id").asText();

        // --- the station is publicly findable ---
        JsonNode found = getJson("/stations/search?lat=51.5308&lng=-0.1238&radiusKm=2"
                + "&connectorType=CCS2&minPowerKw=100&limit=100");
        assertTrue(containsId(found, stationId), "the new station should be within 2 km of itself");

        // --- reserve, charge, stop ---
        JsonNode reservation = postJson("/reservations", alice, """
                {"stationId":"%s","chargerId":"%s","vehicleId":"%s","startTime":"%s"}"""
                .formatted(stationId, connectorId, vehicleId, Instant.now().plusSeconds(60)));
        String reservationId = reservation.get("id").asText();
        assertEquals("CREATED", reservation.get("status").asText());

        // The start checks the Station Service's reservation projection, which is fed from Kafka, so
        // this is the first point in the journey that depends on the round trip actually working.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertTrue(outbox.countByPublishedAtIsNull() == 0, "the relay should have drained the outbox"));

        JsonNode session = postJson("/charging/sessions", alice, """
                {"stationId":"%s","connectorId":"%s","vehicleId":"%s","reservationId":"%s"}"""
                .formatted(stationId, connectorId, vehicleId, reservationId));
        String sessionId = session.get("id").asText();
        assertEquals("ACTIVE", session.get("status").asText());

        assertEquals("ACTIVE", getJson("/reservations/" + reservationId, alice).get("status").asText());

        JsonNode stopped = patchJson("/charging/sessions/" + sessionId + "/stop", alice, """
                {"totalEnergyKwh":42.75}""");
        assertEquals("STOPPED", stopped.get("status").asText());
        assertTrue(stopped.get("totalCost").decimalValue().signum() > 0, "a stopped session should be priced");
        assertEquals("GBP", stopped.get("currency").asText());

        assertEquals("COMPLETED", getJson("/reservations/" + reservationId, alice).get("status").asText());

        // --- the event-driven side, once the relay and the listeners have caught up ---
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            assertEquals(0, outbox.countByPublishedAtIsNull(), "every event should have been published");

            JsonNode audit = getJson("/audit/events?limit=500", olivia);
            assertTrue(hasEventType(audit, "ChargingSessionStartedEvent"),
                    "the audit should hold the start, read back off the topic");
            assertTrue(hasEventType(audit, "ChargingSessionStoppedEvent"),
                    "the audit should hold the stop, read back off the topic");

            JsonNode inbox = getJson("/notifications", alice);
            assertTrue(inbox.size() > 0, "the driver should have been notified about her own session");
        });

        // The connector is free again only once the occupancy read model has seen the stop.
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            JsonNode available = getJson("/stations/search?lat=51.5308&lng=-0.1238&radiusKm=2"
                    + "&available=true&limit=100");
            assertTrue(containsId(available, stationId), "the station should show a free connector again");
        });

        // --- the operator's report adds up ---
        JsonNode report = getJson("/reports/stations/" + stationId, olivia);
        assertEquals(1, report.get("sessions").asInt());
        assertEquals(0, report.get("activeSessions").asInt());
        assertEquals(1, report.get("paidSessions").asInt());
        assertEquals(0, report.get("outstanding").decimalValue().signum());
    }

    private static boolean containsId(JsonNode array, String id) {
        for (JsonNode node : array) {
            if (id.equals(node.path("id").asText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasEventType(JsonNode array, String simpleName) {
        for (JsonNode node : array) {
            if (node.path("eventType").asText().endsWith(simpleName)) {
                return true;
            }
        }
        return false;
    }
}
