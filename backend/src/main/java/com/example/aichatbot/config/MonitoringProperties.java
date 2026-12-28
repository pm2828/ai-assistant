package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * CloudWatch metrics export settings, bound from {@code app.monitoring.cloudwatch.*}.
 *
 * <p>Disabled by default so local runs and tests never try to reach AWS. The AWS
 * task definition sets {@code CLOUDWATCH_METRICS_ENABLED=true} and a namespace;
 * credentials come from the ECS task role through the default AWS SDK provider
 * chain, so no access keys are configured anywhere.
 *
 * @param enabled   ship the {@code chatbot.*} meters to CloudWatch
 * @param namespace CloudWatch custom namespace (e.g. {@code AiChatbot/ai-chatbot-dev})
 * @param step      publishing interval; clamped to at least 1 minute so the
 *                  exporter never silently switches to costlier 1-second
 *                  high-resolution metrics
 * @param region    AWS region for the CloudWatch client
 */
@ConfigurationProperties(prefix = "app.monitoring.cloudwatch")
public record MonitoringProperties(
        boolean enabled,
        String namespace,
        Duration step,
        String region
) {

    private static final Duration MIN_STEP = Duration.ofMinutes(1);

    public MonitoringProperties {
        if (namespace == null || namespace.isBlank()) {
            namespace = "AiChatbot/local";
        }
        namespace = namespace.trim();
        if (step == null || step.compareTo(MIN_STEP) < 0) {
            step = MIN_STEP;
        }
        if (region == null || region.isBlank()) {
            region = "us-east-1";
        }
        region = region.trim();
    }
}
