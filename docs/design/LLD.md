# Low-Level Design (LLD) - AI Chatbot backend and frontend

Phase 12 design document. It documents the system **as built in Phases 1-11** at class, component and
sequence level. Every class name, method, column and config key below exists in the repository;
file paths are relative to the repo root. Architectural targets that are not built (async pipeline,
outbox, graceful shutdown config) are marked **roadmap** and live in [`HLD.md`](HLD.md).

- High-level design: [`HLD.md`](HLD.md) (scaling, capacity, bottlenecks)
- Interview notes: [`../interview-notes/phase-12-system-design.md`](../interview-notes/phase-12-system-design.md)

---

## 1. Backend module map

Base package `com.example.aichatbot` under `backend/src/main/java/`.

| Package | Key classes | Responsibility |
|---------|-------------|----------------|
| `controller` | `AuthController`, `ChatController`, `AdminController`, `HealthController` | HTTP binding, validation trigger, status codes only |
| `service` | `AuthService`, `ChatService`, `MessageService`, `ChatListCache`, `SendRateLimiter`, `IdempotencyCleanupJob` | Business rules, transaction boundaries, ownership, cache and rate-limit policy |
| `repository` | `UserRepository`, `ChatRepository`, `MessageRepository`, `IdempotencyKeyRepository` | Spring Data JPA; derived queries incl. ownership-scoped `...Owner_Id` |
| `entity` | `User`, `Chat`, `Message`, `IdempotencyKey`, `Role`, `MessageRole` | JPA mapping of `db/schema.sql` (`ddl-auto=validate`) |
| `dto` | `AuthResponse`, `ChatDetailResponse`, `ChatResponse`, `CreateChatRequest`, `HealthResponse`, `LoginRequest`, `MessageResponse`, `PageResponse`, `RegisterRequest`, `SendMessageRequest`, `SendMessageResponse`, `UserResponse` | API contract (Java records + Bean Validation) |
| `mapper` | `UserMapper`, `ChatMapper`, `MessageMapper` | Entity -> DTO conversion (entities are never returned) |
| `client` | `AiClient`, `AiMessage`, `AiCompletion`, `OpenAIClient`, `ResilientAiClient` | Provider abstraction (Strategy), HTTP adapter, resilience decorator |
| `analytics` | `UsageEventPublisher`, `UsageEvent`, `LogUsageEventPublisher`, `SqsUsageEventPublisher` | Best-effort usage events (log or SQS) |
| `config` | `OpenAIConfig`, `ResilienceProperties`, `ResilienceConfig`, `CacheProperties`, `RateLimitProperties`, `IdempotencyProperties`, `CorsProperties`, `JwtProperties`, `AnalyticsProperties`, `AsyncConfig`, `SchedulingConfig` | `@ConfigurationProperties` binding and bean wiring |
| `security` | `SecurityConfig`, `JwtService`, `JwtAuthenticationFilter`, `AppUserDetailsService`, `AppUserPrincipal`, `RestAuthenticationEntryPoint`, `RestAccessDeniedHandler` | Stateless JWT filter chain, 401/403 JSON handlers |
| `exception` | `GlobalExceptionHandler`, `ErrorResponse`, `ResourceNotFoundException`, `BadRequestException`, `DuplicateResourceException`, `IdempotencyConflictException`, `RateLimitExceededException`, `AiProviderException`, `RetryableAiProviderException` | One error shape for every failure |

Component view (runtime call relationships):

```mermaid
flowchart LR
    subgraph HTTP[HTTP layer]
        AUTH[AuthController]
        CHAT[ChatController]
        HEALTH[HealthController]
        FLT[JwtAuthenticationFilter]
        GEH[GlobalExceptionHandler]
    end
    subgraph SVC[Service layer]
        AS[AuthService]
        CS[ChatService]
        MS[MessageService]
        CLC[ChatListCache]
        SRL[SendRateLimiter]
        CLJ[IdempotencyCleanupJob]
    end
    subgraph CL[Client / analytics]
        RAC[ResilientAiClient @Primary]
        OAC[OpenAIClient]
        UEP[UsageEventPublisher]
    end
    subgraph DATA[Data]
        REPO[Repositories]
        MYSQL[(MySQL)]
        REDIS[(Redis)]
        SQS[[SQS]]
    end
    OAI[OpenAI Responses API]
    FLT --> PM[JwtService + AppUserDetailsService]
    AUTH --> AS
    CHAT --> CS
    CHAT --> MS
    AS --> REPO
    CS --> REPO
    CS --> CLC
    MS --> REPO
    MS --> SRL
    MS --> CLC
    MS --> RAC
    MS --> UEP
    RAC --> OAC --> OAI
    UEP --> SQS
    CLC --> REDIS
    SRL --> REDIS
    CLJ --> REPO
    REPO --> MYSQL
    HTTP --> GEH
```

---

## 2. Domain model and database schema

Source of truth: [`backend/src/main/resources/db/schema.sql`](../../backend/src/main/resources/db/schema.sql).
Hibernate runs with `ddl-auto=validate` and `open-in-view=false` (no lazy loading in controllers).

```mermaid
erDiagram
    USERS ||--o{ CHATS : owns
    USERS ||--o{ IDEMPOTENCY_KEYS : stores
    CHATS ||--o{ MESSAGES : contains
    USERS {
        bigint id PK
        varchar username UK
        varchar email UK
        varchar password_hash
        varchar role
        datetime created_at
        datetime updated_at
    }
    CHATS {
        bigint id PK
        bigint user_id FK
        varchar title
        datetime created_at
        datetime updated_at
    }
    MESSAGES {
        bigint id PK
        bigint chat_id FK
        varchar role
        text content
        int prompt_tokens
        int completion_tokens
        int total_tokens
        datetime created_at
    }
    IDEMPOTENCY_KEYS {
        bigint id PK
        bigint user_id FK
        varchar idempotency_key
        bigint chat_id
        varchar request_hash
        longtext response_body
        datetime created_at
    }
```

Constraints and indexes (from `schema.sql`):

