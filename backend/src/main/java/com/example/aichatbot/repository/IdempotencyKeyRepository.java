package com.example.aichatbot.repository;

import com.example.aichatbot.entity.IdempotencyKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Database access for {@link IdempotencyKey} rows.
 *
 * <p>Keys are scoped per user, so two users may coincidentally send the same
 * {@code Idempotency-Key} value without interfering with each other.
 */
public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, Long> {

    Optional<IdempotencyKey> findByUser_IdAndIdempotencyKey(Long userId, String idempotencyKey);

    /** Deletes rows created before {@code cutoff}; returns the number of removed rows. */
    @Modifying
    @Query("delete from IdempotencyKey k where k.createdAt < :cutoff")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}
