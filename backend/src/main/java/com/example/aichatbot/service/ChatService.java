package com.example.aichatbot.service;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.CreateChatRequest;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.dto.SendMessageRequest;
import com.example.aichatbot.entity.Chat;
import com.example.aichatbot.entity.Message;
import com.example.aichatbot.entity.MessageRole;
import com.example.aichatbot.exception.BadRequestException;
import com.example.aichatbot.exception.ResourceNotFoundException;
import com.example.aichatbot.mapper.ChatMapper;
import com.example.aichatbot.mapper.MessageMapper;
import com.example.aichatbot.repository.ChatRepository;
import com.example.aichatbot.repository.MessageRepository;
import com.example.aichatbot.repository.UserRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Chat and message use cases.
 *
 * <p>Every method takes the authenticated user id and looks chats up through
 * {@code findByIdAndOwner_Id}, so a user can never read, modify or delete another
 * user's chat: a foreign chat id simply resolves to "Chat not found" (404).
 */
@Service
public class ChatService {

    private static final String DEFAULT_TITLE = "New chat";
    private static final int MAX_PAGE_SIZE = 100;

    private final ChatRepository chatRepository;
    private final MessageRepository messageRepository;
    private final UserRepository userRepository;
    private final ChatMapper chatMapper;
    private final MessageMapper messageMapper;

    public ChatService(ChatRepository chatRepository,
                       MessageRepository messageRepository,
                       UserRepository userRepository,
                       ChatMapper chatMapper,
                       MessageMapper messageMapper) {
        this.chatRepository = chatRepository;
        this.messageRepository = messageRepository;
        this.userRepository = userRepository;
        this.chatMapper = chatMapper;
        this.messageMapper = messageMapper;
    }

    /**
     * Returns the owner's chats, most recently active first.
     *
     * @param page 1-based page number
     * @param size page size (1-100)
     */
    @Transactional(readOnly = true)
    public PageResponse<ChatResponse> listChats(Long ownerId, int page, int size) {
        validatePagination(page, size);
        Pageable pageable = PageRequest.of(page - 1, size,
                Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id")));
        Page<Chat> chats = chatRepository.findByOwner_Id(ownerId, pageable);
        return PageResponse.of(chats.map(chatMapper::toResponse), page);
    }

    /** Creates an empty chat; a missing or blank title becomes "New chat". */
    @Transactional
    public ChatResponse createChat(Long ownerId, CreateChatRequest request) {
        String title = (request == null || request.title() == null || request.title().isBlank())
                ? DEFAULT_TITLE
                : request.title().trim();
        Chat chat = new Chat(userRepository.getReferenceById(ownerId), title);
        return chatMapper.toResponse(chatRepository.saveAndFlush(chat));
    }

    /** Chat metadata plus all messages in chronological order. */
    @Transactional(readOnly = true)
    public ChatDetailResponse getChat(Long ownerId, Long chatId) {
        Chat chat = findOwnedChat(ownerId, chatId);
        List<MessageResponse> messages = messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(chatId)
                .stream()
                .map(messageMapper::toResponse)
                .toList();
        return chatMapper.toDetail(chat, messages);
    }

    /**
     * Appends a user message to the chat and bumps the chat's {@code updated_at}.
     * The AI reply is added in Phase 5 (OpenAI integration).
     */
    @Transactional
    public MessageResponse sendMessage(Long ownerId, Long chatId, SendMessageRequest request) {
        Chat chat = findOwnedChat(ownerId, chatId);
        Message message = new Message(chat, MessageRole.USER, request.content().trim());
        Message saved = messageRepository.saveAndFlush(message);
        chat.touch();
        return messageMapper.toResponse(saved);
    }

    /** Deletes a chat and (via cascade) all of its messages. */
    @Transactional
    public void deleteChat(Long ownerId, Long chatId) {
        Chat chat = findOwnedChat(ownerId, chatId);
        chatRepository.delete(chat);
    }

    private Chat findOwnedChat(Long ownerId, Long chatId) {
        return chatRepository.findByIdAndOwner_Id(chatId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Chat not found"));
    }

    private static void validatePagination(int page, int size) {
        if (page < 1) {
            throw new BadRequestException("page must be greater than or equal to 1");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BadRequestException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
