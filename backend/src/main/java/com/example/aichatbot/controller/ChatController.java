package com.example.aichatbot.controller;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.CreateChatRequest;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.dto.SendMessageResponse;
import com.example.aichatbot.security.AppUserPrincipal;
import com.example.aichatbot.service.ChatService;
import com.example.aichatbot.service.MessageService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Chat and message endpoints. All routes require a valid JWT; the authenticated
 * user id is taken from the security principal and passed to the service.
 */
@RestController
@RequestMapping("/api/chats")
public class ChatController {

    private final ChatService chatService;
    private final MessageService messageService;

    public ChatController(ChatService chatService, MessageService messageService) {
        this.chatService = chatService;
        this.messageService = messageService;
    }

    /** Creates a chat; the JSON body is optional ({@code {"title": "..."}}). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ChatResponse createChat(@AuthenticationPrincipal AppUserPrincipal principal,
                                   @Valid @RequestBody(required = false) CreateChatRequest request) {
        return chatService.createChat(principal.getId(), request);
    }

    /** Lists the current user's chats, most recently active first (page is 1-based). */
    @GetMapping
    public PageResponse<ChatResponse> listChats(@AuthenticationPrincipal AppUserPrincipal principal,
                                                @RequestParam(defaultValue = "1") int page,
                                                @RequestParam(defaultValue = "20") int size) {
        return chatService.listChats(principal.getId(), page, size);
    }

    /** Chat metadata with its messages in chronological order. */
    @GetMapping("/{chatId}")
    public ChatDetailResponse getChat(@AuthenticationPrincipal AppUserPrincipal principal,
                                      @PathVariable Long chatId) {
        return chatService.getChat(principal.getId(), chatId);
    }

    /**
     * Sends a user message to the AI provider, persists the user message and the
     * assistant reply, and returns both.
     *
     * <p>Supplying an {@code Idempotency-Key} header makes the call safe to retry:
     * the same key with the same body replays the stored response instead of
     * calling the AI provider again, and the same key with a different body is
     * rejected with 409.
     */
    @PostMapping("/{chatId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    public SendMessageResponse sendMessage(@AuthenticationPrincipal AppUserPrincipal principal,
                                           @PathVariable Long chatId,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                           @Valid @RequestBody SendMessageRequest request) {
        return messageService.sendMessage(principal.getId(), chatId, request, idempotencyKey);
    }

    /** Deletes a chat and all of its messages. */
    @DeleteMapping("/{chatId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteChat(@AuthenticationPrincipal AppUserPrincipal principal,
                           @PathVariable Long chatId) {
        chatService.deleteChat(principal.getId(), chatId);
    }
}
