package com.example.aichatbot.service;

import com.example.aichatbot.config.CacheProperties;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.observability.ChatbotMetrics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the Redis chat-list cache. Redis is mocked: tests cover hit/miss
 * serialization, TTL usage, fail-open behavior on Redis outages and after-commit
 * eviction semantics.
 */
@ExtendWith(MockitoExtension.class)
class ChatListCacheTest {

    private static final String KEY = "chat:list:7";

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ChatbotMetrics metrics = new ChatbotMetrics(registry);
    private ChatListCache cache;
    private PageResponse<ChatResponse> page;

    @BeforeEach
    void setUp() {
        clearSynchronizationIfActive();
        cache = new ChatListCache(redis, objectMapper, new CacheProperties(Duration.ofSeconds(60)), metrics);
        LocalDateTime timestamp = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        page = new PageResponse<>(
                List.of(new ChatResponse(1L, "Chat", timestamp, timestamp)),
                1, 20, 1, 1, true);
    }

    @AfterEach
    void tearDown() {
        clearSynchronizationIfActive();
    }

    private static void clearSynchronizationIfActive() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void get_returnsCachedPageOnHit() throws Exception {
        when(redis.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(KEY)).thenReturn(objectMapper.writeValueAsString(page));

        assertThat(cache.get(7L)).contains(page);
        assertThat(registry.get("chatbot.cache.hits").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.cache.misses").counter().count()).isZero();
    }

    @Test
    void get_returnsEmptyOnCacheMiss() {
        when(redis.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(KEY)).thenReturn(null);

        assertThat(cache.get(7L)).isEmpty();
        assertThat(registry.get("chatbot.cache.misses").counter().count()).isEqualTo(1.0);
    }

    @Test
    void get_returnsEmptyWhenCachedJsonIsUnreadable() {
        when(redis.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(KEY)).thenReturn("not-json");

        assertThat(cache.get(7L)).isEmpty();
        assertThat(registry.get("chatbot.cache.errors").counter().count()).isEqualTo(1.0);
    }

    @Test
    void get_failsOpenWhenRedisIsUnavailable() {
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("redis down"));

        assertThat(cache.get(7L)).isEmpty();
        assertThat(registry.get("chatbot.cache.errors").counter().count()).isEqualTo(1.0);
    }

    @Test
    void put_serializesPageWithConfiguredTtl() throws Exception {
        when(redis.opsForValue()).thenReturn(valueOperations);
        ChatListCache customTtlCache = new ChatListCache(redis, objectMapper,
                new CacheProperties(Duration.ofSeconds(120)), metrics);

        customTtlCache.put(7L, page);

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq(KEY), jsonCaptor.capture(), eq(Duration.ofSeconds(120)));
        PageResponse<ChatResponse> roundTripped = objectMapper.readValue(
                jsonCaptor.getValue(), new TypeReference<>() {
                });
        assertThat(roundTripped).isEqualTo(page);
    }

    @Test
    void put_failsOpenWhenRedisIsUnavailable() {
        when(redis.opsForValue()).thenReturn(valueOperations);
        doThrow(new RedisConnectionFailureException("redis down"))
                .when(valueOperations).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> cache.put(7L, page)).doesNotThrowAnyException();
        assertThat(registry.get("chatbot.cache.errors").counter().count()).isEqualTo(1.0);
    }

    @Test
    void evict_deletesUserKey() {
        cache.evict(7L);

        verify(redis).delete(KEY);
    }

    @Test
    void evict_failsOpenWhenRedisIsUnavailable() {
        when(redis.delete(KEY)).thenThrow(new RedisConnectionFailureException("redis down"));

        assertThatCode(() -> cache.evict(7L)).doesNotThrowAnyException();
        assertThat(registry.get("chatbot.cache.errors").counter().count()).isEqualTo(1.0);
    }

    @Test
    void evictAfterCommit_evictsImmediatelyWhenNoTransactionIsActive() {
        cache.evictAfterCommit(7L);

        verify(redis).delete(KEY);
    }

    @Test
    void evictAfterCommit_defersEvictionUntilTransactionCommits() {
        TransactionSynchronizationManager.initSynchronization();

        cache.evictAfterCommit(7L);

        verify(redis, never()).delete(anyString());
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        assertThat(synchronizations).hasSize(1);
        synchronizations.forEach(TransactionSynchronization::afterCommit);
        verify(redis).delete(KEY);
    }
}
