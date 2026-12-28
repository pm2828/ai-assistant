package com.example.aichatbot.service;

import com.example.aichatbot.analytics.UsageEvent;
import com.example.aichatbot.analytics.UsageEventPublisher;
import com.example.aichatbot.client.AiClient;
import com.example.aichatbot.client.AiCompletion;
import com.example.aichatbot.client.AiMessage;
import com.example.aichatbot.config.OpenAIConfig;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.dto.SendMessageResponse;
import com.example.aichatbot.entity.Chat;
import com.example.aichatbot.entity.IdempotencyKey;
import com.example.aichatbot.entity.Message;
import com.example.aichatbot.entity.MessageRole;
import com.example.aichatbot.exception.BadRequestException;
import com.example.aichatbot.exception.IdempotencyConflictException;
import com.example.aichatbot.exception.RateLimitExceededException;
import com.example.aichatbot.exception.ResourceNotFoundException;
import com.example.aichatbot.mapper.MessageMapper;
import com.example.aichatbot.observability.ChatbotMetrics;
import com.example.aichatbot.repository.ChatRepository;
import com.example.aichatbot.repository.IdempotencyKeyRepository;
import com.example.aichatbot.repository.MessageRepository;
import com.example.aichatbot.repository.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Send-message use case: persist the user message, ask the AI provider with the
 * chat history as context, persist the assistant reply with token usage.
 *
 * <p>Database work is split into two short programmatic transactions around the
 * outbound HTTP call, so a slow OpenAI request never holds a JDBC connection
 * (HikariCP pool) open. Both messages are written atomically after the provider
 * succeeds: if the AI call fails, nothing is persisted and the client can retry.
 *
 * <p>Reliability features (Phase 6):
 * <ul>
 *   <li><b>Idempotency</b>: an optional {@code Idempotency-Key} header binds a retry
 *       to the stored response of the first request. The same key with the same
 *       request replays the stored response (no second provider call, no duplicate
 *       messages); the same key with a different request is rejected with 409.</li>
 *   <li><b>Per-user send rate limit</b> (Redis, fail-open) checked before the AI call.</li>
 *   <li><b>Cache invalidation</b>: the cached chat list of the owner is evicted after a
 *       successful exchange (the chat just moved to the top).</li>
 *   <li><b>Usage analytics</b>: an async, best-effort event is published after commit.</li>
 * </ul>
 */
@Service
public class MessageService {

    private static final Logger log = LoggerFactory.getLogger(MessageService.class);
    private static final String USAGE_EVENT_TYPE = "message.usage";

    private final ChatRepository chatRepository;
    private final MessageRepository messageRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final UserRepository userRepository;
    private final MessageMapper messageMapper;
    private final AiClient aiClient;
    private final OpenAIConfig openAIConfig;
    private final SendRateLimiter sendRateLimiter;
    private final ChatListCache chatListCache;
    private final UsageEventPublisher usageEventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final ChatbotMetrics metrics;

    public MessageService(ChatRepository chatRepository,
                          MessageRepository messageRepository,
                          IdempotencyKeyRepository idempotencyKeyRepository,
                          UserRepository userRepository,
                          MessageMapper messageMapper,
                          AiClient aiClient,
                          OpenAIConfig openAIConfig,
                          SendRateLimiter sendRateLimiter,
                          ChatListCache chatListCache,
                          UsageEventPublisher usageEventPublisher,
                          ObjectMapper objectMapper,
                          PlatformTransactionManager transactionManager,
                          ChatbotMetrics metrics) {
        this.chatRepository = chatRepository;
        this.messageRepository = messageRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.userRepository = userRepository;
        this.messageMapper = messageMapper;
        this.aiClient = aiClient;
        this.openAIConfig = openAIConfig;
        this.sendRateLimiter = sendRateLimiter;
        this.chatListCache = chatListCache;
        this.usageEventPublisher = usageEventPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.metrics = metrics;
    }

