package com.example.aichatbot.exception;

import org.springframework.http.HttpStatus;

/**
 * A transient AI provider failure that is worth retrying (HTTP 429, 5xx, read
 * timeout or connection error). The Resilience4j retry uses this type as its
 * retry trigger and the circuit breaker counts it as a failure.
 *
 * <p>If the retries are exhausted (or the circuit breaker is open) the client
 * maps it back to a regular {@link AiProviderException} with the HTTP status
 * carried here.
 */
public class RetryableAiProviderException extends AiProviderException {

    /** {@code Retry-After} hint from the provider in milliseconds, or {@code -1} when absent. */
    private final long retryAfterMillis;

    public RetryableAiProviderException(HttpStatus status, String message, long retryAfterMillis) {
        super(status, message);
        this.retryAfterMillis = retryAfterMillis;
    }

    public long getRetryAfterMillis() {
        return retryAfterMillis;
    }
}
