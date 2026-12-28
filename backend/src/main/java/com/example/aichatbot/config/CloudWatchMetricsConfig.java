package com.example.aichatbot.config;

import io.micrometer.cloudwatch2.CloudWatchConfig;
import io.micrometer.cloudwatch2.CloudWatchMeterRegistry;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchAsyncClient;

import java.time.Duration;

/**
 * Optional CloudWatch publishing for the Micrometer metrics (Phase 13).
 *
 * <p>Spring Boot does not auto-configure the CloudWatch registry, so this class
 * wires Micrometer's {@link CloudWatchMeterRegistry} with the AWS SDK v2
 * {@link CloudWatchAsyncClient}. It is created only when
 * {@code app.monitoring.cloudwatch.enabled=true} (set by the ECS task
 * definition; off by default locally and in tests).
 *
 * <p>Only meters whose name starts with {@code chatbot.} are exported. That
 * keeps the bill to a handful of custom metrics; JVM, Tomcat and JDBC meters
 * remain available on {@code /actuator/prometheus} and AWS native metrics
 * (ALB, ECS, RDS, ElastiCache, SQS) cover the infrastructure layer.
 *
 * <p>Micrometer's {@code CloudWatchNamingConvention} keeps metric names as-is
 * and turns tags into dimensions. A counter {@code chatbot.x} is published as
 * {@code chatbot.x.count}; a timer {@code chatbot.y} as {@code chatbot.y.sum},
 * {@code .count}, {@code .avg} and {@code .max} (milliseconds).
 */
@Configuration
@ConditionalOnProperty(prefix = "app.monitoring.cloudwatch", name = "enabled", havingValue = "true")
public class CloudWatchMetricsConfig {

    /** Only application meters with this prefix are shipped to CloudWatch. */
    static final String CLOUDWATCH_METRIC_PREFIX = "chatbot.";

    @Bean(destroyMethod = "close")
    public CloudWatchAsyncClient cloudWatchAsyncClient(MonitoringProperties properties) {
        return CloudWatchAsyncClient.builder()
                .region(Region.of(properties.region()))
                .build();
    }

    @Bean(destroyMethod = "close")
    public CloudWatchMeterRegistry cloudWatchMeterRegistry(MonitoringProperties properties,
                                                           CloudWatchAsyncClient cloudWatchAsyncClient) {
        CloudWatchConfig config = new CloudWatchConfig() {
            @Override
            public String get(String key) {
                return null;
            }

            @Override
            public String namespace() {
                return properties.namespace();
            }

            @Override
            public Duration step() {
                return properties.step();
            }
        };
        CloudWatchMeterRegistry registry = new CloudWatchMeterRegistry(config, Clock.SYSTEM, cloudWatchAsyncClient);
        registry.config().meterFilter(MeterFilter.denyUnless(
                id -> id.getName().startsWith(CLOUDWATCH_METRIC_PREFIX)));
        return registry;
    }
}
