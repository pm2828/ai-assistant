package com.example.aichatbot.controller;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.CreateChatRequest;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.dto.SendMessageResponse;
import com.example.aichatbot.entity.MessageRole;
import com.example.aichatbot.entity.Role;
import com.example.aichatbot.entity.User;
import com.example.aichatbot.exception.AiProviderException;
import com.example.aichatbot.exception.IdempotencyConflictException;
import com.example.aichatbot.exception.RateLimitExceededException;
import com.example.aichatbot.exception.ResourceNotFoundException;
import com.example.aichatbot.security.AppUserDetailsService;
import com.example.aichatbot.security.AppUserPrincipal;
import com.example.aichatbot.security.JwtService;
import com.example.aichatbot.service.ChatService;
import com.example.aichatbot.service.MessageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc slice tests for {@link ChatController}: request mapping, validation,
 * principal propagation and error translation through {@code GlobalExceptionHandler}.
 * Services are mocked and the security filter chain is disabled so the tests focus
 * on the web layer.
 */
@WebMvcTest(controllers = ChatController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(ChatControllerTest.PrincipalArgumentResolverConfig.class)
class ChatControllerTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
    private static final LocalDateTime T1 = T0.plusSeconds(1);
    private static final MessageResponse USER_MESSAGE =
            new MessageResponse(10L, MessageRole.USER, "Hello", null, null, null, T0);
    private static final MessageResponse ASSISTANT_MESSAGE =
            new MessageResponse(11L, MessageRole.ASSISTANT, "Reply", 7, 11, 18, T1);

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChatService chatService;

    @MockitoBean
    private MessageService messageService;

    // JwtAuthenticationFilter is a servlet Filter, so the web slice instantiates it;
    // its collaborators are mocked even though addFilters = false skips the filter chain.
    @MockitoBean
    private JwtService jwtService;

    @MockitoBean
    private AppUserDetailsService appUserDetailsService;

    @BeforeEach
    void setUpPrincipal() {
        User user = new User("alice", "alice@example.com", "hash", Role.USER);
        ReflectionTestUtils.setField(user, "id", 7L);
        AppUserPrincipal principal = new AppUserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    // ---- POST /api/chats ----

    @Test
    void createChat_returns201WithBody() throws Exception {
        when(chatService.createChat(7L, new CreateChatRequest("Trip planning")))
                .thenReturn(new ChatResponse(1L, "Trip planning", T0, T0));

        mockMvc.perform(post("/api/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Trip planning\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.title").value("Trip planning"));

        verify(chatService).createChat(7L, new CreateChatRequest("Trip planning"));
    }

    @Test
    void createChat_withoutBodyPassesNullRequest() throws Exception {
        when(chatService.createChat(7L, null))
                .thenReturn(new ChatResponse(2L, "New chat", T0, T0));

        mockMvc.perform(post("/api/chats"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(2))
                .andExpect(jsonPath("$.title").value("New chat"));

        verify(chatService).createChat(7L, null);
    }

    @Test
    void createChat_rejectsTitleLongerThan255Characters() throws Exception {
        String body = "{\"title\":\"" + "x".repeat(256) + "\"}";

        mockMvc.perform(post("/api/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.path").value("/api/chats"))
                .andExpect(jsonPath("$.fieldErrors.title").value("Title must be at most 255 characters"));

        verifyNoInteractions(chatService);
    }

    // ---- GET /api/chats ----

    @Test
    void listChats_usesDefaultPagination() throws Exception {
        when(chatService.listChats(7L, 1, 20)).thenReturn(new PageResponse<>(
                List.of(new ChatResponse(5L, "My chat", T0, T0)), 1, 20, 1, 1, true));

        mockMvc.perform(get("/api/chats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.last").value(true))
                .andExpect(jsonPath("$.content[0].id").value(5))
                .andExpect(jsonPath("$.content[0].title").value("My chat"));

        verify(chatService).listChats(7L, 1, 20);
    }

    @Test
    void listChats_passesCustomPageAndSize() throws Exception {
        when(chatService.listChats(7L, 3, 5)).thenReturn(new PageResponse<>(List.of(), 3, 5, 0, 0, true));

        mockMvc.perform(get("/api/chats").param("page", "3").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(3))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.content").isEmpty());

        verify(chatService).listChats(7L, 3, 5);
    }

    @Test
    void listChats_rejectsNonNumericPage() throws Exception {
        mockMvc.perform(get("/api/chats").param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Invalid value for parameter 'page'"));

        verifyNoInteractions(chatService);
    }

    // ---- GET /api/chats/{chatId} ----

    @Test
    void getChat_returnsChatDetailWithMessages() throws Exception {
        when(chatService.getChat(7L, 42L)).thenReturn(
                new ChatDetailResponse(42L, "Trip planning", T0, T1, List.of(USER_MESSAGE, ASSISTANT_MESSAGE)));

        mockMvc.perform(get("/api/chats/42"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(42))
                .andExpect(jsonPath("$.title").value("Trip planning"))
                .andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].role").value("USER"))
                .andExpect(jsonPath("$.messages[0].content").value("Hello"))
                .andExpect(jsonPath("$.messages[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.messages[1].promptTokens").value(7))
                .andExpect(jsonPath("$.messages[1].completionTokens").value(11))
                .andExpect(jsonPath("$.messages[1].totalTokens").value(18));

        verify(chatService).getChat(7L, 42L);
    }

    @Test
    void getChat_returns404WhenChatIsMissing() throws Exception {
        when(chatService.getChat(7L, 99L)).thenThrow(new ResourceNotFoundException("Chat not found"));

        mockMvc.perform(get("/api/chats/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Chat not found"))
                .andExpect(jsonPath("$.path").value("/api/chats/99"));
    }

    // ---- POST /api/chats/{chatId}/messages ----

    @Test
    void sendMessage_returns201AndPassesIdempotencyKey() throws Exception {
        SendMessageResponse response = new SendMessageResponse(42L, USER_MESSAGE, ASSISTANT_MESSAGE);
        when(messageService.sendMessage(7L, 42L, new SendMessageRequest("Hello"), "key-1"))
                .thenReturn(response);

        mockMvc.perform(post("/api/chats/42/messages")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.chatId").value(42))
                .andExpect(jsonPath("$.userMessage.id").value(10))
                .andExpect(jsonPath("$.userMessage.role").value("USER"))
                .andExpect(jsonPath("$.userMessage.content").value("Hello"))
                .andExpect(jsonPath("$.assistantMessage.id").value(11))
                .andExpect(jsonPath("$.assistantMessage.content").value("Reply"))
                .andExpect(jsonPath("$.assistantMessage.totalTokens").value(18));

        verify(messageService).sendMessage(7L, 42L, new SendMessageRequest("Hello"), "key-1");
    }

    @Test
    void sendMessage_withoutIdempotencyKeyPassesNull() throws Exception {
        when(messageService.sendMessage(7L, 42L, new SendMessageRequest("Hello"), null))
                .thenReturn(new SendMessageResponse(42L, USER_MESSAGE, ASSISTANT_MESSAGE));

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.chatId").value(42));

        verify(messageService).sendMessage(7L, 42L, new SendMessageRequest("Hello"), null);
    }

    @Test
    void sendMessage_rejectsBlankContent() throws Exception {
        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors.content").value("Message content is required"));

        verifyNoInteractions(messageService);
    }

    @Test
    void sendMessage_rejectsContentLongerThan4000Characters() throws Exception {
        String body = "{\"content\":\"" + "a".repeat(4001) + "\"}";

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors.content").value("Message content must be at most 4000 characters"));

        verifyNoInteractions(messageService);
    }

    @Test
    void sendMessage_rejectsMalformedJson() throws Exception {
        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Malformed JSON request body"))
                .andExpect(jsonPath("$.path").value("/api/chats/42/messages"));

        verifyNoInteractions(messageService);
    }

    @Test
    void sendMessage_rejectsNonNumericChatId() throws Exception {
        mockMvc.perform(post("/api/chats/abc/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid value for parameter 'chatId'"));

        verifyNoInteractions(messageService);
    }

    @Test
    void sendMessage_mapsRateLimitExceededTo429WithRetryAfterHeader() throws Exception {
        when(messageService.sendMessage(eq(7L), eq(42L), any(SendMessageRequest.class), any()))
                .thenThrow(new RateLimitExceededException(
                        "Too many messages sent. Please wait 30 seconds and try again.", 30));

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "30"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.error").value("Too Many Requests"))
                .andExpect(jsonPath("$.message")
                        .value("Too many messages sent. Please wait 30 seconds and try again."))
                .andExpect(jsonPath("$.path").value("/api/chats/42/messages"));
    }

    @Test
    void sendMessage_mapsAiProviderUnavailableTo503() throws Exception {
        when(messageService.sendMessage(eq(7L), eq(42L), any(SendMessageRequest.class), any()))
                .thenThrow(new AiProviderException(HttpStatus.SERVICE_UNAVAILABLE,
                        "AI provider is not configured. Set OPENAI_API_KEY."));

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(jsonPath("$.message").value("AI provider is not configured. Set OPENAI_API_KEY."));
    }

    @Test
    void sendMessage_mapsAiProviderTimeoutTo504() throws Exception {
        when(messageService.sendMessage(eq(7L), eq(42L), any(SendMessageRequest.class), any()))
                .thenThrow(new AiProviderException(HttpStatus.GATEWAY_TIMEOUT, "AI provider timed out"));

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.status").value(504))
                .andExpect(jsonPath("$.error").value("Gateway Timeout"))
                .andExpect(jsonPath("$.message").value("AI provider timed out"));
    }

    @Test
    void sendMessage_mapsIdempotencyConflictTo409() throws Exception {
        when(messageService.sendMessage(eq(7L), eq(42L), any(SendMessageRequest.class), any()))
                .thenThrow(new IdempotencyConflictException(
                        "Idempotency-Key 'key-1' was already used with a different request"));

        mockMvc.perform(post("/api/chats/42/messages")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message")
                        .value("Idempotency-Key 'key-1' was already used with a different request"));
    }

    @Test
    void sendMessage_mapsBackingServiceOutageTo503() throws Exception {
        when(messageService.sendMessage(eq(7L), eq(42L), any(SendMessageRequest.class), any()))
                .thenThrow(new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"));

        mockMvc.perform(post("/api/chats/42/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Hello\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message")
                        .value("A backing service is temporarily unavailable. Please retry shortly."));
    }

    // ---- DELETE /api/chats/{chatId} ----

    @Test
    void deleteChat_returns204NoContent() throws Exception {
        mockMvc.perform(delete("/api/chats/42"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        verify(chatService).deleteChat(7L, 42L);
    }

    @Test
    void deleteChat_returns404WhenChatIsMissing() throws Exception {
        doThrow(new ResourceNotFoundException("Chat not found"))
                .when(chatService).deleteChat(7L, 99L);

        mockMvc.perform(delete("/api/chats/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Chat not found"));
    }

    @TestConfiguration
    static class PrincipalArgumentResolverConfig implements WebMvcConfigurer {

        @Override
        public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
            resolvers.add(new AuthenticationPrincipalArgumentResolver());
        }
    }
}
