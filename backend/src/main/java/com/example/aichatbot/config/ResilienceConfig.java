package com.example.aichatbot.config;

import com.example.aichatbot.exception.RetryableAiProviderException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Programmatic Resilience4j instances for outbound OpenAI calls.
 *
 * <p>Built as plain beans instead of annotations so the composition order is
 * explicit (see {@code ResilientAiClient}):
 * {@code Retry -> CircuitBreaker -> RateLimiter -> Bulkhead -> OpenAIClient}.
 *
 * <ul>
 *   <li><b>Bulkhead</b>: caps concurrent provider calls so a burst cannot pile up threads.</li>
 *   <li><b>RateLimiter</b>: caps calls per refresh period to protect the provider quota.</li>
 *   <li><b>CircuitBreaker</b>: opens when transient failures exceed the threshold and
 *       then fails fast (503) instead of calling a provider that is known to be down.</li>
 *   <li><b>Retry</b>: retries transient failures with exponential backoff or the
 *       provider's {@code Retry-After} hint (capped at 5 seconds).</li>
 * </ul>
 */
@Configuration
public class ResilienceConfig {

    private static final Logger log = LoggerFactory.getLogger(ResilienceConfig.class);

    private static final long BASE_BACKOFF_MS = 300L;
    private static final long MAX_BACKOFF_MS = 2_000L;

    @Bean
    public CircuitBreaker openAiCircuitBreaker(ResilienceProperties properties) {
        ResilienceProperties.CircuitBreakerProps cb = properties.circuitBreaker();
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(cb.slidingWindowSize())
                .minimumNumberOfCalls(cb.minimumNumberOfCalls())
                .failureRateThreshold(cb.failureRateThreshold())
                .waitDurationInOpenState(cb.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(cb.permittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // Only transient provider errors are failures; a rejected request (e.g. 401)
                // says nothing about provider availability.
                .recordExceptions(RetryableAiProviderException.class)
                // Throttling by our own guards must not influence the provider's health.
                .ignoreExceptions(RequestNotPermitted.class, BulkheadFullException.class, CallNotPermittedException.class)
                .build();
        CircuitBreaker circuitBreaker = CircuitBreaker.of("openai", config);
        circuitBreaker.getEventPublisher().onStateTransition(event -> log.warn(
                "OpenAI circuit breaker transition: {} -> {}",
                event.getStateTransition().getFromState(),
                event.getStateTransition().getToState()));
        return circuitBreaker;
    }

    @Bean
    public Retry openAiRetry(OpenAIConfig openAIConfig) {
        int maxAttempts = openAIConfig.maxRetries() + 1;
        RetryConfig config = RetryConfig.custom()
                .maxAttempts(maxAttempts)
                .retryExceptions(RetryableAiProviderException.class)
                // attempt = number of failed attempts so far (1 after the first failure).
                .intervalBiFunction((attempt, either) -> {
                    Throwable error = either.isLeft() ? either.getLeft() : null;
                    if (error instanceof RetryableAiProviderException retryable && retryable.getRetryAfterMillis() >= 0) {
                        return retryable.getRetryAfterMillis();
                    }
                    return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << Math.min(Math.max(attempt - 1, 0), 10));
                })
                .build();
        Retry retry = Retry.of("openai", config);
        retry.getEventPublisher().onRetry(event -> {
            Throwable cause = event.getLastThrowable();
            log.warn("OpenAI call failed ({}), retrying in {} ms (attempt {}/{})",
                    cause != null ? cause.getMessage() : "unknown",
                    event.getWaitInterval().toMillis(),
                    event.getNumberOfRetryAttempts() + 1,
                    maxAttempts);
        });
        return retry;
    }

    @Bean
    public RateLimiter openAiRateLimiter(ResilienceProperties properties) {
        ResilienceProperties.RateLimiterProps rl = properties.rateLimiter();
        RateLimiterConfig config = RateLimiterConfig.custom()
                .limitForPeriod(rl.limitForPeriod())
                .limitRefreshPeriod(rl.limitRefreshPeriod())
                // Do not queue waiting callers: fail fast with 429 instead of buffering requests.
                .timeoutDuration(Duration.ZERO)
                .build();
        return RateLimiter.of("openai", config);
    }

    @Bean
    public Bulkhead openAiBulkhead(ResilienceProperties properties) {
        ResilienceProperties.BulkheadProps bh = properties.bulkhead();
        BulkheadConfig config = BulkheadConfig.custom()
                .maxConcurrentCalls(bh.maxConcurrentCalls())
                .maxWaitDuration(bh.maxWaitDuration())
                .build();
        return Bulkhead.of("openai", config);
    }
}
