# Phase 12 - System design HLD & LLD at scale (interview notes)

Phase 12 is a **design phase**: no runtime code changed. It turns the as-built system (Phases 1-11)
into two design documents - a high-level design that shows how the synchronous Spring Boot
architecture evolves from 1k to 10k to 100k monthly active users, and a low-level design that maps
every important class, table, sequence and pattern to the actual code.

Key docs and code:

- [`docs/design/HLD.md`](../../docs/design/HLD.md) - context, components, AWS topology, data
  architecture, capacity model, bottlenecks B1-B14, tier plans, reliability, security, cost
- [`docs/design/LLD.md`](../../docs/design/LLD.md) - package map, ER diagram, class diagrams,
  sequence diagrams (register/login, send message, list chats), resilience chain, error contract,
  invariants, patterns, frontend design, gaps
- Backend sources read for the LLD: `MessageService`, `ChatService`, `ChatListCache`,
  `SendRateLimiter`, `AuthService`, `ResilientAiClient`, `OpenAIClient`, `ResilienceConfig`,
  `JwtAuthenticationFilter`, `SecurityConfig`, `GlobalExceptionHandler`, `IdempotencyCleanupJob`,
  `SqsUsageEventPublisher`, `AsyncConfig`, entities and `schema.sql`, `application.yml`
- Infrastructure sizing from Phase 10: `infra/terraform/ecs.tf`, `database.tf`, `elasticache.tf`,
  `cloudfront.tf`, `sqs.tf`, `monitoring.tf`

**Honesty note:** the capacity numbers are **analytical estimates**, not load-test results. They use
stated assumptions (20% DAU/MAU, 10 messages per active user per day, 10x peak factor, 3 s average
AI latency) and Little's law; no JMeter/Gatling/k6 test was run and no Redis/MySQL benchmark was
taken. Items marked *roadmap* or *gap* in the docs are **not implemented** in the codebase;
everything described as "as-built" was verified against the source files.

---

## 1. The design in one picture

```mermaid
flowchart LR
    subgraph T1["Tier 1 - up to 1k MAU - as built"]
        A1[1 ECS task 0.5 vCPU] --> D1[(RDS db.t4g.micro<br/>single-AZ)]
        A1 --> R1[(Redis cache.t4g.micro<br/>optional)]
        A1 --> O1[OpenAI Responses API]
        A1 --> Q1[[SQS usage + DLQ]]
    end
    subgraph T2["Tier 2 - up to 10k MAU - same code, sizing"]
        A2[2-4 ECS tasks] --> D2[(RDS t4g.small/medium<br/>Multi-AZ)]
        A2 --> R2[(Redis with replica)]
        A2 --> O2[OpenAI Responses API<br/>higher TPM tier]
    end
    subgraph T3["Tier 3 - up to 100k MAU - target architecture"]
        API[Send API 202] --> OB[(outbox + RDS r6g.large<br/>Multi-AZ + Proxy)]
        OB --> Q3[[SQS send jobs + DLQ]]
        Q3 --> W[Worker pool<br/>scale on queue depth]
        W --> O3[OpenAI<br/>quota strategy]
        API --> RD[(read replicas)]
    end
    T1 --> T2 --> T3
```

The as-built application is **stateless and synchronous**: the HTTP request that sends a message
waits for the AI reply and returns both persisted messages. That design is healthy up to roughly
10k MAU. At 100k MAU three things break: provider token quota, DB connection count across many
tasks, and servlet threads held for seconds waiting on the provider. The fix is architectural -
202 Accepted + SQS job queue + workers + polling/SSE - not just more replicas.

---

## 2. Requirements and SLO targets

