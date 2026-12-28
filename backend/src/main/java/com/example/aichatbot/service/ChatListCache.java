package com.example.aichatbot.service;

import com.example.aichatbot.config.CacheProperties;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.observability.ChatbotMetrics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

/**
 * Redis cache for the first page of a user's chat list (the sidebar query that
 * every page load hits).
 *
 * <p>Only page 1 with the default page size is cached; deeper pages are rare
 * and are always read from MySQL. The entry is invalidated whenever the list
 * changes (chat created, message sent, chat deleted) and expires after
 * {@code app.cache.chat-list-ttl} anyway.
 *
 * <p>Redis is a pure accelerator here: every operation swallows connection
 * errors and logs a warning, so when Redis is down the API simply falls back
 * to MySQL (graceful degradation).
 */
@Component
public class ChatListCache {

    private static final Logger log = LoggerFactory.getLogger(ChatListCache.class);
    private static final String KEY_PREFIX = "chat:list:";
    private static final TypeReference<PageResponse<ChatResponse>> PAGE_TYPE = new TypeReference<>() {
    };

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CacheProperties cacheProperties;
    private final ChatbotMetrics metrics;

    public ChatListCache(StringRedisTemplate redis, ObjectMapper objectMapper,
                         CacheProperties cacheProperties, ChatbotMetrics metrics) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.cacheProperties = cacheProperties;
        this.metrics = metrics;
    }

    public Optional<PageResponse<ChatResponse>> get(Long userId) {
        try {
            String json = redis.opsForValue().get(key(userId));
            if (json == null) {
                metrics.recordCacheMiss();
                return Optional.empty();
            }
            PageResponse<ChatResponse> page = objectMapper.readValue(json, PAGE_TYPE);
            if (page == null) {
                metrics.recordCacheMiss();
                return Optional.empty();
            }
            metrics.recordCacheHit();
            return Optional.of(page);
        } catch (Exception ex) {
            metrics.recordCacheError();
            log.warn("Redis chat-list cache read failed for user {}: {}", userId, ex.getMessage());
            return Optional.empty();
        }
    }

    public void put(Long userId, PageResponse<ChatResponse> chatPage) {
        try {
            redis.opsForValue().set(key(userId), objectMapper.writeValueAsString(chatPage), cacheProperties.chatListTtl());
        } catch (Exception ex) {
            metrics.recordCacheError();
            log.warn("Redis chat-list cache write failed for user {}: {}", userId, ex.getMessage());
        }
    }

    public void evict(Long userId) {
        try {
            redis.delete(key(userId));
        } catch (Exception ex) {
            metrics.recordCacheError();
            log.warn("Redis chat-list cache evict failed for user {}: {}", userId, ex.getMessage());
        }
    }

    /**
     * Evicts after the current transaction commits, so a concurrent list read
     * cannot re-cache the pre-commit state. Falls back to an immediate evict
     * when no transaction is active.
     */
    public void evictAfterCommit(Long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict(userId);
                }
            });
        } else {
            evict(userId);
        }
    }

    private static String key(Long userId) {
        return KEY_PREFIX + userId;
    }
}
