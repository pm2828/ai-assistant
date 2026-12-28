package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Per-user send limit bound from {@code app.rate-limit.*}. The counter lives in
 * Redis so the limit holds across several backend instances. A value of
 * {@code 0} (or less) disables the limit.
 *
 * @param sendPerMinute maximum messages ({@code POST .../messages}) per user per minute
 */
@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(Integer sendPerMinute) {

    public RateLimitProperties {
        if (sendPerMinute == null) {
            sendPerMinute = 30;
        }
    }
}
