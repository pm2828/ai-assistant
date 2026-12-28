package com.example.aichatbot.exception;

/**
 * Raised for invalid client input that Bean Validation cannot express
 * (for example out-of-range pagination parameters). Mapped to HTTP 400.
 */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
