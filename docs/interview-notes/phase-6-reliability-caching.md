# Phase 6 - Reliability & caching (interview notes)

Phase 6 turns the Phase 5 chat turn into a production-grade dependency chain.
`POST /api/chats/{chatId}/messages` now runs through idempotency, a Redis
per-user send limit, Resilience4j guards around the provider call, cache
invalidation and an async usage event - and the API degrades predictably
(`503` / `429` / `409` / `502` / `504`) when OpenAI, Redis or MySQL is down.

Key code:

- `config/ResilienceConfig.java`, `config/ResilienceProperties.java` - programmatic Resilience4j beans (`app.resilience.*`)
- `client/ResilientAiClient.java` - `@Primary AiClient`, decorates `OpenAIClient` with `Retry(CircuitBreaker(RateLimiter(Bulkhead(...))))`
- `client/OpenAIClient.java`, `exception/RetryableAiProviderException.java` - single attempt per call; transient failures carry HTTP status + `Retry-After`
- `service/MessageService.java` - idempotency replay/conflict, rate-limit check, TX 2, cache eviction, usage event
- `entity/IdempotencyKey.java`, `repository/IdempotencyKeyRepository.java`, `service/IdempotencyCleanupJob.java` - persisted idempotency records + nightly purge
- `service/ChatListCache.java`, `service/SendRateLimiter.java` - Redis chat-list cache and per-user fixed-window counter
- `analytics/*`, `config/AsyncConfig.java` - `UsageEvent` + log/SQS publishers on a dedicated executor
- `exception/GlobalExceptionHandler.java`, `security/JwtAuthenticationFilter.java` - `503` mapping for infrastructure failures

---

## 1. End-to-end send flow with the reliability layers

```mermaid
sequenceDiagram
    participant R as React (Phase 8) / Postman
    participant C as ChatController
    participant M as MessageService
    participant RDS as Redis
    participant DB as MySQL
    participant G as ResilientAiClient
    participant O as OpenAI Responses API

    R->>C: POST /api/chats/{chatId}/messages (+ Idempotency-Key)
    C->>M: sendMessage(ownerId, chatId, request, key)
    M->>M: trim content, normalize key, hash = SHA-256(chatId + "\n" + content)
    M->>DB: TX 1: ownership check + lookup (user_id, idempotency_key)
    alt key found and hash matches
        DB-->>M: stored SendMessageResponse
        M-->>R: 201 replayed (no provider call, no quota, no new rows)
    else key found and hash differs
        M-->>R: 409 Idempotency-Key already used with a different request
    else new key or no key
        M->>RDS: INCR ratelimit:send:{userId}:{epochMinute} (Lua + EXPIRE 70s)
        alt over SEND_RATE_LIMIT_PER_MINUTE
            M-->>R: 429 + Retry-After
        else allowed (or Redis down -> fail-open)
            M->>G: createReply(history)
            G->>G: Retry -> CircuitBreaker -> RateLimiter -> Bulkhead
            G->>O: POST /responses (opens no DB transaction)
            O-->>G: reply + usage
            G-->>M: AiCompletion
            M->>DB: TX 2: insert USER + ASSISTANT, touch chat, insert idempotency row
            M->>RDS: DEL chat:list:{userId}
            M-->>M: @Async analyticsExecutor -> usage event (log or SQS)
            M-->>R: 201 SendMessageResponse
        end
    end
```

Numbered:

1. `ChatController` reads the optional `Idempotency-Key` header and passes it with the principal's user id.
2. `MessageService` normalizes the key (trim; blank -> none; > 100 chars -> `400`) and computes a SHA-256 hash of `chatId + "\n" + trimmed content`.
3. **TX 1** checks ownership and looks up the idempotency record. A match replays the stored response immediately; a hash mismatch throws `IdempotencyConflictException` (`409`).
4. The per-user send limit runs **after** the replay check, so an idempotent retry consumes nothing.
5. The provider call happens outside any DB transaction, through `ResilientAiClient`.
6. **TX 2** writes both messages, `chat.touch()` and (if a key was used) the idempotency row atomically.
7. Cache eviction and the async usage event happen only after the commit succeeded.

---

## 2. Resilience4j: guard order and semantics

Composition (fixed in `ResilientAiClient.createReply`):

```
Retry( CircuitBreaker( RateLimiter( Bulkhead( OpenAIClient ) ) ) )
```

