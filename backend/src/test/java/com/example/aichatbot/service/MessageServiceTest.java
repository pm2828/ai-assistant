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
import com.example.aichatbot.entity.Role;
import com.example.aichatbot.entity.User;
import com.example.aichatbot.exception.AiProviderException;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the send-message use case. Every collaborator is mocked, so the
 * tests run without MySQL, Redis or an AI provider and pin down the business rules:
 * history construction/trimming, two-phase persistence, idempotent replay/conflict,
 * rate-limit short-circuiting and best-effort analytics.
 */
@ExtendWith(MockitoExtension.class)
class MessageServiceTest {

    @Mock
    private ChatRepository chatRepository;
    @Mock
    private MessageRepository messageRepository;
    @Mock
    private IdempotencyKeyRepository idempotencyKeyRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private AiClient aiClient;
    @Mock
    private SendRateLimiter sendRateLimiter;
    @Mock
    private ChatListCache chatListCache;
    @Mock
    private UsageEventPublisher usageEventPublisher;
    @Mock
    private PlatformTransactionManager transactionManager;

    private final MessageMapper messageMapper = new MessageMapper();
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private MessageService service;
    private SimpleMeterRegistry registry;
    private ChatbotMetrics metrics;
    private User owner;
    private Chat chat;
    private AtomicLong idSeq;

    @BeforeEach
    void setUp() {
        idSeq = new AtomicLong(100);
        registry = new SimpleMeterRegistry();
        metrics = new ChatbotMetrics(registry);
        service = newService(defaultConfig(20));

        lenient().when(transactionManager.getTransaction(any()))
                .thenAnswer(invocation -> new SimpleTransactionStatus());

        owner = new User("alice", "alice@example.com", "hash", Role.USER);
        ReflectionTestUtils.setField(owner, "id", 7L);
        chat = new Chat(owner, "My chat");
        ReflectionTestUtils.setField(chat, "id", 42L);
        lenient().when(chatRepository.findByIdAndOwner_Id(42L, 7L)).thenReturn(Optional.of(chat));
    }

