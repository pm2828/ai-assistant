package com.example.aichatbot.client;

import com.example.aichatbot.config.OpenAIConfig;
import com.example.aichatbot.config.ResilienceConfig;
import com.example.aichatbot.config.ResilienceProperties;
import com.example.aichatbot.exception.AiProviderException;
import com.example.aichatbot.exception.RetryableAiProviderException;
import com.example.aichatbot.observability.ChatbotMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the Resilience4j gateway. Uses the real programmatic guards from
 * {@link ResilienceConfig} around a mocked {@link OpenAIClient}, proving retry,
 * circuit-breaker, rate-limiter, bulkhead and error-translation behavior in isolation.
 */
@ExtendWith(MockitoExtension.class)
class ResilientAiClientTest {

    private static final List<AiMessage> CONVERSATION = List.of(new AiMessage("user", "Hi"));
    private static final AiCompletion REPLY = new AiCompletion("Hello!", 7, 11, 18);

    private final ResilienceConfig resilienceConfig = new ResilienceConfig();

    @Mock
    private OpenAIClient delegate;

    @Test
    void returnsReplyOnFirstAttempt() {
        when(delegate.createReply(anyList())).thenReturn(REPLY);
        Guarded guarded = guarded(0, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());

        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        verify(delegate, times(1)).createReply(anyList());
        assertThat(guarded.aiCalls("success")).isEqualTo(1.0);
        assertThat(guarded.registry().get("chatbot.ai.latency").timer().count()).isEqualTo(1L);
    }

