package com.example.aichatbot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * Stored result of an idempotent message send, mapped to {@code idempotency_keys}.
 *
 * <p>One row per {@code (user, Idempotency-Key)}: it holds a hash of the original
 * request (to detect the same key used for a different request) and the
 * serialized {@code SendMessageResponse} that is replayed on retries without
 * calling OpenAI again or inserting duplicate messages.
 */
@Entity
@Table(name = "idempotency_keys",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_idempotency_user_key", columnNames = {"user_id", "idempotency_key"})
        },
        indexes = {
                @Index(name = "idx_idempotency_created_at", columnList = "created_at")
        })
public class IdempotencyKey {

    /** Maximum accepted {@code Idempotency-Key} header length. */
    public static final int MAX_KEY_LENGTH = 100;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_idempotency_user"))
    private User user;

    @Column(name = "idempotency_key", nullable = false, length = MAX_KEY_LENGTH)
    private String idempotencyKey;

    @Column(name = "chat_id", nullable = false)
    private Long chatId;

    /** SHA-256 hex of the request (chat id + message content). */
    @Column(name = "request_hash", nullable = false, length = 64)
    private String requestHash;

    /**
     * Serialized JSON of {@code SendMessageResponse}. Stored as MySQL LONGTEXT and
     * mapped to LONGVARCHAR so Hibernate schema validation agrees with the column.
     */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_body", nullable = false, columnDefinition = "LONGTEXT")
    private String responseBody;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** Required by JPA. */
    protected IdempotencyKey() {
    }

    public IdempotencyKey(User user, String idempotencyKey, Long chatId, String requestHash, String responseBody) {
        this.user = user;
        this.idempotencyKey = idempotencyKey;
        this.chatId = chatId;
        this.requestHash = requestHash;
        this.responseBody = responseBody;
    }

    public Long getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public Long getChatId() {
        return chatId;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public String getResponseBody() {
        return responseBody;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
