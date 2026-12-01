package org.evchargingplatform.shared.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One claimed {@code Idempotency-Key}, scoped to the caller who claimed it.
 * <p>
 * The row is both the lock and the cache: inserting it is how a request claims the key (the unique
 * index on {@code (idempotency_key, user_id)} decides a race), and once the request finishes its
 * response is stored here so a retry replays it instead of running the command again.
 */
@Entity
@Table(name = "idempotency_keys")
public class IdempotencyKeyEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;

    @Column(name = "idempotency_key", nullable = false)
    String idempotencyKey;

    @Column(name = "user_id", nullable = false)
    UUID userId;

    @Column(name = "request_fingerprint", nullable = false, length = 64)
    String requestFingerprint;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    IdempotencyStatus status;

    @Column(name = "response_status")
    Integer responseStatus;

    @Column(name = "response_content_type", length = 100)
    String responseContentType;

    @Column(name = "response_body", length = 8000)
    String responseBody;

    @Column(name = "created_at", nullable = false)
    Instant createdAt;

    @Column(name = "completed_at")
    Instant completedAt;

    protected IdempotencyKeyEntity() {
    }

    IdempotencyKeyEntity(String idempotencyKey, UUID userId, String requestFingerprint, Instant createdAt) {
        this.idempotencyKey = idempotencyKey;
        this.userId = userId;
        this.requestFingerprint = requestFingerprint;
        this.status = IdempotencyStatus.IN_PROGRESS;
        this.createdAt = createdAt;
    }

    void completed(int status, String contentType, String body, Instant at) {
        this.status = IdempotencyStatus.COMPLETED;
        this.responseStatus = status;
        this.responseContentType = contentType;
        this.responseBody = body == null ? null : body.substring(0, Math.min(body.length(), 8000));
        this.completedAt = at;
    }

    public Long id() { return id; }
    public String idempotencyKey() { return idempotencyKey; }
    public UUID userId() { return userId; }
    public String requestFingerprint() { return requestFingerprint; }
    public IdempotencyStatus status() { return status; }
    public Integer responseStatus() { return responseStatus; }
    public String responseContentType() { return responseContentType; }
    public String responseBody() { return responseBody; }
    public Instant createdAt() { return createdAt; }
    public Instant completedAt() { return completedAt; }
}
