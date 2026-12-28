package com.example.aichatbot.exception;

/**
 * Raised when creating a resource would violate a uniqueness rule
 * (for example an already registered username or email). Mapped to HTTP 409.
 */
public class DuplicateResourceException extends RuntimeException {

    public DuplicateResourceException(String message) {
        super(message);
    }
}
