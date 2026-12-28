package com.example.aichatbot.analytics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Default publisher (used while SQS is disabled): serializes the event to JSON
 * and writes it to the application log on the analytics thread pool, where a
 * log shipper can pick it up.
 */
@Component
@ConditionalOnProperty(prefix = "app.analytics", name = "sqs-enabled", havingValue = "false", matchIfMissing = true)
public class LogUsageEventPublisher implements UsageEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(LogUsageEventPublisher.class);

    private final ObjectMapper objectMapper;

    public LogUsageEventPublisher(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    @Async("analyticsExecutor")
    public void publish(UsageEvent event) {
        try {
            log.info("usage event {}", objectMapper.writeValueAsString(event));
        } catch (JsonProcessingException ex) {
            log.warn("Could not serialize usage event {}: {}", event.eventId(), ex.getMessage());
        }
    }
}
