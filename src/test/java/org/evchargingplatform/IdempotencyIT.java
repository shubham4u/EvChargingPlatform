package org.evchargingplatform;

import com.fasterxml.jackson.databind.JsonNode;
import org.evchargingplatform.shared.idempotency.IdempotencyStore;
import org.evchargingplatform.support.AbstractPlatformIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.evchargingplatform.support.TestJwt.driver;
import static org.evchargingplatform.support.TestJwt.operator;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Closes the two gaps Sprint 13 could not reach without real infrastructure:
 * <ol>
 *   <li><b>Two threads, one key.</b> The unit tests prove the service handles <em>losing</em> an insert
 *   race once the database reports it; they cannot prove the database actually decides that race,
 *   because they fake the constraint. This runs two real threads through two real connections against
 *   the real unique index.</li>
 *   <li><b>The HTTP replay path end to end</b>, with a real charging session behind it, rather than a
 *   mocked filter chain.</li>
 * </ol>
 */
class IdempotencyIT extends AbstractPlatformIT {

    @Autowired
    private IdempotencyStore idempotency;

    @Test
    @DisplayName("two threads claiming one key: exactly one proceeds, the other is told it is in flight")
    void shouldLetExactlyOneThreadClaimAKey() throws Exception {
        UUID user = UUID.randomUUID();
        String key = "race-" + UUID.randomUUID();
        String fingerprint = "the-same-request-from-both-threads";
        CyclicBarrier bothReady = new CyclicBarrier(2);

        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Callable<IdempotencyStore.Claim> attempt = () -> {
                bothReady.await();
                return idempotency.claim(key, user, fingerprint);
            };
            Future<IdempotencyStore.Claim> first = threads.submit(attempt);
            Future<IdempotencyStore.Claim> second = threads.submit(attempt);

            List<IdempotencyStore.Claim> outcomes = List.of(first.get(), second.get());

            long proceeded = outcomes.stream()
                    .filter(IdempotencyStore.Claim.Proceed.class::isInstance).count();
            long refused = outcomes.stream()
                    .filter(IdempotencyStore.Claim.InFlight.class::isInstance).count();
            assertEquals(1, proceeded, "exactly one thread may own the key: " + outcomes);
            assertEquals(1, refused, "the other must be refused, not given a second claim: " + outcomes);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    @DisplayName("a retried start with the same key creates one session and replays the first response")
    void shouldReplayARetriedStart() throws Exception {
        Fixture fixture = setUpDriverAndStation();
        String key = "start-" + UUID.randomUUID();
        String body = """
                {"stationId":"%s","connectorId":"%s","vehicleId":"%s"}"""
                .formatted(fixture.stationId(), fixture.connectorId(), fixture.vehicleId());

        JsonNode firstResponse = postJson("/charging/sessions", fixture.driver(), body, key);
        JsonNode replayed = postJson("/charging/sessions", fixture.driver(), body, key);

        assertEquals(firstResponse.get("id").asText(), replayed.get("id").asText(),
                "the retry must return the first session, not start a second");
        assertEquals("ACTIVE", replayed.get("status").asText());

        JsonNode sessions = getJson("/charging/sessions", fixture.driver());
        assertEquals(1, sessions.size(), "the driver should have exactly one session");
    }

    @Test
    @DisplayName("without a key, a second start is refused by the connector rule rather than replayed")
    void shouldNotReplayWithoutAKey() throws Exception {
        Fixture fixture = setUpDriverAndStation();
        String body = """
                {"stationId":"%s","connectorId":"%s","vehicleId":"%s"}"""
                .formatted(fixture.stationId(), fixture.connectorId(), fixture.vehicleId());

        postJson("/charging/sessions", fixture.driver(), body);

        int second = statusOf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/charging/sessions")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content(body), fixture.driver());

        assertEquals(409, second, "the same car cannot start twice; this is the pre-existing guard, not a replay");
    }

    @Test
    @DisplayName("the same key with a different body is refused with 422")
    void shouldRefuseAKeyReusedWithADifferentBody() throws Exception {
        Fixture fixture = setUpDriverAndStation();
        String key = "mismatch-" + UUID.randomUUID();

        postJson("/charging/sessions", fixture.driver(), """
                {"stationId":"%s","connectorId":"%s","vehicleId":"%s"}"""
                .formatted(fixture.stationId(), fixture.connectorId(), fixture.vehicleId()), key);

        int status = statusOf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/charging/sessions")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("""
                        {"stationId":"%s","connectorId":"%s","vehicleId":"%s","reservationId":null}"""
                        .formatted(fixture.stationId(), fixture.connectorId(), UUID.randomUUID()))
                .header("Idempotency-Key", key), fixture.driver());

        assertEquals(422, status);
    }

    // --- fixture ---

    private record Fixture(JwtRequestPostProcessor driver, String stationId, String connectorId, String vehicleId) {
    }

    private Fixture setUpDriverAndStation() throws Exception {
        JwtRequestPostProcessor olivia = operator(UUID.randomUUID());
        UUID driverId = UUID.randomUUID();
        JwtRequestPostProcessor alice = driver(driverId);
        String suffix = Integer.toString(100_000 + (int) (Math.random() * 900_000));

        JsonNode station = postJson("/stations", olivia, """
                {"externalReference":"ST-%s","name":"Station %s","countryCode":"GB",
                 "latitude":51.5308,"longitude":-0.1238}""".formatted(suffix, suffix));
        JsonNode connector = postJson("/stations/" + station.get("id").asText() + "/connectors", olivia, """
                {"connectorType":"CCS2","maxPowerKw":150}""");
        putJson("/stations/" + station.get("id").asText() + "/tariff", olivia, """
                {"currency":"GBP","pricePerKwh":0.45,"pricePerMinute":0.05,"sessionFee":0.50}""");

        postJson("/users/me", alice, "{}");
        putJson("/payments/methods/me", alice, """
                {"token":"tok_visa"}""");
        JsonNode car = postJson("/vehicles", alice, """
                {"vin":"5YJ3E1EA7KF%s","make":"Tesla","model":"Model 3"}""".formatted(suffix));

        assertNotNull(Instant.now());
        return new Fixture(alice, station.get("id").asText(), connector.get("id").asText(),
                car.get("id").asText());
    }
}
