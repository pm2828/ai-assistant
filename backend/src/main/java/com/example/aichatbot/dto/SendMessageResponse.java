package com.example.aichatbot.dto;

/**
 * Result of {@code POST /api/chats/{chatId}/messages}: the persisted user message
 * and the AI assistant reply (with token usage) created for it.
 */
public record SendMessageResponse(
        Long chatId,
        MessageResponse userMessage,
        MessageResponse assistantMessage
) {
}
