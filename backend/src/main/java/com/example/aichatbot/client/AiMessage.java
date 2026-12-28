package com.example.aichatbot.client;

/**
 * One message in the conversation history sent to the AI provider.
 *
 * @param role    provider role: {@code user}, {@code assistant} or {@code system}
 * @param content message text
 */
public record AiMessage(String role, String content) {
}
