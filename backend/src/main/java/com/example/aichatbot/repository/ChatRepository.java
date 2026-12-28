package com.example.aichatbot.repository;

import com.example.aichatbot.entity.Chat;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * Database access for {@link Chat} rows.
 *
 * <p>Owner checks are part of the query ({@code ...Owner_Id}) so a user can
 * never fetch another user's chat by guessing an id. The underscore in
 * {@code Owner_Id} makes the path {@code chat.owner.id} explicit.
 */
public interface ChatRepository extends JpaRepository<Chat, Long> {

    /**
     * Sidebar listing: the user's chats. The service passes a {@code Pageable} sorted
     * by {@code updatedAt DESC, id DESC} so the sort matches the composite index.
     */
    Page<Chat> findByOwner_Id(Long ownerId, Pageable pageable);

    Optional<Chat> findByIdAndOwner_Id(Long id, Long ownerId);

    boolean existsByIdAndOwner_Id(Long id, Long ownerId);
}
