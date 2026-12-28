# High-Level Design (HLD) - AI Chatbot platform at scale

Phase 12 design document. It describes the system **as built in Phases 1-11** and the target
architecture for **1k, 10k and 100k monthly active users (MAU)**. Every "as-built" statement was
checked against the code, `application.yml`, `db/schema.sql` and `infra/terraform/`; the capacity
numbers are analytical estimates (stated assumptions + Little's law), **not** results of a load test.

- Companion low-level design: [`LLD.md`](LLD.md) (classes, sequences, patterns).
- Interview notes: [`../interview-notes/phase-12-system-design.md`](../interview-notes/phase-12-system-design.md).
- Cloud runbook and Terraform inventory: [`../aws/README.md`](../aws/README.md).

---

## 1. Scope and goals

**Functional (as-built):** register/login with JWT, per-user private chat threads, send a message and
receive an AI reply (OpenAI Responses API, history context, token usage stored), list/read/delete
chats, paginated sidebar, idempotent retries, per-user send rate limiting, async usage events.

**Design goals**

| Goal | How the design pursues it |
|------|---------------------------|
| Never lose or duplicate a chat turn on retry | Idempotency-Key bound to a stored response; atomic TX of both messages + key |
| Stay responsive when the AI provider is slow or down | Outbound call outside DB transactions; Retry/CircuitBreaker/RateLimiter/Bulkhead; explicit 503/429 |
| Degrade, do not fail, when Redis is down | Cache and rate limiter are fail-open; MySQL remains the source of truth |
| Scale statelessly | No HTTP session, JWT identity, all state in MySQL/Redis/S3, tasks replaceable |
| Secure by default | Stateless Spring Security chain, ownership-scoped queries, secrets out of the repo, OIDC in CI/CD |
| Low idle cost for a demo, clear path to 100k | Single NAT, single-AZ micro RDS, optional Redis in the baseline; explicit scale-up levers below |

**Non-goals (not built):** streaming token responses, multi-tenant organizations, file/image
attachments, fine-tuning, real-time collaboration, multi-region active-active.

---

## 2. System context

```mermaid
flowchart LR
    U[Browser<br/>React 19 SPA] -->|HTTPS| CF[CloudFront<br/>SPA rewrite + TLS]
    CF -->|"default /*"| S3[(S3 frontend bucket<br/>private + OAC)]
    CF -->|"/api/*"| ALB[ALB<br/>origin-verify header only]
    ALB --> APP[ECS Fargate tasks<br/>Spring Boot 3 backend]
    APP -->|JDBC 3306| DB[(RDS MySQL 8.4)]
    APP -->|Redis 6379| RD[(ElastiCache Redis<br/>optional)]
    APP -->|"HTTPS /responses"| OAI[OpenAI Responses API]
    APP -->|SendMessage| SQS[[SQS usage queue + DLQ]]
    APP -->|GetSecretValue| SM[Secrets Manager<br/>OpenAI key, JWT, DB password]
    APP -->|logs/metrics| CW[CloudWatch Logs + Alarms]
    GH[GitHub Actions CD<br/>OIDC role] -->|push image| ECR[ECR] --> APP
    GH -->|s3 sync + invalidation| S3
    GH --> CF
```

Trust boundaries: the browser is untrusted (JWT on every API call, DTO validation, ownership checks);
the internet only reaches CloudFront (and the ALB only accepts the CloudFront origin-facing prefix
list plus the `X-Origin-Verify` header); backend tasks and data stores live in private subnets;
AWS access from CI/CD is a short-lived OIDC role with a least-privilege policy.

---

## 3. Logical architecture

```mermaid
flowchart TB
    subgraph EDGE[Edge]
        CF[CloudFront + SPA rewrite function]
        ALB[ALB + TLS + access logs]
    end
    subgraph APP[Spring Boot backend - one ECS task, stateless]
        SEC[Security filter chain<br/>JwtAuthenticationFilter + CORS]
        subgraph WEB[Controllers]
            AC[AuthController]
            CC[ChatController]
            HC[HealthController]
        end
        subgraph SVC[Services]
            AS[AuthService]
            CS[ChatService]
            MS[MessageService]
            CLC[ChatListCache]
            SRL[SendRateLimiter]
            CLJ[IdempotencyCleanupJob<br/>@Scheduled]
        end
        subgraph OUT[Outbound]
            RAC[ResilientAiClient<br/>Retry > CB > RateLimiter > Bulkhead]
            OAC[OpenAIClient<br/>RestClient /responses]
            UEP[UsageEventPublisher<br/>Log or SQS impl]
        end
        subgraph SECS[Security]
            JS[JwtService HS256]
            AUDS[AppUserDetailsService]
        end
        subgraph REPO[Repositories - Spring Data JPA]
            UR[UserRepository]
            CR[ChatRepository]
            MR[MessageRepository]
            IKR[IdempotencyKeyRepository]
        end
        GEH[GlobalExceptionHandler<br/>ErrorResponse mapping]
    end
    CF --> ALB --> SEC --> WEB
    AC --> AS --> UR
    AS --> JS
    AS --> AUDS
    CC --> CS --> CR
    CC --> MS --> CR
    CC --> MS --> MR
    MS --> IKR
    MS --> SRL
    MS --> CLC
    MS --> RAC --> OAC
    MS --> UEP
    MS --> CLC
    CS --> CLC
    CLJ --> IKR
    WEB --> GEH
```

Responsibilities are layered as in the repository: **Controller** (HTTP only), **Service** (rules,
transactions, ownership), **Repository** (data access), **Client** (provider contract), **Mapper**
(entity to DTO), **Config** (properties and bean wiring), **Security** (JWT filter chain),
**Exception** (`@RestControllerAdvice`). Package details and class diagrams are in the LLD.

---

## 4. Runtime / deployment topology (as built)

| Layer | Resource (Terraform) | Scaling / HA as built |
|-------|----------------------|-----------------------|
| Edge | CloudFront + SPA rewrite function + security headers; private S3 origin with OAC | Global, managed |
| Ingress | ALB in two public subnets, HTTP/2, `idle_timeout = 65`, access logs, default 403 unless origin-verify header | Managed |
| Compute | ECS Fargate service, task 0.5 vCPU / 1024 MiB, `awsvpc`, private app subnets, ALB target `:8080` `/actuator/health` | Desired 1, Auto Scaling target-tracking CPU 60% / memory 75%, min 1 / max 4 (demo default); rolling 100-200%, circuit breaker rollback, `stopTimeout = 30` |
| Database | RDS MySQL 8.4 `db.t4g.micro`, gp3 20 -> 100 GiB, 7-day backups, isolated `private-db` subnets, RDS-managed master password | Single-AZ by default, `db_multi_az` variable for production |
| Cache / rate limit | ElastiCache Redis 7.1 `cache.t4g.micro`, single node, isolated subnets (optional `enable_redis`) | Single node; all uses fail-open |
| Events | SQS usage queue + DLQ (redrive after 5 receives, 4-day retention, SSE-SQS) | Managed |
| Secrets | Secrets Manager: OpenAI key, JWT secret (generated), RDS password (RDS-managed) | Managed, no secrets in state for the OpenAI key |
| Network | VPC `10.20.0.0/16`, 2 AZs, public / private-app / isolated-db subnets, 1 NAT (`single_nat_gateway`) | 2 NAT when `single_nat_gateway = false` |
| Observability | CloudWatch log groups (14-day retention), `chatbot.*` custom metrics, dashboard, 14 alarms -> SNS email, monthly budget alarm (Phase 13) | SLOs and distributed tracing remain roadmap |
| CI/CD | GitHub Actions CI; CD via OIDC role -> ECR push `:<sha>` + `:latest`, ECS force deployment, S3 sync, CloudFront invalidation | Workflow run on `main` |

Deployment constraint that shapes scaling: the backend is **stateless** - any task can serve any
request - so horizontal scaling is just adding tasks, provided shared state (connections, provider
quota, scheduled jobs) is accounted for (Section 10).

---

## 5. Key request paths

| Path | Flow | Cost characteristics |
|------|------|----------------------|
| Static page / asset | Browser -> CloudFront -> S3 (hashed `assets/*` immutable 1 year, `index.html` no-cache + invalidated on deploy) | No backend involvement |
| Read chat list | `GET /api/chats?page=1&size=20` -> JWT filter -> `ChatService.listChats` -> Redis cache (page 1, size 20, TTL 60 s) -> on miss MySQL `idx_chats_user_updated_at` -> cache put | Sub-10 ms cache hit; one index range scan on miss |
| Read chat detail | `GET /api/chats/{id}` -> ownership-scoped query `findByIdAndOwner_Id` -> all messages ordered by `created_at, id` | Grows with conversation length (see Section 10, bottleneck B6) |
| Send message | `POST /api/chats/{id}/messages` -> TX1 (ownership, idempotency replay check, history snapshot) -> Redis send-rate check -> Resilience4j chain -> OpenAI `/responses` -> TX2 (user + assistant messages, `chat.touch()`, idempotency row) -> cache evict -> async usage event | Dominated by provider latency (seconds); holds no JDBC connection during the provider call |
| Auth | `POST /api/auth/register` (BCrypt, unique username/email) and `/login` (`AuthenticationManager`, BCrypt verify, HS256 JWT 15 min) | CPU-bound on BCrypt |
| Health | `GET /api/health` (liveness, no dependencies) and `/actuator/health` (readiness, used by ALB) | Trivial |

**Timeout budget of the send path** (the numbers that decide failure modes):

| Hop | Setting | Value |
|-----|---------|-------|
| Browser | Axios timeout | 60 s |
| CloudFront | `origin_read_timeout` | 60 s |
| ALB | `idle_timeout` | 65 s |
| Backend -> OpenAI | connect / read timeout | 5 s / 30 s per attempt |
| Backend -> OpenAI | retries (`maxRetries = 2`, so 3 attempts) | 300 ms, 600 ms backoff, or provider `Retry-After` capped at 5 s |
| Backend -> OpenAI | Resilience4j bulkhead / rate limiter / CB | 5 concurrent per task, 10 calls/s per task, CB opens at >= 50% failures over 40 calls (min 20), 15 s open, 3 half-open probes |

> **Honest observation:** 3 worst-case attempts (5 s connect + 30 s read each) plus backoff can
> exceed the 60 s CloudFront/browser limit. In practice Retry triggers on fast failures (429/5xx,
> connection reset); a hung read that burns 30 s twice can still end in a client-side timeout while
> the backend is finishing. Because the frontend reuses the same `Idempotency-Key` on retry, the
> retry then replays the stored response instead of creating a duplicate turn. The design fix at
> scale is streaming or an async job pipeline (Section 11).

---

## 6. Data architecture

### 6.1 MySQL (source of truth, `ddl-auto=validate`)

| Table | Purpose | Keys / indexes | Growth driver |
|-------|---------|----------------|---------------|
| `users` | Accounts, BCrypt hash, role | PK `id`, unique `username`, unique `email` | One row per registered user |
| `chats` | Conversation owned by a user | PK `id`, FK `user_id` -> `users` ON DELETE CASCADE, `idx_chats_user_updated_at (user_id, updated_at)` for the sidebar sort | Chats per user |
| `messages` | User/assistant/system turns with token counters | PK `id`, FK `chat_id` -> `chats` ON DELETE CASCADE, `idx_messages_chat_created_at (chat_id, created_at)` | **2 rows per exchanged message** (user + assistant) |
| `idempotency_keys` | `(user_id, idempotency_key)` unique, request SHA-256, stored JSON response (`LONGTEXT`), `created_at` | Unique `(user_id, idempotency_key)`, `idx_idempotency_created_at` for purge | One row per keyed send, retained 24 h then purged by `IdempotencyCleanupJob` at 03:00 |

Write pattern: TX2 inserts two message rows, updates `chats.updated_at`, and inserts one idempotency
row - a few milliseconds, committed atomically. The provider call never runs inside a transaction,
so a 10-30 s AI call does not hold a Hikari connection (pool size 10 per task; Hikari
`connection-timeout` 3 s, `validation-timeout` 2 s, `min-idle` 2).

### 6.2 Redis (accelerator only, fail-open)

| Key | Written by | TTL | Purpose | If Redis is down |
|-----|------------|-----|---------|------------------|
| `chat:list:{userId}` | `ChatListCache.put` (page 1, size 20 only) | 60 s (`CHAT_LIST_CACHE_TTL`) | Sidebar cache; evicted after create/delete commit and after a successful send | Reads go to MySQL; evictions warn and are covered by TTL expiry |
| `ratelimit:send:{userId}:{epochMinute}` | `SendRateLimiter` Lua script `INCR` + first `EXPIRE` | 70 s | Per-user fixed-window limit of 30 sends/minute (`SEND_RATE_LIMIT_PER_MINUTE`, `0` disables), shared across all tasks | Limit is skipped (fail-open) with a warning |

No chat content is cached beyond the sidebar metadata (title/id/timestamps); conversations are always
read from MySQL. Redis holds no unique data, so losing it never loses a chat turn.

### 6.3 SQS and analytics

`UsageEvent` (`eventId`, `eventType = message.usage`, `userId`, `chatId`, `assistantMessageId`,
`model`, `promptTokens`, `completionTokens`, `totalTokens`, `occurredAt`) - identifiers and counters
only, never message text. Published after commit through `UsageEventPublisher`: `LogUsageEventPublisher`
by default, `SqsUsageEventPublisher` when `USAGE_ANALYTICS_SQS_ENABLED=true`, on the
`analyticsExecutor` pool (core 1, max 2, queue 200, 5 s shutdown await). Delivery is best-effort: a
failure logs a warning and the chat response still succeeds. Queue redrive policy moves poison
messages to the DLQ. **There is no transactional outbox yet** - a crash between commit and publish can
lose the analytics event (acceptable for analytics, not for billing; Section 11 shows the outbox).

### 6.4 Object storage and CDN

The frontend is a build artifact: hashed `assets/*` are immutable (`public,max-age=31536000,immutable`),
everything else is `no-cache`; CloudFront invalidates `/` and `/index.html` on deploy. The bucket is
private with OAC and versioning; S3 versioning plus old object versions is the rollback path for the
UI.

---

## 7. Capacity model

### 7.1 Assumptions (stated, adjustable)

| Assumption | Value | Rationale |
|------------|-------|-----------|
| DAU / MAU | 20% | Typical consumer productivity app |
| Messages per active user per day | 10 | Each = one user turn + one AI reply |
| Peak factor | 10x average requests/s | Consumer traffic peaks heavily around lunch/evening; peak rate = 10 x daily average |
| Average AI turn latency | 3 s | gpt-4o-mini on Responses API, short replies |
| History sent to provider | up to 20 messages (`OPENAI_MAX_HISTORY_MESSAGES`) | 1,000-3,000 prompt tokens/request depending on message length |
| Assistant reply size | ~300 completion tokens | Short chat replies |
| Message row size | ~1 KB average | TEXT content + metadata, index overhead excluded |
| Sidebar list calls per DAU per day | 20 | Page loads, chat switches, post-send refresh |
| AI bulkhead per task | 5 concurrent calls | `AI_BULKHEAD_MAX_CONCURRENT`, 0 ms wait |
| Hikari pool per task | 10 connections | `DB_POOL_MAX_SIZE` |

### 7.2 Formulas

- `daily messages = MAU x DAU/MAU x 10`
- `avg msg/s = daily messages / 86,400`
- `peak msg/s = avg msg/s x 10`
- `concurrent AI calls = peak msg/s x 3 s` (Little's law: concurrency = arrival rate x time in system)
- `tasks >= ceil(concurrent AI calls / 5)` (per-task bulkhead), plus headroom
- `message rows/day = daily messages x 2`; `rows/month = x 30`
- `peak prompt tokens/min = peak msg/s x 60 x (1,000..3,000)`
- `DB connections = tasks x 10` (worst case; the pool is idle during provider calls)

### 7.3 Results

| Metric | 1k MAU | 10k MAU | 100k MAU |
|--------|--------|---------|----------|
| DAU (20%) | 200 | 2,000 | 20,000 |
| Messages / day | 2,000 | 20,000 | 200,000 |
| Avg msg/s | 0.023 | 0.23 | 2.31 |
| Peak msg/s (10x) | 0.23 | 2.31 | 23.1 |
| Concurrent AI calls (x3 s) | 0.7 | 7 | 69 |
| ECS tasks at bulkhead 5 (min) | 1 | 2 | 14 (use 18-20 for headroom, or larger tasks) |
| Worst-case DB connections | 10 | 20 | 140 (needs RDS Proxy or a larger instance; `db.t4g.micro` default `max_connections` is ~85) |
| Message rows / day | 4,000 | 40,000 | 400,000 |
| Message rows / month | 120k | 1.2M | 12M |
| Message storage / month (~1 KB/row) | ~0.12 GB | ~1.2 GB | ~12 GB (fills the 100 GiB gp3 cap in ~8 months without archiving) |
| Peak prompt tokens / min (1k-3k tokens/turn) | 14k-41k | 139k-416k | **1.4M-4.2M** |
| Peak completion tokens / min (~300/turn) | 4k-8k | 42k-83k | 416k-832k |
| Peak usage events/s | 0.23 | 2.3 | 23.1 |
| Sidebar list reads peak/s (20/day/DAU) | 0.46 | 4.6 | 46 (almost all cache hits) |
| Redis ops peak/s (list + rate limit + evict) | ~1 | ~10 | ~100 (trivial for Redis) |
| Redis cache memory (worst case, all DAU cached at 4 KB/list) | < 1 MB | ~8 MB | ~80 MB (real usage is lower: 60 s TTL) |
| OpenAI cost / month (illustrative list prices: $0.15/M input, $0.60/M output) | ~$20-40 | ~$200-400 | **~$2,000-3,800** |

> Cost line is an order-of-magnitude estimate at public list prices (prices and model choices change);
> 2,000 / 20,000 / 200,000 turns per day x 30 days x ($0.00015-0.00045 input + $0.00018 output).

### 7.4 Reading the table

- **1k MAU** is comfortably served by a single 0.5 vCPU task: the task is idle > 99% of the time and
  the whole demo stack costs roughly $100-111/month in AWS infrastructure (Phase 10 estimate + Phase 13 observability).
- **10k MAU** needs 2-4 tasks (Auto Scaling max 4 already covers it), a bigger database
  (`db.t4g.small`/`medium`, Multi-AZ for production) and Redis `cache.t4g.small`; ~$250-350/month
  infrastructure plus AI usage. The code does not need to change - only sizing and operational
  hardening (graceful shutdown, dashboards).
- **100k MAU** breaks three assumptions of the synchronous design: (a) provider **token quota** is
  the real limit, (b) 14+ tasks x 10 connections exceed a micro RDS, (c) holding a servlet thread
  for up to 30 s per AI call becomes the dominant resource. Requires the async/streaming pipeline,
  RDS Proxy + larger Multi-AZ instance + read replicas, partitioned/archived messages, and a provider
  quota strategy (Section 11).

---

## 8. Bottleneck analysis and scaling levers

| # | Bottleneck | When it bites | Symptom | Lever | Status |
|---|------------|---------------|---------|-------|--------|
| B1 | OpenAI tokens-per-minute quota | 10k-100k (1.4M-4.2M prompt TPM at 100k peak) | Provider 429 -> retries -> `503 AI provider temporarily unavailable`; circuit opens | Raise org/project TPM tier, multiple keys/projects with routing, shorter history + summarization, prompt caching, cheaper model per chat tier, streaming | Per-request guards exist; **no global quota management, no summarization, no key routing** |
| B2 | Resilience4j state is per JVM | 10k+ (multiple tasks) | Per-task bulkhead 5 and rate limiter 10/s multiply by task count (10 tasks = 50 concurrent, 100/s); one task's circuit opens after seeing only its own 20 calls | Keep per-instance guards for self-protection, size them per task, read metrics per task; if a strict global cap is needed, use a Redis token bucket before the provider call | As built: per-instance; documented trade-off |
| B3 | Synchronous request holds a servlet thread for the whole AI call | 100k (69 concurrent, plus retries) | Thread pool saturation, queueing, tail latency, client/CloudFront 60 s timeouts, memory pressure on 1 GiB tasks | Async job pipeline (`202` + SQS + workers + SSE/polling) or streaming; scale tasks to keep per-task concurrency < 5-10 | **Not built** - main architectural change for 100k |
| B4 | DB connections vs RDS limit | 100k (14 tasks x 10 = 140 > ~85 on t4g.micro) | Hikari `connection-timeout` 3 s -> `CannotCreateTransactionException` -> `503` | RDS Proxy (multiplexing), larger instance class (`db.r6g.large`), lower pool per task (safe: TXs are short), read replicas for read queries | Not built; pool is already small and short-lived |
| B5 | MySQL table growth and cleanup | 100k: 400k rows/day, 12M/month, 12 GB/month | Slower backups, larger indexes, long singleton `DELETE` at 03:00, lock contention from every replica running `IdempotencyCleanupJob` | Message pagination, monthly partitions or archive cold chats to S3/Athena, batched purge, `ShedLock` for the scheduled job | Cleanup exists but runs on every replica and deletes in one statement |
| B6 | Full conversation load for the provider history and `GET /chats/{id}` | Long chats at any scale | `findByChat_IdOrderByCreatedAtAscIdAsc` loads every message, then trims in Java to 20; detail endpoint returns all messages | SQL LIMIT / keyset pagination for history, cursor pagination for messages, rolling summary | Not built |
| B7 | Timeout envelope mismatch | Slow provider / hung read | Client 60 s abort or CloudFront 504 while backend may still commit TX2; retry replays via idempotency key | Tune read timeout vs retries, stream responses, move to async | Partially mitigated by idempotency; not eliminated |
| B8 | Fixed-window rate limit | Boundary bursts | Up to 2x the limit in a 2-second window around minute rollover; Redis outage disables the limit | Sliding window/token bucket in Redis if abuse is a concern; WAF rate rules at the edge | Accepted trade-off; fail-open by design |
| B9 | Analytics publishing throughput | 100k: ~23 events/s through core 1 / max 2 threads, one synchronous `SendMessage` per event | Queue grows (200), tasks rejected (caught and logged), events dropped; `analyticsExecutor` shutdown waits 5 s | Batch SQS sends, bigger executor, or write events from the worker/outbox instead of the request path | Best-effort by design; not tuned |
| B10 | Container sizing | Any sustained CPU burst | 0.5 vCPU task with 1 GiB: JVM default heap cap 25% of container memory; CPU throttling during TLS/JSON/BCrypt bursts | Task 1-2 vCPU / 2-4 GiB, explicit `MaxRAMPercentage`, right-size per task | Demo sizing only |
| B11 | Scheduled cleanup on every replica | 10k+ | N replicas run the same DELETE at 03:00 | ShedLock or a one-off ECS scheduled task | Not built; DELETE is idempotent so correctness is safe |
| B12 | BCrypt login bursts | Any scale where logins spike | BCrypt cost ~60-100 ms CPU per hash; a 30 logins/s burst needs ~3 vCPU | Autoscaling on CPU, edge rate limit on `/api/auth/login`, optionally asymmetrically costly login (not needed at these volumes) | Fine through 100k with autoscaling |
| B13 | Full-chat deletion cascade | User with very long chats | `DELETE /chats/{id}` cascades messages synchronously in one TX | Async deletion job / batched deletes for huge chats | Not built; fine at normal chat sizes |
| B14 | Status of the client retry hygiene | Edge case | A retry **without** `Idempotency-Key` after a timeout can duplicate a turn | Frontend always sends per-send key on retry (already done in Phase 8); document key requirement for API clients | Client-side pattern |

---

## 9. Scaling plan by tier

### Tier 1 - up to ~1k MAU (as-built demo)

- 1 ECS task (0.5 vCPU / 1 GiB), desired 1, autoscaling max 4.
- RDS `db.t4g.micro` single-AZ, 20-100 GiB gp3, 7-day backups.
- Optional single-node ElastiCache `cache.t4g.micro` (`enable_redis`).
- 1 NAT gateway; CloudFront + S3; SQS + DLQ; CloudWatch alarms.
- Infrastructure approx. $95-105/month + OpenAI approx. $20-40/month.
- Hardening worth doing even here: `server.shutdown=graceful` (Section 12), the one-time CI/CD setup.

### Tier 2 - up to ~10k MAU

Changes are mostly configuration/infrastructure; **no application rewrite**:

- ECS desired 2, max 6-8, still 0.5-1 vCPU tasks; CPU 60% / memory 75% targets.
- RDS `db.t4g.small`/`medium`, Multi-AZ, storage autoscaling to 200+ GiB; consider one read replica
  only if list/read detail QPS hurts (it should not at 10k with caching).
- ElastiCache `cache.t4g.small` with a replica for cache/rate-limit availability (still fail-open).
- 2 NAT gateways (`single_nat_gateway = false`), ALB + CloudFront unchanged.
- Add WAF rate rules on CloudFront/ALB (login and send endpoints), CloudWatch dashboards and
  alarms from Phase 13.
- Turn on `server.shutdown=graceful` + `spring.lifecycle.timeout-per-shutdown-phase=25s`;
  add ShedLock (or move cleanup to an ECS scheduled task) so only one replica purges.
- Raise provider TPM tier to cover 139k-416k prompt TPM peak.
- Infrastructure approx. $250-350/month + OpenAI approx. $200-400/month.

### Tier 3 - up to ~100k MAU (target architecture)

This tier changes the **request model** for sending messages and adds data-tier scale-outs.

```mermaid
flowchart LR
    C[Browser<br/>SPA] -->|"POST /chats/id/messages<br/>Idempotency-Key"| API[Send API<br/>stateless ECS tasks]
    API -->|"TX1: validate + store user msg<br/>+ outbox row"| DB[(RDS MySQL<br/>Multi-AZ + Proxy)]
    OUTBOX[Outbox relay<br/>polls unsent rows] -->|publish job| Q[[SQS send-job queue<br/>+ DLQ]]
    DB --> OUTBOX
    Q --> W[Worker pool<br/>ECS tasks / Fargate Spot]
    W -->|"ResilientAiClient<br/>Retry > CB > RateLimiter > Bulkhead"| OAI[OpenAI Responses API<br/>org TPM raised / key routing]
    W -->|"TX: assistant message<br/>+ job status DONE"| DB
    W -->|event| EV[[SQS usage / analytics]]
    C -.->|"202 Accepted + job/messageId<br/>poll GET message OR SSE stream"| API
    API -.-> DB
```

Key changes:

1. **Async send**: `POST /api/chats/{id}/messages` validates ownership, checks the idempotency key,
   persists the user message plus a pending job/outbox row in one short transaction, publishes a job
   to SQS (via the outbox relay to make DB write + publish atomic) and returns `202 Accepted` with
   the user message id and a job id (replayed from the idempotency record on retry, as today).
2. **Workers** consume SQS jobs, call `ResilientAiClient` (unchanged), persist the assistant message
   and job status in a short transaction, and emit the usage event. Workers scale on **queue depth**
   (Application Auto Scaling custom metric or KEDA on EKS) rather than CPU. Worker tasks can run on
   Fargate Spot for cost.
3. **Delivery to the client**: polling `GET /api/chats/{id}/messages/{messageId}` (simple, survives
   proxies) or SSE (`GET /api/chats/{id}/events`) for push. Streaming token-by-token from the
   provider (SSE through ALB; CloudFront can introduce buffering for SSE, so API SSE may go through
   ALB with a dedicated `api.` domain) is the preferred UX at this scale; queueing then happens only
   when provider concurrency/quota requires smoothing.
4. **Data tier**: RDS `db.r6g.large` Multi-AZ + **RDS Proxy** (multiplexes 14-20 task pools into a few
   hundred server connections) + one or two read replicas for list/detail reads; ElastiCache Redis
   7.1 with replica; monthly partitions on `messages` and `idempotency_keys` (or batched purge +
   retention) and cold-chat archive to S3; SQL `LIMIT` history query; cursor pagination for
   `GET /chats/{id}`.
5. **Provider quota**: raise OpenAI org/project TPM (1.4M-4.2M prompt TPM peak at 100k), or route
   across multiple projects/keys per task/shard, add history summarization (cap prompt tokens per
   turn), retry only on fast 429/5xx (cap total latency), and fall back to a smaller/alternate model
   when the circuit opens.
6. **Observability**: OpenTelemetry traces via ADOT collector, Micrometer metrics (AI latency,
   circuit state, queue depth, DB pool, Redis fallbacks), structured JSON logs with trace ids,
   SLO dashboards and alarms (Phase 13 starts this).
7. **Hardening**: graceful shutdown end-to-end, `ShedLock`/scheduled task for cleanup, WAF, secrets
   rotation, Multi-AZ everywhere, and optionally warm standby in a second region (RDS cross-region
   read replica, S3 CRR, Route 53 failover) - not built.

Infrastructure order of magnitude: ECS tasks $150-400, RDS r6g.large Multi-AZ + Proxy $400-500,
ElastiCache $50-100, NAT $65, ALB $20-25, CloudFront/S3 $20-50 -> roughly **$800-1,200/month** plus
**$2,000-3,800/month** of OpenAI usage. AI dominates cost; the scaling levers for AI (history size,
model choice, caching) matter more than compute tuning.

---

## 10. Reliability, failure modes and DR

| Failure | Detection | Behaviour (as built) | Recovery |
|---------|-----------|----------------------|----------|
| OpenAI 429/5xx/timeouts | `OpenAIClient` maps to `RetryableAiProviderException` | Retry with backoff / `Retry-After` (cap 5 s); after 3 attempts `503`/`504`; CB opens after >= 50% failures and fails fast `503` for 15 s, then 3 half-open probes | Automatic; alert on 5xx/target errors |
| OpenAI credentials invalid/not configured | `AiProviderException` 503/502 | Fails fast, no retry, no CB penalty (`recordExceptions` only retryable) | Fix secret, redeploy |
| Task flood inside one instance | Bulkhead / RateLimiter | `503 AI provider is busy` / `429 Too many AI requests` (no queueing, 0 ms wait) | Client retries; autoscaling |
| User sends > 30/min | Redis counter | `429` with `Retry-After` seconds to next minute; idempotent replays do not consume quota | Automatic |
| Redis down | Exceptions caught and logged | Cache and rate limiter fail-open; list served from MySQL; send still works | ElastiCache replacement; nothing to restore |
| MySQL down / pool exhausted | Hikari timeout / `DataAccessException` | `503 A backing service is temporarily unavailable`; login wraps the failure as 503 (not 401) | RDS Multi-AZ failover (if enabled), task restart |
| SQS down | `SqsUsageEventPublisher` catches | Warning only; chat unaffected; events lost | Analytics best-effort |
| Duplicate concurrent send with same key | Unique `(user_id, idempotency_key)` | Loser transaction rolls back, winner's stored response replayed; different body -> `409` | Automatic |
| AZ failure | ECS/ALB/RDS | Tasks re-created in the other AZ; single-AZ RDS is the SPOF (Multi-AZ recommended at 10k+) | Terraform/ECS self-healing |
| Bad deploy | ECS deployment circuit breaker | Failed task health -> automatic rollback of the service to the previous task set | CI/CD redeploy; `wait_for_steady_state=false` means ECS rolls forward and rolls back on its own |
| Static site bad release | CD smoke test, CloudFront invalidation | Old S3 object versions remain (versioning) | Re-sync previous artifact |

**RPO / RTO:** RDS automated backups (7-day retention) provide point-in-time recovery; typical RPO
is minutes (transaction log shipping) and RTO is tens of minutes to a couple of hours (manual
restore + repoint). Redis holds no unique data, so its loss has no data impact. S3 versioning
protects the frontend. There is no cross-region DR, no hot standby and no chaos/load test in this
repo.

**Deploy without downtime (as built vs gaps):**

- As built: rolling ECS deployment (min healthy 100%, max 200%), ALB target deregistration delay
  30 s, ECS `stopTimeout` 30 s, health check `/actuator/health` with 60 s grace period, circuit
  breaker rollback, CloudFront/S3 atomic-ish swap via `index.html` no-cache.
- **Gap:** `application.yml` does not set `server.shutdown=graceful` (default `immediate`). On
  SIGTERM Spring stops accepting new requests and interrupts in-flight work immediately; ECS then
  waits up to `stopTimeout` 30 s before SIGKILL, but in-flight requests can be dropped unless
  graceful shutdown is enabled. Clients see a connection reset/502; a retry with the same
  `Idempotency-Key` is safe, but the clean fix is:
  `server.shutdown=graceful` and `spring.lifecycle.timeout-per-shutdown-phase=25s` (< ECS
  `stopTimeout` 30 s < ALB deregistration delay 30 s - raise deregistration to 40-60 s so it ends
  first).
- DB migrations are not part of a deploy: `ddl-auto=validate` and `schema.sql` are idempotent
  `CREATE TABLE IF NOT EXISTS`; schema evolution at scale needs a migration tool (Flyway/Liquibase)
  with expand-contract discipline - not built.

---

## 11. Security at scale

| Area | As-built control | Scale consideration / gap |
|------|------------------|---------------------------|
| Authentication | HS256 JWT (`iss=ai-chatbot`, claims `sub`, `uid`, `role`, 15 min expiry), stateless filter | One shared secret per deployment; rotation invalidates all sessions (acceptable at 15 min TTL); asymmetric keys/issuer (`RS256` + JWKS) if other services must verify tokens |
| Authorization | Ownership encoded in every query (`findByIdAndOwner_Id`); foreign ids return 404; `@PreAuthorize` enabled | No tenancy/roles beyond `USER`/`ADMIN`; admin endpoint is role-guarded |
| Credentials | BCrypt hashes, unique username/email, uniform login error | BCrypt is CPU-expensive: add WAF rate rules on `/api/auth/login`; MFA/refresh tokens out of scope |
| Input | Bean Validation DTOs, size/length limits, `GlobalExceptionHandler` never exposes stack traces | Request body size limit (max message length) should be checked before the provider call - the provider also charges tokens |
| Edge | CloudFront + OAC, ALB 403 without `X-Origin-Verify`, SG prefix list, TLS 1.2_2021 when a domain is set, security headers policy | Add AWS WAF (managed rule groups + rate-based rule) - not built |
| Network | Backend in private subnets, RDS/Redis isolated subnets, SG-to-SG rules | Single NAT is an egress SPOF (not security) |
| Secrets | Secrets Manager (OpenAI, JWT, RDS-managed), no secrets in images/state/GitHub; OIDC for CI/CD | Rotation automation for OpenAI key/JWT not built; rotate the previously exposed key (standing reminder) |
| Data at rest/in transit | RDS/ElastiCache/S3 SSE, TLS on DB (`sslMode=REQUIRED`), HTTPS end-to-end | Chat content is PII-adjacent; retention/export/delete policies and audit logs are not built |
| Logging hygiene | Usage events carry no content; errors log ids/status only | APM tracing must redact prompt/completion text |

---

## 12. Observability and SLO targets

**As built:** `/api/health` (liveness, no dependencies), `/actuator/health` (readiness, DB/Redis
indicators; Redis indicator disabled when Redis is off), `/actuator/info`, structured application
logs to `awslogs`, 5 CloudWatch alarms (ALB 5xx, target 5xx, unhealthy hosts, RDS CPU > 80%, RDS
free storage < 2 GiB) -> SNS email, monthly budget alarm. Micrometer is on the classpath through
Actuator but only `health,info` are exposed.

**Target SLOs (proposed, to be instrumented in Phase 13):**

| SLI | Target | Measurement |
|-----|--------|-------------|
| API availability | 99.9% monthly (non-5xx / all requests, excluding client 4xx) | ALB metrics + backend Micrometer |
| Read latency | p95 < 200 ms cached, < 400 ms DB | Request timer by endpoint |
| Send message success | >= 99% excluding provider outage windows | HTTP 201 / total (new turns) |
| Send latency | p95 < 6 s (provider-dependent) | Split: pre-provider vs provider vs TX2 |
| AI guard rejections | < 1% of sends during normal load | Bulkhead/RateLimiter/CB counters |
| Redis fallback rate | visible, not a page | Cache/limiter warning counter |
| Idempotency replay rate | informational | Replay branch counter |

Tracing (OpenTelemetry + ADOT -> X-Ray/CloudWatch) is not built; correlation ids should be added
to logs first because CloudFront/ALB logs and ECS logs currently share no request id.

---

## 13. Cost model drivers

| Driver | 1k | 10k | 100k | Main lever |
|--------|----|-----|------|------------|
| OpenAI tokens | ~$20-40/mo | ~$200-400/mo | ~$2k-3.8k/mo | History size/summarization, model tier, prompt caching, cap retries on slow errors |
| Fargate tasks | ~$15/mo | ~$30-60/mo | ~$150-400/mo | Right-size task, Fargate Spot for workers, scale on queue depth |
| RDS | ~$15/mo (t4g.micro) | ~$50-150/mo | ~$400-500/mo (r6g.large Multi-AZ + Proxy) | Instance class, Proxy only when connection count demands it, read replica only if needed |
| NAT | ~$32/mo (1) | ~$65/mo (2) | ~$65/mo | Single NAT for non-prod; VPC endpoints for ECR/Logs/SQS/Secrets to cut NAT data processing |
| ElastiCache | optional ~$12/mo | ~$25-50/mo | ~$50-100/mo | Single node is fine while fail-open is acceptable |
| ALB + CloudFront + S3 | ~$20-25/mo | ~$25-40/mo | ~$40-75/mo | CloudFront caching, asset compression |

Cheapest meaningful optimizations in order: (1) shorter history window / summarization, because it
cuts provider tokens per turn; (2) VPC endpoints to remove NAT data charges; (3) Fargate Spot for
async workers; (4) storage lifecycle (archive cold chats, expire idempotency rows in batches).

---

## 14. As-built vs roadmap

| Capability | As built (Phases 1-11) | 100k target | Status |
|------------|------------------------|-------------|--------|
| Send message | Synchronous 201 with both messages | 202 + SQS worker + polling/SSE; streaming optional | Async design in Section 9 |
| Transactional outbox | None (best-effort publish after commit) | Outbox table + relay for send jobs and usage events | Not built |
| Idempotency | MySQL unique key + stored JSON response, 24 h retention | Same, retained until job terminal + TTL; key maps to job id | Built |
| Rate limit | Redis fixed window 30/min/user, fail-open | Same + WAF edge rules for login | Built |
| Provider protection | Retry/CB/RateLimiter/Bulkhead per task | Per task unchanged + global quota/key routing if strict caps needed | Built (per instance) |
| Chat list cache | Redis page 1 TTL 60 s, evict after commit, fail-open | Same | Built |
| Chat detail / history | Loads all messages; trims history in Java | SQL LIMIT + cursor pagination + summaries | Gap |
| DB connectivity | Hikari 10/task, RDS micro single-AZ | RDS Proxy, r6g.large Multi-AZ, read replicas | Gap |
| Message retention | Unlimited | Partitions + archive to S3 + TTL policy | Gap |
| Cleanup job | `@Scheduled` on every replica, single DELETE | Batched + ShedLock / one-off task | Gap |
| Graceful shutdown | Not configured (`immediate`) | `server.shutdown=graceful` + lifecycle timeout + deregistration order | Gap |
| Analytics | Async executor (1-2 threads) -> log or SQS, best-effort | Batch publisher or outbox-driven, SQS -> Firehose -> S3/Athena | Partial |
| Observability | Health, `chatbot.*` metrics, dashboard, 14 alarms, request ids (`X-Request-Id`), budget (Phase 13) | SLOs, distributed tracing (OpenTelemetry/ADOT) | Partial |
| Edge protection | CloudFront + OAC + ALB origin-verify | + WAF managed rules and rate rules | Partial |
| DR | Single region, RDS PITR, S3 versioning | Warm standby region, RDS cross-region replica, Route 53 failover | Gap |

---

## 15. References

- Low-level design: [`LLD.md`](LLD.md)
- Interview notes: [`../interview-notes/phase-12-system-design.md`](../interview-notes/phase-12-system-design.md)
- AWS architecture and cost: [`../aws/README.md`](../aws/README.md)
- CI/CD and OIDC: [`../cicd/README.md`](../cicd/README.md)
- Schema source of truth: [`../../backend/src/main/resources/db/schema.sql`](../../backend/src/main/resources/db/schema.sql)
- Configuration: [`../../backend/src/main/resources/application.yml`](../../backend/src/main/resources/application.yml)
- Terraform: [`../../infra/terraform/`](../../infra/terraform/)