| Type | Requirement | How the design meets it |
|------|-------------|-------------------------|
| Functional | Private per-user chats, AI reply with history, token usage recorded | Ownership-scoped repositories, TX2 persists user + assistant messages |
| Reliability | Retry never duplicates a turn | `Idempotency-Key` + unique `(user_id, idempotency_key)` + stored response replay |
| Availability target | 99.9% monthly API availability (proposed) | Multi-AZ tasks, rolling deploy, fail-open Redis, circuit breaker around provider |
| Latency target | Read p95 < 200-400 ms; send p95 < 6 s (provider-bound) | Redis cache for sidebar; no DB connection held during provider call |
| Security | No cross-user access, no secrets in repo, least-privilege CI/CD | `findByIdAndOwner_Id`, 404 on foreign ids, Secrets Manager, GitHub OIDC role |
| Scale | 1k -> 10k -> 100k MAU with documented levers | Tier plan in HLD Section 9 |
| Cost | Demo <= ~$105/month infra; AI dominates at 100k | Single NAT, micro RDS, optional Redis; AI cost levers (history size, model) |

---

## 3. HLD walkthrough

### 3.1 Capacity model - the math an interviewer wants to see

Assumptions (put them on the whiteboard first; they matter more than the arithmetic):

- DAU/MAU = **20%**; **10 messages** per active user per day (each = user turn + AI reply)
- Peak factor = **10x** the daily average rate
- Average AI turn latency = **3 s**; AI bulkhead = **5 concurrent** calls per task
- Provider history = last **20 messages** -> roughly **1,000-3,000 prompt tokens** per turn
- One message row ~1 KB; Hikari pool = **10 connections** per task

Formulas:

