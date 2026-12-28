package com.example.aichatbot.mapper;

import com.example.aichatbot.dto.UserResponse;
import com.example.aichatbot.entity.User;
import org.springframework.stereotype.Component;

/**
 * Converts {@link User} entities into safe API DTOs.
 */
@Component
public class UserMapper {

    public UserResponse toResponse(User user) {
        return new UserResponse(
                user.getId(),
                user.getUsername(),
                user.getEmail(),
                user.getRole(),
                user.getCreatedAt());
    }
}
