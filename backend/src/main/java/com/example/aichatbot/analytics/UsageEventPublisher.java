package com.example.aichatbot.analytics;

/**
 * Sink for {@link UsageEvent}s. Implementations must return quickly and never
 * throw for delivery problems: analytics is best effort and must not break
 * the chat flow.
 */
public interface UsageEventPublisher {

    void publish(UsageEvent event);
}
