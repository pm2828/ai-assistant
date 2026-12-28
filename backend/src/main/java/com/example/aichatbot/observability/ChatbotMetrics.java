package com.example.aichatbot.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

/**
 * Business metrics for the chatbot, recorded through Micrometer (Phase 13).
 *
 * <p>Every meter name starts with {@code chatbot.} so the CloudWatch registry
 * (see {@code CloudWatchMetricsConfig}) can export only these application
 * meters and stay within a handful of custom metrics. The same meters are
 * exposed in Prometheus format on {@code /actuator/prometheus} and as JSON on
 * {@code /actuator/metrics}.
 *
 * <p>Naming in the two backends:
 * <ul>
 *   <li>Prometheus: {@code chatbot_messages_sent_total},
 *       {@code chatbot_ai_calls_total{outcome="success"}},
 *       {@code chatbot_ai_latency_seconds_max}.</li>
 *   <li>CloudWatch: {@code chatbot.messages.sent.count},
 *       {@code chatbot.ai.calls.count} (dimension {@code outcome}),
 *       {@code chatbot.ai.latency.avg} / {@code .max} / {@code .sum} /
 *       {@code .count} in milliseconds.</li>
 * </ul>
 *
 * <p>All methods are cheap in-memory increments; callers never need to guard
 * them against failures.
 */
@Component
public class ChatbotMetrics {

    /** Outcome of one guarded AI call, used as the {@code outcome} tag. */
    public enum AiOutcome {
        SUCCESS("success"),
        ERROR("error"),
        CIRCUIT_OPEN("circuit_open"),
        BULKHEAD_FULL("bulkhead_full"),
        RATE_LIMITED("rate_limited");

        private final String tag;

        AiOutcome(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    private final Counter messagesSent;
    private final Counter promptTokens;
    private final Counter completionTokens;
    private final Counter messagesReplayed;
    private final Counter idempotencyConflicts;
    private final Counter sendRateLimited;
    private final Counter cacheHits;
    private final Counter cacheMisses;
    private final Counter cacheErrors;
    private final Counter rateLimiterFailOpen;
    private final Timer aiLatency;
    private final Map<AiOutcome, Counter> aiCalls;

    public ChatbotMetrics(MeterRegistry registry) {
        this.messagesSent = Counter.builder("chatbot.messages.sent")
                .description("Chat exchanges completed successfully (user + assistant persisted)")
                .register(registry);
        this.promptTokens = Counter.builder("chatbot.tokens.prompt")
                .description("Prompt tokens reported by the AI provider")
                .register(registry);
        this.completionTokens = Counter.builder("chatbot.tokens.completion")
                .description("Completion tokens reported by the AI provider")
                .register(registry);
        this.messagesReplayed = Counter.builder("chatbot.messages.replayed")
                .description("Send requests answered from a stored Idempotency-Key response")
                .register(registry);
        this.idempotencyConflicts = Counter.builder("chatbot.idempotency.conflicts")
                .description("Send requests rejected with 409 because the Idempotency-Key matched a different request")
                .register(registry);
        this.sendRateLimited = Counter.builder("chatbot.send.rate_limited")
                .description("Send requests rejected by the per-user Redis rate limit (429)")
                .register(registry);
        this.cacheHits = Counter.builder("chatbot.cache.hits")
                .description("Chat-list cache hits in Redis")
                .register(registry);
        this.cacheMisses = Counter.builder("chatbot.cache.misses")
                .description("Chat-list cache misses in Redis")
                .register(registry);
        this.cacheErrors = Counter.builder("chatbot.cache.errors")
                .description("Redis chat-list cache operations that failed (requests fell back to MySQL)")
                .register(registry);
        this.rateLimiterFailOpen = Counter.builder("chatbot.rate_limiter.fail_open")
                .description("Send rate-limit checks allowed through because Redis was unavailable")
                .register(registry);
        this.aiLatency = Timer.builder("chatbot.ai.latency")
                .description("End-to-end latency of successful AI provider calls including retries")
                .register(registry);
        this.aiCalls = new EnumMap<>(AiOutcome.class);
        for (AiOutcome outcome : AiOutcome.values()) {
            aiCalls.put(outcome, Counter.builder("chatbot.ai.calls")
                    .description("Guarded AI provider calls by outcome")
                    .tag("outcome", outcome.tag())
                    .register(registry));
        }
    }

    /**
     * One completed chat turn (both messages committed) with its token usage.
     * Providers may omit token counts (both arguments {@code null}), in which
     * case only the exchange counter moves.
     */
    public void recordExchange(Integer promptTokensCount, Integer completionTokensCount) {
        messagesSent.increment();
        if (promptTokensCount != null && promptTokensCount > 0) {
            promptTokens.increment(promptTokensCount);
        }
        if (completionTokensCount != null && completionTokensCount > 0) {
            completionTokens.increment(completionTokensCount);
        }
    }

    /** A send request answered from a stored idempotent response (no AI call). */
    public void recordReplay() {
        messagesReplayed.increment();
    }

    /** A send request rejected with 409 because the key was reused for another payload. */
    public void recordIdempotencyConflict() {
        idempotencyConflicts.increment();
    }

    /** A send request rejected with 429 by the per-user send rate limit. */
    public void recordSendRateLimited() {
        sendRateLimited.increment();
    }

    public void recordCacheHit() {
        cacheHits.increment();
    }

    public void recordCacheMiss() {
        cacheMisses.increment();
    }

    public void recordCacheError() {
        cacheErrors.increment();
    }

    /** Redis was down during a send rate-limit check and the request was allowed through. */
    public void recordRateLimiterFailOpen() {
        rateLimiterFailOpen.increment();
    }

    /** Outcome of one call through {@code ResilientAiClient}. */
    public void recordAiCall(AiOutcome outcome) {
        aiCalls.get(outcome).increment();
    }

    /** Latency of one successful AI provider call. */
    public void recordAiLatency(Duration latency) {
        aiLatency.record(latency);
    }
}
