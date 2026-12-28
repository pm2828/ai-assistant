package com.example.aichatbot.mapper;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.entity.Chat;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Converts {@link Chat} entities into API DTOs.
 */
@Component
public class ChatMapper {

    public ChatResponse toResponse(Chat chat) {
        return new ChatResponse(
                chat.getId(),
                chat.getTitle(),
                chat.getCreatedAt(),
                chat.getUpdatedAt());
    }

    public ChatDetailResponse toDetail(Chat chat, List<MessageResponse> messages) {
        return new ChatDetailResponse(
                chat.getId(),
                chat.getTitle(),
                chat.getCreatedAt(),
                chat.getUpdatedAt(),
                messages);
    }
}