| Table | Constraint / index | Design reason |
|-------|--------------------|---------------|
| `users` | `uk_users_username`, `uk_users_email` | Uniqueness enforced by the DB even under concurrent registration |
| `chats` | FK `user_id` -> `users(id)` ON DELETE CASCADE; `idx_chats_user_updated_at (user_id, updated_at)` | Sidebar query `WHERE user_id = ? ORDER BY updated_at DESC, id DESC` matches the index; deleting a user removes chats |
| `messages` | FK `chat_id` -> `chats(id)` ON DELETE CASCADE; `idx_messages_chat_created_at (chat_id, created_at)`; `CHECK role IN ('USER','ASSISTANT','SYSTEM')` | Chronological history; title snapshot ordering; token columns nullable (only assistant rows have them) |
| `idempotency_keys` | `uk_idempotency_user_key (user_id, idempotency_key)`; `idx_idempotency_created_at`; FK `user_id` CASCADE | Unique constraint is the concurrency arbiter for retries; created_at index serves the daily purge |

Entity notes: `Chat` has LAZY `owner` and LAZY `messages` (`@OrderBy("createdAt ASC, id ASC")`,
`orphanRemoval`); `Chat.touch()` sets `updatedAt` so Hibernate flushes an UPDATE that moves the chat to
the top of the sidebar. `Message` maps `TEXT` as `LONGVARCHAR` and `IdempotencyKey.responseBody` as
`LONGTEXT` so validation matches MySQL. `User` has no `chats` collection on purpose (a user lookup
never drags thousands of chats into memory).

---

## 3. Class design

### 3.1 Chat and message core

```mermaid
classDiagram
    class ChatController {
        -ChatService chatService
        -MessageService messageService
        +createChat(principal, request) ChatResponse
        +listChats(principal, page, size) PageResponse
        +getChat(principal, chatId) ChatDetailResponse
        +sendMessage(principal, chatId, idempotencyKey, request) SendMessageResponse
        +deleteChat(principal, chatId) void
    }
    class ChatService {
        -ChatRepository chatRepository
        -MessageRepository messageRepository
        -UserRepository userRepository
        -ChatMapper chatMapper
        -MessageMapper messageMapper
        -ChatListCache chatListCache
        +listChats(ownerId, page, size) PageResponse
        +createChat(ownerId, request) ChatResponse
        +getChat(ownerId, chatId) ChatDetailResponse
        +deleteChat(ownerId, chatId) void
    }
    class MessageService {
        -ChatRepository chatRepository
        -MessageRepository messageRepository
        -IdempotencyKeyRepository idempotencyKeyRepository
        -UserRepository userRepository
        -MessageMapper messageMapper
        -AiClient aiClient
        -OpenAIConfig openAIConfig
        -SendRateLimiter sendRateLimiter
        -ChatListCache chatListCache
        -UsageEventPublisher usageEventPublisher
        -ObjectMapper objectMapper
        -TransactionTemplate transactionTemplate
        +sendMessage(ownerId, chatId, request, idempotencyKeyHeader) SendMessageResponse
        -persistExchange(...) SendMessageResponse
        -buildHistory(chatId, pendingContent) List~AiMessage~
        -replay(stored, requestHash) SendMessageResponse
        -publishUsageEvent(userId, response) void
    }
    class AiClient {
        <<interface>>
        +createReply(conversation) AiCompletion
    }
    class ResilientAiClient {
        -OpenAIClient openAIClient
        -CircuitBreaker circuitBreaker
        -Retry retry
        -RateLimiter rateLimiter
        -Bulkhead bulkhead
        +createReply(conversation) AiCompletion
    }
    class OpenAIClient {
        -OpenAIConfig config
        -RestClient restClient
        +createReply(conversation) AiCompletion
    }
    class ChatListCache {
        -StringRedisTemplate redis
        -ObjectMapper objectMapper
        -CacheProperties cacheProperties
        +get(userId) Optional
        +put(userId, page) void
        +evict(userId) void
        +evictAfterCommit(userId) void
    }
    class SendRateLimiter {
        -StringRedisTemplate redis
        -RateLimitProperties properties
        +checkSendAllowed(userId) void
    }
    class UsageEventPublisher {
        <<interface>>
        +publish(event) void
    }
    class LogUsageEventPublisher
    class SqsUsageEventPublisher
    class ChatRepository {
        <<interface>>
        +findByOwner_Id(ownerId, pageable) Page
        +findByIdAndOwner_Id(id, ownerId) Optional
        +existsByIdAndOwner_Id(id, ownerId) boolean
    }
    class MessageRepository {
        <<interface>>
        +findByChat_IdOrderByCreatedAtAscIdAsc(chatId) List
    }
    class IdempotencyKeyRepository {
        <<interface>>
        +findByUser_IdAndIdempotencyKey(userId, key) Optional
        +deleteOlderThan(cutoff) int
    }
    ChatController --> ChatService
    ChatController --> MessageService
    ChatService --> ChatRepository
    ChatService --> MessageRepository
    ChatService --> ChatListCache
    MessageService --> ChatRepository
    MessageService --> MessageRepository
    MessageService --> IdempotencyKeyRepository
    MessageService --> SendRateLimiter
    MessageService --> ChatListCache
    MessageService --> UsageEventPublisher
    MessageService --> AiClient
    AiClient <|.. ResilientAiClient
    AiClient <|.. OpenAIClient
    ResilientAiClient o-- OpenAIClient
    UsageEventPublisher <|.. LogUsageEventPublisher
    UsageEventPublisher <|.. SqsUsageEventPublisher
```

Key method contracts:

- `MessageService.sendMessage(ownerId, chatId, request, idempotencyKeyHeader)` - one public entry
  point; returns both persisted messages; all reliability logic lives here (Section 5).
- `ChatService.listChats(ownerId, page, size)` - validates `page >= 1`, `1 <= size <= 100`; caches
  only `page == 1 && size == 20`; not `@Transactional` (single query, cache calls outside a JDBC
  connection).
- `ChatListCache.evictAfterCommit(userId)` - registers a `TransactionSynchronization.afterCommit`
  callback when a transaction is active, otherwise evicts immediately.
