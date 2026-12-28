# Phase 4 - Chat & Message APIs (interview notes)

Phase 4 exposes the conversation data from Phase 2 over REST, protected by the JWT authentication from Phase 3. The AI answer itself is not generated yet - `POST /api/chats/{chatId}/messages` only persists the user message; Phase 5 plugs the OpenAI call into the same use case.

---

## 1. API surface

| Method | Path | Auth | Success | Errors |
|--------|------|------|---------|--------|
| `GET` | `/api/health` | public | `200 {"status":"UP",...}` | - |
| `POST` | `/api/chats` | Bearer | `201 ChatResponse` | `400` validation / malformed JSON, `401`, `415` wrong Content-Type |
| `GET` | `/api/chats?page=1&size=20` | Bearer | `200 PageResponse<ChatResponse>` | `400` page/size out of range, `401` |
| `GET` | `/api/chats/{chatId}` | Bearer | `200 ChatDetailResponse` | `400` non-numeric id, `401`, `404` unknown/foreign chat |
| `POST` | `/api/chats/{chatId}/messages` | Bearer | `201 MessageResponse` | `400` validation, `401`, `404` unknown/foreign chat |
| `DELETE` | `/api/chats/{chatId}` | Bearer | `204` no body | `400`, `401`, `404` unknown/foreign chat |

Controller: `ChatController` (thin - binds `@Valid` DTOs, reads `@AuthenticationPrincipal AppUserPrincipal`, returns DTOs/status codes). All logic and `@Transactional` boundaries live in `ChatService`.

Why a 1-based `page`? External APIs usually present pages as 1, 2, 3... while Spring's `PageRequest` is 0-based. The controller receives the 1-based number, the service converts (`PageRequest.of(page - 1, size)`) and the response echoes the 1-based `page`. Validation happens in the service (`BadRequestException` -> 400) so the controller stays free of conditionals.

`PageResponse` is our own envelope `{ content, page, size, totalElements, totalPages, last }` instead of returning Spring's `Page` JSON directly. Spring's `PageImpl` serialization is not a stable API contract (the warning `Serializing PageImpl instances as-is is not supported` exists for a reason); a dedicated record also makes the 0-based/1-based translation explicit.

---

## 2. Ownership checks - how one user is prevented from touching another user's chat

The classic vulnerability here is **IDOR** (Insecure Direct Object Reference): user B changes the `chatId` in the URL and reads/edits/deletes user A's chat.

Three rules make that impossible:

1. **The owner id always comes from the JWT principal**, never from the request body or a query parameter:
   `chatService.getChat(principal.getId(), chatId)`.
2. **Every single-chat query filters by owner in SQL**:
   `chatRepository.findByIdAndOwner_Id(chatId, ownerId)` -> `select ... from chats where id=? and user_id=?`.
   Lists use `findByOwner_Id(ownerId, pageable)`, so user B's sidebar simply cannot contain user A's chats.
3. **A foreign chat and a non-existent chat return the same `404 "Chat not found"`**.
   Returning `403` for "exists but not yours" would leak that the id exists (an enumeration oracle). The service maps both cases to `ResourceNotFoundException("Chat not found")`.

`ChatRepository.existsByIdAndOwner_Id` is also available for write-only operations that do not need the entity.

---

## 3. Ordering, timestamps and dirty checking

- Sidebar ordering: `Sort.by(desc("updatedAt"), desc("id"))`. The leading column matches the composite index `idx_chats_user_updated_at (user_id, updated_at)`, so MySQL can satisfy both the filter and the sort from the index. The `id DESC` tie-breaker keeps ordering deterministic when two chats share the same timestamp (common in tests / fast consecutive inserts).
- `created_at` / `updated_at` are filled by Hibernate `@CreationTimestamp` / `@UpdateTimestamp`.
- When a message is added, Hibernate would not touch the `chats` row by itself (the FK lives on `messages`). So `ChatService.sendMessage` calls `chat.touch()`, which sets `updatedAt = now()` on the managed entity. Dirty checking then flushes an `UPDATE chats SET updated_at = ... WHERE id = ?`, and the conversation jumps to the top of the sidebar.
  Alternative approaches: a `@Modifying` JPQL update, or a DB trigger. The entity method keeps the logic in the domain model and avoids an extra query.
- Transactions: read methods use `@Transactional(readOnly = true)` (lets the driver skip dirty checks and allows read-replica/optimization routing later); writes use `@Transactional`. `open-in-view` is `false`, so all lazy loading must happen inside the service transaction - the `GET /api/chats/{chatId}` detail loads the messages explicitly through `MessageRepository` and maps them to DTOs before returning.

---

## 4. Cascade delete

`deleteChat` loads the owned chat and calls `chatRepository.delete(chat)`.

Two mechanisms remove the messages:

1. **JPA**: `@OneToMany(mappedBy = "chat", cascade = ALL, orphanRemoval = true)` - Hibernate deletes child messages first, then the chat.
2. **Database**: `fk_messages_chat ... ON DELETE CASCADE` - even a raw `DELETE FROM chats WHERE id = ?` cleans up messages, so the schema protects itself if someone bypasses the app.

`POST /api/chats/{chatId}/messages` uses the inverse: it saves `new Message(chat, MessageRole.USER, content)` directly through `MessageRepository`, because the owning side of the relation is `Message.chat` (only the owning side writes the FK).

`saveAndFlush` is used for creates so `id`, `createdAt` are populated before mapping to the response.

---

## 5. Validation & error handling contract