Built with decorators from the inside out:

```java
call = Bulkhead.decorateSupplier(bulkhead, call);
call = RateLimiter.decorateSupplier(rateLimiter, call);
call = CircuitBreaker.decorateSupplier(circuitBreaker, call);
call = Retry.decorateSupplier(retry, call);
```

| Guard | Why it is where it is | What it protects |
|-------|-----------------------|------------------|
| Retry (outermost) | Every retry is a real new attempt, so each one must consume a rate-limiter permit and be recorded by the circuit breaker. | Transient provider errors: 429, 5xx, connect errors, read timeouts. |
| Circuit breaker | Outside the rate limiter and bulkhead: when OPEN it rejects immediately with `CallNotPermittedException` - no permit consumed, no thread parked, no network call. | Tomcat threads and the provider from a dependency that is known to be down. |
| Rate limiter | Ahead of the bulkhead so rejected calls never occupy a concurrency slot. | The provider's quota (calls per second across all users/instances). |
| Bulkhead (innermost) | Closest to the actual I/O; only currently executing calls hold a slot. | Thread pile-up during slow responses (bounded concurrency, zero wait). |

Why programmatic beans instead of `@Retry` / `@CircuitBreaker` annotations? With
annotations the order depends on aspect ordering and is easy to get wrong (and
self-invocation bypasses proxies). Plain beans make the chain explicit, unit
testable and independent of Spring AOP.

### 2.1 Retry

- `maxAttempts = OPENAI_MAX_RETRIES + 1` (default 3 total attempts).
- Retries only `RetryableAiProviderException`. Non-retryable `AiProviderException`
  (upstream 4xx such as 401/400, malformed JSON, empty assistant text, missing API key)
  escapes immediately - retrying a bad key or a parse error only burns time and money.
- Backoff: `intervalBiFunction` uses the `retryAfterMillis` carried by the exception
  when the provider sent a `Retry-After` delta-seconds header (capped at 5s in
  `OpenAIClient`), otherwise exponential `300ms * 2^(attempt-1)` capped at 2s
  (300ms, 600ms, ...). HTTP-date forms fall back to exponential.
- On exhaustion the final `RetryableAiProviderException` is still an
  `AiProviderException`, so `GlobalExceptionHandler` renders its carried status
  (`503` for upstream 429, `502` for 5xx, `504` for read timeout).

### 2.2 Circuit breaker

- Count-based sliding window: `slidingWindowSize = 40`, `minimumNumberOfCalls = 20`,
  `failureRateThreshold = 50%`, `waitDurationInOpenState = 15s`,
  `permittedNumberOfCallsInHalfOpenState = 3`,
  `automaticTransitionFromOpenToHalfOpenEnabled = true`.
- `recordExceptions(RetryableAiProviderException.class)`: only transient provider
  failures count as failures. An upstream `401` (our misconfiguration) or a malformed
  response says nothing about provider availability and is recorded as a success.
- `ignoreExceptions(RequestNotPermitted, BulkheadFullException, CallNotPermittedException)`:
  throttling by our own guards must not influence the provider's health.
- States: `CLOSED -> OPEN` when the failure rate is reached (only once at least 20 calls
  were recorded in the window); after 15s `OPEN -> HALF_OPEN`; 3 permitted probe calls -
  enough successes closes it, a failure re-opens it. Every transition is logged at WARN.
- Open state maps to `503 "AI provider is temporarily unavailable (circuit open). Please try again shortly."`

**Nuance worth knowing (found during verification):** the circuit breaker wraps
*each attempt* because Retry is outermost. With a small `minimumNumberOfCalls`,
the breaker can open in the middle of a single request's retries, so the client
sees `503 circuit open` instead of the `502` from the failed attempts. That is
correct behaviour (the breaker learned quickly), but it matters when tuning
thresholds and writing tests: with `minimumNumberOfCalls=4` and a baseline
success, a persistent 500 request (3 attempts) gives 1 success + 3 failures =
4 calls at 75% -> the breaker opens on the final attempt and that request still
returns `502`; the *next* request fails fast with `503`.

### 2.3 Rate limiter and bulkhead

