package com.example.aichatbot.repository;

import com.example.aichatbot.entity.Chat;
import com.example.aichatbot.entity.IdempotencyKey;
import com.example.aichatbot.entity.Message;
import com.example.aichatbot.entity.MessageRole;
import com.example.aichatbot.entity.Role;
import com.example.aichatbot.entity.User;
import com.example.aichatbot.support.TestInfrastructure;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Repository tests against a real MySQL 8.4 container (Testcontainers).
 *
 * <p>The schema comes from {@code schema.sql} and Hibernate runs with
 * {@code ddl-auto=validate}, so these tests also prove the entities match the
 * production schema. Each test runs in a rolled-back transaction.
 */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Tag("integration")
class RepositoryTest {

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TestInfrastructure::jdbcUrl);
        registry.add("spring.datasource.username", () -> TestInfrastructure.MYSQL_USERNAME);
        registry.add("spring.datasource.password", () -> TestInfrastructure.MYSQL_PASSWORD);
    }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * Other test classes (e.g. the full integration test) commit real rows to the
     * shared container. Deleting them inside this test's transaction gives every
     * test a clean view; the rollback at the end restores whatever was there.
     */
    @BeforeEach
    void clearTables() {
        jdbcTemplate.update("delete from idempotency_keys");
        jdbcTemplate.update("delete from messages");
        jdbcTemplate.update("delete from chats");
        jdbcTemplate.update("delete from users");
    }

    private User saveUser(String username, String email) {
        return userRepository.saveAndFlush(new User(username, email, "$2a$10$hash", Role.USER));
    }

    private Chat saveChat(User owner, String title) {
        return chatRepository.saveAndFlush(new Chat(owner, title));
    }

    private static String hash(char fill) {
        return String.valueOf(fill).repeat(64);
    }

    // ---- users ----

    @Test
    void userRepository_findsByUsernameEmailAndIdentifier() {
        User alice = saveUser("alice", "alice@example.com");
        entityManager.flush();
        entityManager.clear();

        assertThat(userRepository.findByUsername("alice"))
                .get().extracting(User::getId).isEqualTo(alice.getId());
        assertThat(userRepository.findByEmail("alice@example.com"))
                .get().extracting(User::getId).isEqualTo(alice.getId());
        assertThat(userRepository.findByUsernameOrEmail("alice", "alice")).isPresent();
        assertThat(userRepository.findByUsernameOrEmail("alice@example.com", "alice@example.com")).isPresent();
        assertThat(userRepository.findByUsernameOrEmail("nobody", "nobody@example.com")).isEmpty();
        assertThat(userRepository.existsByUsername("alice")).isTrue();
        assertThat(userRepository.existsByUsername("bob")).isFalse();
        assertThat(userRepository.existsByEmail("alice@example.com")).isTrue();
        assertThat(userRepository.existsByEmail("bob@example.com")).isFalse();
    }

    @Test
    void userRepository_rejectsDuplicateUsername() {
        saveUser("alice", "alice@example.com");

        assertThatThrownBy(() -> userRepository.saveAndFlush(
                new User("alice", "other@example.com", "$2a$10$hash", Role.USER)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void userRepository_rejectsDuplicateEmail() {
        saveUser("alice", "alice@example.com");

        assertThatThrownBy(() -> userRepository.saveAndFlush(
                new User("alice2", "alice@example.com", "$2a$10$hash", Role.USER)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- chats ----

    @Test
    void chatRepository_scopesQueriesToOwner() {
        User alice = saveUser("alice", "alice@example.com");
        User bob = saveUser("bob", "bob@example.com");
        Chat aliceChat = saveChat(alice, "Alice chat");
        Chat bobChat = saveChat(bob, "Bob chat");
        entityManager.flush();
        entityManager.clear();

        Page<Chat> alicePage = chatRepository.findByOwner_Id(alice.getId(), PageRequest.of(0, 20));
        assertThat(alicePage.getContent()).extracting(Chat::getId).containsExactly(aliceChat.getId());
        assertThat(chatRepository.findByIdAndOwner_Id(aliceChat.getId(), alice.getId())).isPresent();
        assertThat(chatRepository.findByIdAndOwner_Id(aliceChat.getId(), bob.getId())).isEmpty();
        assertThat(chatRepository.findByIdAndOwner_Id(bobChat.getId(), alice.getId())).isEmpty();
        assertThat(chatRepository.existsByIdAndOwner_Id(aliceChat.getId(), alice.getId())).isTrue();
        assertThat(chatRepository.existsByIdAndOwner_Id(aliceChat.getId(), bob.getId())).isFalse();
    }

    @Test
    void chatRepository_returnsChatsNewestFirstAndPaginates() {
        User alice = saveUser("alice", "alice@example.com");
        User bob = saveUser("bob", "bob@example.com");
        Chat first = saveChat(alice, "First");
        Chat second = saveChat(alice, "Second");
        Chat third = saveChat(alice, "Third");
        saveChat(bob, "Bob's chat");
        entityManager.flush();
        setChatUpdatedAt(first.getId(), LocalDateTime.of(2026, 1, 1, 10, 0));
        setChatUpdatedAt(second.getId(), LocalDateTime.of(2026, 1, 1, 12, 0));
        // Same updated_at as the second chat: the secondary id sort breaks the tie.
        setChatUpdatedAt(third.getId(), LocalDateTime.of(2026, 1, 1, 12, 0));
        entityManager.clear();

        Pageable newestFirst = PageRequest.of(0, 2,
                Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id")));
        Page<Chat> firstPage = chatRepository.findByOwner_Id(alice.getId(), newestFirst);
        assertThat(firstPage.getContent()).extracting(Chat::getId)
                .containsExactly(third.getId(), second.getId());
        assertThat(firstPage.getTotalElements()).isEqualTo(3);
        assertThat(firstPage.getTotalPages()).isEqualTo(2);

        Page<Chat> secondPage = chatRepository.findByOwner_Id(alice.getId(),
                PageRequest.of(1, 2, Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id"))));
        assertThat(secondPage.getContent()).extracting(Chat::getId).containsExactly(first.getId());
    }

    // ---- messages ----

    @Test
    void messageRepository_ordersChronologicallyAndStoresTokenUsage() {
        User alice = saveUser("alice", "alice@example.com");
        Chat chat = saveChat(alice, "Chat");
        Message m1 = messageRepository.saveAndFlush(new Message(chat, MessageRole.USER, "first"));
        Message m2 = new Message(chat, MessageRole.ASSISTANT, "second");
        m2.setTokenUsage(7, 11, 18);
        m2 = messageRepository.saveAndFlush(m2);
        Message m3 = messageRepository.saveAndFlush(new Message(chat, MessageRole.USER, "third"));
        Message m4 = messageRepository.saveAndFlush(new Message(chat, MessageRole.ASSISTANT, "fourth"));
        entityManager.flush();
        // Deliberately assign created_at so ordering by timestamp differs from ordering by id:
        // m3 and m4 share a timestamp, so their id tie-break keeps m3 before m4.
        setMessageCreatedAt(m1.getId(), LocalDateTime.of(2026, 1, 2, 10, 0));
        setMessageCreatedAt(m3.getId(), LocalDateTime.of(2026, 1, 2, 10, 1));
        setMessageCreatedAt(m4.getId(), LocalDateTime.of(2026, 1, 2, 10, 1));
        setMessageCreatedAt(m2.getId(), LocalDateTime.of(2026, 1, 2, 10, 2));
        entityManager.clear();

        List<Message> history = messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(chat.getId());
        assertThat(history).extracting(Message::getId)
                .containsExactly(m1.getId(), m3.getId(), m4.getId(), m2.getId());
        assertThat(history).extracting(Message::getContent)
                .containsExactly("first", "third", "fourth", "second");
        assertThat(history.get(0).getPromptTokens()).isNull();
        Message assistant = history.get(3);
        assertThat(assistant.getRole()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(assistant.getPromptTokens()).isEqualTo(7);
        assertThat(assistant.getCompletionTokens()).isEqualTo(11);
        assertThat(assistant.getTotalTokens()).isEqualTo(18);

        assertThat(messageRepository.countByChat_Id(chat.getId())).isEqualTo(4);

        Page<Message> page = messageRepository.findByChat_IdOrderByCreatedAtAscIdAsc(
                chat.getId(), PageRequest.of(0, 2));
        assertThat(page.getContent()).extracting(Message::getId).containsExactly(m1.getId(), m3.getId());
        assertThat(page.getTotalElements()).isEqualTo(4);

        assertThat(messageRepository.findByIdAndChat_Id(m2.getId(), chat.getId())).isPresent();
        assertThat(messageRepository.findByIdAndChat_Id(m2.getId(), chat.getId() + 999)).isEmpty();
    }

    // ---- cascade deletes ----

    @Test
    void deletingChatCascadesToMessages() {
        User alice = saveUser("alice", "alice@example.com");
        Chat chat = saveChat(alice, "Chat");
        messageRepository.saveAndFlush(new Message(chat, MessageRole.USER, "Hi"));
        messageRepository.saveAndFlush(new Message(chat, MessageRole.ASSISTANT, "Hello"));
        entityManager.flush();
        entityManager.clear();

        // Delete a freshly loaded chat, exactly like ChatService does.
        Chat managed = chatRepository.findById(chat.getId()).orElseThrow();
        chatRepository.delete(managed);
        entityManager.flush();
        entityManager.clear();

        assertThat(chatRepository.count()).isZero();
        assertThat(messageRepository.count()).isZero();
    }

    @Test
    void deletingUserCascadesToChatsMessagesAndIdempotencyKeys() {
        User alice = saveUser("alice", "alice@example.com");
        Chat chat = saveChat(alice, "Chat");
        messageRepository.saveAndFlush(new Message(chat, MessageRole.USER, "Hi"));
        idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "key-1", chat.getId(), hash('a'), "{\"chatId\":1}"));
        entityManager.flush();
        entityManager.clear();

        User managed = userRepository.findById(alice.getId()).orElseThrow();
        userRepository.delete(managed);
        entityManager.flush();
        entityManager.clear();

        assertThat(userRepository.count()).isZero();
        assertThat(chatRepository.count()).isZero();
        assertThat(messageRepository.count()).isZero();
        assertThat(idempotencyKeyRepository.count()).isZero();
    }

    // ---- idempotency keys ----

    @Test
    void idempotencyKeys_areScopedPerUser() {
        User alice = saveUser("alice", "alice@example.com");
        User bob = saveUser("bob", "bob@example.com");
        Chat chat = saveChat(alice, "Chat");
        idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "shared-key", chat.getId(), hash('a'), "{}"));
        idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(bob, "shared-key", chat.getId(), hash('b'), "{}"));
        entityManager.clear();

        assertThat(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(alice.getId(), "shared-key"))
                .get().extracting(IdempotencyKey::getRequestHash).isEqualTo(hash('a'));
        assertThat(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(bob.getId(), "shared-key"))
                .get().extracting(IdempotencyKey::getRequestHash).isEqualTo(hash('b'));
        assertThat(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(alice.getId(), "other-key")).isEmpty();
    }

    @Test
    void idempotencyKeyRepository_rejectsDuplicateUserAndKey() {
        User alice = saveUser("alice", "alice@example.com");
        Chat chat = saveChat(alice, "Chat");
        idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "key-1", chat.getId(), hash('a'), "{}"));

        assertThatThrownBy(() -> idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "key-1", chat.getId(), hash('c'), "{}")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deleteOlderThan_removesOnlyExpiredRows() {
        User alice = saveUser("alice", "alice@example.com");
        Chat chat = saveChat(alice, "Chat");
        IdempotencyKey oldKey = idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "old-key", chat.getId(), hash('a'), "{}"));
        IdempotencyKey freshKey = idempotencyKeyRepository.saveAndFlush(
                new IdempotencyKey(alice, "fresh-key", chat.getId(), hash('b'), "{}"));
        entityManager.flush();
        // created_at is @CreationTimestamp updatable=false, so back-date via SQL.
        jdbcTemplate.update("update idempotency_keys set created_at = ? where id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusHours(48)), oldKey.getId());
        jdbcTemplate.update("update idempotency_keys set created_at = ? where id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusHours(1)), freshKey.getId());
        entityManager.clear();

        int deleted = idempotencyKeyRepository.deleteOlderThan(LocalDateTime.now().minusHours(24));

        assertThat(deleted).isEqualTo(1);
        assertThat(idempotencyKeyRepository.count()).isEqualTo(1);
        assertThat(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(alice.getId(), "old-key")).isEmpty();
        assertThat(idempotencyKeyRepository.findByUser_IdAndIdempotencyKey(alice.getId(), "fresh-key")).isPresent();
    }

    private void setChatUpdatedAt(Long id, LocalDateTime updatedAt) {
        jdbcTemplate.update("update chats set updated_at = ? where id = ?",
                Timestamp.valueOf(updatedAt), id);
    }

    private void setMessageCreatedAt(Long id, LocalDateTime createdAt) {
        jdbcTemplate.update("update messages set created_at = ? where id = ?",
                Timestamp.valueOf(createdAt), id);
    }
}