- `SendRateLimiter.checkSendAllowed(userId)` - one Redis Lua call (`INCR`, first `EXPIRE` 70 s);
  throws `RateLimitExceededException` with seconds to the next minute; fail-open on Redis errors.
- `IdempotencyCleanupJob.purgeExpiredKeys()` - `@Scheduled(cron = "${app.idempotency.cleanup-cron:0 0 3 * * *}")`,
  `@Transactional`, single `deleteOlderThan(now - retention)`.

### 3.2 Security, auth and error handling

```mermaid
classDiagram
    class AuthController {
        -AuthService authService
        +register(request) UserResponse
        +login(request) AuthResponse
        +me(principal) UserResponse
    }
    class AuthService {
        -UserRepository userRepository
        -PasswordEncoder passwordEncoder
        -AuthenticationManager authenticationManager
        -JwtService jwtService
        -UserMapper userMapper
        +register(request) UserResponse
        +login(request) AuthResponse
        +getCurrentUser(userId) UserResponse
    }
    class JwtService {
        -JwtProperties properties
        +generateToken(user) String
        +parseToken(token) Claims
        +isTokenValid(claims, userDetails) boolean
        +expirationSeconds() long
    }
    class JwtAuthenticationFilter {
        -JwtService jwtService
        -AppUserDetailsService userDetailsService
        -ObjectMapper objectMapper
        #doFilterInternal(request, response, chain) void
    }
    class AppUserDetailsService {
        -UserRepository userRepository
        +loadUserByUsername(usernameOrEmail) UserDetails
    }
    class SecurityConfig {
        +passwordEncoder() PasswordEncoder
        +authenticationManager(configuration) AuthenticationManager
        +securityFilterChain(...) SecurityFilterChain
        +corsConfigurationSource(corsProperties) CorsConfigurationSource
    }
    class AppUserPrincipal {
        -Long id
        -String username
        -String password
        -Role role
        +getId() Long
        +getAuthorities() Collection
    }
    class GlobalExceptionHandler {
        +handleValidation(ex, request) ResponseEntity
        +handleNotFound(ex, request) ResponseEntity
        +handleRateLimitExceeded(ex, request) ResponseEntity
        +handleBackingServiceUnavailable(ex, request) ResponseEntity
        +handleAiProvider(ex, request) ResponseEntity
        +handleAuthentication(ex, request) ResponseEntity
        +handleUnexpected(ex, request) ResponseEntity
    }
    AuthController --> AuthService
    AuthService --> UserRepository
    AuthService ..> AppUserDetailsService : via AuthenticationManager
    AuthService --> JwtService
    AuthService --> UserMapper
    JwtAuthenticationFilter --> JwtService
    JwtAuthenticationFilter --> AppUserDetailsService
    SecurityConfig --> JwtAuthenticationFilter
    AppUserDetailsService --> AppUserPrincipal
```

Security chain facts: stateless sessions, CSRF disabled (no cookie session), CORS from
`CorsProperties` (allowed headers include `Idempotency-Key`, exposed headers `Authorization` and
`Retry-After`), public routes `OPTIONS /**`, `/api/auth/register`, `/api/auth/login`, `/api/health`,
`/actuator/health`, `/actuator/info`, `/error`; everything else authenticated; `JwtAuthenticationFilter`
runs before `UsernamePasswordAuthenticationFilter`. The filter parses the HS256 token
(`iss=ai-chatbot`, `sub=username`, `uid`, `role`), **then loads the user from MySQL on every
request** (`AppUserDetailsService.loadUserByUsername`) so deleted users are rejected and role
changes apply immediately - one indexed lookup per authenticated request. Invalid tokens leave the
request anonymous (401 from the entry point); a database failure during verification returns 503
from the filter itself instead of a misleading 401.

`AuthService.register` trims username, lowercases email, pre-checks `existsByUsername` /
`existsByEmail` and maps a `DataIntegrityViolationException` (concurrent duplicate) to 409.
`AuthService.login` delegates credential verification to `AuthenticationManager` (BCrypt) and signs
a 15-minute token. `JwtService` uses an ephemeral dev key with a warning when `JWT_SECRET` is
blank and requires a key of at least 32 bytes.

---

## 4. Sequence diagrams

### 4.1 Register and login

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant AC as AuthController
    participant AS as AuthService
    participant UR as UserRepository
    participant PE as PasswordEncoder
    participant AM as AuthenticationManager
    participant UDS as AppUserDetailsService
    participant JS as JwtService
    C->>AC: POST /api/auth/register
    AC->>AS: register(request)
    AS->>AS: trim username, lowercase email
    AS->>UR: existsByUsername / existsByEmail
    alt duplicate
        AS-->>AC: DuplicateResourceException
        AC-->>C: 409 Conflict
    else new account
        AS->>PE: encode(password) BCrypt
        AS->>UR: saveAndFlush(user with Role.USER)
        Note over UR: unique index race -> DataIntegrityViolationException mapped to 409
        AS-->>AC: UserResponse
        AC-->>C: 201 Created
    end
    C->>AC: POST /api/auth/login
    AC->>AS: login(request)
    AS->>AM: authenticate(usernameOrEmail, password)
    AM->>UDS: loadUserByUsername
    UDS->>UR: findByUsernameOrEmail(identifier, identifier)
    UR-->>UDS: User
    UDS-->>AM: AppUserPrincipal
    AM->>AM: BCrypt verify
    alt credentials invalid
        AM-->>AS: BadCredentialsException
        AS-->>AC: AuthenticationException -> 401 Invalid username/email or password
    else valid
        AM-->>AS: Authentication
        AS->>UR: findById(principal.id)
        AS->>JS: generateToken(user)
        JS-->>AS: HS256 JWT exp 15m
        AS-->>AC: AuthResponse(accessToken, Bearer, expiresIn, user)
        AC-->>C: 200 OK
    end
    Note over AS,UR: MySQL unreachable during login is wrapped as InternalAuthenticationServiceException -> handler returns 503, not 401