| | Rate limiter | Bulkhead |
|--|--------------|----------|
| Type | `RateLimiter` (5 permits per 1s by default) | `Bulkhead` (semaphore, 5 concurrent calls) |
| Wait | `timeoutDuration = 0` - no queueing | `maxWaitDuration = 0ms` - no queueing |
| Rejection | `RequestNotPermitted` -> `429 "Too many AI requests. Please slow down and try again."` | `BulkheadFullException` -> `503 "AI provider is busy. Please try again shortly."` |
| Purpose | Smooth outbound call rate against the provider quota | Bound in-flight calls so slow replies cannot consume every Tomcat thread |

Why fail fast instead of queueing? A queue of waiting requests just moves the
latency problem to the client and hides overload; `429`/`503` with a short
message lets the caller back off. Note that retries consume permits too
(`Retry` is outside `RateLimiter`), which is intentional: three attempts are
three calls to the provider.

Why the bulkhead default (5) is below HikariCP's pool (10): the AI call holds no
DB connection (Phase 5 transaction design), so the bulkhead is the real
concurrency bound for Tomcat threads handling sends. The rest of the thread
pool stays available for auth, chat CRUD and listing.

---

## 3. Error contract: 502 vs 503 vs 504 vs 429 vs 409

All errors use the same `ErrorResponse` shape (`timestamp, status, error, message, path`;
plus `fieldErrors` for validation).

| Scenario | Status | Where it comes from |
|----------|--------|---------------------|
| `OPENAI_API_KEY` blank | `503` | `OpenAIClient` before any network call |
| Provider 4xx (400/401/403/404) | `502` | `OpenAIClient`, no retry |
| Malformed JSON / empty assistant text | `502` | `OpenAIClient`, no retry |
| Provider 5xx / unreachable after retries | `502` | Retry exhausted -> `AiProviderException` carried status |
| Read timeout after retries | `504` | same, timeout mapped to `GATEWAY_TIMEOUT` |
| Upstream 429 after retries | `503` | upstream rate limit is "temporarily overloaded, retry later" |
| Circuit breaker open | `503` | `CallNotPermittedException` -> `ResilientAiClient` |
| Bulkhead full | `503` | `BulkheadFullException` -> `ResilientAiClient` |
| Provider rate limiter reject | `429` | `RequestNotPermitted` -> `ResilientAiClient` |
| Per-user send limit exceeded | `429` + `Retry-After` | `SendRateLimiter` -> `RateLimitExceededException` |
| Same `Idempotency-Key`, different request | `409` | `MessageService.replay` -> `IdempotencyConflictException` |
| `Idempotency-Key` > 100 chars | `400` | `MessageService.normalizeIdempotencyKey` |
| MySQL pool timeout / unreachable, Redis unreachable | `503` | `GlobalExceptionHandler` / `JwtAuthenticationFilter` |

Rules of thumb:

