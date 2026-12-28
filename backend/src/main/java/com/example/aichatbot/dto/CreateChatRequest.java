package com.example.aichatbot.dto;

import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/chats}. The body is optional: when the title
 * is missing or blank the service falls back to a default title.
 *
 * @param title optional chat title (max 255 characters)
 */
public record CreateChatRequest(
        @Size(max = 255, message = "Title must be at most 255 characters")
        String title
) {
}
