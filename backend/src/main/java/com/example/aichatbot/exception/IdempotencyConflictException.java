package com.example.aichatbot.exception;

/**
 * An {@code Idempotency-Key} was reused with a different request (different chat
 * or different message content). Mapped to HTTP 409 because the original
 * response for that key belongs to another request.
 */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