```

### 4.2 Send message - the critical path

```mermaid
sequenceDiagram
    autonumber
    actor C as Browser
    participant CC as ChatController
    participant MS as MessageService
    participant TX as TransactionTemplate
    participant CR as ChatRepository
    participant IKR as IdempotencyKeyRepository
    participant MR as MessageRepository
    participant SRL as SendRateLimiter
    participant RAC as ResilientAiClient
    participant OAC as OpenAIClient
    participant OAI as OpenAI
    participant CLC as ChatListCache
    participant UEP as UsageEventPublisher
    C->>CC: POST /api/chats/chatId/messages + Idempotency-Key header
    CC->>MS: sendMessage(ownerId, chatId, request, key)
    MS->>MS: trim content, normalize key max 100, requestHash = sha256(chatId + content)
    rect rgb(238, 242, 255)
    Note over MS,MR: TX1 short reads, no provider call
    MS->>TX: execute
    TX->>CR: findByIdAndOwner_Id(chatId, ownerId)
    alt chat missing or foreign
        CR-->>TX: empty -> ResourceNotFoundException
        TX-->>CC: 404 Chat not found
    end
    alt key present and idempotency row exists
        TX->>IKR: findByUser_IdAndIdempotencyKey(ownerId, key)
        alt request hash matches
            TX-->>MS: SendPlan.replay(stored JSON response)
            MS-->>CC: replayed SendMessageResponse
            CC-->>C: 201 Created - no provider call, no quota, no usage event
        else request hash differs
            TX-->>MS: IdempotencyConflictException
            MS-->>CC: 409 Conflict
        end
    else proceed with a new turn
        TX->>MR: findByChat_IdOrderByCreatedAtAscIdAsc(chatId)
        TX->>TX: append pending user message, keep last maxHistoryMessages 20
        TX-->>MS: SendPlan.proceed(history snapshot)
    end
    end
    MS->>SRL: checkSendAllowed(ownerId)
    alt counter over 30 per minute
        SRL-->>MS: RateLimitExceededException
        MS-->>CC: 429 Too Many Requests + Retry-After
    else Redis unavailable
        SRL-->>MS: fail-open allow with warning
    end
    Note over MS,OAI: Provider call runs outside any DB transaction
    MS->>RAC: createReply(history)
    loop Retry wraps CB wraps RateLimiter wraps Bulkhead wraps OpenAIClient
        RAC->>OAC: createReply(history) one attempt
        OAC->>OAI: POST /responses model, instructions, input, store=false
        alt 200 with output_text
            OAI-->>OAC: output + usage tokens
            OAC-->>RAC: AiCompletion
        else 429/5xx/timeout
            OAI-->>OAC: error
            OAC-->>RAC: RetryableAiProviderException
            Note over RAC: backoff 300-2000ms or Retry-After cap 5s, up to 3 attempts
        else other 4xx or bad payload
            OAC-->>RAC: AiProviderException 502 no retry
        end
    end
    RAC-->>MS: AiCompletion
    rect rgb(236, 253, 245)
    Note over MS,IKR: TX2 atomic persist, short
    MS->>TX: execute persistExchange(...)
    TX->>CR: findByIdAndOwner_Id re-check
    TX->>MR: saveAndFlush user message
    TX->>MR: saveAndFlush assistant message with token usage
    TX->>CR: chat.touch() -> UPDATE chats.updated_at
    opt key present
        TX->>IKR: saveAndFlush idempotency row with JSON of SendMessageResponse
    end
    TX-->>MS: SendMessageResponse
    end
    alt unique user_id+key violated by concurrent same-key request
        Note over MS,IKR: TX2 rolled back, winner replayed from idempotency row, cache evicted
    end
    MS->>CLC: evict(ownerId) Redis DEL chat:list:userId
    MS->>UEP: publish(UsageEvent) async best-effort on analyticsExecutor
    MS-->>CC: SendMessageResponse
    CC-->>C: 201 Created userMessage + assistantMessage
```

Failure behaviour on this path:

| Failure point | What is persisted | Client sees | Safe retry? |
|---------------|-------------------|-------------|-------------|
| TX1 fails (DB down) | Nothing | 503 | Yes, same key |
| Rate limit exceeded | Nothing | 429 + `Retry-After` | After the window; same key not consumed |
| Provider unreachable/timeout/exhausted retries | Nothing (both messages absent by design) | 502/503/504/429 from `AiProviderException` | Yes, same key; a retry is a new attempt |
| TX2 fails after provider succeeded | Nothing (rollback) | 500/503/409 | Yes, same key (provider is called again - no partial state) |
| Client times out while backend finishes TX2 | Both messages + idempotency row | First attempt: client abort; retry: replayed 201 | Yes, same key replays stored response |

### 4.3 List chats with cache-aside

```mermaid
sequenceDiagram
    autonumber
    actor C as Browser
    participant CC as ChatController
    participant CS as ChatService
    participant CLC as ChatListCache
    participant R as Redis
    participant CR as ChatRepository
    participant DB as MySQL
    C->>CC: GET /api/chats?page=1&size=20
    CC->>CS: listChats(ownerId, 1, 20)
    CS->>CS: validate page >= 1, size 1..100, cacheable = page == 1 and size == 20
    opt cacheable
        CS->>CLC: get(ownerId)
        CLC->>R: GET chat:list:userId
        alt hit
            R-->>CLC: JSON PageResponse
            CLC-->>CS: Optional.of(page)
            CS-->>CC: PageResponse
        else miss or Redis error
            CLC-->>CS: Optional.empty, warn on error
        end
    end
    CS->>CR: findByOwner_Id(ownerId, PageRequest.of(0, 20, updatedAt DESC, id DESC))
    CR->>DB: SELECT ... WHERE user_id = ? ORDER BY updated_at DESC, id DESC LIMIT 20 OFFSET 0
    DB-->>CR: page + total count
    CS->>CS: PageResponse.of(page.map(chatMapper::toResponse), 1)
    opt cacheable
        CS->>CLC: put(ownerId, response)
        CLC->>R: SET chat:list:userId JSON EX 60
    end
    CS-->>CC: PageResponse
    CC-->>C: 200 OK content, page, size, totalElements, totalPages, last
