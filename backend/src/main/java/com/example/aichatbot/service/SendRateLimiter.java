package com.example.aichatbot.service;

import com.example.aichatbot.config.RateLimitProperties;
import com.example.aichatbot.exception.RateLimitExceededException;
import com.example.aichatbot.observability.ChatbotMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Per-user fixed-window rate limit for sending messages, backed by Redis so the
 * limit holds across all backend instances (an in-memory counter would allow N
 * times the limit with N instances).
 *
 * <p>Each user gets a counter key per calendar minute:
 * {@code ratelimit:send:{userId}:{epochMinute}}. The INCR and the first EXPIRE
 * run in one Lua script, so the key always expires even if the process dies
 * between the two commands.
 *
 * <p>Fail-open on purpose: if Redis is unreachable the request is allowed (with
 * a warning) rather than blocking every user from chatting. The AI provider's
 * own quota limits still apply.
 */
@Component
public class SendRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(SendRateLimiter.class);

    private static final DefaultRedisScript<Long> INCR_WITH_EXPIRE = new DefaultRedisScript<>(
            "local current = redis.call('INCR', KEYS[1]) "
                    + "if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
                    + "return current",
            Long.class);

    /** TTL slightly longer than the 60-second window to cover clock skew at the boundary. */
    private static final String KEY_TTL_SECONDS = "70";

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;
    private final ChatbotMetrics metrics;

    public SendRateLimiter(StringRedisTemplate redis, RateLimitProperties properties, ChatbotMetrics metrics) {
        this.redis = redis;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * Counts one send for the user and throws {@link RateLimitExceededException}
     * when the per-minute limit is exceeded.
     */
    public void checkSendAllowed(Long userId) {
        int limit = properties.sendPerMinute();
        if (limit <= 0) {
            return;
        }
        long nowEpochSeconds = Instant.now().getEpochSecond();
        String key = "ratelimit:send:" + userId + ":" + (nowEpochSeconds / 60);
        long count;
        try {
            Long result = redis.execute(INCR_WITH_EXPIRE, List.of(key), KEY_TTL_SECONDS);
            count = result == null ? 0L : result;
        } catch (Exception ex) {
            metrics.recordRateLimiterFailOpen();
            log.warn("Redis send rate limiter unavailable, allowing request for user {}: {}", userId, ex.getMessage());
            return;
        }
        if (count > limit) {
            long secondsLeft = 60 - (nowEpochSeconds % 60);
            log.warn("Send rate limit exceeded for user {} ({}/{} per minute)", userId, count, limit);
            throw new RateLimitExceededException(
                    "Too many messages sent. Please wait " + secondsLeft + " seconds and try again.",
                    secondsLeft);
        }
    }
}
