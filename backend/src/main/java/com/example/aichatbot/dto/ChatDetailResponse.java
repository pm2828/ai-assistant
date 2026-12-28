package com.example.aichatbot.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Full chat view returned by {@code GET /api/chats/{chatId}}: chat metadata plus
 * its messages in chronological order.
 */
public record ChatDetailResponse(
        Long id,
        String title,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        List<MessageResponse> messages
) {
}
