package com.example.aichatbot.service;

import com.example.aichatbot.config.IdempotencyProperties;
import com.example.aichatbot.repository.IdempotencyKeyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Daily cleanup of expired idempotency records so the table does not grow
 * forever. Runs at {@code app.idempotency.cleanup-cron} (03:00 by default). The
 * delete is a single range DELETE on {@code idx_idempotency_created_at}.
 */
@Component
public class IdempotencyCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupJob.class);

    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final IdempotencyProperties idempotencyProperties;

    public IdempotencyCleanupJob(IdempotencyKeyRepository idempotencyKeyRepository,
                                 IdempotencyProperties idempotencyProperties) {
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.idempotencyProperties = idempotencyProperties;
    }

    @Scheduled(cron = "${app.idempotency.cleanup-cron:0 0 3 * * *}")
    @Transactional
    public void purgeExpiredKeys() {
        LocalDateTime cutoff = LocalDateTime.now().minus(idempotencyProperties.retention());
        int deleted = idempotencyKeyRepository.deleteOlderThan(cutoff);
        if (deleted > 0) {
            log.info("Purged {} idempotency keys created before {}", deleted, cutoff);
        }
    }
}
