package com.example.aichatbot.exception;

/**
 * The authenticated user exceeded the per-minute send limit. Mapped to HTTP 429
 * with a {@code Retry-After} header (seconds).
 */
public class RateLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
