package com.example.aichatbot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables {@code @Scheduled} jobs (see {@code IdempotencyCleanupJob}, which
 * purges expired idempotency records once a day).
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
