-- ============================================================
-- AI Chatbot - MySQL 8.4 schema (Phase 2)
--
-- Executed automatically by the MySQL Docker container the first
-- time its data volume is initialised (see docker-compose.yml).
-- Hibernate runs with ddl-auto=validate, so this script is the
-- single source of truth for the database structure.
--
-- To re-run it locally: docker compose down -v ; docker compose up -d mysql
-- ============================================================

-- One row per registered user. `users` is used instead of `user`
-- because USER is a reserved keyword in many SQL dialects.
CREATE TABLE IF NOT EXISTS users (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    username      VARCHAR(50)  NOT NULL,
    email         VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role          VARCHAR(20)  NOT NULL DEFAULT 'USER',
    created_at    DATETIME(6)  NOT NULL,
    updated_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_users_username UNIQUE (username),
    CONSTRAINT uk_users_email    UNIQUE (email)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

-- One row per conversation. Deleting a user removes all of their chats.
CREATE TABLE IF NOT EXISTS chats (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    user_id    BIGINT       NOT NULL,
    title      VARCHAR(255) NOT NULL,
    created_at DATETIME(6)  NOT NULL,
    updated_at DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    -- Composite index also serves lookups by user_id alone (leftmost prefix)
    -- and the "my chats, newest first" query (WHERE user_id = ? ORDER BY updated_at DESC).
    KEY idx_chats_user_updated_at (user_id, updated_at),
    CONSTRAINT fk_chats_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

-- One row per message in a chat. Deleting a chat removes all of its messages.
CREATE TABLE IF NOT EXISTS messages (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    chat_id           BIGINT      NOT NULL,
    role              VARCHAR(20) NOT NULL,  -- USER, ASSISTANT, SYSTEM
    content           TEXT        NOT NULL,
    prompt_tokens     INT         NULL,      -- filled for ASSISTANT replies (Phase 5)
    completion_tokens INT         NULL,
    total_tokens      INT         NULL,
    created_at        DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    -- Serves "messages of a chat in chronological order" and the FK.
    KEY idx_messages_chat_created_at (chat_id, created_at),
    CONSTRAINT fk_messages_chat FOREIGN KEY (chat_id)
        REFERENCES chats (id) ON DELETE CASCADE,
    CONSTRAINT chk_messages_role CHECK (role IN ('USER', 'ASSISTANT', 'SYSTEM'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

-- Phase 6: idempotency records for POST /api/chats/{chatId}/messages.
-- One row per (user, Idempotency-Key) stores the original response so a retry
-- (network timeout, double click) replays it instead of calling OpenAI again.
-- Rows older than app.idempotency.retention are purged by a scheduled job.
CREATE TABLE IF NOT EXISTS idempotency_keys (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    user_id         BIGINT       NOT NULL,
    idempotency_key VARCHAR(100) NOT NULL,
    chat_id         BIGINT       NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,  -- SHA-256 of chatId + content; detects key reuse
    response_body   LONGTEXT     NOT NULL,  -- serialized SendMessageResponse returned on replay
    created_at      DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_idempotency_user_key UNIQUE (user_id, idempotency_key),
    KEY idx_idempotency_created_at (created_at),
    CONSTRAINT fk_idempotency_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;
