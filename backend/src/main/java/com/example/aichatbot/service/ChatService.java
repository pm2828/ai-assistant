package com.example.aichatbot.service;

import com.example.aichatbot.dto.ChatDetailResponse;
import com.example.aichatbot.dto.ChatResponse;
import com.example.aichatbot.dto.CreateChatRequest;
import com.example.aichatbot.dto.MessageResponse;
import com.example.aichatbot.dto.PageResponse;
import com.example.aichatbot.entity.Chat;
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
import java.util.Optional;

/**
 * Chat use cases: list, create, read and delete. Sending messages (AI call)
 * lives in {@link MessageService}.
 *
 * <p>Every method takes the authenticated user id and looks chats up through
 * {@code findByIdAndOwner_Id}, so a user can never read, modify or delete another
 * user's chat: a foreign chat id simply resolves to "Chat not found" (404).
 *
 * <p>The first page of the chat list is served from Redis ({@link ChatListCache})
 * and invalidated whenever the list changes.
 */
@Service
public class ChatService {

    private static final String DEFAULT_TITLE = "New chat";
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;

    private final ChatRepository chatRepository;
    private final MessageRepository messageRepository;
    private final UserRepository userRepository;
    private final ChatMapper chatMapper;
    private final MessageMapper messageMapper;
    private final ChatListCache chatListCache;

    public ChatService(ChatRepository chatRepository,
                       MessageRepository messageRepository,
                       UserRepository userRepository,
                       ChatMapper chatMapper,
                       MessageMapper messageMapper,
                       ChatListCache chatListCache) {
        this.chatRepository = chatRepository;
        this.messageRepository = messageRepository;
        this.userRepository = userRepository;
        this.chatMapper = chatMapper;
        this.messageMapper = messageMapper;
        this.chatListCache = chatListCache;
    }

    /**
     * Returns the owner's chats, most recently active first. Page 1 with the
     * default page size is cached in Redis for {@code app.cache.chat-list-ttl}.
     *
     * @param page 1-based page number
     * @param size page size (1-100)
     */
    public PageResponse<ChatResponse> listChats(Long ownerId, int page, int size) {
        validatePagination(page, size);
        boolean cacheable = page == 1 && size == DEFAULT_PAGE_SIZE;
        if (cacheable) {
            Optional<PageResponse<ChatResponse>> cached = chatListCache.get(ownerId);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        // The lookup does not need an explicit transaction: it is a single repository
        // query and the cache must not be touched while a JDBC connection is held.
        Pageable pageable = PageRequest.of(page - 1, size,
                Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id")));
        Page<Chat> chats = chatRepository.findByOwner_Id(ownerId, pageable);
        PageResponse<ChatResponse> response = PageResponse.of(chats.map(chatMapper::toResponse), page);
        if (cacheable) {
            chatListCache.put(ownerId, response);
        }
        return response;
    }

    /** Creates an empty chat; a missing or blank title becomes "New chat". */
    @Transactional
    public ChatResponse createChat(Long ownerId, CreateChatRequest request) {
        String title = (request == null || request.title() == null || request.title().isBlank())
                ? DEFAULT_TITLE
                : request.title().trim();
        Chat chat = new Chat(userRepository.getReferenceById(ownerId), title);
        ChatResponse response = chatMapper.toResponse(chatRepository.saveAndFlush(chat));
        chatListCache.evictAfterCommit(ownerId);
        return response;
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

    /** Deletes a chat and (via cascade) all of its messages. */
    @Transactional
    public void deleteChat(Long ownerId, Long chatId) {
        Chat chat = findOwnedChat(ownerId, chatId);
        chatRepository.delete(chat);
        chatListCache.evictAfterCommit(ownerId);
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
