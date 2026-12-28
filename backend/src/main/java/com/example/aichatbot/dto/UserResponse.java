package com.example.aichatbot.dto;

import com.example.aichatbot.entity.Role;

import java.time.LocalDateTime;

/**
 * Public view of a user account. Never contains the password hash.
 */
public record UserResponse(
        Long id,
        String username,
        String email,
        Role role,
        LocalDateTime createdAt
) {
}
