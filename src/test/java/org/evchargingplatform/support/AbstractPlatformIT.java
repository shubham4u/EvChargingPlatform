package org.evchargingplatform.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Base for the {@code *IT} tests: the real application against real PostgreSQL, Kafka and Redis
 * (remaining-work section 1, item 3).
 * <p>
 * These exist to cover what the unit and {@code @DataJpaTest} suites structurally cannot:
 * <ul>
 *   <li>the <b>PostgreSQL-only</b> migrations — {@code V14} on Postgres uses a {@code btree_gist}
 *   exclusion constraint, and the H2 variant has no equivalent, so the reservation overlap rule has
 *   never actually been executed by a test;</li>
 *   <li>the <b>round trip through Kafka</b> — outbox relay to broker to consumer to read model. The
 *   unit tests stub the sender, so the serialisation, the topic names and the listener dispatch are
 *   only ever exercised by hand;</li>
 *   <li><b>concurrency across real connections</b>, where two requests race for one row rather than
 *   taking turns inside a single test transaction.</li>
 * </ul>
 *
 * <h2>What is deliberately not real here</h2>
 * Token validation. The app is an OAuth2 resource server, and running Keycloak as a fourth container
 * would add a slow dependency to test something Keycloak already guarantees. Requests are
 * authenticated with {@link TestJwt}'s post-processors and a stub {@link JwtDecoder} replaces the
 * Nimbus one, so nothing reaches the network. {@code scripts/demo-flow.ps1} covers real tokens
 * end to end, including a forged signature.
 *
 * <h2>Containers</h2>
 * Started once for the whole run and shared by every {@code *IT} (the singleton-container pattern)
 * rather than per class, which would restart three containers for each test class.
 * {@code @Testcontainers(disabledWithoutDocker = true)} skips these classes when no Docker daemon is
 * reachable, so {@code mvn verify} still passes on a machine without Docker and CI runs them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
public abstract class AbstractPlatformIT {

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @DynamicPropertySource
    static void platformProperties(DynamicPropertyRegistry registry) {
        PlatformContainers.register(registry);
    }

    /**
     * Replaces the Nimbus decoder so no JWKS endpoint is contacted. MockMvc's {@code jwt()}
     * post-processors never call it; this only has to exist for the resource server to start.
     */
    @TestConfiguration
    static class StubTokenValidation {
        @Bean
        JwtDecoder jwtDecoder() {
            return token -> {
                throw new UnsupportedOperationException(
                        "Integration tests authenticate with TestJwt, not by decoding a real token");
            };
        }
    }

    // --- a small JSON-over-MockMvc client, so the tests read like the demo script ---

    protected JsonNode postJson(String path, JwtRequestPostProcessor as, String body) throws Exception {
        return send(post(path).contentType(MediaType.APPLICATION_JSON).content(body), as);
    }

    protected JsonNode postJson(String path, JwtRequestPostProcessor as, String body, String idempotencyKey)
            throws Exception {
        return send(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Idempotency-Key", idempotencyKey), as);
    }

    protected JsonNode putJson(String path, JwtRequestPostProcessor as, String body) throws Exception {
        return send(put(path).contentType(MediaType.APPLICATION_JSON).content(body), as);
    }

    protected JsonNode patchJson(String path, JwtRequestPostProcessor as, String body) throws Exception {
        return send(patch(path).contentType(MediaType.APPLICATION_JSON).content(body), as);
    }

    protected JsonNode getJson(String path, JwtRequestPostProcessor as) throws Exception {
        return send(get(path), as);
    }

    /** Unauthenticated GET, for the public station endpoints. */
    protected JsonNode getJson(String path) throws Exception {
        MvcResult result = mockMvc.perform(get(path)).andReturn();
        return read(result);
    }

    private JsonNode send(MockHttpServletRequestBuilder request, JwtRequestPostProcessor as) throws Exception {
        MvcResult result = mockMvc.perform(request.with(as)).andReturn();
        return read(result);
    }

    private JsonNode read(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (status >= 400) {
            throw new AssertionError("%s %s returned %d: %s".formatted(
                    result.getRequest().getMethod(), result.getRequest().getRequestURI(), status, body));
        }
        return body.isEmpty() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    }

    /** The status of a request expected to fail, without throwing. */
    protected int statusOf(MockHttpServletRequestBuilder request, JwtRequestPostProcessor as) throws Exception {
        return mockMvc.perform(request.with(as)).andReturn().getResponse().getStatus();
    }
}
