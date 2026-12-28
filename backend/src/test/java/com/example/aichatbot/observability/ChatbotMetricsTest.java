package com.example.aichatbot.observability;

import com.example.aichatbot.observability.ChatbotMetrics.AiOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the business metric facade: every meter is registered up front
 * (so dashboards see the series before the first event) and each recording
 * method increments exactly the expected meter/tag.
 */
class ChatbotMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ChatbotMetrics metrics = new ChatbotMetrics(registry);

    @Test
    void registersAllMetersAtStartup() {
        for (String name : new String[]{
                "chatbot.messages.sent",
                "chatbot.tokens.prompt",
                "chatbot.tokens.completion",
                "chatbot.messages.replayed",
                "chatbot.idempotency.conflicts",
                "chatbot.send.rate_limited",
                "chatbot.cache.hits",
                "chatbot.cache.misses",
                "chatbot.cache.errors",
                "chatbot.rate_limiter.fail_open"}) {
            assertThat(registry.find(name).counter()).as(name).isNotNull();
        }
        assertThat(registry.find("chatbot.ai.latency").timer()).isNotNull();
        for (AiOutcome outcome : AiOutcome.values()) {
            assertThat(registry.find("chatbot.ai.calls").tag("outcome", outcome.tag()).counter())
                    .as("outcome " + outcome.tag()).isNotNull();
        }
    }

    @Test
    void recordExchangeCountsExchangeAndTokens() {
        metrics.recordExchange(7, 11);
        metrics.recordExchange(3, 5);

        assertThat(registry.get("chatbot.messages.sent").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("chatbot.tokens.prompt").counter().count()).isEqualTo(10.0);
        assertThat(registry.get("chatbot.tokens.completion").counter().count()).isEqualTo(16.0);
    }

    @Test
    void recordExchangeToleratesMissingTokenCounts() {
        metrics.recordExchange(null, null);
        metrics.recordExchange(0, null);

        assertThat(registry.get("chatbot.messages.sent").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("chatbot.tokens.prompt").counter().count()).isZero();
        assertThat(registry.get("chatbot.tokens.completion").counter().count()).isZero();
    }

    @Test
    void recordAiCallCountsEachOutcomeSeparately() {
        metrics.recordAiCall(AiOutcome.SUCCESS);
        metrics.recordAiCall(AiOutcome.SUCCESS);
        metrics.recordAiCall(AiOutcome.ERROR);
        metrics.recordAiCall(AiOutcome.CIRCUIT_OPEN);
        metrics.recordAiCall(AiOutcome.BULKHEAD_FULL);
        metrics.recordAiCall(AiOutcome.RATE_LIMITED);

        assertThat(aiCalls("success")).isEqualTo(2.0);
        assertThat(aiCalls("error")).isEqualTo(1.0);
        assertThat(aiCalls("circuit_open")).isEqualTo(1.0);
        assertThat(aiCalls("bulkhead_full")).isEqualTo(1.0);
        assertThat(aiCalls("rate_limited")).isEqualTo(1.0);
    }

    @Test
    void recordAiLatencyStoresTimerSamples() {
        metrics.recordAiLatency(Duration.ofMillis(250));
        metrics.recordAiLatency(Duration.ofMillis(750));

        assertThat(registry.get("chatbot.ai.latency").timer().count()).isEqualTo(2L);
        assertThat(registry.get("chatbot.ai.latency").timer().totalTime(java.util.concurrent.TimeUnit.MILLISECONDS))
                .isEqualTo(1000.0);
        assertThat(registry.get("chatbot.ai.latency").timer().max(java.util.concurrent.TimeUnit.MILLISECONDS))
                .isEqualTo(750.0);
    }

    @Test
    void recordsIdempotencyCacheAndRateLimitEvents() {
        metrics.recordReplay();
        metrics.recordIdempotencyConflict();
        metrics.recordSendRateLimited();
        metrics.recordCacheHit();
        metrics.recordCacheMiss();
        metrics.recordCacheError();
        metrics.recordCacheError();
        metrics.recordRateLimiterFailOpen();

        assertThat(registry.get("chatbot.messages.replayed").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.idempotency.conflicts").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.send.rate_limited").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.cache.hits").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.cache.misses").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.cache.errors").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("chatbot.rate_limiter.fail_open").counter().count()).isEqualTo(1.0);
    }

    private double aiCalls(String outcome) {
        return registry.get("chatbot.ai.calls").tag("outcome", outcome).counter().count();
    }
}
