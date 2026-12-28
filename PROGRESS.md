# Project Progress Checklist

Update this file at the end of every phase.

## Phase 1 - Project setup & local environment (Section 1)
- [x] Repository skeleton, `.gitignore`, `.env.example`
- [x] `docker-compose.yml` with MySQL 8.4 + health check
- [x] `backend/pom.xml` (Spring Boot 3.5.16, Java 17, Maven)
- [x] `AiChatbotApplication` + layered package structure
- [x] `application.yml` with env-var placeholders
- [ ] Local tools verified: JDK 17, Maven, Node.js, Docker Desktop, Git
      (verified: Maven 3.9.16, Docker 29.6.1, Git installed; JDK 17 and Node.js not installed yet - run uses JBR 25 via `JAVA_HOME`)
- [x] MySQL container healthy (`docker compose up -d mysql`)
- [x] Backend starts and `/actuator/health` reachable (`{"status":"UP"}`)

## Phase 2 - Database design (Section 6)
- [x] SQL schema script (users, chats, messages, FKs, indexes) - `backend/src/main/resources/db/schema.sql`
- [x] JPA entities: User, Chat, Message (+ Role, MessageRole)
- [x] Repositories: UserRepository, ChatRepository, MessageRepository
- [x] Switch `ddl-auto` to `validate` (enforced through `JPA_DDL_AUTO` default)
- [x] Interview notes: keys, relationships, lazy/eager, transactions, pagination - `docs/interview-notes/phase-2-database-design.md`
- [x] Verified: schema initialised in MySQL 8.4, Hibernate validation passes on startup

## Phase 3 - Security & authentication (Sections 4, 7)
- [x] `SecurityConfig`, `JwtService`, `JwtAuthenticationFilter` (+ `AppUserPrincipal`, `AppUserDetailsService`, JSON 401/403 handlers, CORS)
- [x] `POST /api/auth/register`, `POST /api/auth/login` (+ `GET /api/auth/me`, `GET /api/admin/ping` role check)
- [x] BCrypt password hashing, role-based authorization (`@PreAuthorize("hasRole('ADMIN')")`)
- [x] Interview notes: authN vs authZ, complete JWT flow - `docs/interview-notes/phase-3-security-jwt.md`
- [x] Verified: register 201 / duplicate 409 / validation 400 / login 200 / bad credentials 401 / invalid token 401 / USER->admin 403, ADMIN->admin 200

## Phase 4 - Chat & message APIs (Sections 3, 4)
- [x] `POST /api/chats`, `GET /api/chats`, `GET /api/chats/{chatId}`
- [x] `POST /api/chats/{chatId}/messages`, `DELETE /api/chats/{chatId}`
- [x] `GET /api/health`
- [x] DTOs, mappers, validation, `GlobalExceptionHandler`
      (added `PageResponse`, `BadRequestException`; handler now maps type-mismatch/missing-param -> 400, unsupported media type -> 415, not acceptable -> 406)