Layers of defense:

| Layer | Example |
|-------|---------|
| Bean Validation on DTO records | `@NotBlank @Size(max = 4000)` on `SendMessageRequest.content`; `@Size(max = 255)` on title |
| Service-level validation | missing/blank title -> default `"New chat"`; content is trimmed; pagination bounds (`page >= 1`, `1 <= size <= 100`) -> `BadRequestException` |
| Database constraints | `NOT NULL`, `VARCHAR(255)` title, `CHECK` on `role`, FKs |

All errors use the same `ErrorResponse` JSON shape (`timestamp, status, error, message, path, fieldErrors`) from `GlobalExceptionHandler`:

- `MethodArgumentNotValidException` -> `400` with `fieldErrors` map (first message per field)
- `BadRequestException` -> `400` (service rules, e.g. `page=0`)
- `HttpMessageNotReadableException` -> `400` malformed JSON
- `MethodArgumentTypeMismatchException` -> `400` non-numeric `chatId` / `page`
- `HttpMediaTypeNotSupportedException` -> `415` wrong `Content-Type` (e.g. a form post to a JSON endpoint)
- `ResourceNotFoundException` -> `404`
- `DuplicateResourceException` / `DataIntegrityViolationException` -> `409`
- `AuthenticationException` -> `401`, `AccessDeniedException` -> `403`
- everything else -> `500` with a generic message (details only in server logs)

Interview story worth telling: a catch-all `@ExceptionHandler(Exception.class)` **also intercepts Spring MVC's own exceptions**. During Phase 4 verification a body-less PowerShell POST sent `Content-Type: application/x-www-form-urlencoded`, Spring threw `HttpMediaTypeNotSupportedException` (normally a 415), and our generic handler converted it to a 500. Lesson: every framework-level client error you expect to see must have its own handler before the catch-all, otherwise the catch-all silently downgrades 4xx into 5xx. (`@RestControllerAdvice` with the generic handler overrides `DefaultHandlerExceptionResolver` for those exception types.)

Boundary choices:
- Title blank -> default title (not an error): convenient for a "New chat" button.
- Message content blank -> `400` (not an error worth persisting).
- Title/content max lengths protect the DB columns and the future OpenAI token budget (`4000` chars).
- Unknown chat / foreign chat -> `404` (see section 2).

---

## 6. DTOs vs entities

Controllers never return entities:

- Entities are managed inside an open transaction; serializing them outside it causes `LazyInitializationException` (bidirectional `Chat <-> Message` would also recurse infinitely - Jackson would choke on `chat.messages[i].chat`).
- Persistence fields (e.g. `User.passwordHash`) must never leak.
- A DTO record is the explicit API contract: renaming a column does not break clients.
- Mapping happens in `ChatMapper` / `MessageMapper`: `MessageResponse` carries token counters that stay `null` for user messages and will be filled for assistant messages in Phase 5.

---

## 7. Q&A

**Q: Why is `GET /api/chats/{chatId}` not paginated for messages while the chat list is?**
Messages are loaded chronologically for a single conversation, usually dozens; pagination is needed for the unbounded collection (chats per user). If conversations grow into thousands of messages we would add cursor pagination on `(created_at, id)` (keyset pagination avoids the OFFSET cost of deep pages).

**Q: Why `findByOwner_Id` instead of `@Where`/Hibernate filters or row-level security?**
Explicit query methods are visible in code review and in the SQL they generate; ownership is part of the repository contract and easily unit-tested. `@Where` is invisible in method signatures and error-prone. DB row-level security is an additional layer for multi-tenant systems, not a replacement.

**Q: What happens if the user is deleted while their token is still valid?**
`JwtAuthenticationFilter` reloads the user each request (`AppUserDetailsService`) and rejects the request with 401 (`UsernameNotFoundException` -> cleared security context). Even if it did not, the FK would block inserts.

**Q: Why is `updated_at` changed by a new message rather than ordering by `max(messages.created_at)`?**
Denormalizing activity into `chats.updated_at` keeps the sidebar query a single indexed lookup on `(user_id, updated_at)`; computing `MAX(created_at)` per chat would require a join/group-by over all messages on every sidebar load.

**Q: Why does a message create return 201 with only the message, not the whole chat?**
The resource created is the message (`Location` could point to the chat detail). The client already holds the chat; Phase 5 will extend the response to include the assistant reply (or return both messages). Returning the minimal created resource keeps responses small.

**Q: What would you change for high read volume on the sidebar?**
Cache the first page of chats per user in Redis with eviction on create/delete/message-send (Phase 6), and/or use keyset pagination with `(updated_at, id)` instead of OFFSET.

**Q: Why validate `page`/`size` manually instead of `@Min`/`@Max` on `@RequestParam`?**
Method-parameter validation (`@Validated` on the controller) in Spring 6.1 throws `HandlerMethodValidationException`, whose structure needs its own mapping to produce the same `ErrorResponse` shape. Doing the two trivial bounds checks in the service produces a plain `BadRequestException` (400) and keeps pagination policy in one place. With many query params, switching to `@Validated` + a dedicated handler is reasonable.

**Q: How is the "foreign chat -> 404" behavior verified?**
An automated verification script (`backend/target/verify-phase4.ps1`, build folder - not committed) registers two users, creates chats and messages as user A, then as user B performs GET / POST message / DELETE on A's chat ids (all 404), checks B's list is empty, and checks directly in MySQL that A's rows are untouched. It also checks that deleting a chat removes its messages in the DB (0 rows left).