    @Test
    void sendMessage_persistsExchangeTouchesChatEvictsCacheAndPublishesUsage() {
        stubMessageSaving();
        stubReply();

        SendMessageResponse response = service.sendMessage(
                7L, 42L, new SendMessageRequest("  Hi there  "), null);

        assertThat(response.chatId()).isEqualTo(42L);
        assertThat(response.userMessage().id()).isEqualTo(100L);
        assertThat(response.userMessage().role()).isEqualTo(MessageRole.USER);
        assertThat(response.userMessage().content()).isEqualTo("Hi there");
        assertThat(response.userMessage().promptTokens()).isNull();
        assertThat(response.assistantMessage().id()).isEqualTo(101L);
        assertThat(response.assistantMessage().role()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(response.assistantMessage().content()).isEqualTo("Hello!");
        assertThat(response.assistantMessage().promptTokens()).isEqualTo(7);
        assertThat(response.assistantMessage().completionTokens()).isEqualTo(11);
        assertThat(response.assistantMessage().totalTokens()).isEqualTo(18);
        assertThat(response.assistantMessage().createdAt()).isNotNull();

        verify(messageRepository, times(2)).saveAndFlush(any(Message.class));
        verify(sendRateLimiter).checkSendAllowed(7L);
        verify(chatListCache).evict(7L);
        verify(idempotencyKeyRepository, never()).findByUser_IdAndIdempotencyKey(any(), any());
        verify(idempotencyKeyRepository, never()).saveAndFlush(any(IdempotencyKey.class));
        assertThat(chat.getUpdatedAt()).isNotNull();

        ArgumentCaptor<List<AiMessage>> historyCaptor = historyCaptor();
        verify(aiClient).createReply(historyCaptor.capture());
        assertThat(historyCaptor.getValue()).containsExactly(new AiMessage("user", "Hi there"));

        ArgumentCaptor<UsageEvent> eventCaptor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(usageEventPublisher).publish(eventCaptor.capture());
        UsageEvent event = eventCaptor.getValue();
        assertThat(event.eventId()).isNotBlank();
        assertThat(event.eventType()).isEqualTo("message.usage");
        assertThat(event.userId()).isEqualTo(7L);
        assertThat(event.chatId()).isEqualTo(42L);
        assertThat(event.assistantMessageId()).isEqualTo(response.assistantMessage().id());
        assertThat(event.model()).isEqualTo("gpt-4o-mini");
        assertThat(event.promptTokens()).isEqualTo(7);
        assertThat(event.completionTokens()).isEqualTo(11);
        assertThat(event.totalTokens()).isEqualTo(18);
        assertThat(event.occurredAt()).isNotNull();

        assertThat(registry.get("chatbot.messages.sent").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.tokens.prompt").counter().count()).isEqualTo(7.0);
        assertThat(registry.get("chatbot.tokens.completion").counter().count()).isEqualTo(11.0);
    }

    @Test
    void sendMessage_sendsExistingHistoryInChronologicalOrderPlusPendingMessage() {
        stubMessageSaving();
        stubReply();
        when(messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(42L)).thenReturn(List.of(
                new Message(chat, MessageRole.USER, "old question"),
                new Message(chat, MessageRole.ASSISTANT, "old answer"),
                new Message(chat, MessageRole.SYSTEM, "system note")));

        service.sendMessage(7L, 42L, new SendMessageRequest("new question"), null);

        ArgumentCaptor<List<AiMessage>> historyCaptor = historyCaptor();
        verify(aiClient).createReply(historyCaptor.capture());
        assertThat(historyCaptor.getValue()).containsExactly(
                new AiMessage("user", "old question"),
                new AiMessage("assistant", "old answer"),
                new AiMessage("system", "system note"),
                new AiMessage("user", "new question"));
    }

    @Test
    void sendMessage_trimsHistoryToConfiguredMaximum() {
        stubMessageSaving();
        stubReply();
        MessageService limited = newService(defaultConfig(2));
        when(messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(42L)).thenReturn(List.of(
                new Message(chat, MessageRole.ASSISTANT, "a1"),
                new Message(chat, MessageRole.USER, "u2"),
                new Message(chat, MessageRole.ASSISTANT, "a2")));

        limited.sendMessage(7L, 42L, new SendMessageRequest("u3"), null);

        ArgumentCaptor<List<AiMessage>> historyCaptor = historyCaptor();
        verify(aiClient).createReply(historyCaptor.capture());
        assertThat(historyCaptor.getValue()).containsExactly(
                new AiMessage("assistant", "a2"),
                new AiMessage("user", "u3"));
    }

    @Test
    void sendMessage_providerFailurePersistsNothing() {
        when(aiClient.createReply(anyList()))
                .thenThrow(new AiProviderException(HttpStatus.GATEWAY_TIMEOUT, "AI provider timed out"));

        assertThatThrownBy(() -> service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "key-1"))
                .isInstanceOf(AiProviderException.class)
                .hasMessage("AI provider timed out");

        verify(messageRepository, never()).saveAndFlush(any(Message.class));
        verify(chatListCache, never()).evict(any());
        verify(usageEventPublisher, never()).publish(any());
        verify(idempotencyKeyRepository, never()).saveAndFlush(any(IdempotencyKey.class));
        assertThat(chat.getUpdatedAt()).isNull();
        assertThat(registry.get("chatbot.messages.sent").counter().count()).isZero();
    }

    @Test
    void sendMessage_replaysStoredResponseForSameKeyAndTrimmedContent() throws Exception {
        stubMessageSaving();
        stubReply();
        when(userRepository.getReferenceById(7L)).thenReturn(owner);
        AtomicReference<IdempotencyKey> stored = stubIdempotencyStore("key-1");

        SendMessageResponse first = service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "key-1");
        SendMessageResponse replay = service.sendMessage(7L, 42L,
                new SendMessageRequest("  Hi  "), "  key-1  ");

        assertThat(replay.chatId()).isEqualTo(first.chatId());
        assertThat(replay.userMessage().id()).isEqualTo(first.userMessage().id());
        assertThat(replay.assistantMessage().id()).isEqualTo(first.assistantMessage().id());
        assertThat(replay.userMessage().content()).isEqualTo("Hi");
        assertThat(replay.assistantMessage().content()).isEqualTo("Hello!");
        assertThat(replay.assistantMessage().totalTokens()).isEqualTo(18);
        assertThat(replay.userMessage().createdAt()).isEqualTo(first.userMessage().createdAt());
        assertThat(replay.assistantMessage().createdAt()).isEqualTo(first.assistantMessage().createdAt());

        verify(aiClient, times(1)).createReply(anyList());
        verify(sendRateLimiter, times(1)).checkSendAllowed(7L);
        verify(messageRepository, times(2)).saveAndFlush(any(Message.class));
        verify(chatListCache, times(1)).evict(7L);
        verify(usageEventPublisher, times(1)).publish(any(UsageEvent.class));

        IdempotencyKey row = stored.get();
        assertThat(row.getIdempotencyKey()).isEqualTo("key-1");
        assertThat(row.getChatId()).isEqualTo(42L);
        assertThat(row.getRequestHash()).isEqualTo(sha256("42\nHi"));
        assertThat(row.getResponseBody()).contains("\"content\":\"Hello!\"");
        assertThat(registry.get("chatbot.messages.sent").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.messages.replayed").counter().count()).isEqualTo(1.0);
    }

    @Test
    void sendMessage_rejectsSameKeyReusedForDifferentContent() throws Exception {
        stubMessageSaving();
        stubReply();
        when(userRepository.getReferenceById(7L)).thenReturn(owner);
        stubIdempotencyStore("key-1");
        service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "key-1");

        assertThatThrownBy(() -> service.sendMessage(7L, 42L, new SendMessageRequest("Different"), "key-1"))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessage("Idempotency-Key 'key-1' was already used with a different request");

        verify(aiClient, times(1)).createReply(anyList());
        verify(messageRepository, times(2)).saveAndFlush(any(Message.class));
        verify(chatListCache, times(1)).evict(7L);
        verify(usageEventPublisher, times(1)).publish(any(UsageEvent.class));
        assertThat(registry.get("chatbot.idempotency.conflicts").counter().count()).isEqualTo(1.0);
    }