- `daily messages = MAU x 0.2 x 10`
- `peak msg/s = daily / 86400 x 10`
- `concurrent AI calls = peak msg/s x 3 s` (Little's law)
- `tasks >= ceil(concurrent / 5)` (bulkhead), plus headroom
- `peak prompt tokens/min = peak msg/s x 60 x 1000..3000`

| Metric | 1k MAU | 10k MAU | 100k MAU |
|--------|--------|---------|----------|
| DAU | 200 | 2,000 | 20,000 |
| Messages/day | 2,000 | 20,000 | 200,000 |
| Avg -> peak msg/s | 0.023 -> 0.23 | 0.23 -> 2.3 | 2.3 -> **23** |
| Concurrent AI calls | 0.7 | 7 | **69** |
| ECS tasks @ bulkhead 5 | 1 | 2 | **14 min, 18-20 with headroom** |
| DB connections (tasks x 10) | 10 | 20 | **140 > ~85 on db.t4g.micro** |
| Message rows/month | 120k | 1.2M | **12M (~12 GB/month)** |
| Peak prompt tokens/min | 14k-41k | 139k-416k | **1.4M-4.2M** |
| OpenAI cost/month (list price est.) | ~$20-40 | ~$200-400 | **~$2k-3.8k** |

Three conclusions from the table:

1. **1k MAU is tiny** for one 0.5 vCPU task - the task is idle almost all the time.
2. **10k MAU fits the same code** with 2-4 tasks, a larger RDS class and Redis; no rewrite.
3. **100k MAU is provider- and connection-bound**: 1.4M-4.2M prompt TPM at peak is above typical
   project quotas, 14+ tasks x 10 connections exceed a micro RDS, and 69 concurrent requests each
   holding a servlet thread for seconds is wasteful.

### 3.2 Top bottlenecks (HLD Section 8)

| # | Bottleneck | Where it bites | Lever |
|---|------------|----------------|-------|
| B1 | OpenAI TPM quota | 10k-100k | Raise TPM tier, multiple keys/projects + routing, history summarization, cheaper model, prompt caching |
| B2 | Resilience4j state is per JVM | 10k+ | Size per task; global caps need a shared Redis token bucket; read metrics per task |
| B3 | Servlet thread held for whole AI call | 100k | Async: 202 + SQS + workers + polling/SSE; or streaming |
| B4 | DB connections vs RDS `max_connections` | 100k | RDS Proxy, larger class, keep pool small (TXs are short), read replicas |
| B5 | MySQL growth + cleanup job on every replica | 100k | Message partitions/archive, batched purge, ShedLock or scheduled task |
| B6 | Full history loaded then trimmed in Java | long chats | SQL `LIMIT` query, cursor pagination on detail, rolling summaries |
| B7 | Retry envelope vs 60 s edge timeouts | slow provider | Cap total attempt time, stream or async |
| B8-B14 | Fixed-window burst, analytics executor throughput, 0.5 vCPU sizing, BCrypt bursts, cascade delete, retry hygiene without key | various | See HLD Section 8 |

A good answer names **one primary bottleneck** (provider token quota at 100k) and shows the
secondary cascade it triggers (retries -> longer thread holds -> timeouts -> DB pool pressure).

### 3.3 Data architecture at scale

| Store | As-built | At 100k |
|-------|----------|---------|
| MySQL | 4 tables, `ddl-auto=validate`, FK cascades, composite indexes `(user_id, updated_at)` and `(chat_id, created_at)`, Hikari 10/task | RDS r6g.large Multi-AZ + RDS Proxy + read replicas; monthly partitions for `messages`; archive cold chats to S3; Flyway migrations (not built) |
| Redis | `chat:list:{userId}` TTL 60 s (page 1 size 20 only), `ratelimit:send:{userId}:{epochMinute}` TTL 70 s; both fail-open | Same keys, ElastiCache with replica; optional global AI token bucket; cache memory is tens of MB, ops ~100/s |
| SQS | Best-effort usage events after commit via `@Async` executor (core 1, max 2, queue 200), queue + DLQ redrive 5, retention 4 days | Batch publisher or outbox-driven events; queue-driven workers for send jobs |
| S3 + CloudFront | Private bucket + OAC, SPA rewrite function, hashed assets immutable 1 year, `index.html` no-cache + invalidation | Same; add WAF rules |

---

## 4. LLD walkthrough

### 4.1 Send message critical path in eight steps

1. `ChatController.sendMessage` binds `SendMessageRequest(content)` (1-4000 chars) and optional
   `Idempotency-Key` (<= 100 chars), passes the JWT principal's id.
2. `MessageService.sendMessage` trims content, normalizes the key, computes
   `requestHash = sha256(chatId + "\n" + content)`.
3. **TX1** (`TransactionTemplate`, short): ownership check `findByIdAndOwner_Id` (404 `Chat not
   found`), idempotency lookup: existing row + same hash -> replay stored JSON; different hash ->
   409; otherwise load messages (`findByChat_IdOrderByCreatedAtAscIdAsc`), append the pending user
   message, keep the last `maxHistoryMessages` (20). Returns record `SendPlan.replay(...)` or
   `SendPlan.proceed(history)`.
4. `SendRateLimiter.checkSendAllowed` (Redis Lua `INCR` + first `EXPIRE`, key per user per minute,
   limit 30/min, fail-open). Checked **after** replay so idempotent retries cost no quota.
5. `aiClient.createReply(history)` - Spring injects `@Primary ResilientAiClient`, which builds
   `Retry(CircuitBreaker(RateLimiter(Bulkhead(OpenAIClient))))`. No DB transaction is open here.
6. **TX2** `persistExchange`: re-check ownership, `saveAndFlush` user message, `saveAndFlush`
   assistant message with token usage, `chat.touch()` (UPDATE `updated_at`), `saveAndFlush`
   idempotency row with the JSON response - all atomic.
7. If TX2 hits `DataIntegrityViolationException` because a concurrent request with the same key
   committed first, replay the winner's stored response (the loser's TX rolled back, so no
   duplicates).
8. After commit: `chatListCache.evict(ownerId)`, then `usageEventPublisher.publish(UsageEvent)`
   (async, best-effort, no message content).

### 4.2 Why two transactions around the AI call

A single transaction spanning the provider call would hold a Hikari connection for 3-30 s. With a
pool of 10 per task, a few slow provider responses would exhaust the pool and every endpoint
(including login and list) would fail with `CannotCreateTransactionException` -> 503. Split
transactions keep connection hold time to milliseconds; the trade-off is that if the task crashes
between provider success and TX2, the reply is lost and a retry (same key) calls the provider
again - there is no partial state in the DB.

### 4.3 Idempotency and the concurrency race

- The unique index `uk_idempotency_user_key (user_id, idempotency_key)` is the arbiter - not a
  distributed lock.
- Two concurrent requests with the same key can both call the provider (rare), but only one TX2
  commits. The other catches `DataIntegrityViolationException`, reads the winner row, verifies the
  hash and returns the winner's response.