```

Cache invalidation triggers:

| Writer | Pattern | When |
|--------|---------|------|
| `ChatService.createChat` | `chatListCache.evictAfterCommit(ownerId)` inside `@Transactional` | After the insert commits |
| `ChatService.deleteChat` | `chatListCache.evictAfterCommit(ownerId)` inside `@Transactional` | After the delete cascade commits |
| `MessageService.sendMessage` | `chatListCache.evict(ownerId)` after TX2 returns | After the exchange is committed |

`evictAfterCommit` prevents a concurrent list read from caching the pre-commit state. If Redis is down
at eviction time the stale entry survives at most 60 s (TTL).

---

## 5. Outbound AI call: resilience chain

```mermaid
flowchart LR
    CALL["MessageService.sendMessage"] --> RETRY["Retry max 3 attempts<br/>backoff 300ms..2s or Retry-After cap 5s"]
    RETRY --> CB["CircuitBreaker openai<br/>40-call window, min 20, 50% threshold<br/>open 15s, 3 half-open probes"]
    CB --> RL["RateLimiter openai<br/>10 permits per 1s, 0ms wait"]
    RL --> BH["Bulkhead openai<br/>5 concurrent, 0ms wait"]
    BH --> HTTP["OpenAIClient<br/>one attempt, 5s connect, 30s read"]
