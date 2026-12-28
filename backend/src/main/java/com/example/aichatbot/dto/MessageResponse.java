package com.example.aichatbot.dto;

import com.example.aichatbot.entity.MessageRole;

import java.time.LocalDateTime;

/**
 * Public view of a single message. Token counters are present only for assistant
 * messages that have been answered by the AI provider (from Phase 5).
 */
public record MessageResponse(
        Long id,
        MessageRole role,
        String content,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens,
        LocalDateTime createdAt
) {
}
