package com.example.aichatbot.dto;

import java.time.Instant;

/**
 * Simple public health payload for {@code GET /api/health}.
 */
public record HealthResponse(String status, String service, Instant timestamp) {
}
