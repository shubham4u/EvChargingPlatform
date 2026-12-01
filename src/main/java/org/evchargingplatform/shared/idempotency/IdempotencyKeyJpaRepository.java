package org.evchargingplatform.shared.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface IdempotencyKeyJpaRepository extends JpaRepository<IdempotencyKeyEntity, Long> {

    Optional<IdempotencyKeyEntity> findByIdempotencyKeyAndUserId(String idempotencyKey, UUID userId);

    @Modifying
    @Query("DELETE FROM IdempotencyKeyEntity k WHERE k.createdAt < :before")
    int deleteCreatedBefore(@Param("before") Instant before);
}