- Same key with a different chat or content -> 409 `Idempotency-Key ... was already used with a
  different request` (request hash mismatch).
- Retention 24 h; `IdempotencyCleanupJob` runs at 03:00 with a single range DELETE on
  `idx_idempotency_created_at`. Even with the key purged, the messages themselves are in the chat.

### 4.4 Cache and rate limiter: fail-open by design

- `ChatListCache` caches only page 1 / size 20 (`chat:list:{userId}`, TTL 60 s) and converts errors
  to a warning + `Optional.empty()`. `evictAfterCommit` uses a `TransactionSynchronization` so a
  concurrent list read cannot re-cache pre-commit data.
- `SendRateLimiter` uses one Lua script (`INCR` + `EXPIRE 70` when count == 1) so a crash between
  the two commands cannot leave a key without TTL. When Redis is unreachable the request is
  allowed (warn) - provider quota and the circuit breaker still protect the system.
- Consequence to state honestly: while Redis is down the per-user limit is not enforced, and cache
  evictions rely on the 60 s TTL.

### 4.5 Patterns in one table

| Pattern | Where | One-line "why" |
|---------|-------|----------------|
| Strategy | `AiClient` (OpenAIClient / ResilientAiClient), `UsageEventPublisher` (Log / SQS) | Swap provider or analytics sink without touching `MessageService` |
| Decorator | `ResilientAiClient` wrapping `OpenAIClient` | Keep the HTTP adapter free of resilience policy; explicit guard order |
| Adapter | `OpenAIClient` + private wire records for `/responses` | Only class that knows the provider JSON |
| Repository | Spring Data JPA repos; `findByIdAndOwner_Id` | Ownership enforced by query shape |
| Mapper | `UserMapper`, `ChatMapper`, `MessageMapper` | Entities never leak to the API |
| Chain of Responsibility | Security filter chain + `JwtAuthenticationFilter` | Cross-cutting auth, filter writes 503 on DB failure |
| Cache-Aside | `ChatListCache` | Protect the hottest read, explicit eviction |
| Circuit Breaker / Bulkhead / Rate Limiter / Retry | Resilience4j beans in `ResilienceConfig` | Fail fast, isolate provider slowness |
| Idempotency Key | `MessageService` + `idempotency_keys` | Safe retries with stored response replay |
| Fail-open degradation | Cache, rate limiter, SQS publisher | Redis/SQS are accelerators, never hard dependencies |
| Transactional Outbox | *Not built - roadmap* | Would make DB commit + publish atomic |

---

## 5. Scaling playbook (what to say in an interview)

**To 10k MAU - configuration only:**

1. ECS desired 2, max 6-8; keep CPU 60% / memory 75% targets.
2. RDS `db.t4g.small`/`medium`, Multi-AZ, storage autoscaling to 200+ GiB.
3. ElastiCache `cache.t4g.small` with replica; 2 NAT gateways.
4. `server.shutdown=graceful` + `spring.lifecycle.timeout-per-shutdown-phase=25s`.
5. ShedLock (or ECS scheduled task) for `IdempotencyCleanupJob`.
6. Raise OpenAI TPM tier; add WAF rate rules on login and send; dashboards + alarms (Phase 13).

**To 100k MAU - architecture changes:**

1. **Async send**: `POST` validates, stores user message + outbox row in one short TX, publishes a
   job to SQS (relay from outbox), returns 202 with job/message id; retries replay via idempotency.
2. **Workers**: consume SQS, call the same `ResilientAiClient`, persist the assistant message +
   job status in a short TX; scale on **queue depth** (Fargate Spot is fine).
3. **Delivery**: polling `GET .../messages/{id}` or SSE; token streaming from the provider is the
   best UX (note CloudFront buffering for SSE - use an ALB `api.` hostname).
4. **Data tier**: RDS r6g.large Multi-AZ + RDS Proxy + read replicas; partitions for `messages`;
   archive cold chats to S3; SQL `LIMIT` history query; cursor pagination for chat detail.