    public SendMessageResponse sendMessage(Long ownerId,
                                           Long chatId,
                                           SendMessageRequest request,
                                           String idempotencyKeyHeader) {
        String userContent = request.content().trim();
        String idempotencyKey = normalizeIdempotencyKey(idempotencyKeyHeader);
        String requestHash = idempotencyKey != null ? sha256(chatId + "\n" + userContent) : null;

        // Transaction 1: ownership check, idempotency replay check, history snapshot.
        SendPlan plan = transactionTemplate.execute(status -> {
            findOwnedChat(ownerId, chatId);
            if (idempotencyKey != null) {
                Optional<IdempotencyKey> existing =
                        idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(ownerId, idempotencyKey);
                if (existing.isPresent()) {
                    return SendPlan.replay(replay(existing.get(), requestHash));
                }
            }
            return SendPlan.proceed(buildHistory(chatId, userContent));
        });
        if (plan.isReplay()) {
            // Same Idempotency-Key and same request: return the stored result without calling the provider.
            return plan.replayResponse();
        }

        // Per-user limit, checked after the replay check so idempotent retries use no quota.
        try {
            sendRateLimiter.checkSendAllowed(ownerId);
        } catch (RateLimitExceededException ex) {
            metrics.recordSendRateLimited();
            throw ex;
        }

        // External call outside any transaction (guarded by Resilience4j in ResilientAiClient).
        AiCompletion completion = aiClient.createReply(plan.history());

        SendMessageResponse response;
        try {
            // Transaction 2: both messages + idempotency record commit atomically.
            response = transactionTemplate.execute(status -> persistExchange(
                    ownerId, chatId, userContent, completion, idempotencyKey, requestHash));
        } catch (DataIntegrityViolationException ex) {
            // A concurrent request with the same Idempotency-Key won the race. Our
            // transaction was rolled back (no duplicate messages), so replay the winner.
            SendMessageResponse winner = idempotencyKey == null ? null : transactionTemplate.execute(status ->
                    idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(ownerId, idempotencyKey)
                            .map(key -> replay(key, requestHash))
                            .orElse(null));
            if (winner == null) {
                throw ex;
            }
            chatListCache.evict(ownerId);
            return winner;
        }

        metrics.recordExchange(completion.promptTokens(), completion.completionTokens());
        chatListCache.evict(ownerId);
        publishUsageEvent(ownerId, response);
        return response;
    }

    /**
     * Persists the user message, the assistant reply (with token usage), touches the
     * chat so it moves to the top of the list, and stores the idempotency record.
     * Runs inside transaction 2.
     */
    private SendMessageResponse persistExchange(Long ownerId,
                                                Long chatId,
                                                String userContent,
                                                AiCompletion completion,
                                                String idempotencyKey,
                                                String requestHash) {
        Chat chat = findOwnedChat(ownerId, chatId);
        Message userMessage = messageRepository.saveAndFlush(
                new Message(chat, MessageRole.USER, userContent));
        Message assistantMessage = new Message(chat, MessageRole.ASSISTANT, completion.content());
        assistantMessage.setTokenUsage(completion.promptTokens(), completion.completionTokens(),
                completion.totalTokens());
        Message savedAssistant = messageRepository.saveAndFlush(assistantMessage);
        chat.touch();
        SendMessageResponse response = new SendMessageResponse(chatId,
                messageMapper.toResponse(userMessage),
                messageMapper.toResponse(savedAssistant));
        if (idempotencyKey != null) {
            idempotencyKeyRepository.saveAndFlush(new IdempotencyKey(
                    userRepository.getReferenceById(ownerId),
                    idempotencyKey,
                    chatId,
                    requestHash,
                    toJson(response)));
        }
        return response;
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

    /** Returns the stored response, or fails with 409 when the key was used for another request. */
    private SendMessageResponse replay(IdempotencyKey stored, String requestHash) {
        if (!stored.getRequestHash().equals(requestHash)) {
            metrics.recordIdempotencyConflict();
            throw new IdempotencyConflictException(
                    "Idempotency-Key '" + stored.getIdempotencyKey() + "' was already used with a different request");
        }
        try {
            SendMessageResponse storedResponse = objectMapper.readValue(stored.getResponseBody(), SendMessageResponse.class);
            metrics.recordReplay();
            return storedResponse;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Stored idempotency response is unreadable", ex);
        }
    }

    private static String normalizeIdempotencyKey(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String key = header.trim();
        if (key.length() > IdempotencyKey.MAX_KEY_LENGTH) {
            throw new BadRequestException(
                    "Idempotency-Key must be at most " + IdempotencyKey.MAX_KEY_LENGTH + " characters");
        }
        return key;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private String toJson(SendMessageResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize idempotency response", ex);
        }
    }

    private void publishUsageEvent(Long userId, SendMessageResponse response) {
        try {
            MessageResponse assistant = response.assistantMessage();
            usageEventPublisher.publish(new UsageEvent(
                    UUID.randomUUID().toString(),
                    USAGE_EVENT_TYPE,
                    userId,
                    response.chatId(),
                    assistant.id(),
                    openAIConfig.model(),
                    assistant.promptTokens(),
                    assistant.completionTokens(),
                    assistant.totalTokens(),
                    Instant.now()));
        } catch (Exception ex) {
            // Analytics is best effort - a completed chat turn must never fail because of it.
            log.warn("Could not schedule usage event for chat {}: {}", response.chatId(), ex.getMessage());
        }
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

    /**
     * Outcome of transaction 1: either a stored response to replay (idempotent
     * retry) or the conversation history to send to the provider.
     */
    private record SendPlan(SendMessageResponse replayResponse, List<AiMessage> history) {

        static SendPlan replay(SendMessageResponse response) {
            return new SendPlan(response, null);
        }

        static SendPlan proceed(List<AiMessage> history) {
            return new SendPlan(null, history);
        }

        boolean isReplay() {
            return replayResponse != null;
        }
    }
}