    @Test
    void sendMessage_rejectsSameKeyReusedForDifferentChat() throws Exception {
        stubMessageSaving();
        stubReply();
        when(userRepository.getReferenceById(7L)).thenReturn(owner);
        Chat otherChat = new Chat(owner, "Other chat");
        ReflectionTestUtils.setField(otherChat, "id", 43L);
        when(chatRepository.findByIdAndOwner_Id(43L, 7L)).thenReturn(Optional.of(otherChat));
        stubIdempotencyStore("key-1");
        service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "key-1");

        assertThatThrownBy(() -> service.sendMessage(7L, 43L, new SendMessageRequest("Hi"), "key-1"))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessage("Idempotency-Key 'key-1' was already used with a different request");

        verify(aiClient, times(1)).createReply(anyList());
    }

    @Test
    void sendMessage_rejectsIdempotencyKeyLongerThanOneHundredCharacters() {
        String tooLong = "x".repeat(101);

        assertThatThrownBy(() -> service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), tooLong))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("Idempotency-Key must be at most 100 characters");

        verifyNoInteractions(sendRateLimiter, chatListCache, usageEventPublisher,
                aiClient, messageRepository, idempotencyKeyRepository);
        assertThat(chat.getUpdatedAt()).isNull();
    }

    @Test
    void sendMessage_treatsBlankIdempotencyKeyAsAbsent() {
        stubMessageSaving();
        stubReply();

        SendMessageResponse response = service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "   ");

        assertThat(response.assistantMessage().content()).isEqualTo("Hello!");
        verify(idempotencyKeyRepository, never()).findByUser_IdAndIdempotencyKey(any(), any());
        verify(idempotencyKeyRepository, never()).saveAndFlush(any(IdempotencyKey.class));
    }

    @Test
    void sendMessage_rateLimiterRejectionStopsBeforeCallingProvider() {
        doThrow(new RateLimitExceededException(
                "Too many messages sent. Please wait 12 seconds and try again.", 12))
                .when(sendRateLimiter).checkSendAllowed(7L);

        assertThatThrownBy(() -> service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), null))
                .isInstanceOf(RateLimitExceededException.class)
                .hasMessageContaining("Too many messages sent");

        verify(sendRateLimiter).checkSendAllowed(7L);
        verify(aiClient, never()).createReply(anyList());
        verify(messageRepository, never()).saveAndFlush(any(Message.class));
        verify(chatListCache, never()).evict(any());
        verify(usageEventPublisher, never()).publish(any());
        assertThat(registry.get("chatbot.send.rate_limited").counter().count()).isEqualTo(1.0);
    }

    @Test
    void sendMessage_succeedsEvenWhenUsagePublisherThrows() {
        stubMessageSaving();
        stubReply();
        doThrow(new RuntimeException("analytics down"))
                .when(usageEventPublisher).publish(any(UsageEvent.class));

        SendMessageResponse response = service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), null);

        assertThat(response.assistantMessage().content()).isEqualTo("Hello!");
        verify(chatListCache).evict(7L);
        verify(usageEventPublisher).publish(any(UsageEvent.class));
    }

    @Test
    void sendMessage_persistsNullTokenUsageWhenProviderDoesNotReportTokens() {
        stubMessageSaving();
        when(aiClient.createReply(anyList())).thenReturn(new AiCompletion("Hello!", null, null, null));

        SendMessageResponse response = service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), null);

        assertThat(response.assistantMessage().promptTokens()).isNull();
        assertThat(response.assistantMessage().completionTokens()).isNull();
        assertThat(response.assistantMessage().totalTokens()).isNull();
        ArgumentCaptor<UsageEvent> eventCaptor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(usageEventPublisher).publish(eventCaptor.capture());
        assertThat(eventCaptor.getValue().promptTokens()).isNull();
    }

    @Test
    void sendMessage_concurrentDuplicateKeyReplaysWinnersResponse() throws Exception {
        stubMessageSaving();
        stubReply();
        when(userRepository.getReferenceById(7L)).thenReturn(owner);
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 1, 10, 0);
        SendMessageResponse winnerResponse = new SendMessageResponse(42L,
                new MessageResponse(1L, MessageRole.USER, "Hi", null, null, null, t0),
                new MessageResponse(2L, MessageRole.ASSISTANT, "Winner", 7, 11, 18, t0.plusSeconds(1)));
        IdempotencyKey winnerRow = new IdempotencyKey(owner, "race-key", 42L, sha256("42\nHi"),
                objectMapper.writeValueAsString(winnerResponse));
        when(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(7L, "race-key"))
                .thenReturn(Optional.empty(), Optional.of(winnerRow));
        when(idempotencyKeyRepository.saveAndFlush(any(IdempotencyKey.class)))
                .thenThrow(new DataIntegrityViolationException("Duplicate entry"));

        SendMessageResponse result = service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), "race-key");

        assertThat(result.assistantMessage().id()).isEqualTo(2L);
        assertThat(result.assistantMessage().content()).isEqualTo("Winner");
        verify(aiClient, times(1)).createReply(anyList());
        verify(chatListCache).evict(7L);
        verify(usageEventPublisher, never()).publish(any());
        // The losing duplicate replays the winner; the winner's exchange was already counted.
        assertThat(registry.get("chatbot.messages.replayed").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("chatbot.messages.sent").counter().count()).isZero();
    }

    @Test
    void sendMessage_throwsNotFoundWhenChatIsMissingOrNotOwned() {
        when(chatRepository.findByIdAndOwner_Id(42L, 7L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.sendMessage(7L, 42L, new SendMessageRequest("Hi"), null))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Chat not found");

        verify(chatRepository).findByIdAndOwner_Id(42L, 7L);
        verifyNoInteractions(sendRateLimiter, chatListCache, usageEventPublisher, aiClient, messageRepository);
    }

    // ---- helpers ----

    private MessageService newService(OpenAIConfig config) {
        return new MessageService(chatRepository, messageRepository, idempotencyKeyRepository,
                userRepository, messageMapper, aiClient, config, sendRateLimiter, chatListCache,
                usageEventPublisher, objectMapper, transactionManager, metrics);
    }

    private static OpenAIConfig defaultConfig(int maxHistoryMessages) {
        return new OpenAIConfig("test-key", "gpt-4o-mini", "http://localhost:9/v1",
                Duration.ofSeconds(1), Duration.ofSeconds(1), 0, "You are a helpful assistant.",
                maxHistoryMessages);
    }

    private void stubMessageSaving() {
        when(messageRepository.saveAndFlush(any(Message.class))).thenAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            ReflectionTestUtils.setField(message, "id", idSeq.getAndIncrement());
            ReflectionTestUtils.setField(message, "createdAt", LocalDateTime.now());
            return message;
        });
    }

    private void stubReply() {
        when(aiClient.createReply(anyList())).thenReturn(new AiCompletion("Hello!", 7, 11, 18));
    }

    private AtomicReference<IdempotencyKey> stubIdempotencyStore(String key) {
        AtomicReference<IdempotencyKey> stored = new AtomicReference<>();
        when(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(7L, key))
                .thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        when(idempotencyKeyRepository.saveAndFlush(any(IdempotencyKey.class)))
                .thenAnswer(invocation -> {
                    IdempotencyKey row = invocation.getArgument(0);
                    ReflectionTestUtils.setField(row, "id", 500L);
                    stored.set(row);
                    return row;
                });
        return stored;
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<AiMessage>> historyCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }

    private static String sha256(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