5. **Provider quota**: higher TPM tier, multiple projects/keys with routing, history summarization,
   fallback model when the circuit is open.
6. **Ops**: OpenTelemetry + ADOT, Micrometer SLO dashboards, request ids in logs, WAF, Flyway
   expand-contract migrations.

---

## 6. Deploy without downtime

**As built:**

- ECS rolling deployment (min healthy 100%, max 200%), new task must pass `/actuator/health`
  (ALB target group, 15 s interval, 2 healthy / 3 unhealthy thresholds, 60 s grace period).
- ALB target deregistration delay 30 s; ECS `stopTimeout` 30 s.
- Deployment circuit breaker with rollback: a task that never becomes healthy is rolled back
  automatically.
- CloudFront/S3 frontend: hashed `assets/*` immutable, `index.html` no-cache + invalidated on
  deploy, so users get the new shell immediately; old S3 object versions still exist (versioning)
  for rollback.
- Client retries use the same `Idempotency-Key`, so an interrupted deploy mid-send does not create
  duplicates.

**The honest gap:** `application.yml` does not set `server.shutdown=graceful` (Spring Boot default
is `immediate`). On SIGTERM, in-flight requests can be cut even though ECS `stopTimeout` is 30 s.
Fix: `server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=25s`, and raise ALB
deregistration delay to 40-60 s so the ALB drains before the app's graceful window ends. Also:
schema changes are manual (`schema.sql`, `CREATE TABLE IF NOT EXISTS`) - at scale use Flyway with
expand-contract (add nullable column -> dual write/backfill -> switch reads -> drop old), never
`ddl-auto=update`.

---

## 7. Interview Q&A

**Q1. Walk me through scaling this system from 1k to 100k users.**
At 1k a single 0.5 vCPU Fargate task is enough (~0.23 peak msg/s). At 10k we need ~2.3 peak msg/s
and ~7 concurrent AI calls, so 2-4 tasks, a bigger Multi-AZ RDS, Redis with a replica and a higher
OpenAI TPM tier - no code change. At 100k we reach ~23 peak msg/s, ~69 concurrent calls, 1.4M-4.2M
prompt tokens/min, 12M message rows/month and 140+ DB connections: move sends to an SQS worker
pipeline returning 202, add RDS Proxy + read replicas + partitions/archiving, and fix the provider
quota strategy.

**Q2. What is the first bottleneck you would hit?**
Not CPU - the OpenAI project token-per-minute limit. The second is the database connection limit
when many tasks each open a 10-connection Hikari pool (db.t4g.micro default `max_connections` is
roughly 85), and the third is servlet threads blocked on 3-30 s provider calls.

**Q3. Why is the AI call outside a transaction?**
If the transaction covered the provider call, a Hikari connection would be held for seconds. With
10 connections per task, a handful of slow replies would exhaust the pool and take down even
unrelated endpoints. Two short `TransactionTemplate` blocks keep hold time to milliseconds; the
trade-off is that a crash between provider success and TX2 loses the reply (safe to retry).

**Q4. How do you prevent duplicate messages when a client retries?**
The client sends `Idempotency-Key`; the backend stores `(user_id, key, request_hash, response_json)`
with a unique constraint. A retry with the same key and payload replays the stored 201 without a
provider call or quota consumption; a different payload with the same key gets 409. If two
concurrent requests race, the loser's TX2 hits the unique index, rolls back and replays the
winner.

**Q5. What happens when Redis is down?**
Nothing breaks: `ChatListCache` and `SendRateLimiter` catch Redis exceptions and fail-open - list
reads come from MySQL and sends are allowed (the per-user 30/min limit is skipped while Redis is
unavailable). Chat content is never stored only in Redis, so there is no data loss.

**Q6. What if the AI provider is down or slow?**
`ResilientAiClient` guards every call: bulkhead 5 concurrent/task (503 "AI provider is busy"),
rate limiter 10/s/task (429), circuit breaker opens at >= 50% retryable failures over 40 calls
(min 20) for 15 s and fails fast with 503, retry does 3 attempts with 300 ms-2 s backoff or the
provider's `Retry-After` capped at 5 s. If the call still fails, no messages are persisted and the
client can retry with the same idempotency key.