```

Why this order:

- **Retry outermost**: every retried attempt passes through the circuit breaker, rate limiter and
  bulkhead, so a retried call consumes a permit and counts toward provider health.
- **Circuit breaker outside the limiter and bulkhead**: when open it fails fast (503) without
  consuming permits or network time.
- **Only retryable failures count**: the CB records `RetryableAiProviderException` only and ignores
  `RequestNotPermitted`, `BulkheadFullException`, `CallNotPermittedException`, so our own throttling
  never trips the provider-health breaker.

Exception mapping at the edge of the chain:

| Thrown by | Cause | `AiProviderException` status / message |
|-----------|-------|----------------------------------------|
| `Bulkhead` | 5 concurrent calls already running in this task | 503 `AI provider is busy. Please try again shortly.` |
| `RateLimiter` | > 10 calls/s in this task | 429 `Too many AI requests. Please slow down and try again.` |
| `CircuitBreaker` | Open circuit | 503 `AI provider is temporarily unavailable (circuit open)...` |
| `Retry` | Attempts exhausted (429/5xx/timeout/reset) | 503 for upstream 429, 504 for timeout/upstream 504, 502 otherwise (message names the HTTP status or timeout) |
| `OpenAIClient` | Non-retryable 4xx, bad/empty body | 502 `AI provider rejected the request (HTTP n)` / `...unexpected response` |
| `OpenAIClient` | `OPENAI_API_KEY` blank | 503 `AI provider is not configured. Set OPENAI_API_KEY.` |

The rate limiter 429 here does **not** carry a `Retry-After` header (the 429 from `SendRateLimiter`
does). Guards are per JVM instance (see HLD bottleneck B2).

---

## 6. Error contract

Every failure uses `ErrorResponse(timestamp, status, error, message, path, fieldErrors)` where
`fieldErrors` is present only for validation failures. Mapping in `GlobalExceptionHandler`:

| Exception | HTTP | Message |
|-----------|------|---------|
| `MethodArgumentNotValidException` | 400 | `Validation failed` + `fieldErrors` map |
| `HttpMessageNotReadableException` | 400 | `Malformed JSON request body` |
| `BadRequestException` | 400 | exception message (e.g. pagination bounds, key too long) |
| `MethodArgumentTypeMismatchException` | 400 | `Invalid value for parameter 'name'` |
| `MissingServletRequestParameterException` / `MissingRequestHeaderException` | 400 | `Required parameter/header 'x' is missing` |
| `AuthenticationException` | 401 | `Invalid username/email or password` (503 if cause chain contains a data-access/Redis failure) |
| `AccessDeniedException` | 403 | `You do not have permission to access this resource` |
| `ResourceNotFoundException` | 404 | exception message (`Chat not found`) |
| `NoResourceFoundException` | 404 | `Resource not found` |
| `DuplicateResourceException` | 409 | exception message (`Username is already taken`, ...) |
| `IdempotencyConflictException` | 409 | `Idempotency-Key '...' was already used with a different request` |
| `DataIntegrityViolationException` (fallback) | 409 | `Request conflicts with existing data` |
| `HttpRequestMethodNotSupportedException` | 405 | `HTTP method not supported for this endpoint` |
| `HttpMediaTypeNotAcceptableException` | 406 | `Requested media type is not acceptable` |
| `HttpMediaTypeNotSupportedException` | 415 | `Content-Type '...' is not supported. Use application/json.` |
| `RateLimitExceededException` | 429 | `Too many messages sent. Please wait N seconds and try again.` + `Retry-After: N` |
| `CannotCreateTransactionException`, `DataAccessResourceFailureException`, `QueryTimeoutException`, `RedisConnectionFailureException` | 503 | `A backing service is temporarily unavailable. Please retry shortly.` |
| `AiProviderException` | its status | its message |
| Anything else | 500 | `An unexpected error occurred` (full stack logged, never returned) |

`JwtAuthenticationFilter` and the security entry point/access-denied handlers write the same JSON
shape directly (filter runs before Spring MVC).

---

## 7. API contract summary

Status codes: 201 create/register/send, 200 read/login, 204 delete.

| Endpoint | Auth | Request | Success | Notable errors |
|----------|------|---------|---------|----------------|
| `POST /api/auth/register` | Public | `RegisterRequest`: `username` 3-50 `[a-zA-Z0-9_]`, `email` valid <= 255, `password` 8-72 | 201 `UserResponse(id, username, email, role, createdAt)` | 400, 409 |
| `POST /api/auth/login` | Public | `LoginRequest`: `usernameOrEmail`, `password` | 200 `AuthResponse(accessToken, tokenType=Bearer, expiresIn, user)` | 400, 401, 503 |
| `GET /api/auth/me` | Bearer | - | 200 `UserResponse` | 401, 404 |
| `POST /api/chats` | Bearer | optional `CreateChatRequest(title)`; blank -> `New chat` | 201 `ChatResponse(id, title, createdAt, updatedAt)` | 400, 401 |
| `GET /api/chats` | Bearer | query `page` default 1, `size` default 20 (1-100) | 200 `PageResponse` of `ChatResponse` ordered `updatedAt DESC, id DESC` | 400, 401 |
| `GET /api/chats/{chatId}` | Bearer | - | 200 `ChatDetailResponse(id, title, createdAt, updatedAt, messages[])`, messages `createdAt ASC, id ASC` | 401, 404 |
| `DELETE /api/chats/{chatId}` | Bearer | - | 204 | 401, 404 |
| `POST /api/chats/{chatId}/messages` | Bearer | `SendMessageRequest(content)` 1-4000 chars; optional header `Idempotency-Key` <= 100 chars | 201 `SendMessageResponse(chatId, userMessage, assistantMessage)`; `MessageResponse` has token counters on assistant only | 400, 401, 404, 409, 429, 502, 503, 504 |
| `GET /api/health` | Public | - | 200 `HealthResponse(status=UP, service=ai-chatbot, timestamp)` (no dependency touch) | - |
| `GET /actuator/health`, `/actuator/info` | Public | - | 200 (readiness for ALB) | - |
| `GET /api/admin/ping` | Bearer + `ROLE_ADMIN` (`@PreAuthorize`) | - | 200 `{message, requiredRole}` | 401, 403 |

Ownership rule: every chat-scoped query filters by `owner_id` from the JWT principal; a chat that
belongs to another user returns 404 `Chat not found` (no existence leak).

Serialization: `spring.jackson.default-property-inclusion: non_null` omits null fields (for example
`fieldErrors` in `ErrorResponse`, token counters on user messages); clients should treat absent and
null alike.

---

## 8. Concurrency and consistency invariants

| # | Invariant | Mechanism |
|---|-----------|-----------|
| I1 | A user can never read/modify/delete another user's chat | `findByIdAndOwner_Id`, `findByOwner_Id`; foreign id -> 404 |
| I2 | No JDBC connection is held during the provider call | TX1 and TX2 are programmatic `TransactionTemplate` blocks around `aiClient.createReply` |
| I3 | A chat turn is all-or-nothing | TX2 writes user message, assistant message, chat touch and idempotency row atomically; provider failure persists nothing |
| I4 | Same key + same request executes once | Unique `(user_id, idempotency_key)`; pre-check in TX1 replays; race loser catches `DataIntegrityViolationException` and replays the winner; `request_hash` mismatch -> 409 |
| I5 | Idempotent replay costs no quota and no provider call | Replay returns before `sendRateLimiter.checkSendAllowed` and before `createReply`; replay also skips the usage event |
| I6 | Sidebar cache is never permanently stale | Evict after commit (create/delete) or after TX2 (send); TTL 60 s upper bound; fail-open |
| I7 | Rate limit holds across all instances | Redis key shared by tasks; Lua makes INCR+EXPIRE atomic |
| I8 | Analytics never breaks a chat turn | `@Async` executor, exceptions swallowed/logged, call wrapped in try/catch in `MessageService` |
| I9 | Chat list order reflects latest activity | `chat.touch()` sets `updated_at` in TX2 |
| I10 | Deleted users cannot use old tokens | `JwtAuthenticationFilter` reloads the user each request; missing user -> anonymous -> 401 |

Race scenarios:

| Race | Outcome |
|------|---------|
| Two concurrent sends with the same `Idempotency-Key` | Both may call the provider (no distributed lock), but only one TX2 commits; the loser's TX2 hits the unique index, rolls back, and returns the winner's stored response. No duplicate messages, though provider cost may be paid twice in the rare race |
| Same key reused with a different chat or content | TX1 detects `request_hash` mismatch -> 409 |
| `listChats` concurrent with a send/create/delete | Pre-commit read may cache old page briefly; after-commit evict removes it; worst case TTL 60 s |
| Two concurrent registrations with the same username/email | Pre-checks pass, unique index rejects the second -> `DataIntegrityViolationException` -> 409 |
| Daily cleanup concurrent with an in-flight send | Cleanup only deletes rows older than 24 h; a new send inserts a fresh row - no conflict. On a multi-task deployment every task runs the same idempotent DELETE (HLD B11) |

---

## 9. Design patterns catalogue

| Pattern | Where in the code | Why | Trade-off / note |
|---------|-------------------|-----|------------------|
| **Strategy** | `AiClient` interface with `OpenAIClient` and `@Primary ResilientAiClient`; `UsageEventPublisher` with `LogUsageEventPublisher` (default) and `SqsUsageEventPublisher` (`@ConditionalOnProperty app.analytics.sqs-enabled=true`) | Swap provider implementation or analytics sink without touching `MessageService`; tests inject stubs via Mockito / stub servers | `ResilientAiClient` itself also implements `AiClient` (decorator); adding a second provider means a routing strategy - not built |
| **Decorator** | `ResilientAiClient` wraps `OpenAIClient` with `Retry(CircuitBreaker(RateLimiter(Bulkhead(...))))` | Keeps the adapter free of resilience policy; order is explicit in one place | Guards are per JVM; state not shared across tasks |
| **Adapter** | `OpenAIClient` maps `AiMessage`/`AiCompletion` to the Responses API wire format (`ResponsesRequest`, `InputMessage`, `OutputItem`, `ContentPart`, `Usage` private records) | The only class that knows the provider's JSON; the domain sees provider-neutral records | Wire records are private; changing provider = new adapter |
| **Repository** | `UserRepository`, `ChatRepository`, `MessageRepository`, `IdempotencyKeyRepository` extend `JpaRepository`; derived query names encode ownership (`findByIdAndOwner_Id`) | No hand-written SQL/JPQL for the common paths; ownership is enforced by query shape | Entities are mapped to DTOs by mappers; no projections yet |
| **Mapper** | `ChatMapper.toResponse/toDetail`, `MessageMapper.toResponse`, `UserMapper.toResponse` | Stable API DTOs, no password hash or lazy proxies leak | Manual mappers (no MapStruct dependency) |
| **Chain of Responsibility** | Spring Security filter chain + `JwtAuthenticationFilter` (`OncePerRequestFilter`) | Cross-cutting auth without controller code | Filter writes 503 itself when the user store is unreachable |
| **Front Controller + centralized exception translation** | DispatcherServlet + `@RestControllerAdvice GlobalExceptionHandler` | One error shape for every controller/service exception | Filter-level errors bypass it and re-use `ErrorResponse` manually |
| **Configuration Properties binding** | `OpenAIConfig`, `ResilienceProperties`, `CacheProperties`, `RateLimitProperties`, `IdempotencyProperties`, `CorsProperties`, `JwtProperties`, `AnalyticsProperties` | Type-safe config with defaults in compact constructors (`OpenAIConfig` normalizes base URL, timeouts, etc.) | Env vars map to `app.*` in `application.yml` |
| **Cache-Aside** | `ChatListCache` used by `ChatService.listChats` (get on miss -> DB -> put); explicit eviction | Protects the hottest read (sidebar) without changing semantics | Only page 1 / size 20 cached; stale at most 60 s; fail-open |
| **Circuit Breaker, Bulkhead, Rate Limiter, Retry** (Resilience4j) | `ResilienceConfig` beans `openAiCircuitBreaker`, `openAiRetry`, `openAiRateLimiter`, `openAiBulkhead` + `ResilientAiClient` | Isolate provider slowness; fail fast instead of exhausting servlet threads | See HLD B2/B7 |
| **Idempotency Key** | `MessageService` + `idempotency_keys` table + `IdempotencyKey` entity | Safe client retries; at-most-once persistence per key | Provider may still be called twice in a rare concurrent race |
| **Fail-open degradation** | `ChatListCache`, `SendRateLimiter` swallow Redis errors; `SqsUsageEventPublisher` swallows SQS errors; analytics try/catch | Redis/SQS are accelerators, never a hard dependency | Limits are off while Redis is down (accepted) |
| **Optimistic lock by DB constraint** | Unique indexes on users, chats owner scope, idempotency keys | Correctness without distributed locks | Application catches `DataIntegrityViolationException`, which triggers rollback - acceptable because it is the rare path |
| **Transactional Outbox** | *Not implemented* - roadmap for async send jobs and billing-grade usage events | Would make DB commit + SQS publish atomic | HLD Section 9 tier 3 |
| **Template Method / Saga** | Not used | Single-transaction operations; no cross-service workflow yet | - |

---

## 10. Frontend design (as built in Phase 8)

Component tree (`frontend/src/`):

```mermaid
flowchart TB
    MAIN[main.jsx StrictMode] --> ROUTER[BrowserRouter]
    ROUTER --> AUTHP[AuthProvider AuthContext]
    AUTHP --> APP[App routes]
    APP -->|/login| LOGIN[LoginPage -> AuthLayout]
    APP -->|/register| REG[RegisterPage -> AuthLayout]
    APP -->|/ and /chats/:chatId| PROT[ProtectedRoute]
    PROT -->|state checking| LOAD[LoadingScreen]
    PROT -->|state unreachable| CONN[ConnectionScreen]
    PROT -->|state authenticated| CHATP[ChatPage]
    CHATP --> SIDE[ChatSidebar]
    CHATP --> MSG[MessageList]
    CHATP --> INPUT[MessageInput]
