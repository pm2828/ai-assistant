package com.example.aichatbot.client;

import java.util.List;

/**
 * Strategy interface for AI providers. Services depend on this abstraction so a
 * different provider (or a fake in tests) can be plugged in without touching
 * business logic.
 */
public interface AiClient {

    /**
     * Sends the conversation to the provider and returns the assistant reply.
     *
     * @param conversation chronological messages, the last one being the user's new message
     * @throws com.example.aichatbot.exception.AiProviderException when the provider is
     *         not configured, fails, or returns an unusable response
     */
    AiCompletion createReply(List<AiMessage> conversation);
}
