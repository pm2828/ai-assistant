package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Redis cache settings bound from {@code app.cache.*}.
 *
 * @param chatListTtl how long the first page of a user's chat list is cached
 */
@ConfigurationProperties(prefix = "app.cache")
public record CacheProperties(Duration chatListTtl) {

    public CacheProperties {
        if (chatListTtl == null || chatListTtl.isZero() || chatListTtl.isNegative()) {
            chatListTtl = Duration.ofSeconds(60);
        }
    }
}
