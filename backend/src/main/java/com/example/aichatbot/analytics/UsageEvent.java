package com.example.aichatbot.analytics;

import java.time.Instant;

/**
 * One usage record emitted after an assistant reply is persisted. It carries
 * only identifiers and token counters (never message content) so it can be
 * aggregated for billing or dashboards without exposing conversations.
 *
 * @param eventId           unique id of this event (useful for deduplication)
 * @param eventType         always {@code message.usage} for now
 * @param userId            owner of the chat
 * @param chatId            chat that received the reply
 * @param assistantMessageId id of the persisted assistant message
 * @param model             provider model that produced the reply
 * @param promptTokens      input tokens reported by the provider
 * @param completionTokens  output tokens reported by the provider
 * @param totalTokens       total tokens reported by the provider
 * @param occurredAt        when the reply was produced
 */
public record UsageEvent(
        String eventId,
        String eventType,
        Long userId,
        Long chatId,
        Long assistantMessageId,
        String model,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens,
        Instant occurredAt
) {
}