- `4xx` = the caller must change something: `400` fix input, `409` resolve the key
  misuse, `429` slow down (our limit or the provider's).
- `502 Bad Gateway` = the upstream gave an invalid/failed answer.
- `503 Service Unavailable` = a dependency is temporarily unavailable or shedding load -
  the same request may succeed later.
- `504 Gateway Timeout` = we gave up waiting on the upstream.
- `401` from our API always means bad/missing JWT. It is never reused for "cannot verify
  the JWT because MySQL is down" - that is `503`, otherwise clients would log users out
  during a DB blip.

---

## 4. Idempotency for message send

Problem: `POST .../messages` is not safe to retry blindly. A timeout or double-click
after the provider already answered creates a second exchange and bills a second
generation.

Solution: an optional `Idempotency-Key` request header (industry pattern used by
Stripe/OpenAI), scoped per user.

| Aspect | Implementation |
|--------|----------------|
| Key normalization | `trim()`; blank -> treated as absent; longer than 100 chars -> `400` |
| Scope | `(user_id, idempotency_key)` unique - two users may send the same value |
| Request fingerprint | `request_hash = SHA-256(chatId + "\n" + trimmed content)` stored as 64 hex chars |
| Stored result | `response_body LONGTEXT` = JSON of `SendMessageResponse` (both message ids, contents, tokens) |
| Replay | Same key + same hash -> return stored JSON with `201`; no provider call, no new rows, no send quota, no new usage event |
| Conflict | Same key + different hash (different content or different chat) -> `409` |
| Atomicity | The idempotency row is inserted in TX 2 together with both messages and `touch()` |
| Failed sends | Provider failure -> TX 2 never runs -> no row -> the same key can be retried |
| Concurrency | Unique constraint fires -> TX 2 rolls back (no duplicate messages) -> `DataIntegrityViolationException` caught -> winner's row re-read and replayed |
| Retention | `IdempotencyCleanupJob` deletes `created_at < now - IDEMPOTENCY_RETENTION` (24h) daily at 03:00 (`IDEMPOTENCY_CLEANUP_CRON`), single range delete on `idx_idempotency_created_at` |

Why the response is stored instead of just an id reference? Replaying the original
response guarantees the client sees identical message ids and content even if the
chat was modified or deleted afterwards (the stored JSON is self-contained). It costs
a few KB per keyed send and rows expire after 24h.

Why MySQL and not Redis?

- The record must commit in the **same transaction** as the messages; Redis cannot
  participate in the InnoDB transaction, so a crash between the two writes would
  either lose the key (duplicate reply on retry) or keep a key for a rolled-back exchange.
- Redis eviction/flush would silently break the replay window.
- The unique constraint gives a free race-condition guard.

Trade-offs to mention:

- Two concurrent requests with the same key both call OpenAI; only the winner's
  exchange is persisted and the loser replays the winner. Avoiding the double call
  would need a reservation row in an `IN_PROGRESS` state before the provider call
  (and a cleanup for crashed requests) - a good follow-up design.
- Without a key (header omitted) the endpoint keeps the Phase 4/5 behaviour: every
  successful call is a new exchange. Idempotency is opt-in per request.

---

## 5. Redis: chat-list cache and per-user rate limit

Redis is an **accelerator, never a dependency**: every operation in `ChatListCache`
and `SendRateLimiter` is wrapped in try/catch, logs a warning and fails open.

### 5.1 Chat-list cache (`service/ChatListCache.java`)

| Property | Value |
|----------|-------|
| Key | `chat:list:{userId}` |
| Scope | only `GET /api/chats?page=1&size=20` (the sidebar query hit on every page load) |
| Value | `PageResponse<ChatResponse>` serialized with Jackson (`TypeReference`) |
| TTL | `CHAT_LIST_CACHE_TTL` (default 60s) |
| Eviction | after commit on chat create/delete (`evictAfterCommit`), immediately after a successful message send (`evict`) |

Design points:

- **Why only page 1 / size 20?** It is the hot query; deeper pages and custom sizes
  are rare and caching them multiplies keys and invalidation surface.
- **Why manual `StringRedisTemplate` + `ObjectMapper`?** Explicit JSON with the
  exact same DTO the API returns; no Spring Cache proxy pitfalls, TTL is per key,
  and the fail-open try/catch is visible.
- **Evict after commit** (`TransactionSynchronization.afterCommit`): if we evicted
  inside the transaction, a concurrent reader could load the pre-commit data and
  re-populate the cache with stale rows that then live for the full TTL.
- **Serialization failures** are caught like Redis errors (warn, continue).
- **No `@Transactional` around the list lookup:** the cache is checked before any
  JDBC connection is acquired and written after the query returns, so no connection
  is held while talking to Redis.

### 5.2 Per-user send limiter (`service/SendRateLimiter.java`)

Fixed window per calendar minute:

```
key = ratelimit:send:{userId}:{epochSecond / 60}
```

```lua
local current = redis.call('INCR', KEYS[1])
if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
return current
```

- The `INCR` and the first `EXPIRE` run atomically in one Lua script, so a crash
  between the two commands cannot leave a counter without a TTL.
- TTL is 70s (slightly more than the 60s window) to absorb clock skew at the edge.
- `count > SEND_RATE_LIMIT_PER_MINUTE` (default 30, `0` disables) ->
  `RateLimitExceededException` -> `429` with `Retry-After: 60 - (epochSecond % 60)`.
- Fail-open: if Redis is unreachable, log
  `Redis send rate limiter unavailable, allowing request for user ...` and allow
  the request. Blocking every user because a cache is down is worse than a
  temporary lack of a courtesy limit; the provider rate limiter, bulkhead and
  circuit breaker still protect capacity and cost.
- Checked after the idempotency replay check, so retries with the same key do not
  consume quota.
- Known limitation of fixed windows: up to 2x the limit can pass across a minute
  boundary (30 at 12:00:59 + 30 at 12:01:00). Acceptable for a UX limit; a sliding
  window log or token bucket in Lua removes it if the limit must be strict.

Why Redis rather than an in-memory `Bucket4j`/`ConcurrentHashMap` counter? Limits
must hold across every backend instance. With N instances behind an ALB, an
in-memory limit is effectively N x the configured value, and it resets on deploy.
Redis is the shared, atomic counter store.

---

## 6. Async usage analytics

`MessageService.publishUsageEvent` runs after TX 2 commits and after cache eviction:

```java
usageEventPublisher.publish(new UsageEvent(
        UUID.randomUUID().toString(), "message.usage",
        userId, response.chatId(), assistant.id(),
        openAIConfig.model(),
        assistant.promptTokens(), assistant.completionTokens(), assistant.totalTokens(),
        Instant.now()));
```

| Aspect | Implementation |
|--------|----------------|
| Payload | identifiers + model + token counters + timestamp; **never message content** |
| Executor | `analyticsExecutor` (`AsyncConfig`): core 1, max 2, queue 200, prefix `analytics-`, wait 5s on shutdown |
| Sync path | `publish` is `@Async` and also wrapped in try/catch in `MessageService` - scheduling failures cannot fail the chat turn |
| Local / default | `LogUsageEventPublisher` (`USAGE_ANALYTICS_SQS_ENABLED=false`) writes `usage event {json}` to the log at INFO |
| AWS | `SqsUsageEventPublisher` (`USAGE_ANALYTICS_SQS_ENABLED=true`) sends the JSON to `USAGE_ANALYTICS_QUEUE_URL` with AWS SDK v2 |
| Credentials | SDK default provider chain (env, profile, ECS task IAM role) - never in config files |
| Delivery | best effort / at-least-once; failures logged and swallowed; consumers deduplicate on `eventId` |
| DLQ | queue redrive policy (`maxReceiveCount` -> DLQ) keeps poison messages from being retried forever |

Why a bounded queue of 200? When SQS is slow or down, tasks pile up in the
executor queue. A bounded queue with the default abort policy rejects new tasks
once full - the rejection surfaces to the caller of `publish`, which
`MessageService.publishUsageEvent` catches and logs as a warning. Memory stays
bounded and chat responses are unaffected. Losing analytics events during an
outage is an accepted trade-off; losing chat replies is not.

If events must never be lost: transactional outbox - insert the event into an
`outbox` table inside TX 2, and a relay publishes and deletes rows. That is the
standard answer for "DB commit + message publish" atomicity (Phase 12 topic).

---

## 7. Graceful degradation, 503s, pool exhaustion and timeouts

### 7.1 Timeout budget

Every blocking step has a bound so a hung dependency turns into an error, not a
parked thread:

| Hop | Setting | Default |
|-----|---------|---------|
| TCP connect to OpenAI | `OPENAI_CONNECT_TIMEOUT` | 5s |
| Wait for OpenAI response | `OPENAI_READ_TIMEOUT` | 30s |
| Acquire a JDBC connection | `DB_CONNECTION_TIMEOUT` (Hikari, ms) | 3000 ms |
| Validate a pooled connection | `DB_VALIDATION_TIMEOUT` (Hikari, ms) | 2000 ms |
| Redis command / connect | `REDIS_TIMEOUT` / `REDIS_CONNECT_TIMEOUT` | 2s / 2s |
| Retry backoff | per attempt, capped | 5s (`Retry-After`) / 2s (backoff) |
| Rate limiter / bulkhead wait | fail fast | 0 / 0ms |

Worst-case send latency is roughly `maxAttempts * readTimeout + backoff + DB time`
- with defaults that is a few seconds typically, up to ~90s only if OpenAI hangs
on all three attempts. In practice the bulkhead and circuit breaker stop new
requests long before that.

**Hikari gotcha found in Phase 6:** `spring.datasource.hikari.connection-timeout`
and `validation-timeout` bind as plain **milliseconds** (`long`), not Spring
`Duration` strings. Setting `3s` fails startup with
`NumberFormatException: For string "3s"`. Use `3000` / `2000`.

### 7.2 Pool exhaustion

HikariCP default pool here is 10 connections (`DB_POOL_MAX_SIZE=10`,
`minimum-idle=2`). Pool exhaustion means all 10 are checked out and a new request
cannot get one within `connection-timeout`:

1. Hikari throws `SQLTransientConnectionException` after 3s.
2. Spring wraps it in `CannotCreateTransactionException` (or
   `DataAccessResourceFailureException`).
3. `GlobalExceptionHandler.handleBackingServiceUnavailable` returns
   `503 "A backing service is temporarily unavailable. Please retry shortly."`
   within ~3s - fast failure instead of threads queued forever.

What causes exhaustion in a JPA app? Long-running `@Transactional` methods that do
remote I/O inside the transaction. `MessageService` avoids exactly that: the
OpenAI call is outside both `TransactionTemplate` blocks, so no connection is held
while waiting 30s for the provider. Other common culprits: `open-in-view=true`
(disabled here: `spring.jpa.open-in-view: false`), N+1 queries inside a
transaction, and unbounded batch jobs.

### 7.3 What happens when each dependency is down

| Dependency down | `/api/health` | `/actuator/health` | Auth | Chat CRUD | Send |
|-----------------|---------------|--------------------|------|-----------|------|
| OpenAI | `200 UP` | `200 UP` | works | works | `502`/`503`/`504`, then fast `503` when the circuit opens |
| Redis | `200 UP` | `503 DOWN` | works | works (cache misses -> MySQL) | works (limiter fail-open) |
| MySQL | `200 UP` | `503 DOWN` | login/register `503`; requests with a JWT get `503` from the filter | `503` | `503` |

- `/api/health` is a **liveness** probe: process is up and serving HTTP. It must
  not fail because a dependency is down, otherwise the orchestrator restarts
  healthy instances during a DB failover.
- `/actuator/health` includes the `db` and `redis` health indicators, so it is a
  **readiness** probe: `503 DOWN` tells the load balancer to stop sending traffic
  until the dependency returns.
- `JwtAuthenticationFilter`: if the token is valid but `AppUserDetailsService`
  cannot reach MySQL (`DataAccessException` / `TransactionException`), the filter
  writes a `503 ErrorResponse` itself and stops the chain. The token may be
  perfectly valid; `401` would wrongly make clients log the user out.
- `GlobalExceptionHandler.handleAuthentication` walks the cause chain of an
  `AuthenticationException` (Spring Security wraps `UserDetailsService` failures in
  `InternalAuthenticationServiceException`) and returns `503` instead of
  "Invalid username/email or password".
- `RedisConnectionFailureException` is mapped to `503` for any endpoint that does
  not catch it itself; the cache and limiter catch it earlier and fail open.

---

## 8. How Phase 6 was verified without spending API credits

Same approach as Phase 5: a local OpenAI stub (`backend/target/OpenAiStub.java`,
gitignored) on port 9099 plus PowerShell verification scripts, with the backend
started in different modes via environment overrides.

| Run | Env overrides that shape the scenario | Checks |
|-----|----------------------------------------|--------|
| Phase 5 regression, main | stub mode (defaults + tiny timeouts, stub base URL) | 67/67 |
| Phase 5 regression, trim | `OPENAI_MAX_HISTORY_MESSAGES=2` | 9/9 |
| Phase 5 regression, unconfigured | blank `OPENAI_API_KEY` | 9/9 |
| Phase 6 main | stub mode + `IDEMPOTENCY_CLEANUP_CRON=*/5 * * * * *` | 120/120 |
| Phase 6 limits | `OPENAI_READ_TIMEOUT=4s`, `OPENAI_MAX_RETRIES=0`, `AI_BULKHEAD_MAX_CONCURRENT=1`, `AI_BULKHEAD_MAX_WAIT=0ms`, `SEND_RATE_LIMIT_PER_MINUTE=2`, CB effectively disabled | 23/23 |
| Phase 6 circuit | `AI_CB_SLIDING_WINDOW_SIZE=10`, `AI_CB_MINIMUM_CALLS=4`, `AI_CB_FAILURE_RATE_THRESHOLD=50`, `AI_CB_WAIT_DURATION=4s`, `AI_CB_HALF_OPEN_CALLS=1`, `SEND_RATE_LIMIT_PER_MINUTE=0` | 22/22 |
| Phase 6 provider rate limit | `AI_RATE_LIMIT_PER_SECOND=1`, `AI_RATE_LIMIT_REFRESH_PERIOD=60s`, `SEND_RATE_LIMIT_PER_MINUTE=0` | 12/12 |

Total: **262 checks, 0 failures.**

What the runs prove:

- **Idempotency:** first send `201` and one provider call; replay with the same key
  returns identical message ids with zero provider calls and no new rows; same key
  with different content -> `409`; same key + same content in a different chat ->
  `409`; padded key (`"  key  "`) is trimmed and replays with the unpadded value;
  101-char key -> `400`; a failed send (upstream 401 -> `502`) stores no key and a
  retry with the same key is attempted again; another user reusing the same key
  succeeds independently. DB assertions cover the hash length (64) and
  `JSON_VALID(response_body)`.
- **Cleanup job:** a row back-dated 2 days is purged within one accelerated cron
  tick while a fresh key survives; log contains `Purged`.
- **Cache and analytics:** key `chat:list:{userId}` is created on first list with a
  TTL between 1 and 60s; a DB title edit is hidden behind the cached page (proving
  a cache hit); the most recently *active* chat (one that received a message) is
  first; sending evicts the cache; the `usage event` JSON appears on an
  `analytics-N` thread with `message.usage`, model `gpt-4o-mini`, tokens 7/11/18,
  chatId and assistant message id; page 2 and size 5 are never cached; create and
  delete evict.
- **Redis down:** with the container stopped, list is served from MySQL in under
  5s, send returns `201`, create works and is visible, `/actuator/health` is `503`
  DOWN, logs contain both fail-open warnings; after restart (`PING -> PONG`) the
  list returns `200` and the cache is repopulated.
- **MySQL down:** with the container stopped, `/api/health` stays `200 UP`,
  `/actuator/health` is `503 DOWN`, login and register return `503` with the
  backing-service message in under 6s, an authenticated list call returns `503`
  with the standard `ErrorResponse` (written by the JWT filter), send returns `503`,
  and a request without a token still gets `401`; after restart everything recovers.
- **Limits:** with a limit of 2 per minute: send 1 -> `201`, replay -> `201` (same
  ids), send 2 -> `201` (replay consumed no quota), send 3 -> `429` with
  `Retry-After` 1..60 and the standard shape, Redis counter key exists, provider
  call delta is 2, 4 messages stored. Bulkhead: a slow in-flight send
  (`trigger-timeout`) blocks the only slot; a concurrent send fails fast with
  `503 "AI provider is busy..."` in under 1.5s; the slow call still finishes `201`.
- **Circuit breaker:** baseline success, then a persistent-500 send -> `502`,
  exactly 3 provider attempts, nothing persisted, log shows `CLOSED -> OPEN`; the
  next send fails fast with `503 "(circuit open)"`, zero provider calls, nothing
  persisted; after the 4s wait the log shows `OPEN -> HALF_OPEN`; a successful probe
  `201` closes it (`HALF_OPEN -> CLOSED`) and the next send succeeds.
- **Provider rate limiter:** second send within the same window -> `429 "Too many AI
  requests..."` in under 1s, standard shape, provider delta 1, nothing persisted,
  log shows `OpenAI rate limiter rejected a call`.

Tooling notes:

- The stub got a `slow-call-start` log marker before its timeout sleep so the
  scripts can wait for the in-flight call instead of guessing with `Start-Sleep`.
- PowerShell 5.1's `Invoke-WebRequest` could not read the body of the `503` the
  filter writes (the response uses `Connection: close`); the script uses
  `curl.exe -s -o file -w "%{http_code}"` for that check. The server response was
  verified with `curl.exe` to be a complete `ErrorResponse` JSON.
- Circuit mode needs `AI_CB_MINIMUM_CALLS=4` (see the mid-retry nuance in Section
  2.2) so the failing request still returns `502` and the following one observes
  the open circuit.

In Phase 7 these become JUnit 5 + Mockito unit tests (mock `AiClient`, `StringRedisTemplate`,
`IdempotencyKeyRepository`) and integration tests (MockMvc + the stub / WireMock).

---

## 9. Q&A

**Q: Why is Retry the outermost decorator and not the innermost?**
If Retry were inside the circuit breaker, the breaker would see one outcome per
caller request instead of one per attempt, and a request that succeeds on attempt 2
would look like a single success (hiding flakiness). Outermost Retry means every
attempt is a distinct call for the breaker (so a flaky provider opens the circuit)
and every attempt spends a rate-limiter permit. The cost is the mid-retry open
described above - acceptable and visible in logs.

**Q: Why does an open circuit return 503 rather than 500 or 429?**
`503 Service Unavailable` is the standard "temporarily overloaded/unavailable,
retry later" signal; clients already treat it like upstream 429/5xx. `429` is
reserved for "you are sending too fast" (client should throttle), and `500` would
wrongly suggest a bug in our code.

**Q: Two users spam the endpoint at the same time - what protects the system?**
Layers: per-user Redis limit (30/min default) stops one user; provider rate limiter
(10/s) smooths global outbound rate; bulkhead (5 concurrent) bounds threads;
circuit breaker stops calling a failing provider; OpenAI connect/read timeouts and
bounded retries bound each call; the AI call holds no DB connection, so chat CRUD
stays responsive.

**Q: Why fail-open for Redis? Why not fail-closed for the rate limiter?**
The cache is an optimisation: serving from MySQL is slower but correct. The send
limit is a fairness/cost guard, not a security control; if Redis is down, blocking
every user from chatting would turn a cache outage into a full outage. The
provider-side quota, bulkhead and circuit breaker still cap real capacity.
A security control (e.g. login attempt throttling) would be fail-closed or backed
by the database instead.

**Q: How does cache invalidation avoid stale data?**
Every write path that changes the sidebar evicts `chat:list:{userId}`: create and
delete evict in `afterCommit` (so a concurrent reader cannot re-cache pre-commit
state), and a successful send evicts after TX 2. The 60s TTL is only a safety net
for missed evictions (crash between commit and evict).

**Q: Why cache the whole page response JSON rather than entity objects or query results?**
The cached value is exactly the API contract (`PageResponse<ChatResponse>`), so a
cache hit needs no mapping and cannot leak lazy JPA proxies. Entities must never be
serialized into Redis (session/lazy-loading issues, schema drift).

**Q: Your client retries a timed-out send. What happens?**
Without an `Idempotency-Key`: a second exchange is created and the provider is
called again (Phase 5 behaviour). With a key: if the first request completed, the
retry replays the stored `201`; if it failed before TX 2, no key row exists and the
retry is attempted normally. The window where both could execute concurrently is
closed by the unique constraint: only the winner commits and the loser replays it.

**Q: Why store a request hash instead of comparing the stored body?**
The stored body is the response, not the request. A SHA-256 of `chatId + content`
is fixed-size, comparable with `equals`, and avoids keeping a second copy of the
prompt text in plain columns (security scanners like Stripe's recommend hashing
for fingerprinting). A hash collision is computationally infeasible for this use.

**Q: What is pool exhaustion and how would you diagnose it?**
All HikariCP connections are in use, so callers wait for `connection-timeout` and
then fail. Symptoms: `503` backing-service responses, logs with
`SQLTransientConnectionException: Connection is not available, request timed out
after 3000ms`, Hikari metrics `hikaricp.connections.pending > 0` and
`active == max`. Fixes: shorten transactions, never call remote services inside a
transaction (as `MessageService` does), raise the pool only with DB capacity, add
query timeouts, and fix N+1 queries (`open-in-view` is off).

**Q: Why is `/api/health` 200 while `/actuator/health` is 503 when MySQL is down?**
They answer different questions. Liveness asks "is the process alive?" - if it
returns 503, Kubernetes/ECS may kill and restart it, which cannot fix a DB outage.
Readiness asks "can this instance serve traffic?" - 503 removes it from the load
balancer until the dependency recovers.

**Q: How does the frontend get a token refresh or re-login decision right during an outage?**
Because the API never returns `401` for "DB down": the JWT filter and the login
handler return `503`. Clients should retry `503` with backoff and only clear the
stored token on a real `401`.

**Q: What are the remaining gaps before this is fully production-grade?**
- Concurrent same-key requests still make two provider calls (reservation/`IN_PROGRESS`
  state would avoid it).
- The circuit breaker, rate limiter and bulkhead are per-instance in-memory;
  global limits across many instances need a shared store or careful sizing per instance.
- Analytics delivery is best effort; a transactional outbox is needed for at-least-once
  guarantees.
- Redis is a single node locally; ElastiCache with a replica/failover is the AWS answer.
- Fixed-window rate limit allows boundary bursts.
These are the classic Phase 12 (system design at scale) discussion points.
