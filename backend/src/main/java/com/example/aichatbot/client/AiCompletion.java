package com.example.aichatbot.client;

/**
 * Provider-independent result of one AI completion.
 *
 * @param content          assistant reply text
 * @param promptTokens     input tokens billed for the request (may be {@code null})
 * @param completionTokens output tokens billed for the reply (may be {@code null})
 * @param totalTokens      total tokens reported by the provider (may be {@code null})
 */
public record AiCompletion(
        String content,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens
) {
}