**Q7. Your retries are per JVM - how do you enforce a global provider limit at 100k?**
Per-instance guards only protect each task. Aggregate capacity = tasks x limits (e.g. 14 tasks x 5
concurrent = 70 provider calls), so a strict global cap would need a shared Redis token bucket
before the provider call, or per-key quotas distributed across task shards. I would first size
each task's bulkhead to the provider quota divided by task count, and monitor per-task metrics.

**Q8. What is the timeout budget for a send?**
Browser Axios 60 s, CloudFront `origin_read_timeout` 60 s, ALB idle timeout 65 s, provider connect
5 s + read 30 s per attempt with up to 3 attempts. Worst case retries (e.g. two hung reads) can
exceed 60 s, in which case the client times out while the backend may still commit; the retry with
the same key replays the stored response. The real fix is summing attempts against a total
deadline, or moving to async/streaming.

**Q9. How is the sidebar cache kept fresh?**
Cache-aside with `chat:list:{userId}`, TTL 60 s, only page 1 / size 20. Created/deleted chats evict
after commit via `TransactionSynchronization`; a successful send evicts immediately after TX2.
`chat.touch()` updates `updated_at` in TX2 so the ordering is right on the next read. If eviction
fails, staleness is bounded by the 60 s TTL.

**Q10. Why SQS for usage analytics, and is it lossless?**
It decouples a non-critical side effect (token usage events) from the chat request: publish happens
after commit on a dedicated `@Async` pool (core 1, max 2, bounded queue 200) and failures are only
logged. It is **not** lossless - a crash between commit and publish loses the event, and the small
executor can reject tasks at high throughput. For billing-grade events the next step is a
transactional outbox: write the event row in TX2, relay it to SQS from a poller, dedupe by
`eventId` in the consumer.

**Q11. How would you make the chat response asynchronous at 100k?**
POST writes the user message + a pending job row + outbox row in one TX, returns 202 with ids;
the outbox relay publishes to an SQS jobs queue; workers call the provider, persist the assistant
message and mark the job done; the client polls a message-status endpoint or subscribes to SSE.
Workers scale on queue depth (Fargate Spot). The idempotency table still replays retries, now keyed
to the job id.

**Q12. Why 404 instead of 403 for another user's chat?**
Every chat query includes `owner_id` from the JWT, so a foreign id simply does not exist for this
user - returning 404 avoids leaking whether a chat id exists. 403 is reserved for authenticated
users lacking a role (e.g. `GET /api/admin/ping` requires `ROLE_ADMIN`).

**Q13. Is the API stateless? What does the JWT filter query?**
No HTTP session; identity comes from the HS256 JWT (`iss=ai-chatbot`, `sub`, `uid`, `role`, 15 min).
After verifying the token, `JwtAuthenticationFilter` reloads the user from MySQL on each request
so deleted users are rejected and role changes apply immediately - one indexed lookup. If MySQL is
down during that lookup the filter answers 503 instead of a misleading 401.

**Q14. How do you deploy without downtime? Is anything missing?**
Rolling ECS deployment 100-200%, ALB health checks with a 60 s grace period, 30 s deregistration
delay, `stopTimeout` 30 s, circuit breaker rollback, immutable frontend assets with no-cache
`index.html` + invalidation, and idempotent retries. Missing: `server.shutdown=graceful` in
`application.yml`, without which Spring drops in-flight requests immediately on SIGTERM; and a
migration tool (Flyway) for expand-contract schema changes.

**Q15. What about DR and RPO/RTO?**
Single region; RDS automated backups with 7-day retention give point-in-time recovery (RPO in
minutes, RTO tens of minutes to a couple of hours depending on restore). S3 versioning protects the
frontend; Redis holds no unique data; tasks are stateless. Multi-AZ for RDS is a variable (default
off for demo). A warm standby in a second region (RDS cross-region read replica, S3 CRR, Route 53
failover) is documented as roadmap, not built.

