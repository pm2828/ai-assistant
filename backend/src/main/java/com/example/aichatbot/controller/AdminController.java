package com.example.aichatbot.controller;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Admin-only endpoints. Lives here mainly to exercise role-based authorization
 * ({@code @PreAuthorize} with {@code ROLE_ADMIN}): a {@code USER} token gets 403.
 */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    @GetMapping("/ping")
    public Map<String, String> ping() {
        return Map.of("message", "pong", "requiredRole", "ADMIN");
    }
}
