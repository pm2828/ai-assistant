package com.example.aichatbot.exception;

import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.Map;

/**
 * Standard error body returned by every failing endpoint (same shape for controller,
 * validation and security errors).
 *
 * @param timestamp   when the error happened
 * @param status      HTTP status code
 * @param error       HTTP reason phrase, e.g. {@code Not Found}
 * @param message     human-readable description safe to show to the client
 * @param path        request URI that failed
 * @param fieldErrors per-field validation messages, only present for 400 validation errors
 */
public record ErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path,
        Map<String, String> fieldErrors) {

    public static ErrorResponse of(HttpStatus status, String message, String path) {
        return new ErrorResponse(Instant.now(), status.value(), status.getReasonPhrase(), message, path, null);
    }
}
