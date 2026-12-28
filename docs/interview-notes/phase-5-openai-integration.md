# Phase 5 - OpenAI integration (interview notes)

Phase 5 connects the chat use case from Phase 4 to the OpenAI Responses API.
`POST /api/chats/{chatId}/messages` now performs a complete conversation turn:
validate + authorize, build the context, call OpenAI, persist the user message
and the assistant reply together, and return both.

Key code:

- `config/OpenAIConfig.java` - `@ConfigurationProperties(prefix = "app.openai")` record
- `client/AiClient.java`, `client/AiMessage.java`, `client/AiCompletion.java` - provider-neutral abstraction
- `client/OpenAIClient.java` - the only class that knows the OpenAI HTTP contract
- `service/MessageService.java` - send-message orchestration (`TransactionTemplate` around the HTTP call)
- `dto/SendMessageResponse.java` - `{ chatId, userMessage, assistantMessage }`
- `exception/AiProviderException.java` + `GlobalExceptionHandler` - 502/503/504 mapping

---

## 1. End-to-end chat flow (React -> Spring -> OpenAI -> back)

```mermaid
sequenceDiagram
    participant R as React (Phase 8) / Postman
    participant J as JwtAuthenticationFilter
    participant C as ChatController
    participant M as MessageService
    participant DB as MySQL
    participant O as OpenAI Responses API

    R->>J: POST /api/chats/{chatId}/messages + Bearer JWT
    J->>J: verify JWT, load user, set SecurityContext
    J->>C: authenticated request -> AppUserPrincipal
    C->>C: Bean Validation on SendMessageRequest
    C->>M: sendMessage(ownerId, chatId, request)
    M->>DB: TX 1: findByIdAndOwner_Id + load messages chronologically
    DB-->>M: chat history (trimmed to last N messages)
    M->>O: POST {OPENAI_BASE_URL}/responses (Authorization: Bearer key)
    Note over M,O: no DB transaction open here (connect + read timeouts, retries on 429/5xx/timeout)
    O-->>M: 200 { output: [message with output_text], usage: {input_tokens, output_tokens, total_tokens} }
    M->>DB: TX 2: insert USER message, insert ASSISTANT message + token usage, touch chat.updated_at
    M-->>C: SendMessageResponse { chatId, userMessage, assistantMessage }
    C-->>R: 201 application/json
```

Numbered:

1. `JwtAuthenticationFilter` validates the token and sets `AppUserPrincipal` (user id, role).
2. `ChatController.sendMessage` binds `@Valid SendMessageRequest` and passes `principal.getId()` + `chatId` to `MessageService`. The owner id never comes from the client.
3. **Transaction 1** (read-only work): ownership check `findByIdAndOwner_Id(chatId, ownerId)` (foreign/unknown -> `404` before any provider call) and history load.
4. History = every stored message of the chat in `(created_at, id)` order plus the pending user message, trimmed to the most recent `app.openai.max-history-messages` (default 20).
5. `OpenAIClient` maps the history to the Responses API payload and performs the HTTP call **outside** any DB transaction.
6. On success, **transaction 2** reloads the owned chat, inserts the `USER` message, inserts the `ASSISTANT` message with token usage, and calls `chat.touch()` so the chat moves to the top of the sidebar. Both rows commit together.
7. The controller returns `201` with both messages. The React client (Phase 8) appends/refetches the chat and displays the assistant reply with usage metadata.

---

## 2. Responses API contract

Request (`POST {OPENAI_BASE_URL}/responses`):

```json
{
  "model": "gpt-4o-mini",
  "instructions": "You are a helpful assistant.",
  "input": [
    { "role": "user", "content": "Plan a 3-day trip to Kyoto" },
    { "role": "assistant", "content": "..." },
    { "role": "user", "content": "Make it cheaper" }
  ],
  "store": false
}
```

Response (fields we consume):

```json
{
  "id": "resp_...",
  "status": "completed",
  "output": [
    {
      "type": "message",
      "role": "assistant",
      "content": [ { "type": "output_text", "text": "Day 1 ..." } ]
    }
  ],
  "usage": { "input_tokens": 120, "output_tokens": 310, "total_tokens": 430 }
}
```

Implementation notes:

- `OpenAIClient` parses the response into private records (`ResponsesResponse`, `OutputItem`, `ContentPart`, `Usage`) annotated with `@JsonIgnoreProperties(ignoreUnknown = true)` so new provider fields never break us.
- Reply text = concatenation of `output_text` parts of all `message` items; if the result is blank -> `502` ("AI provider returned no assistant message"). `output: []` is treated as incomplete.
- Token mapping: `input_tokens -> promptTokens`, `output_tokens -> completionTokens`, `total_tokens -> totalTokens`.
- `store: false` keeps the provider from storing the conversation server-side (data minimisation; MySQL is our source of truth).
- The system prompt is sent as `instructions` (a first-class field) rather than as a fake input message.

