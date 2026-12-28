package com.example.aichatbot.entity;

import jakarta.persistence.CascadeType;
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
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Conversation owned by a {@link User}, mapped to the {@code chats} table.
 *
 * <p>The {@code user} association is LAZY: most queries only need the chat row
 * (for example the sidebar listing), so the owning user is not loaded unless
 * {@code getOwner()} is called inside a transaction.
 */
@Entity
@Table(name = "chats", indexes = {
        @Index(name = "idx_chats_user_updated_at", columnList = "user_id, updated_at")
})
public class Chat {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_chats_user"))
    private User owner;

    @Column(name = "title", nullable = false, length = 255)
    private String title;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /**
     * Messages of this chat, oldest first. LAZY and only used when the whole
     * conversation is loaded; the repository has dedicated queries otherwise.
     */
    @OneToMany(mappedBy = "chat", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC, id ASC")
    private List<Message> messages = new ArrayList<>();

    /** Required by JPA. */
    protected Chat() {
    }

    public Chat(User owner, String title) {
        this.owner = owner;
        this.title = title;
    }

    public Long getId() {
        return id;
    }

    public User getOwner() {
        return owner;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public void addMessage(Message message) {
        messages.add(message);
        message.setChat(this);
    }

    /**
     * Marks the chat as recently active so it moves to the top of the owner's
     * sidebar after a new message. Changing {@code updatedAt} makes the managed
     * entity dirty; Hibernate's {@code @UpdateTimestamp} then writes the UPDATE.
     */
    public void touch() {
        this.updatedAt = LocalDateTime.now();
    }
}