    @Test
    void retriesTransientFailureThenSucceeds() {
        when(delegate.createReply(anyList()))
                .thenThrow(new RetryableAiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                        "AI provider is temporarily unavailable (HTTP 429)", -1))
                .thenReturn(REPLY);
        Guarded guarded = guarded(1, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());

        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        verify(delegate, times(2)).createReply(anyList());
    }

    @Test
    void retryHonoursProviderRetryAfterHint() {
        when(delegate.createReply(anyList()))
                .thenThrow(new RetryableAiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                        "AI provider is temporarily unavailable (HTTP 429)", 5))
                .thenReturn(REPLY);
        Guarded guarded = guarded(1, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());

        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        verify(delegate, times(2)).createReply(anyList());
    }

    @Test
    void exhaustedRetriesRethrowLastRetryableException() {
        when(delegate.createReply(anyList()))
                .thenThrow(new RetryableAiProviderException(HttpStatus.BAD_GATEWAY,
                        "AI provider is temporarily unavailable (HTTP 500)", -1));
        Guarded guarded = guarded(1, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());

        assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                .isInstanceOfSatisfying(RetryableAiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider is temporarily unavailable (HTTP 500)");
                });
        verify(delegate, times(2)).createReply(anyList());
        // One client-level call: exactly one outcome is recorded, regardless of internal retries.
        assertThat(guarded.aiCalls("error")).isEqualTo(1.0);
        assertThat(guarded.aiCalls("success")).isZero();
    }

    @Test
    void nonRetryableProviderErrorIsNotRetried() {
        when(delegate.createReply(anyList()))
                .thenThrow(new AiProviderException(HttpStatus.BAD_GATEWAY,
                        "AI provider rejected the request (HTTP 401)"));
        Guarded guarded = guarded(2, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());

        assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex).isNotInstanceOf(RetryableAiProviderException.class);
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ex.getMessage()).isEqualTo("AI provider rejected the request (HTTP 401)");
                });
        verify(delegate, times(1)).createReply(anyList());
        assertThat(guarded.aiCalls("error")).isEqualTo(1.0);
        assertThat(guarded.registry().get("chatbot.ai.latency").timer().count()).isZero();
    }

    @Test
    void circuitBreakerOpensFailsFastAndClosesAfterSuccessfulProbe() throws Exception {
        ResilienceProperties.CircuitBreakerProps cb = new ResilienceProperties.CircuitBreakerProps(
                10, 3, 50f, Duration.ofMillis(100), 1);
        Guarded guarded = guarded(0, cb, relaxedRateLimiter(), relaxedBulkhead());
        when(delegate.createReply(anyList())).thenThrow(new RetryableAiProviderException(
                HttpStatus.BAD_GATEWAY, "AI provider is temporarily unavailable (HTTP 500)", -1));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                    .isInstanceOf(RetryableAiProviderException.class);
        }
        assertThat(guarded.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        verify(delegate, times(3)).createReply(anyList());
        assertThat(guarded.aiCalls("error")).isEqualTo(3.0);

        assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(ex.getMessage()).isEqualTo(
                            "AI provider is temporarily unavailable (circuit open). Please try again shortly.");
                });
        verify(delegate, times(3)).createReply(anyList());
        assertThat(guarded.aiCalls("circuit_open")).isEqualTo(1.0);

        Thread.sleep(400);
        doReturn(REPLY).when(delegate).createReply(anyList());
        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        assertThat(guarded.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        verify(delegate, times(4)).createReply(anyList());

        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        verify(delegate, times(5)).createReply(anyList());
        assertThat(guarded.aiCalls("success")).isEqualTo(2.0);
        assertThat(guarded.aiCalls("error")).isEqualTo(3.0);
        assertThat(guarded.aiCalls("circuit_open")).isEqualTo(1.0);
    }

    @Test
    void rateLimiterRejectsCallsAboveConfiguredLimit() {
        Guarded guarded = guarded(0, relaxedCircuitBreaker(),
                new ResilienceProperties.RateLimiterProps(1, Duration.ofMinutes(1)), relaxedBulkhead());
        when(delegate.createReply(anyList())).thenReturn(REPLY);

        assertThat(guarded.client().createReply(CONVERSATION)).isEqualTo(REPLY);
        assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(ex.getMessage()).isEqualTo("Too many AI requests. Please slow down and try again.");
                });
        verify(delegate, times(1)).createReply(anyList());
        assertThat(guarded.aiCalls("success")).isEqualTo(1.0);
        assertThat(guarded.aiCalls("rate_limited")).isEqualTo(1.0);
    }

    @Test
    void bulkheadRejectsConcurrentCallWhenAllSlotsAreBusy() throws Exception {
        Guarded guarded = guarded(0, relaxedCircuitBreaker(), relaxedRateLimiter(),
                new ResilienceProperties.BulkheadProps(1, Duration.ZERO));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(delegate.createReply(anyList())).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return REPLY;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<AiCompletion> first = executor.submit(() -> guarded.client().createReply(CONVERSATION));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> guarded.client().createReply(CONVERSATION))
                    .isInstanceOfSatisfying(AiProviderException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getMessage()).isEqualTo("AI provider is busy. Please try again shortly.");
                    });
            verify(delegate, times(1)).createReply(anyList());

            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(REPLY);
            assertThat(guarded.aiCalls("bulkhead_full")).isEqualTo(1.0);
            assertThat(guarded.aiCalls("success")).isEqualTo(1.0);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    // ---- helpers ----

    private Guarded guarded(int maxRetries,
                            ResilienceProperties.CircuitBreakerProps circuitBreakerProps,
                            ResilienceProperties.RateLimiterProps rateLimiterProps,
                            ResilienceProperties.BulkheadProps bulkheadProps) {
        OpenAIConfig openAIConfig = new OpenAIConfig("test-key", "gpt-4o-mini", "http://localhost:9/v1",
                Duration.ofSeconds(1), Duration.ofSeconds(1), maxRetries, "You are a helpful assistant.", 20);
        ResilienceProperties properties = new ResilienceProperties(
                circuitBreakerProps, rateLimiterProps, bulkheadProps);
        CircuitBreaker circuitBreaker = resilienceConfig.openAiCircuitBreaker(properties);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ChatbotMetrics metrics = new ChatbotMetrics(registry);
        ResilientAiClient client = new ResilientAiClient(delegate,
                circuitBreaker,
                resilienceConfig.openAiRetry(openAIConfig),
                resilienceConfig.openAiRateLimiter(properties),
                resilienceConfig.openAiBulkhead(properties),
                metrics);
        return new Guarded(client, circuitBreaker, registry);
    }

    private static ResilienceProperties.CircuitBreakerProps relaxedCircuitBreaker() {
        return new ResilienceProperties.CircuitBreakerProps(100, 100, 50f, Duration.ofSeconds(15), 3);
    }

    private static ResilienceProperties.RateLimiterProps relaxedRateLimiter() {
        return new ResilienceProperties.RateLimiterProps(1000, Duration.ofMinutes(1));
    }

    private static ResilienceProperties.BulkheadProps relaxedBulkhead() {
        return new ResilienceProperties.BulkheadProps(50, Duration.ZERO);
    }

    private record Guarded(ResilientAiClient client, CircuitBreaker circuitBreaker, SimpleMeterRegistry registry) {

        double aiCalls(String outcome) {
            return registry.get("chatbot.ai.calls").tag("outcome", outcome).counter().count();
        }
    }
}
