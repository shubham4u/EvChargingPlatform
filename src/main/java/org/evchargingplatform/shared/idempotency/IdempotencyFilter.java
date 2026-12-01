package org.evchargingplatform.shared.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StreamUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/**
 * Makes a retried command safe to repeat (remaining-work section 1, item 2).
 * <p>
 * A driver's app sends {@code POST /charging/sessions}, the response is lost to a dropped
 * connection, and the app retries. Without this, the retry authorizes a second hold on the card.
 * With it, the retry replays the first response.
 * <p>
 * <b>Opt-in by header.</b> The filter only acts when the request carries an {@code Idempotency-Key},
 * which is the convention payment APIs use. It avoids a hardcoded list of paths drifting out of date
 * as endpoints are added. Safe methods ignore the header.
 * <p>
 * <b>Where it sits.</b> After Spring Security's authorization filter, so the caller is known (keys
 * are scoped per user) and an unauthorized request is refused without ever claiming a key.
 * <p>
 * <b>Outcomes.</b>
 * <ul>
 *   <li>first request: claims the key, runs the command, stores the response;</li>
 *   <li>retry with the same key and body: replays the stored response, with
 *   {@code Idempotency-Replayed: true};</li>
 *   <li>retry while the first is still running: 409, because the outcome is not known yet and
 *   guessing either way could double-charge;</li>
 *   <li>same key, different body: 422. The client has a bug, and replaying would answer a question
 *   it did not ask;</li>
 *   <li>the command returned 5xx or threw: the key is released, so an honest retry can work.</li>
 * </ul>
 * Responses below 500 are stored, including 4xx: a declined card or a busy connector is a real,
 * repeatable answer, and replaying it beats letting a retry try the card again.
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    static final String HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotency-Replayed";

    private static final Logger log = LoggerFactory.getLogger(IdempotencyFilter.class);
    private static final Set<String> GUARDED_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final IdempotencyStore idempotency;
    private final IdempotencyProperties properties;
    private final ObjectMapper objectMapper;

    public IdempotencyFilter(IdempotencyStore idempotency, IdempotencyProperties properties,
                             ObjectMapper objectMapper) {
        this.idempotency = idempotency;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(HEADER);
        UUID userId = callerId();
        if (key == null || key.isBlank() || !GUARDED_METHODS.contains(request.getMethod()) || userId == null) {
            chain.doFilter(request, response);
            return;
        }
        if (key.length() > properties.maxKeyLength()) {
            writeProblem(request, response, HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key",
                    "An Idempotency-Key may be at most " + properties.maxKeyLength() + " characters");
            return;
        }

        byte[] body = StreamUtils.copyToByteArray(request.getInputStream());
        HttpServletRequest cached = new CachedBodyHttpServletRequest(request, body);
        String fingerprint = fingerprint(request.getMethod(), request.getRequestURI(), body);

        switch (idempotency.claim(key, userId, fingerprint)) {
            case IdempotencyStore.Claim.Replay replay -> {
                log.info("Replaying {} {} for an Idempotency-Key from user {}", request.getMethod(),
                        request.getRequestURI(), userId);
                replay(response, replay);
            }
            case IdempotencyStore.Claim.InFlight ignored -> writeProblem(request, response, HttpStatus.CONFLICT,
                    "Request in progress",
                    "A request with this Idempotency-Key is still being processed; retry once it has finished");
            case IdempotencyStore.Claim.Mismatch ignored -> writeProblem(request, response,
                    HttpStatus.UNPROCESSABLE_ENTITY, "Idempotency-Key reused",
                    "This Idempotency-Key was already used with different request parameters");
            case IdempotencyStore.Claim.Proceed proceed -> runAndRecord(cached, response, chain, proceed.id());
        }
    }

    private void runAndRecord(HttpServletRequest request, HttpServletResponse response, FilterChain chain, long claimId)
            throws ServletException, IOException {
        ContentCachingResponseWrapper captured = new ContentCachingResponseWrapper(response);
        boolean recorded = false;
        try {
            chain.doFilter(request, captured);
            int status = captured.getStatus();
            if (status < 500) {
                idempotency.complete(claimId, status, captured.getContentType(),
                        new String(captured.getContentAsByteArray(), StandardCharsets.UTF_8));
                recorded = true;
            }
        } finally {
            // A 5xx or an exception says nothing about whether repeating the command is safe, so the
            // key goes back rather than pinning the client to an answer nobody chose.
            if (!recorded) {
                idempotency.release(claimId);
            }
            captured.copyBodyToResponse();
        }
    }

    private void replay(HttpServletResponse response, IdempotencyStore.Claim.Replay replay) throws IOException {
        response.setStatus(replay.status());
        response.setHeader(REPLAYED_HEADER, "true");
        if (replay.contentType() != null) {
            response.setContentType(replay.contentType());
        }
        if (replay.body() != null && !replay.body().isEmpty()) {
            response.getOutputStream().write(replay.body().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Matches ApiExceptionHandler's shape; a filter is outside a controller advice's reach. */
    private void writeProblem(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                              String title, String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setType(URI.create("https://api.evchargingplatform.org/errors/" + status.value()));
        problem.setInstance(URI.create(request.getRequestURI()));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }

    private static UUID callerId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        try {
            return UUID.fromString(jwt.getSubject());
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }

    private static String fingerprint(String method, String path, byte[] body) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update(method.getBytes(StandardCharsets.UTF_8));
            sha256.update((byte) 0x20);
            sha256.update(path.getBytes(StandardCharsets.UTF_8));
            sha256.update((byte) 0x0a);
            sha256.update(body);
            return HexFormat.of().formatHex(sha256.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every JVM", impossible);
        }
    }
}
