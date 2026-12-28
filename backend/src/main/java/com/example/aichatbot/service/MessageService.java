package com.example.aichatbot.service;

import com.example.aichatbot.client.AiClient;
import com.example.aichatbot.client.AiCompletion;
import com.example.aichatbot.client.AiMessage;
import com.example.aichatbot.config.OpenAIConfig;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.dto.SendMessageResponse;
import com.example.aichatbot.entity.Chat;
import com.example.aichatbot.entity.Message;
import com.example.aichatbot.entity.MessageRole;
import com.example.aichatbot.exception.ResourceNotFoundException;
import com.example.aichatbot.mapper.MessageMapper;
import com.example.aichatbot.repository.ChatRepository;
import com.example.aichatbot.repository.MessageRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Send-message use case: persist the user message, ask the AI provider with the
 * chat history as context, persist the assistant reply with token usage.
 *
 * <p>Database work is split into two short programmatic transactions around the
 * outbound HTTP call, so a slow OpenAI request never holds a JDBC connection
 * (HikariCP pool) open. Both messages are written atomically after the provider
 * succeeds: if the AI call fails, nothing is persisted and the client can retry.
 */
@Service
public class MessageService {

    private final ChatRepository chatRepository;
    private final MessageRepository messageRepository;
    private final MessageMapper messageMapper;
    private final AiClient aiClient;
    private final OpenAIConfig openAIConfig;
    private final TransactionTemplate transactionTemplate;

    public MessageService(ChatRepository chatRepository,
                          MessageRepository messageRepository,
                          MessageMapper messageMapper,
                          AiClient aiClient,
                          OpenAIConfig openAIConfig,
                          PlatformTransactionManager transactionManager) {
        this.chatRepository = chatRepository;
        this.messageRepository = messageRepository;
        this.messageMapper = messageMapper;
        this.aiClient = aiClient;
        this.openAIConfig = openAIConfig;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public SendMessageResponse sendMessage(Long ownerId, Long chatId, SendMessageRequest request) {
        String userContent = request.content().trim();

        List<AiMessage> history = transactionTemplate.execute(status -> {
            findOwnedChat(ownerId, chatId);
            return buildHistory(chatId, userContent);
        });

        // External call outside any transaction.
        AiCompletion completion = aiClient.createReply(history);

        return transactionTemplate.execute(status -> {
            Chat chat = findOwnedChat(ownerId, chatId);
            Message userMessage = messageRepository.saveAndFlush(
                    new Message(chat, MessageRole.USER, userContent));
            Message assistantMessage = new Message(chat, MessageRole.ASSISTANT, completion.content());
            assistantMessage.setTokenUsage(completion.promptTokens(), completion.completionTokens(),
                    completion.totalTokens());
            Message savedAssistant = messageRepository.saveAndFlush(assistantMessage);
            chat.touch();
            return new SendMessageResponse(chatId,
                    messageMapper.toResponse(userMessage),
                    messageMapper.toResponse(savedAssistant));
        });
    }

    /**
     * Existing messages in chronological order plus the pending user message,
     * trimmed to the most recent {@code app.openai.max-history-messages}.
     */
    private List<AiMessage> buildHistory(Long chatId, String pendingUserContent) {
        List<AiMessage> history = new ArrayList<>();
        for (Message message : messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(chatId)) {
            history.add(new AiMessage(toProviderRole(message.getRole()), message.getContent()));
        }
        history.add(new AiMessage("user", pendingUserContent));

        int max = openAIConfig.maxHistoryMessages();
        if (history.size() > max) {
            history = new ArrayList<>(history.subList(history.size() - max, history.size()));
        }
        return List.copyOf(history);
    }

    private static String toProviderRole(MessageRole role) {
        return switch (role) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case SYSTEM -> "system";
        };
    }

    private Chat findOwnedChat(Long ownerId, Long chatId) {
        return chatRepository.findByIdAndOwner_Id(chatId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Chat not found"));
    }
}
