package com.example.aichatbot.controller;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.CreateChatRequest;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.security.AppUserPrincipal;
import com.example.aichatbot.service.ChatService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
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

    /** Appends a user message to the chat. */
    @PostMapping("/{chatId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    public MessageResponse sendMessage(@AuthenticationPrincipal AppUserPrincipal principal,
                                       @PathVariable Long chatId,
                                       @Valid @RequestBody SendMessageRequest request) {
        return chatService.sendMessage(principal.getId(), chatId, request);
    }

    /** Deletes a chat and all of its messages. */
    @DeleteMapping("/{chatId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteChat(@AuthenticationPrincipal AppUserPrincipal principal,
                           @PathVariable Long chatId) {
        chatService.deleteChat(principal.getId(), chatId);
    }
}
