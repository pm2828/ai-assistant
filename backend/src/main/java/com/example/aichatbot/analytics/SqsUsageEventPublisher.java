package com.example.aichatbot.analytics;

import com.example.aichatbot.config.AnalyticsProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/**
 * SQS publisher used when {@code USAGE_ANALYTICS_SQS_ENABLED=true}. Each event
 * is sent as a JSON message to {@code USAGE_ANALYTICS_QUEUE_URL} on the analytics
 * thread pool. Failures are logged and swallowed (best effort); in a deployment
 * the queue's redrive policy moves messages that cannot be processed to a DLQ.
 *
 * <p>AWS credentials come from the standard SDK provider chain (environment,
 * profile, IAM role) - never from application config.
 */
@Component
@ConditionalOnProperty(prefix = "app.analytics", name = "sqs-enabled", havingValue = "true")
public class SqsUsageEventPublisher implements UsageEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(SqsUsageEventPublisher.class);

    private final AnalyticsProperties properties;
    private final ObjectMapper objectMapper;
    private final SqsClient sqsClient;

    public SqsUsageEventPublisher(AnalyticsProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.sqsClient = SqsClient.builder()
                .region(Region.of(properties.awsRegion()))
                .build();
        if (properties.sqsQueueUrl().isBlank()) {
            log.warn("USAGE_ANALYTICS_SQS_ENABLED=true but USAGE_ANALYTICS_QUEUE_URL is empty - usage events will be dropped");
        }
    }

    @Override
    @Async("analyticsExecutor")
    public void publish(UsageEvent event) {
        if (properties.sqsQueueUrl().isBlank()) {
            return;
        }
        try {
            sqsClient.sendMessage(SendMessageRequest.builder()
                    .queueUrl(properties.sqsQueueUrl())
                    .messageBody(objectMapper.writeValueAsString(event))
                    .build());
        } catch (Exception ex) {
            log.warn("Failed to publish usage event {} to SQS: {}", event.eventId(), ex.getMessage());
        }
    }

    @PreDestroy
    public void close() {
        sqsClient.close();
    }
}
