package org.evchargingplatform.shared.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * What a client actually sees. Mocks {@link IdempotencyStore} rather than the service: a port is an
 * interface, so this does not depend on Byte Buddy being able to instrument a concrete class, which
 * it cannot do on every JDK the build runs on.
 * <p>
 * What a client actually sees. The important case is the last one: the command must run exactly once
 * even though the request arrives twice, because the second arrival is a retry of a lost response.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IdempotencyFilterTest {

    private static final UUID USER = UUID.randomUUID();
    private static final String KEY = "a-client-generated-key";
    private static final String BODY = "{\"stationId\":\"s1\",\"connectorId\":\"c1\"}";

    @Mock
    private IdempotencyStore idempotency;

    private IdempotencyFilter filter;

    @BeforeEach
    void setUp() {
        filter = new IdempotencyFilter(idempotency,
                new IdempotencyProperties(true, Duration.ofHours(24), 3_600_000L, 255), new ObjectMapper());
        authenticateAs(USER);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("a request without the header is passed straight through")
    void shouldIgnoreRequestsWithoutTheHeader() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(null, BODY), new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        verifyNoInteractions(idempotency);
    }

    @Test
    @DisplayName("a GET carrying the header is passed straight through")
    void shouldIgnoreSafeMethods() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/charging/sessions");
        request.addHeader(IdempotencyFilter.HEADER, KEY);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        verifyNoInteractions(idempotency);
    }

    @Test
    @DisplayName("an unauthenticated request is passed through without claiming a key")
    void shouldIgnoreUnauthenticatedRequests() throws Exception {
        SecurityContextHolder.clearContext();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        verifyNoInteractions(idempotency);
    }

    @Test
    @DisplayName("an over-long key is a 400, not a truncated row")
    void shouldRejectAnOverLongKey() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(post("k".repeat(256), BODY), response, new MockFilterChain());

        assertEquals(HttpStatus.BAD_REQUEST.value(), response.getStatus());
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON_VALUE, response.getContentType());
        verifyNoInteractions(idempotency);
    }

    @Test
    @DisplayName("the first request runs the command and stores its response")
    void shouldRunAndStoreTheFirstRequest() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(post(KEY, BODY), response, respondWith(HttpStatus.CREATED, "{\"id\":\"abc\"}"));

        assertEquals(HttpStatus.CREATED.value(), response.getStatus());
        assertEquals("{\"id\":\"abc\"}", response.getContentAsString());
        verify(idempotency).complete(7L, 201, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"abc\"}");
        verify(idempotency, never()).release(anyLong());
    }

    @Test
    @DisplayName("a retry of a finished request replays the stored response and does not run the command")
    void shouldReplayWithoutRunningTheCommand() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(
                new IdempotencyStore.Claim.Replay(201, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"abc\"}"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        CountingChain chain = new CountingChain(HttpStatus.CREATED, "should not be reached");

        filter.doFilter(post(KEY, BODY), response, chain);

        assertEquals(0, chain.calls, "the command must not run again on a replay");
        assertEquals(HttpStatus.CREATED.value(), response.getStatus());
        assertEquals("{\"id\":\"abc\"}", response.getContentAsString());
        assertEquals("true", response.getHeader(IdempotencyFilter.REPLAYED_HEADER));
    }

    @Test
    @DisplayName("a retry while the first request is still running is a 409")
    void shouldRefuseAnInFlightRetry() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.InFlight());
        MockHttpServletResponse response = new MockHttpServletResponse();
        CountingChain chain = new CountingChain(HttpStatus.CREATED, "should not be reached");

        filter.doFilter(post(KEY, BODY), response, chain);

        assertEquals(0, chain.calls);
        assertEquals(HttpStatus.CONFLICT.value(), response.getStatus());
        assertTrue(response.getContentAsString().contains("still being processed"));
    }

    @Test
    @DisplayName("the same key with a different body is a 422")
    void shouldRefuseAKeyReusedWithADifferentBody() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Mismatch());
        MockHttpServletResponse response = new MockHttpServletResponse();
        CountingChain chain = new CountingChain(HttpStatus.CREATED, "should not be reached");

        filter.doFilter(post(KEY, BODY), response, chain);

        assertEquals(0, chain.calls);
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY.value(), response.getStatus());
    }

    @Test
    @DisplayName("a 4xx is stored, so a retry is told the same thing rather than trying the card again")
    void shouldStoreClientErrors() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(),
                respondWith(HttpStatus.PAYMENT_REQUIRED, "{\"title\":\"Payment declined\"}"));

        verify(idempotency).complete(7L, 402, MediaType.APPLICATION_JSON_VALUE, "{\"title\":\"Payment declined\"}");
        verify(idempotency, never()).release(anyLong());
    }

    @Test
    @DisplayName("a 5xx releases the key, so an honest retry can work")
    void shouldReleaseTheKeyOnServerError() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(),
                respondWith(HttpStatus.INTERNAL_SERVER_ERROR, "{}"));

        verify(idempotency).release(7L);
        verify(idempotency, never()).complete(anyLong(), anyInt(), any(), any());
    }

    @Test
    @DisplayName("an exception escaping the command releases the key and still propagates")
    void shouldReleaseTheKeyOnException() {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));
        FilterChain throwing = (request, response) -> {
            throw new IOException("the database went away");
        };

        assertThrows(IOException.class,
                () -> filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), throwing));
        verify(idempotency).release(7L);
    }

    @Test
    @DisplayName("the command can still read the body, which the filter has already consumed")
    void shouldLetTheCommandReadTheBody() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));
        StringBuilder seen = new StringBuilder();
        FilterChain reader = (request, response) -> seen.append(
                StreamUtils.copyToString(request.getInputStream(), StandardCharsets.UTF_8));

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), reader);

        assertEquals(BODY, seen.toString());
    }

    @Test
    @DisplayName("the fingerprint covers the body, so the same key with a different body is a different request")
    void shouldFingerprintTheBody() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), respondWith(HttpStatus.CREATED, "{}"));
        filter.doFilter(post(KEY, "{\"stationId\":\"somewhere-else\"}"), new MockHttpServletResponse(),
                respondWith(HttpStatus.CREATED, "{}"));

        org.mockito.ArgumentCaptor<String> fingerprints = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(idempotency, times(2)).claim(eq(KEY), eq(USER), fingerprints.capture());
        assertNotEquals(fingerprints.getAllValues().get(0), fingerprints.getAllValues().get(1));
    }

    @Test
    @DisplayName("the same key, path and body always fingerprint the same")
    void shouldFingerprintStably() throws Exception {
        when(idempotency.claim(eq(KEY), eq(USER), anyString())).thenReturn(new IdempotencyStore.Claim.Proceed(7L));

        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), respondWith(HttpStatus.CREATED, "{}"));
        filter.doFilter(post(KEY, BODY), new MockHttpServletResponse(), respondWith(HttpStatus.CREATED, "{}"));

        org.mockito.ArgumentCaptor<String> fingerprints = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(idempotency, times(2)).claim(eq(KEY), eq(USER), fingerprints.capture());
        assertEquals(fingerprints.getAllValues().get(0), fingerprints.getAllValues().get(1));
    }

    // --- helpers ---

    private static MockHttpServletRequest post(String key, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/charging/sessions");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        if (key != null) {
            request.addHeader(IdempotencyFilter.HEADER, key);
        }
        return request;
    }

    private static FilterChain respondWith(HttpStatus status, String body) {
        return new CountingChain(status, body);
    }

    private static final class CountingChain implements FilterChain {
        private final HttpStatus status;
        private final String body;
        private int calls;

        private CountingChain(HttpStatus status, String body) {
            this.status = status;
            this.body = body;
        }

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response)
                throws IOException {
            calls++;
            HttpServletResponse http = (HttpServletResponse) response;
            http.setStatus(status.value());
            http.setContentType(MediaType.APPLICATION_JSON_VALUE);
            http.getWriter().write(body);
            http.getWriter().flush();
        }
    }

    private static void authenticateAs(UUID userId) {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "none").subject(userId.toString()).build();
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(jwt, null, "ROLE_USER"));
    }
}