```

| Module | Responsibility |
|--------|----------------|
| `api/client.js` | Axios instance, base URL `VITE_API_BASE_URL` (default `http://localhost:8080`, Docker build `/`), 60 s timeout; request interceptor adds `Authorization: Bearer`; response interceptor on 401 clears storage and emits `UNAUTHORIZED_EVENT` (except login/register) |
| `api/auth.js`, `api/chats.js` | Typed wrappers per endpoint |
| `auth/AuthContext.jsx`, `storage.js` | Session state machine `checking -> authenticated | anonymous | unreachable`; boot check via `/api/auth/me`; token/user persistence |
| `utils/errors.js` | `toApiError` normalizes backend `ErrorResponse` (message, status, fieldErrors, `Retry-After`) |
| `pages/ChatPage.jsx` | Loads chat list ("Load more" appends the next page) and the selected chat; keeps one `pendingSend` state `{chatId, content, idempotencyKey, status, error}`, generates a `crypto.randomUUID()` `Idempotency-Key` per send, retries failures with the **same** key, dismiss restores the draft, treats delete 404 as already gone, resets per-chat state on route change; `MessageInput` is disabled while `sending` |
| `components/*` | `ChatSidebar` (list, new chat, delete), `MessageList` (bubbles, token/date formatting), `MessageInput` (validation, send), `ProtectedRoute`, `ConnectionScreen`, `LoadingScreen`, `AuthLayout`, `Icons` |
| `styles/*` | `global.css` design tokens/primitives, `auth.css`, `chat.css` |

Frontend reliability behavior: the optimistic UI shows the user's message immediately; if the request
fails the bubble is marked `Not sent` and the pending send can be retried with the **same**
`Idempotency-Key`, so a retry after a timeout either replays the stored response or performs the turn
once. A 401 on any authenticated call logs the user out through `UNAUTHORIZED_EVENT`.

---

## 11. Configuration surface (internal keys)

Bound from `application.yml` / environment (full env var table in README Section 18):

