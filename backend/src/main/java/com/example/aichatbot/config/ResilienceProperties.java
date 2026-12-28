package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Resilience4j settings for outbound OpenAI calls, bound from
 * {@code app.resilience.*} (see {@code application.yml}).
 */
@ConfigurationProperties(prefix = "app.resilience")
public record ResilienceProperties(
        CircuitBreakerProps circuitBreaker,
        RateLimiterProps rateLimiter,
        BulkheadProps bulkhead
) {

    public ResilienceProperties {
        if (circuitBreaker == null) {
            circuitBreaker = new CircuitBreakerProps(null, null, null, null, null);
        }
        if (rateLimiter == null) {
            rateLimiter = new RateLimiterProps(null, null);
        }
        if (bulkhead == null) {
            bulkhead = new BulkheadProps(null, null);
        }
    }

    /**
     * Count-based sliding window. Only transient provider errors
     * ({@code RetryableAiProviderException}) count as failures.
     */
    public record CircuitBreakerProps(
            Integer slidingWindowSize,
            Integer minimumNumberOfCalls,
            Float failureRateThreshold,
            Duration waitDurationInOpenState,
            Integer permittedNumberOfCallsInHalfOpenState
    ) {

        public CircuitBreakerProps {
            if (slidingWindowSize == null || slidingWindowSize < 1) {
                slidingWindowSize = 40;
            }
            if (minimumNumberOfCalls == null || minimumNumberOfCalls < 1) {
                minimumNumberOfCalls = 20;
            }
            if (minimumNumberOfCalls > slidingWindowSize) {
                minimumNumberOfCalls = slidingWindowSize;
            }
            if (failureRateThreshold == null || failureRateThreshold <= 0 || failureRateThreshold > 100) {
                failureRateThreshold = 50f;
            }
            if (waitDurationInOpenState == null || waitDurationInOpenState.toMillis() < 1) {
                waitDurationInOpenState = Duration.ofSeconds(15);
            }
            if (permittedNumberOfCallsInHalfOpenState == null || permittedNumberOfCallsInHalfOpenState < 1) {
                permittedNumberOfCallsInHalfOpenState = 3;
            }
        }
    }

    /** Protects the provider's rate quota: at most N calls per refresh period. */
    public record RateLimiterProps(
            Integer limitForPeriod,
            Duration limitRefreshPeriod
    ) {

        public RateLimiterProps {
            if (limitForPeriod == null || limitForPeriod < 1) {
                limitForPeriod = 10;
            }
            if (limitRefreshPeriod == null || limitRefreshPeriod.toMillis() < 1) {
                limitRefreshPeriod = Duration.ofSeconds(1);
            }
        }
    }

    /** Caps how many outbound AI calls may run at the same time. */
    public record BulkheadProps(
            Integer maxConcurrentCalls,
            Duration maxWaitDuration
    ) {

        public BulkheadProps {
            if (maxConcurrentCalls == null || maxConcurrentCalls < 1) {
                maxConcurrentCalls = 5;
            }
            if (maxWaitDuration == null || maxWaitDuration.isNegative()) {
                maxWaitDuration = Duration.ZERO;
            }
        }
    }
}
