package com.example.aichatbot.service;

import com.example.aichatbot.config.RateLimitProperties;
import com.example.aichatbot.exception.RateLimitExceededException;
import com.example.aichatbot.observability.ChatbotMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Unit tests for the per-user send rate limiter. The Redis template is mocked so
 * the Lua counter result is controlled directly; tests cover the disabled mode,
 * key format, limit enforcement with Retry-After seconds and fail-open behavior.
 */
@ExtendWith(MockitoExtension.class)
class SendRateLimiterTest {

    @Mock
    private StringRedisTemplate redis;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ChatbotMetrics metrics = new ChatbotMetrics(registry);

    @Test
    void disabledLimitDoesNotTouchRedis() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(0), metrics);

        assertThatCode(() -> limiter.checkSendAllowed(5L)).doesNotThrowAnyException();

        verifyNoInteractions(redis);
    }

    @Test
    void negativeLimitIsAlsoDisabled() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(-1), metrics);

        assertThatCode(() -> limiter.checkSendAllowed(5L)).doesNotThrowAnyException();

        verifyNoInteractions(redis);
    }

    @Test
    void allowsRequestsAtOrBelowTheLimit() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(3), metrics);
        doReturn(1L, 2L, 3L).when(redis).execute(any(RedisScript.class), anyList(), any());

        assertThatCode(() -> {
            limiter.checkSendAllowed(5L);
            limiter.checkSendAllowed(5L);
            limiter.checkSendAllowed(5L);
        }).doesNotThrowAnyException();

        verify(redis, times(3)).execute(any(RedisScript.class), anyList(), any());
    }

    @Test
    void usesPerUserPerMinuteKeyWithTtl() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(30), metrics);
        doReturn(1L).when(redis).execute(any(RedisScript.class), anyList(), any());

        limiter.checkSendAllowed(5L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(scriptCaptor.capture(), keysCaptor.capture(), eq("70"));
        assertThat(scriptCaptor.getValue()).isNotNull();
        assertThat(keysCaptor.getValue()).hasSize(1);
        assertThat(keysCaptor.getValue().get(0)).matches("ratelimit:send:5:\\d+");
    }

    @Test
    void rejectsRequestWhenCountExceedsLimit() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(2), metrics);
        doReturn(3L).when(redis).execute(any(RedisScript.class), anyList(), any());

        assertThatThrownBy(() -> limiter.checkSendAllowed(5L))
                .isInstanceOfSatisfying(RateLimitExceededException.class, ex -> {
                    assertThat(ex.getRetryAfterSeconds()).isBetween(1L, 60L);
                    assertThat(ex.getMessage()).isEqualTo("Too many messages sent. Please wait "
                            + ex.getRetryAfterSeconds() + " seconds and try again.");
                });
    }

    @Test
    void failsOpenWhenRedisIsUnavailable() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(5), metrics);
        doThrow(new RedisConnectionFailureException("redis down"))
                .when(redis).execute(any(RedisScript.class), anyList(), any());

        assertThatCode(() -> limiter.checkSendAllowed(5L)).doesNotThrowAnyException();

        assertThat(registry.get("chatbot.rate_limiter.fail_open").counter().count()).isEqualTo(1.0);
    }

    @Test
    void treatsNullScriptResultAsZeroAndAllowsRequest() {
        SendRateLimiter limiter = new SendRateLimiter(redis, new RateLimitProperties(1), metrics);
        doReturn((Long) null).when(redis).execute(any(RedisScript.class), anyList(), any());

        assertThatCode(() -> limiter.checkSendAllowed(5L)).doesNotThrowAnyException();
    }
}
