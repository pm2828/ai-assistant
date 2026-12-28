package com.example.aichatbot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * OpenAI settings bound from {@code app.openai.*} (see {@code application.yml}).
 *
 * <p>The API key is read from the environment ({@code OPENAI_API_KEY}); it is never
 * hardcoded or exposed to clients. When the key is blank the application still starts,
 * but the send-message endpoint answers {@code 503} until it is configured.
 *
 * @param apiKey             secret API key; blank disables AI calls
 * @param model              model id sent to the Responses API (default {@code gpt-4o-mini})
 * @param baseUrl            API base URL, {@code https://api.openai.com/v1} by default
 * @param connectTimeout     TCP connect timeout (default {@code 5s})
 * @param readTimeout        time allowed for the provider to produce a response (default {@code 30s})
 * @param maxRetries         retries after the first attempt for 429/5xx/timeouts (default {@code 2})
 * @param systemPrompt       system instructions prepended to every conversation
 * @param maxHistoryMessages most recent messages (including the new one) sent as context
 */
@ConfigurationProperties(prefix = "app.openai")
public record OpenAIConfig(
        String apiKey,
        String model,
        String baseUrl,
        Duration connectTimeout,
        Duration readTimeout,
        Integer maxRetries,
        String systemPrompt,
        Integer maxHistoryMessages
) {

    public OpenAIConfig {
        if (model == null || model.isBlank()) {
            model = "gpt-4o-mini";
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api.openai.com/v1";
        }
        baseUrl = baseUrl.trim();
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()) {
            connectTimeout = Duration.ofSeconds(5);
        }
        if (readTimeout == null || readTimeout.isZero() || readTimeout.isNegative()) {
            readTimeout = Duration.ofSeconds(30);
        }
        if (maxRetries == null || maxRetries < 0) {
            maxRetries = 2;
        }
        if (systemPrompt == null || systemPrompt.isBlank()) {
            systemPrompt = "You are a helpful assistant.";
        }
        if (maxHistoryMessages == null || maxHistoryMessages < 1) {
            maxHistoryMessages = 20;
        }
    }

    /** True when an API key is present; otherwise AI calls fail fast with 503. */
    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }
}