- [x] User-specific ownership checks (one user cannot read another user's chats)
      (all lookups via `findByIdAndOwner_Id` / `findByOwner_Id`; foreign chat returns 404 "Chat not found")
- [x] Postman examples for every endpoint - `docs/postman/ai-chatbot.postman_collection.json`
- [x] Interview notes - `docs/interview-notes/phase-4-chat-message-apis.md`
- [x] Verified: 47 checks pass (create/list/get/message/delete, pagination, validation, 415, chat ordering after touch, ownership isolation, DB cascade delete)

## Phase 5 - OpenAI integration (Section 5)
- [x] `OpenAIConfig` (`@ConfigurationProperties`), `OpenAIClient` (Responses API)
      (`config/OpenAIConfig` record + `client/AiClient` interface + `client/OpenAIClient`; `systemPrompt` and `maxHistoryMessages` added to `app.openai`)
- [x] Configurable `OPENAI_MODEL`, API key via env var only
      (key only from `OPENAI_API_KEY`; blank key still starts the app and the send endpoint returns 503; key is sent only in the Authorization header and never logged)
- [x] Connect/read timeouts, rate-limit & failure handling, retry policy
      (JDK HttpClient connect timeout + `JdkClientHttpRequestFactory` read timeout; retries HTTP 429/5xx/I-O errors with exponential backoff, honouring `Retry-After`; non-retryable 4xx, malformed or incomplete responses fail fast; mapped to 502/503/504 via `AiProviderException`)
- [x] Token usage tracking persisted on messages
      (assistant `Message.setTokenUsage(prompt/completion/total)` from Responses `usage`; user rows stay NULL; returned in `SendMessageResponse` and chat detail)
- [x] End-to-end chat flow explanation (React -> Spring -> OpenAI -> back)
      (README Section 9 + `docs/interview-notes/phase-5-openai-integration.md`)
- [x] Verified: 85 checks pass against a local Responses API stub (success + history context, 429 retry recovers, 500 x3 -> 502, 401 no retry -> 502, malformed JSON / empty output -> 502, read timeout x3 -> 504, failures persist nothing, history trimming, missing key -> 503)

## Phase 6 - Reliability & caching (Sections 12, 14)
- [x] Resilience4j: retry with backoff, circuit breaker, rate limiter, bulkhead
      (`config/ResilienceConfig` + `config/ResilienceProperties` build plain beans; `client/ResilientAiClient` (`@Primary`) decorates `OpenAIClient` as `Retry(CircuitBreaker(RateLimiter(Bulkhead(OpenAIClient))))`; `OpenAIClient` does one attempt and throws `RetryableAiProviderException` for 429/5xx/timeout/connect errors; retry = `OPENAI_MAX_RETRIES + 1` attempts with exponential backoff 300ms..2s or the provider `Retry-After` (capped 5s); count-based CB (window 40, min calls 20, 50%, 15s open, 3 half-open probes) counts only retryable errors and ignores guard rejections; guard rejections -> 503 busy / 429 provider rate limit / 503 circuit open)
- [x] Redis caching where it helps (e.g. chat metadata / rate limits)
      (`service/ChatListCache`: `chat:list:{userId}` caches `GET /api/chats` page 1 size 20 for `CHAT_LIST_CACHE_TTL` (60s), evicted after commit on create/delete and after a send; manual Jackson JSON, fail-open when Redis is down. `service/SendRateLimiter`: per-user fixed-window Lua `INCR`+`EXPIRE` on `ratelimit:send:{userId}:{epochMinute}`, `SEND_RATE_LIMIT_PER_MINUTE` (30, 0 disables), fail-open, `429` + `Retry-After`; checked after the idempotent replay check so retries use no quota)
- [x] Async usage analytics via SQS (optional deploy) + DLQ
      (`analytics/UsageEvent` (eventId, eventType `message.usage`, userId, chatId, assistantMessageId, model, tokens, occurredAt - no message content), `UsageEventPublisher`; `@Async("analyticsExecutor")` in `config/AsyncConfig` (1-2 threads, queue 200); `LogUsageEventPublisher` is the default (`USAGE_ANALYTICS_SQS_ENABLED=false`), `SqsUsageEventPublisher` when `true` (AWS SDK v2, credentials from the default provider chain; a queue redrive policy moves poison messages to the DLQ); publish is fire-and-forget - analytics failures never fail the chat turn)
- [x] Idempotency for message send
      (optional `Idempotency-Key` header, trimmed, max 100 chars -> 400; `idempotency_keys` table + `entity/IdempotencyKey` + `repository/IdempotencyKeyRepository`; request hash = SHA-256 of `chatId + "\n" + content`; same key + same request replays the stored 201 response (no provider call, no new rows, no quota); same key + different request -> `409` `IdempotencyConflictException`; row commits in the same TX as both messages; concurrent duplicate caught via unique `(user_id, idempotency_key)` (`DataIntegrityViolationException`) and answered with the winner's response; `service/IdempotencyCleanupJob` purges rows older than `IDEMPOTENCY_RETENTION` (24h) daily at 03:00 (`IDEMPOTENCY_CLEANUP_CRON`))
- [x] Graceful degradation when OpenAI/MySQL is down
      (Hikari `connection-timeout`/`validation-timeout` bind as plain ms (3000/2000) so MySQL failures fail fast; `GlobalExceptionHandler` maps `CannotCreateTransactionException`/`DataAccessResourceFailureException`/`QueryTimeoutException`/`RedisConnectionFailureException` and wrapped login failures to 503 "A backing service is temporarily unavailable. Please retry shortly."; `JwtAuthenticationFilter` writes a 503 `ErrorResponse` when the user store cannot be reached; Redis outage degrades to MySQL and allows sends; `/api/health` stays 200 (liveness) while `/actuator/health` reports 503 DOWN (readiness). Verified: MySQL down -> `/api/health` 200, `/actuator/health` 503, login/register/list/send 503 within seconds, recovery after restart; Redis down -> list 200 from MySQL, send 201, warnings logged, cache repopulates after restart)
- [x] Interview notes: 503s, pool exhaustion, timeouts - `docs/interview-notes/phase-6-reliability-caching.md`
- [x] Verified: 262 checks pass against the local Responses API stub - Phase 5 regression 67/67 (main) + 9/9 (trim) + 9/9 (unconfigured); Phase 6 main 120 (idempotency first send/replay/409/400/padded key/cross-user/failed send not cached, cleanup job purge, cache hit/TTL/eviction/ordering/page-scope, async usage event on the analytics thread, Redis-down and MySQL-down degradation with recovery), limits 23 (per-user 429 + `Retry-After`, replay consumes no quota, bulkhead 503 while a slow call is in flight), circuit 22 (retries exhausted -> 502 + CLOSED->OPEN, fail fast 503 without a provider call, OPEN->HALF_OPEN->CLOSED after a successful probe), ratelimit 12 (provider rate limiter 429, nothing persisted)

## Phase 7 - Testing (Section 17)
- [x] JUnit 5 + Mockito service unit tests
      (53 fast unit tests, no Spring context, no Docker: `MessageServiceTest` 14 (idempotent replay/409/400 key, rate-limit 429 + `Retry-After`, 502/503/504 mapping, history passing, cache evict + usage event only after TX 2), `ChatListCacheTest` 10 (hit/TTL/evict/evict-after-commit/fail-open/serialization), `SendRateLimiterTest` 7 (Lua script args, allow/deny, `Retry-After`, disabled + fail-open), `OpenAIClientTest` 14 (request body map, usage parsing, 429/5xx retryable, 4xx non-retryable, malformed JSON, empty output, missing key, timeout -> retryable, `Retry-After` cap; stubbed with the JDK `com.sun.net.httpserver.HttpServer`), `ResilientAiClientTest` 8 (real Resilience4j guards: retry then success, exhaustion maps provider status, circuit opens + fails fast, non-retryable escapes, half-open recovery, rate limiter 429, bulkhead 503, error mapping); `backend/src/test/java/com/example/aichatbot/{service,client}/`)
- [x] Controller tests (MockMvc), repository tests, integration tests
      (33 `@WebMvcTest` slice tests: `ChatControllerTest` 21 (create/list/get/send/delete happy paths + validation, 404/400/409/429/502/503/504 mappings, pagination defaults, `Idempotency-Key` pass-through) and `AuthControllerTest` 12 (register 201 without password fields, validation, duplicate 409, malformed JSON, login 200, bad credentials 401, backing-store failure 503, `/api/auth/me` 200/404); `@MockitoBean` for services and the filter's `JwtService`/`AppUserDetailsService`; real `AuthenticationPrincipalArgumentResolver` imported; 18 Testcontainers tests: `support/TestInfrastructure` boots singleton MySQL 8.4 (init script `db/schema.sql`, Hibernate `validate`) + Redis 7; `RepositoryTest` 11 `@DataJpaTest` (finders/duplicates, owner scoping, ordering + pagination tie-break, chronological messages + token columns, cascade deletes, per-user idempotency keys, cleanup delete) and `ChatFlowIntegrationTest` 7 `@SpringBootTest` (register -> login -> create -> cached list -> send with idempotency replay/409/history/cascade -> provider 500 recovery -> per-user 429 + `Retry-After` -> cleanup job -> ownership 404 -> health); AI provider stubbed by a local JDK `HttpServer`; classes tagged `@Tag("integration")`, runnable with `-DexcludedGroups=integration`; `backend/src/test/java/com/example/aichatbot/{controller,repository,integration,support}/`)
- [x] Postman collection
      (already present from Phase 4 - `docs/postman/ai-chatbot.postman_collection.json` covers every endpoint: auth, chats CRUD, messages with `Idempotency-Key`, health)
- [x] Interview notes: unit vs integration testing - `docs/interview-notes/phase-7-testing.md`
- [x] Verified: `mvn test` -> 104 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS (~45s warm; unit 53, web slices 33, Testcontainers repository 11 + integration 7; first run pulls `mysql:8.4` + `redis:7-alpine`)

## Phase 8 - React frontend (Section 8)
- [x] Vite + React scaffold in `frontend/`
      (Vite 7.3.8 + `@vitejs/plugin-react` 5.2, React 19.3, react-router-dom 7.18, axios 1.23; `package.json`, `vite.config.js` (dev 5173 strictPort, preview 4173), `index.html`, `public/favicon.svg`, `.env.example` (`VITE_API_BASE_URL`); no CSS framework and no icon library - hand-written CSS tokens in `styles/global.css` and inline SVG `components/Icons.jsx`)
- [x] Register, login, dashboard, sidebar, new chat, messages, loading/error states
      (`pages/LoginPage` (inline validation, session-expired notice, returns to `state.from`), `pages/RegisterPage` (client rules mirror `RegisterRequest`, server `fieldErrors` + 409 mapped onto fields, auto-login), `pages/ChatPage` (single state owner: paged sidebar list + "Load older chats", active chat via `/chats/:chatId`, optimistic send, new chat, delete with inline confirm, invalid id -> `/`), `components/ChatSidebar` (dark sidebar, off-canvas drawer <= 820px with hamburger/backdrop/Escape, skeleton/empty/error states, user chip + logout), `components/MessageList` (user/assistant bubbles, typing dots, token-count tooltip, failed-exchange card with Retry/Dismiss, auto-scroll), `components/MessageInput` (auto-grow textarea, Enter sends / Shift+Enter newline, 4000-char counter), `components/ProtectedRoute`, `components/ConnectionScreen` (503/network keeps the stored token + Try again), `components/LoadingScreen`, `styles/{global,auth,chat}.css`. Failed sends stay local as "Not sent" and Retry reuses the SAME `Idempotency-Key` - failed sends store no idempotency row so the provider is called again, while a timeout after the exchange committed replays the stored 201 instead of duplicating messages)
- [x] Axios instance with JWT interceptor, `VITE_API_BASE_URL`
      (`api/client.js`: base URL from `VITE_API_BASE_URL` (default `http://localhost:8080`), 60s timeout, request interceptor adds `Authorization: Bearer`, response interceptor clears storage + emits `UNAUTHORIZED_EVENT` on 401 except from `/api/auth/login` and `/api/auth/register`; `api/auth.js`, `api/chats.js` (passes `Idempotency-Key`), `utils/errors.js` (`toApiError` -> status/message/fieldErrors/retryAfter from `ErrorResponse`), `utils/format.js`; `auth/storage.js` localStorage token + user with in-memory fallback; `auth/AuthContext.jsx` state machine `checking|authenticated|anonymous|unreachable` - only a real 401 clears the session, 503/network keeps the token and shows the retry screen)
- [x] CORS configured for `http://localhost:5173` (done and verified in Phase 3)
- [x] Verified: `npm install` (93 packages) and `npm run build` (Vite 7.3.8, 120 modules, JS 361 kB / 117 kB gzip, CSS 21 kB / 4.9 kB gzip); browser E2E against the real backend + a local Responses API stub: 11/11 flows PASS - logged-out redirect -> register (empty/mismatch validation) -> auto-login -> welcome dashboard -> new chat -> send + assistant reply (32 tokens) -> `[fail-once]` simulated provider 500 -> "Not sent" bubble + error card -> Retry (same key) succeeds with no duplicate -> reload keeps session + 4 messages -> second chat + sidebar switching -> inline-confirm delete -> welcome panel -> 390x844 mobile off-canvas sidebar -> logout -> wrong password 401 banner -> re-login with chats restored. One bug found and fixed during verification: `global.css` was bundled after `chat.css`, so `.icon-button` overrode `.menu-button`/`.sidebar-close` `display:none` on desktop - `global.css` is now imported first in `main.jsx` and computed `display:none` was re-verified at 1280px (visible at 390px). Verified with Node v24.11.1 (this machine has no Node on PATH; the Playwright-bundled Node was prepended to PATH for the run)

## Phase 9 - Docker & Compose (Section 9)
- [ ] Backend Dockerfile (multi-stage, non-root)
- [ ] Frontend Dockerfile (build + static serving)
- [ ] Full `docker-compose.yml` (backend, frontend, mysql) + health checks
- [ ] Full stack verified locally

## Phase 10 - AWS architecture (Section 10)
- [ ] S3 + CloudFront + ACM (+ Route 53 optional)
- [ ] ECR + ECS Fargate + ALB + auto scaling
- [ ] RDS MySQL in private subnets, security groups, backups
- [ ] VPC (public/private subnets, IGW, NAT), Secrets Manager, CloudWatch
- [ ] Budget alerts & cleanup documented

## Phase 11 - CI/CD (Section 11)
- [ ] GitHub Actions CI: compile, tests, SonarQube, Docker build, push to ECR
- [ ] GitHub Actions CD: OIDC to AWS, ECS deploy, S3 upload, CloudFront invalidation
- [ ] No hardcoded AWS credentials
- [ ] Troubleshooting guide for failed pipelines

## Phase 12 - System design HLD & LLD (Sections 12, 13)
- [ ] HLD: scaling 1k / 10k / 100k users, capacity assumptions, Redis, SQS, replicas
- [ ] LLD: class, sequence, component diagrams; patterns (Strategy, Repository)
- [ ] Interview notes: scaling, bottlenecks, deploy without downtime

## Phase 13 - Monitoring & logging (Section 15)
- [ ] Actuator metrics + CloudWatch dashboards/alarms/alerts
- [ ] Incident troubleshooting playbook

## Phase 14 - Optional Kubernetes / EKS (Section 18)
- [ ] Deployment, Service, ConfigMap, Secret, Ingress, HPA, probes YAML
- [ ] EKS vs ECS Fargate comparison

## Phase 15 - Documentation & interview prep (Sections 19, 20)
- [ ] README, HLD/LLD docs, schema, API docs, AWS guide, CI/CD guide, troubleshooting guide
- [ ] Interview question bank with concise answers per module
