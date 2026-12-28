package com.example.aichatbot.repository;

import com.example.aichatbot.entity.Message;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * Database access for {@link Message} rows.
 *
 * <p>Messages are ordered by {@code createdAt, id} - {@code id} breaks ties
 * when two messages are inserted within the same microsecond.
 */
public interface MessageRepository extends JpaRepository<Message, Long> {

    /** Full history of a chat in chronological order (sent to OpenAI as context). */
    List<Message> findByChat_IdOrderByCreatedAtAscIdAsc(Long chatId);

    /** Same query paginated, for long conversations in the UI. */
    Page<Message> findByChat_IdOrderByCreatedAtAscIdAsc(Long chatId, Pageable pageable);

    Optional<Message> findByIdAndChat_Id(Long id, Long chatId);

    long countByChat_Id(Long chatId);
}
