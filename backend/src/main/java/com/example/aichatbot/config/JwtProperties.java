package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * JWT settings bound from {@code app.jwt.*} (see {@code application.yml}).
 *
 * @param secret     HMAC signing secret; Base64-encoded recommended (at least 32 bytes
 *                   once decoded). When blank a random development key is generated at startup.
 * @param expiration token lifetime (default {@code 15m})
 */
@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(String secret, Duration expiration) {

    public JwtProperties {
        if (expiration == null || expiration.isZero() || expiration.isNegative()) {
            expiration = Duration.ofMinutes(15);
        }
    }
}
