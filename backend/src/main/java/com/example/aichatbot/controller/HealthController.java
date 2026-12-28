package com.example.aichatbot.controller;

import com.example.aichatbot.dto.HealthResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Lightweight public liveness endpoint ({@code GET /api/health}).
 * Detailed dependency health stays on {@code /actuator/health}.
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    @GetMapping
    public HealthResponse health() {
        return new HealthResponse("UP", "ai-chatbot", Instant.now());
    }
}
