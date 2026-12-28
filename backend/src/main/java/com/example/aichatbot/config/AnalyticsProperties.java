package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Optional async usage analytics, bound from {@code app.analytics.*}.
 *
 * <p>By default ({@code sqsEnabled=false}) usage events are written to the
 * application log. Setting {@code USAGE_ANALYTICS_SQS_ENABLED=true} and a queue
 * URL switches to publishing JSON events to an SQS queue (usually with a DLQ
 * configured on the queue for messages that cannot be processed).
 *
 * @param sqsEnabled   publish usage events to SQS instead of the log
 * @param sqsQueueUrl  target SQS queue URL (required when {@code sqsEnabled} is true)
 * @param awsRegion    AWS region of the queue (default {@code us-east-1})
 */
@ConfigurationProperties(prefix = "app.analytics")
public record AnalyticsProperties(
        Boolean sqsEnabled,
        String sqsQueueUrl,
        String awsRegion
) {

    public AnalyticsProperties {
        if (sqsEnabled == null) {
            sqsEnabled = false;
        }
        if (sqsQueueUrl == null) {
            sqsQueueUrl = "";
        }
        sqsQueueUrl = sqsQueueUrl.trim();
        if (awsRegion == null || awsRegion.isBlank()) {
            awsRegion = "us-east-1";
        }
        awsRegion = awsRegion.trim();
    }
}