**Q16. What would you load test first?**
The send path: ramp concurrent sends per task to confirm the bulkhead rejects cleanly at 5 with
503 rather than queueing, measure provider latency distribution, verify p95 end-to-end under the
60 s edge budget, watch Hikari active connections and Tomcat threads, and test Redis-down and
provider-429 failure injection. Also test 100 concurrent sidebar list reads to confirm cache hit
ratio and DB load.

**Q17. What is the cost story?**
Infra is ~$95-105/month at 1k, ~$250-350 at 10k, ~$800-1,200 at 100k (Fargate, RDS Multi-AZ +
Proxy, Redis, 2 NAT, ALB, CloudFront). OpenAI usage dominates at 100k (~$2k-3.8k/month at list
prices for 200k turns/day), so the highest-leverage optimizations are prompt-token reduction
(shorter history/summaries), model tiering and prompt caching - plus VPC endpoints to cut NAT data
charges and Fargate Spot for async workers.

**Q18. Why is there no outbox yet, and what would it change?**
Because the current publish is analytics only and best-effort - losing an event never corrupts a
chat. An outbox becomes mandatory as soon as the async send pipeline (job must be published
exactly once) or billing-grade usage events depend on the publish. Design: outbox row written in
the same TX as the state change, a relay polls unsent rows with `SELECT ... FOR UPDATE SKIP
LOCKED` (or CDC), publishes to SQS with the outbox id as dedupe key, marks sent.

---

## 8. Pitfalls checklist (things interviewers probe)

- [ ] Quoting capacity numbers without assumptions - always state DAU/MAU, messages/day, peak factor, latency first.
- [ ] Saying "add more replicas" for 100k without noticing provider TPM quota and per-task DB pools.
- [ ] Forgetting Resilience4j state is per JVM - limits multiply by task count.
- [ ] Claiming the analytics pipeline is exactly-once - it is best-effort with no outbox.
- [ ] Claiming zero-downtime deploys without `server.shutdown=graceful` - the gap is real in this repo.
- [ ] Saying the retry chain fits the edge timeout - 3 attempts x (5 s + 30 s) can exceed 60 s.
- [ ] Saying idempotency prevents duplicate provider calls - it prevents duplicate *persistence*; concurrent same-key requests may both call the provider.
- [ ] Confusing cache eviction timing - create/delete evict after commit, send evicts after TX2 commits, TTL is the backstop.
- [ ] Forgetting that `JwtAuthenticationFilter` does a DB lookup per request (stateless session, not stateless DB).
- [ ] Calling the 12 GB/month estimate storage-exact - it is 12M rows x ~1 KB, excluding indexes and idempotency duplication.
- [ ] Presenting roadmap items (async pipeline, outbox, RDS Proxy, partitions, WAF, migrations) as already built.

---

## 9. Where to verify each claim

| Claim | File |
|-------|------|
| Two transactions around the AI call, replay, race handling | `backend/src/main/java/com/example/aichatbot/service/MessageService.java` |
| Guard order and exception mapping | `client/ResilientAiClient.java`, `config/ResilienceConfig.java`, `client/OpenAIClient.java` |
| Cache key, TTL, fail-open, evictAfterCommit | `service/ChatListCache.java`, `config/CacheProperties.java` |
| Rate limiter Lua, key format, fail-open | `service/SendRateLimiter.java` |
| Auth flow, BCrypt, 503 on DB failure | `service/AuthService.java`, `security/JwtAuthenticationFilter.java`, `security/JwtService.java` |
| Error mapping | `exception/GlobalExceptionHandler.java`, `exception/ErrorResponse.java` |
| Cleanup job schedule and retention | `service/IdempotencyCleanupJob.java`, `config/IdempotencyProperties.java` |
| Async executor and SQS publisher | `config/AsyncConfig.java`, `analytics/SqsUsageEventPublisher.java` |
| Schema, indexes, cascades | `backend/src/main/resources/db/schema.sql` |
| Config defaults (pool, timeouts, guards, TTLs) | `backend/src/main/resources/application.yml` |
| Sizing, autoscaling, RDS/Redis, timeouts | `infra/terraform/ecs.tf`, `database.tf`, `elasticache.tf`, `cloudfront.tf`, `alb.tf` |