Why the Responses API instead of Chat Completions? It is OpenAI's current unified API
(used by their own SDKs for new projects); the request/response shapes are still tiny and
easy to isolate. The rest of the app only sees `AiClient.createReply(List<AiMessage>)`,
so swapping to Chat Completions or another provider touches exactly one class
(`OpenAIClient`) - Strategy pattern.

---

## 3. Configuration & secret handling

`OpenAIConfig` is a record bound from `app.openai.*`; compact-constructor defaults keep
the app usable even if a property is omitted:

| Property | Env var | Default | Notes |
|----------|---------|---------|-------|
| `api-key` | `OPENAI_API_KEY` | *(empty)* | Secret. Never logged, never returned to clients, never in React |
| `model` | `OPENAI_MODEL` | `gpt-4o-mini` | Change model without code change |
| `base-url` | `OPENAI_BASE_URL` | `https://api.openai.com/v1` | Overridable for proxies / local stubs in tests |
| `connect-timeout` | `OPENAI_CONNECT_TIMEOUT` | `5s` | TCP connect timeout |
| `read-timeout` | `OPENAI_READ_TIMEOUT` | `30s` | Time waiting for the provider response |
| `max-retries` | `OPENAI_MAX_RETRIES` | `2` | Extra attempts after the first (total 3) |
| `system-prompt` | `OPENAI_SYSTEM_PROMPT` | `You are a helpful assistant.` | Sent as `instructions` |
| `max-history-messages` | `OPENAI_MAX_HISTORY_MESSAGES` | `20` | Most recent messages sent as context |

Design choices:

- **Missing key does not stop startup.** The app still serves auth, chat CRUD and health; only the send endpoint fails fast with `503 "AI provider is not configured. Set OPENAI_API_KEY."`. A developer without a key can still run and test everything else, and a misconfigured deployment shows a clear warning in the log at startup.
- **The key only exists in the backend process environment** (`.env` locally, Secrets Manager / ECS task definition on AWS). The browser calls Spring; Spring calls OpenAI server-to-server. Putting the key in React would leak it to every visitor.
- `OpenAIClient` logs only status codes, attempt numbers and exception messages - never the `Authorization` header or the API key. Verification asserts the key string never appears in `backend.log`.

---

## 4. Timeouts, retries and rate limits

Transport: JDK `java.net.http.HttpClient` via Spring's `JdkClientHttpRequestFactory`
and `RestClient`. `connectTimeout` is set on the `HttpClient`; `readTimeout` on the
request factory. Without timeouts a hung provider would tie up Tomcat request threads
until they are exhausted.

Retry policy (bounded, ~10 lines in `OpenAIClient`):

| Upstream outcome | Retried? | Final API status after retries |
|------------------|----------|-------------------------------|
| HTTP 429 Too Many Requests | Yes | `503` "temporarily unavailable (HTTP 429)" |
| HTTP 5xx (incl. 504) | Yes | `502` (or `504` for upstream 504) |
| Connect error / read timeout / I/O error | Yes | `502` (connect) or `504` (timeout) |
| Other HTTP 4xx (400, 401, 403, 404) | **No** - client bug or invalid key, retrying wastes time | `502` "rejected the request (HTTP 4xx)" |
| Malformed / unparseable JSON body | **No** | `502` "unexpected response" |
| Valid JSON without assistant text | **No** | `502` "no assistant message" |
| Missing API key | **No** - fails before any network call | `503` "not configured" |

Backoff:

- Exponential: `300ms * 2^(attempt-1)` capped at `2s` (300ms, 600ms, ...).
- If the provider sends `Retry-After` delta-seconds, that value is used instead,
  capped at `5s` so one request cannot block a Tomcat thread for minutes.
  HTTP-date form falls back to exponential backoff.
- Interrupted sleep restores the interrupt flag and aborts with `503`.

Retrying a `POST /responses` is not perfectly idempotent: if the provider generated a
reply but the connection dropped before we read it, a retry bills a second generation.
This is an accepted trade-off for transient 429/5xx/timeout errors, bounded by
`maxRetries` (default 2). Phase 6 adds Resilience4j (circuit breaker, bulkhead, rate
limiter) and idempotency for message send to make this production-grade at scale.
Phase 5 deliberately keeps the retry loop hand-written so the mechanics are explicit
before swapping in the library.

---

## 5. Failure handling contract

All provider failures become `AiProviderException(HttpStatus, safeMessage)` and are
rendered by `GlobalExceptionHandler` into the same `ErrorResponse` shape as every other
error (`timestamp, status, error, message, path`):

