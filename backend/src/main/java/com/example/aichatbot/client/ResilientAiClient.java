package com.example.aichatbot.client;

import com.example.aichatbot.exception.AiProviderException;
import com.example.aichatbot.observability.ChatbotMetrics;
import com.example.aichatbot.observability.ChatbotMetrics.AiOutcome;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.retry.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * Primary {@link AiClient} that wraps {@link OpenAIClient} with Resilience4j
 * guards in a fixed order:
 *
 * <pre>
 * Retry( CircuitBreaker( RateLimiter( Bulkhead( OpenAIClient ) ) ) )
 * </pre>
 *
 * <ul>
 *   <li>Retry is outermost, so every attempt passes through the other guards
 *       (each failed attempt counts for the circuit breaker and consumes a
 *       rate-limiter permit).</li>
 *   <li>The circuit breaker sits outside the rate limiter and bulkhead: when it
 *       is open, calls fail fast (503) without touching any guard or the network.</li>
 *   <li>Guard rejections are translated into {@link AiProviderException}s with
 *       client-friendly messages and the right HTTP status.</li>
 * </ul>
 */
@Component
@Primary
public class ResilientAiClient implements AiClient {

    private static final Logger log = LoggerFactory.getLogger(ResilientAiClient.class);

    private final OpenAIClient openAIClient;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;
    private final RateLimiter rateLimiter;
    private final Bulkhead bulkhead;
    private final ChatbotMetrics metrics;

    public ResilientAiClient(OpenAIClient openAIClient,
                             CircuitBreaker openAiCircuitBreaker,
                             Retry openAiRetry,
                             RateLimiter openAiRateLimiter,
                             Bulkhead openAiBulkhead,
                             ChatbotMetrics metrics) {
        this.openAIClient = openAIClient;
        this.circuitBreaker = openAiCircuitBreaker;
        this.retry = openAiRetry;
        this.rateLimiter = openAiRateLimiter;
        this.bulkhead = openAiBulkhead;
        this.metrics = metrics;
    }

    @Override
    public AiCompletion createReply(List<AiMessage> conversation) {
        Supplier<AiCompletion> call = () -> openAIClient.createReply(conversation);
        call = Bulkhead.decorateSupplier(bulkhead, call);
        call = RateLimiter.decorateSupplier(rateLimiter, call);
        call = CircuitBreaker.decorateSupplier(circuitBreaker, call);
        call = Retry.decorateSupplier(retry, call);
        long startedAt = System.nanoTime();
        try {
            AiCompletion completion = call.get();
            metrics.recordAiLatency(Duration.ofNanos(System.nanoTime() - startedAt));
            metrics.recordAiCall(AiOutcome.SUCCESS);
            return completion;
        } catch (BulkheadFullException ex) {
            metrics.recordAiCall(AiOutcome.BULKHEAD_FULL);
            log.warn("OpenAI bulkhead full (max {} concurrent calls) - rejecting request",
                    bulkhead.getBulkheadConfig().getMaxConcurrentCalls());
            throw new AiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                    "AI provider is busy. Please try again shortly.");
        } catch (RequestNotPermitted ex) {
            metrics.recordAiCall(AiOutcome.RATE_LIMITED);
            log.warn("OpenAI rate limiter rejected a call");
            throw new AiProviderException(HttpStatus.TOO_MANY_REQUESTS,
                    "Too many AI requests. Please slow down and try again.");
        } catch (CallNotPermittedException ex) {
            metrics.recordAiCall(AiOutcome.CIRCUIT_OPEN);
            log.warn("OpenAI circuit breaker is open - failing fast without calling the provider");
            throw new AiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                    "AI provider is temporarily unavailable (circuit open). Please try again shortly.");
        } catch (RuntimeException ex) {
            // Retryable/non-retryable provider failures and anything unexpected.
            metrics.recordAiCall(AiOutcome.ERROR);
            throw ex;
        }
    }
}
