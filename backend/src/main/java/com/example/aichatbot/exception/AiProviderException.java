package com.example.aichatbot.exception;

import org.springframework.http.HttpStatus;

/**
 * Raised when the AI provider cannot produce a reply (not configured, upstream
 * error, timeout, exhausted retries or malformed response). Carries the HTTP
 * status the API should return to the client.
 */
public class AiProviderException extends RuntimeException {

    private final HttpStatus status;

    public AiProviderException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