| Scenario | HTTP status | Client sees |
|----------|-------------|-------------|
| `OPENAI_API_KEY` blank | `503` | "AI provider is not configured. Set OPENAI_API_KEY." |
| 429 persists after retries | `503` | "AI provider is temporarily unavailable (HTTP 429)" |
| Provider 400/401/403/etc | `502` | "AI provider rejected the request (HTTP 401)" |
| Provider 5xx persists after retries | `502` | "AI provider is temporarily unavailable (HTTP 500)" |
| Read timeout persists | `504` | "AI provider timed out" |
| Connect refused | `502` | "Could not reach AI provider" |
| Malformed body / no assistant text | `502` | "AI provider returned an unexpected response" / "...no assistant message" |

Rules:

- Upstream error bodies (which can contain provider internals or echoed request data) are **not** forwarded to clients; only the status code appears in the safe message.
- Expected upstream failures are logged at `WARN` (with status/attempt, no stack trace, no key) - they are not bugs in our code. Only unexpected exceptions hit the generic `ERROR` handler.
- `400` validation / `401` / `404` ownership failures short-circuit before any provider call (verified: the stub receives zero requests for those).
- Nothing is persisted when the AI call fails: user message + assistant message are written in one transaction only after the provider succeeds, so a failed request leaves the chat untouched and the client can safely retry.

---

## 6. Token usage tracking

- The assistant `Message` stores `prompt_tokens`, `completion_tokens`, `total_tokens` from the provider's `usage` block (`Message.setTokenUsage(...)`). User rows keep `NULL` - they do not consume tokens.
- Values are returned in `SendMessageResponse.assistantMessage` and in `GET /api/chats/{chatId}` (`MessageResponse`), so the UI can show usage per reply.
- Why per message instead of per chat? The assistant message is the billable unit; summing `total_tokens` per user/chat/month is a simple aggregate query. Phase 6 can stream these events to SQS for usage analytics and cost dashboards without schema changes.
- `usage` is optional in the parser: if a provider omits it, the columns stay `NULL` rather than failing the request.

---

## 7. Why the OpenAI call sits outside a DB transaction

Naive implementation: put `@Transactional` on `sendMessage`, load history, call OpenAI,
save both messages. Problem: the JDBC connection is checked out for the entire HTTP
call (up to `read-timeout`, ~30s in production). With 10 concurrent slow completions
and a default HikariCP pool of 10, the whole application stalls - even login and chat
listing wait for a connection. Long transactions also block InnoDB purge and hold
locks/gap locks.

Instead `MessageService` uses two short programmatic transactions (`TransactionTemplate`):

1. **TX 1** - ownership check + load history; commit; connection returned to pool.
2. **HTTP call** - no DB connection held.
3. **TX 2** - reload owned chat, insert both messages, touch chat; commit.

Consequences worth mentioning in an interview:

- If TX 2 fails after OpenAI succeeded, the reply is lost and might be re-billed on retry (rare; DB outage scenario). The alternative - persisting before the call - leaves dangling user-only messages and still cannot make the pair atomic with the external call. There is no distributed transaction across OpenAI and MySQL; Phase 6 idempotency keys address client retries.
- If the user deletes the chat while the provider is thinking, TX 2's ownership lookup returns `404` and nothing is written - no orphan messages, because the FK points at the chat id.
- Constructor-injected `TransactionTemplate` avoids the spring `@Transactional` self-invocation pitfall (an internal call on `this` bypasses the proxy). An alternative is a second `@Service` bean with `@Transactional` methods.

History is read in TX 1 before the new message exists, so the pending user message is
appended in memory; the DB insert happens only in TX 2. This keeps the pair atomic and
prevents "user message saved without reply" rows.

---

## 8. Context management

- Every new request sends the conversation so far as context (`user`/`assistant` roles in chronological order), which is what makes the chatbot remember previous turns.
- `OPENAI_MAX_HISTORY_MESSAGES` (default 20) caps the context to the most recent messages **including the pending user message**; older messages stay in MySQL but are not sent. This bounds token cost and latency for long chats.
- Trimming keeps a contiguous tail of the conversation; if a future version needs strict role alternation it can drop a leading `assistant` message.
- Message length is capped at 4000 characters (`SendMessageRequest`), so the worst-case payload is bounded: `20 * 4000` chars + system prompt.
- Future improvements: token-aware truncation with `tiktoken`-style counting, rolling summaries for very long conversations, and per-user token quotas (Phase 6+).

---

## 9. How Phase 5 was verified without spending API credits

A tiny local stand-in for the Responses API (`backend/target/OpenAiStub.java`, single-file
JDK HTTP server, gitignored) was started on port 9099 and the backend pointed at it with
`OPENAI_BASE_URL=http://127.0.0.1:9099/v1`, `OPENAI_API_KEY=test-key`,
`OPENAI_READ_TIMEOUT=1s`. The stub requires the exact bearer token, echoes how many
input messages and which model/instructions it received, returns fixed usage
`7/11/18`, and exposes failure triggers in the user message (`trigger-429`,
`trigger-500`, `trigger-401`, `trigger-badjson`, `trigger-nooutput`, `trigger-timeout`).

