package com.example.aichatbot.dto;

import java.time.LocalDateTime;

/**
 * Chat summary used in listings and create responses (no messages attached).
 */
public record ChatResponse(
        Long id,
        String title,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