| Key | Class | Default | Used by |
|-----|-------|---------|---------|
| `app.openai.*` | `OpenAIConfig` | `gpt-4o-mini`, base URL `https://api.openai.com/v1`, connect 5s, read 30s, max-retries 2, history 20 | `OpenAIClient`, `MessageService` |
| `app.resilience.circuit-breaker.*` | `ResilienceProperties` | window 40, min calls 20, failure rate 50%, open 15s, half-open 3 | `ResilienceConfig` |
| `app.resilience.rate-limiter.*` | `ResilienceProperties` | 10 permits / 1s, timeout 0 | `ResilienceConfig` |
| `app.resilience.bulkhead.*` | `ResilienceProperties` | 5 concurrent, wait 0 | `ResilienceConfig` |
| `app.cache.chat-list-ttl` | `CacheProperties` | 60s | `ChatListCache` |
| `app.rate-limit.send-per-minute` | `RateLimitProperties` | 30 (`0` disables) | `SendRateLimiter` |
| `app.idempotency.retention` / `cleanup-cron` | `IdempotencyProperties` | 24h / `0 0 3 * * *` | `IdempotencyCleanupJob` |
| `app.analytics.sqs-enabled` / `queue-url` / `aws-region` | `AnalyticsProperties` | false / empty / `us-east-1` | `SqsUsageEventPublisher` |
| `app.monitoring.cloudwatch.*` | `MonitoringProperties` | Phase 13: enabled `false` (`CLOUDWATCH_METRICS_ENABLED`), namespace `AiChatbot/local`, step `1m` (clamped >= 1 min), region `AWS_REGION` -> `us-east-1` | `CloudWatchMetricsConfig` (`CloudWatchMeterRegistry`) |
| `app.jwt.*` | `JwtProperties` | secret from `JWT_SECRET` (ephemeral dev key if blank), expiration 15m; issuer `ai-chatbot` is hardcoded in `JwtService` | `JwtService` |
| `app.cors.allowed-origins` | `CorsProperties` | `http://localhost:5173` | `SecurityConfig` |
| `analyticsExecutor` (hardcoded in `AsyncConfig`) | `AsyncConfig` | core 1, max 2, queue 200, `analytics-` prefix, wait on shutdown, 5s await | `@Async("analyticsExecutor")` |
| `spring.datasource.hikari.*` | - | pool max 10, min idle 2, connection timeout 3000ms, validation 2000ms | HikariCP |
| `spring.data.redis.*` | - | timeout 2s, connect-timeout 2s | Redis template |
| `spring.jpa.*` | - | `ddl-auto=validate`, `open-in-view=false` | Hibernate |

Extension points: a new AI provider implements `AiClient` (or wraps the current `ResilientAiClient`);
a new event sink implements `UsageEventPublisher` with a `@ConditionalOnProperty`; a new cached query
follows `ChatListCache` with explicit eviction + TTL; a new endpoint belongs in a controller that
delegates to a service.

---

## 12. Known gaps and hardening backlog

| Gap | Code location | Impact | Fix |
|-----|---------------|--------|-----|
| No `server.shutdown=graceful` | `application.yml` | In-flight sends cut on deploy/SIGTERM | Add `server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=25s`, raise ALB deregistration delay above it |
| Full history loaded then trimmed in Java | `MessageService.buildHistory` via `findByChat_IdOrderByCreatedAtAscIdAsc` | Long chats read all rows per send | SQL query with `ORDER BY created_at DESC, id DESC LIMIT 20` (then reverse), summary memory for older turns |
| `GET /chats/{id}` returns all messages | `ChatService.getChat` | Large payload for long chats | Cursor pagination (`beforeId`, `limit`) |
| Idempotency response body duplicates the whole reply in `LONGTEXT` | `idempotency_keys.response_body` | Storage and row size at 100k | Keep key + status + reference to assistant message id; store body in Redis/S3 or reconstruct from DB |
| Cleanup runs on every replica, single DELETE | `IdempotencyCleanupJob` | Duplicate work and lock contention at 03:00 | ShedLock or ECS scheduled task; batched delete with limit |
| Per-request user lookup in JWT filter | `JwtAuthenticationFilter` | One extra indexed SELECT per authenticated request (see HLD) | Acceptable at these volumes; cache user validity/role with short TTL if it ever shows |
| Per-JVM Resilience4j state | `ResilienceConfig`, `ResilientAiClient` | Aggregate limits multiply with task count | Size per task; optional shared Redis token bucket for a strict global cap |
| No transactional outbox | `MessageService.publishUsageEvent`, `SqsUsageEventPublisher` | Event can be lost if the task dies between commit and publish | Outbox table + relay, or write events in the worker |
| Analytics executor small, one SQS call per event | `AsyncConfig`, `SqsUsageEventPublisher` | Events dropped at high throughput | Batch `sendMessageBatch`, bigger queue/executor |
| Synchronous send | `MessageService.sendMessage` | Threads held for provider latency | Async job pipeline (`202` + SQS + worker + polling/SSE) - HLD tier 3 |
| No schema migration tool | `schema.sql` + `ddl-auto=validate` | Schema evolution manual | Flyway/Liquibase with expand-contract |
| No distributed tracing | all layers | Request correlation exists via `X-Request-Id` / MDC (Phase 13), but browser -> API -> OpenAI spans are not traced | OpenTelemetry / ADOT instrumentation (roadmap) |
| Retry envelope can exceed edge timeouts | `OpenAIConfig` retries vs CloudFront/axios 60s | Client timeout while provider finishes; safe via idempotency | Cap total attempt time or stream/async |
| Login has no edge rate limit | `/api/auth/login` | Credential stuffing | AWS WAF rate-based rule + app-side per-IP limiter |

---

## 13. References

- High-level design: [`HLD.md`](HLD.md)
- Interview notes: [`../interview-notes/phase-12-system-design.md`](../interview-notes/phase-12-system-design.md)
- Backend sources: [`../../backend/src/main/java/com/example/aichatbot/`](../../backend/src/main/java/com/example/aichatbot/)
- Schema: [`../../backend/src/main/resources/db/schema.sql`](../../backend/src/main/resources/db/schema.sql)
- Configuration: [`../../backend/src/main/resources/application.yml`](../../backend/src/main/resources/application.yml)
- Frontend sources: [`../../frontend/src/`](../../frontend/src/)
- AWS runbook: [`../aws/README.md`](../aws/README.md)
- CI/CD guide: [`../cicd/README.md`](../cicd/README.md)
