package com.example.aichatbot.mapper;

import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.entity.Message;
import org.springframework.stereotype.Component;

/**
 * Converts {@link Message} entities into API DTOs.
 */
@Component
public class MessageMapper {

    public MessageResponse toResponse(Message message) {
        return new MessageResponse(
                message.getId(),
                message.getRole(),
                message.getContent(),
                message.getPromptTokens(),
                message.getCompletionTokens(),
                message.getTotalTokens(),
                message.getCreatedAt());
    }
}
