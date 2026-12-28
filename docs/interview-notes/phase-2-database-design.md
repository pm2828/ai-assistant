# Interview Notes - Phase 2: Database Design & JPA

Schema: [`backend/src/main/resources/db/schema.sql`](../../backend/src/main/resources/db/schema.sql)
Entities: `backend/src/main/java/com/example/aichatbot/entity/`
Repositories: `backend/src/main/java/com/example/aichatbot/repository/`

## 1. Entity-relationship model

```mermaid
erDiagram
    USERS ||--o{ CHATS : owns
    CHATS ||--o{ MESSAGES : contains

    USERS {
        BIGINT id PK
        VARCHAR username UK
        VARCHAR email UK
        VARCHAR password_hash
        VARCHAR role
        DATETIME created_at
        DATETIME updated_at
    }
    CHATS {
        BIGINT id PK
        BIGINT user_id FK
        VARCHAR title
        DATETIME created_at
        DATETIME updated_at
    }
    MESSAGES {
        BIGINT id PK
        BIGINT chat_id FK
        VARCHAR role
        TEXT content
        INT prompt_tokens
        INT completion_tokens
        INT total_tokens
        DATETIME created_at
    }
```

Cardinality: one `user` has many `chats` (1:N); one `chat` has many `messages` (1:N).
Both relations are enforced twice: by the Hibernate mapping (`@ManyToOne` / `@OneToMany`)
and by real foreign keys with `ON DELETE CASCADE` in MySQL.

## 2. Keys & indexes

| Kind | Where | Why |
|------|-------|-----|
| Primary key (surrogate) | `id BIGINT AUTO_INCREMENT` on every table | Small, monotonic, index-friendly; no business meaning so it never changes. |
| Foreign key | `chats.user_id -> users.id`, `messages.chat_id -> chats.id` | Referential integrity; `ON DELETE CASCADE` removes children with the parent. |
| Unique key | `uk_users_username`, `uk_users_email` | Login identifiers must be unique; also serves lookups by that column. |
| Composite index | `idx_chats_user_updated_at (user_id, updated_at)` | Covers the sidebar query `WHERE user_id = ? ORDER BY updated_at DESC` and, via the leftmost prefix, lookups by `user_id` alone. |
| Composite index | `idx_messages_chat_created_at (chat_id, created_at)` | Covers `WHERE chat_id = ? ORDER BY created_at` (conversation history) and the FK check. |
| CHECK constraint | `chk_messages_role` | Defense in depth: only `USER`, `ASSISTANT`, `SYSTEM` can be stored. |

Talking points:

- **Surrogate vs natural key**: natural keys (email, username) change; INT/BIGINT PKs keep secondary indexes small.
- **Leftmost prefix rule**: `(user_id, updated_at)` also serves `WHERE user_id = ?`. Do not add a separate `(user_id)` index - it would be redundant.
- **Index selectivity / write cost**: every index slows down INSERT/UPDATE and uses disk; only add indexes that back real queries.
- **Covering index**: if a query only needs indexed columns MySQL answers from the index without reading the table.
- **Why `users`, not `user`**: `USER` is a reserved word in SQL and `user` causes quoting pain.
- **Why `VARCHAR(20)` + CHECK instead of MySQL native `ENUM`**: adding a new role is a metadata-only change, not an `ALTER TABLE`; the value is portable to other databases.
- **`DATETIME(6)`**: microsecond precision avoids ordering ties; range is wider than `TIMESTAMP` (which ends in 2038 on some engines); UTC is used everywhere (`serverTimezone=UTC`).
- **`utf8mb4`**: full Unicode including emoji in chat messages.
- **`TEXT` for content**: 64 KB; token counters are nullable because only assistant messages carry them.

## 3. Relationships in JPA

- **Owning side** is always the `@ManyToOne` side (`Chat.owner`, `Message.chat`) because that is the table holding the FK column. `mappedBy = "chat"` on `Chat.messages` marks the inverse side.
- **No `User.chats` collection**: the sidebar queries chats through `ChatRepository`. Keeping the association single-directional also prevents accidental loading of a huge collection.
- **`cascade = ALL, orphanRemoval = true`** on `Chat.messages`: deleting a `Chat` through JPA deletes its messages in the same transaction. The SQL `ON DELETE CASCADE` is the safety net when rows are deleted outside JPA.
- **`@OrderBy("createdAt ASC, id ASC")`**: deterministic history order; `id` breaks ties on equal timestamps.
- **Helper method `Chat.addMessage`** keeps both sides of the in-memory relationship consistent (no `addMessage` on the inverse side that forgets to set `chat`).
- **Ownership checks in queries**: `findByIdAndOwner_Id(chatId, userId)` returns empty for someone else's chat - the query itself enforces isolation, so a missed `if` cannot leak data.

## 4. Lazy vs eager loading

| Mapping | JPA default | Used here | Reason |
|---------|-------------|-----------|--------|
| `@ManyToOne` | EAGER | `LAZY` | A message list should not load the chat and the user for every row. |
| `@OneToMany` | LAZY | `LAZY` | Chats can have hundreds of messages; load only when needed. |