85 checks passed across three backend runs:

- **Main run (67 checks):** full exchange (`201` with both messages; assistant content echoes request; model `gpt-4o-mini`; instructions present; tokens 7/11/18 in response, DB and `GET /api/chats/{id}`; user row token columns NULL), second exchange proving history is sent (`inputs=3`), guards never call the provider (401/404/400), 429-then-success recovers transparently in exactly 2 calls, persistent 500 -> `502` after exactly 3 calls, 401 -> `502` after 1 call, malformed JSON -> `502` (1 call), empty output -> `502` (1 call), read timeout -> `504` after 3 calls and >= 3s, and in every failure case the DB row count is unchanged. Also: API key and Authorization header never appear in the backend log.
- **Trim run (9 checks):** backend started with `OPENAI_MAX_HISTORY_MESSAGES=2`; first message sends 1 input, second sends only the 2 newest messages (`inputs=2`) while MySQL still stores all 4 rows.
- **Unconfigured run (9 checks):** backend started with blank `OPENAI_API_KEY`; send returns `503` with the standard error shape, nothing is persisted, chat stays readable, and startup logged the warning.

Why a stub? Real keys cost money, are rate-limited and cannot deterministically produce
429/500/timeouts in CI. In Phase 7 these scenarios become JUnit 5 + Mockito unit tests
(`AiClient` mocked in `MessageServiceTest`) and integration tests (MockMvc + WireMock /
the same stub), so they run on every pipeline.

---

## 10. Q&A

**Q: Why not call OpenAI directly from React?**
The API key would ship to every browser (extractable from devtools) and could be abused for unlimited spend. Also the backend owns conversation persistence, ownership checks, token accounting, retries and rate limiting. Keeping the key server-side is the standard proxy pattern.

**Q: Why does a missing API key return 503 instead of failing at startup?**
Startup fail-fast is good for production misconfiguration, but bad for local development: chat CRUD, auth and health checks do not need OpenAI. A `WARN` log plus a clear `503` on the one dependent endpoint gives a better developer experience while still being visible. In production, the health/startup check can escalate this to a readiness failure (Phase 10+).

**Q: Why is 503 returned for an exhausted 429 and 502 for an exhausted 500?**
`503 Service Unavailable` tells clients "temporarily overloaded, retry later" - fitting for rate limiting. `502 Bad Gateway` tells them our upstream returned an invalid response (4xx bug or 5xx failure). `504 Gateway Timeout` is specifically an upstream timeout. All three are 5xx - the client's request was valid; the failure is on the dependency side, which is also why they are logged as warnings rather than errors.

**Q: How do you avoid double replies if a client retries a timed-out request?**
In Phase 5 a retry creates another exchange (two more rows). The browser UI disables the send button while waiting and shows a retry affordance; the user message is not persisted on failure, so retrying from the UI produces a single clean exchange. Phase 6 adds an `Idempotency-Key` header stored per user/chat so repeated POSTs with the same key return the original response instead of calling OpenAI twice.

**Q: What about two users spamming the endpoint?**
Per-request timeouts + retry bounds protect threads; Phase 6 adds per-user rate limiting (Redis/Bucket4j or Resilience4j RateLimiter), bulkheads to isolate AI calls from the rest of the API, and circuit breaking when the provider degrades.

**Q: Why does `OpenAIClient` implement `AiClient` instead of being injected directly?**
Dependency inversion: `MessageService` depends on the capability ("give me a reply for this conversation"), not on OpenAI's HTTP details. Tests inject a fake `AiClient` with no network; a second provider can be selected via configuration without touching business logic (Strategy pattern).

**Q: Why keep message history server-side instead of sending it from the browser?**
Server-side history is authoritative (the client cannot inject fake assistant turns to manipulate the model, and cannot omit context by accident). The request body stays tiny: just `{ "content": "..." }`.

**Q: What happens if the provider returns multiple `message` items or non-text items?**
The parser concatenates all `output_text` content parts across all `message` items and ignores other item types (e.g. tool calls) - forward compatible with richer response shapes. If no text is found, it fails with `502` instead of persisting an empty assistant message.

**Q: How would you unit test `MessageService`?**
Mock `AiClient` (return a fixed `AiCompletion`), mock repositories, use a real or mocked `PlatformTransactionManager`/`TransactionTemplate`. Assert: history contains prior messages plus the pending user message in order; trimming respects `maxHistoryMessages`; assistant message has token usage set; `chat.touch()` called; on `AiProviderException` no `saveAndFlush` happens. Phase 7 implements these with Mockito.
