package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Idempotency settings bound from {@code app.idempotency.*}.
 *
 * @param retention how long a stored {@code Idempotency-Key} response stays valid;
 *                  older rows are deleted by the scheduled cleanup job
 */
@ConfigurationProperties(prefix = "app.idempotency")
public record IdempotencyProperties(Duration retention) {

    public IdempotencyProperties {
        if (retention == null || retention.isZero() || retention.isNegative()) {
            retention = Duration.ofHours(24);
        }
    }
}