- **N+1 problem**: loading N chats and then calling `chat.getOwner().getUsername()` triggers N+1 additional SELECTs. Fixes: `JOIN FETCH`, `@EntityGraph`, DTO projections, or `@BatchSize`.
- **`LazyInitializationException`**: a lazy proxy can only be initialised while the session is open. Because `spring.jpa.open-in-view: false`, all access to lazy associations must happen inside the `@Transactional` service method, or data must be mapped to DTOs there.
- **`open-in-view: false`** is the production default we want: no DB connection is held open while rendering, and lazy-loading bugs surface during tests instead of in production.

## 5. Transactions

- Declared at the **service layer** with `@Transactional`; controllers and repositories do not own transactions.
- `@Transactional(readOnly = true)` for queries: Hibernate skips dirty checking and MySQL can use a read-only connection.
- **Rollback rules**: Spring rolls back on unchecked (`RuntimeException`, `Error`) exceptions; checked exceptions do not roll back unless `rollbackFor` is set.
- **Propagation `REQUIRED` (default)**: joining an outer transaction - chat title update + message insert + token update commit together or not at all.
- **Self-invocation pitfall**: calling a `@Transactional` method on `this` bypasses the Spring proxy, so no transaction starts.
- Keep transactions short: do not call external APIs (OpenAI) inside a long DB transaction; persist input, call the client, then open a short transaction for the reply (Phase 5).
- **Concurrency**: MySQL `REPEATABLE READ` (default) + `SELECT ... FOR UPDATE` or optimistic `@Version` if concurrent updates to the same chat matter.

## 6. Pagination

- `JpaRepository` gives `Page<T>` (content + `totalElements` + `totalPages`): **2 queries** - data + `COUNT`.
- `Slice<T>`: content + `hasNext`, **1 query** (fetch `size + 1`). Use it for infinite scroll.
- `List<T>`: no metadata.
- `Pageable` (`PageRequest.of(page, size, Sort.by(...))`) is **0-based** on the server; REST APIs usually expose a 1-based `page` query param and subtract 1 in the controller.
- Always pass a `Sort` bound to an indexed column with a tie-breaker (`updated_at DESC, id DESC`) - offset pagination over an unstable sort can repeat or skip rows.
- **Deep offset cost**: `LIMIT 100000, 20` still scans 100000 rows. For very large lists use **keyset pagination**: `WHERE (updated_at, id) < (:lastUpdatedAt, :lastId) ORDER BY updated_at DESC, id DESC LIMIT 20`.
- Cap `size` (e.g. max 100) so a client cannot request 1,000,000 rows.

## 7. Schema ownership (no `ddl-auto: update`)

| `ddl-auto` | Behaviour | Verdict |
|------------|-----------|---------|
| `create` / `create-drop` | drops and recreates tables | tests only |
| `update` | Hibernate alters tables on startup | never in production - unchecked, non-reviewable DDL |
| `validate` | checks entities match the existing tables; fails fast if not | **used here** |
| `none` | no checks | hides mismatches |

Our schema lives in `db/schema.sql`, mounted into MySQL's `/docker-entrypoint-initdb.d/`
and executed on the first start of an empty volume. Reviewable, versioned, identical everywhere.

**Mapping details for `validate`**: Hibernate 6 maps Java enums to MySQL native ENUM and
`String` to `varchar` by default. To match explicit `VARCHAR` / `TEXT` columns we add
`@JdbcTypeCode(SqlTypes.VARCHAR)` on enum fields and `@JdbcTypeCode(SqlTypes.LONGVARCHAR)`
on `content`.

## 8. Likely interview questions

1. **Why a surrogate primary key?** Stable, compact, index-friendly; business keys change.
2. **Why is `(user_id, updated_at)` indexed instead of `updated_at` alone?** The query filters on `user_id` first; the index is filtered by the leading column then sorted for free.
3. **What does `ON DELETE CASCADE` on the FK do?** Database deletes child rows automatically when the parent is deleted.
4. **JPA cascade vs DB cascade?** JPA cascade only works when deletes go through the persistence context; DB cascade is enforced for every SQL statement.
5. **Why LAZY everywhere?** Avoid loading data that is not needed; prevents accidental memory bloat.
6. **What is the N+1 problem and how do you fix it?** One query per association; fix with join fetch / `@EntityGraph` / DTO projections.
7. **What does `@Transactional(readOnly = true)` optimise?** Skips dirty checking, may hint read-only connection.
8. **When does `@Transactional` roll back?** On unchecked exceptions by default; checked exceptions require `rollbackFor`.
9. **`Page` vs `Slice`?** `Page` runs a COUNT query for total elements; `Slice` only checks for more rows.
10. **Why is offset pagination slow for big offsets?** The database scans and discards all skipped rows; use keyset pagination.
11. **Why is `ddl-auto: update` dangerous?** Uncontrolled schema changes on startup, no migration history, typos drop data silently.
12. **Why `open-in-view: false`?** Do not hold a DB connection open during view rendering; forces explicit transaction boundaries.
