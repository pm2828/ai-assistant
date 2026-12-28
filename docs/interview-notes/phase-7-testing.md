# Phase 7 - Testing (interview notes)

Phase 7 turns the manual verification scripts from Phases 3-6 into an automated
JUnit 5 suite: **104 tests** across three layers - fast Mockito unit tests, MockMvc
web slices, and Testcontainers tests against real MySQL 8.4 + Redis 7 with the AI
provider stubbed by a local JDK `HttpServer`. A full `mvn test` runs in ~45s warm
with no API key and no external network.

Key code:

- `backend/pom.xml` - test dependencies: `spring-boot-starter-test`, `spring-security-test`, `spring-boot-testcontainers`, `org.testcontainers:junit-jupiter`, `org.testcontainers:mysql`
- `src/test/java/com/example/aichatbot/service/MessageServiceTest.java` (14) - send use case with every collaborator mocked
- `.../service/ChatListCacheTest.java` (10), `.../service/SendRateLimiterTest.java` (7) - Redis wrappers with a mocked `StringRedisTemplate`
- `.../client/OpenAIClientTest.java` (14) - Responses API wire contract against a JDK `HttpServer` stub
- `.../client/ResilientAiClientTest.java` (8) - real Resilience4j guards around a mocked delegate
- `.../controller/ChatControllerTest.java` (21), `.../controller/AuthControllerTest.java` (12) - `@WebMvcTest` slices
- `.../support/TestInfrastructure.java` - singleton MySQL 8.4 + Redis 7 containers shared per test JVM
- `.../repository/RepositoryTest.java` (11) - `@DataJpaTest` against real MySQL
- `.../integration/ChatFlowIntegrationTest.java` (7) - `@SpringBootTest` end-to-end flows

---

## 1. Strategy: three layers, 104 tests

```mermaid
flowchart TB
    subgraph FAST["Fast - no Docker, no Spring context (~2s)"]
        U1[MessageServiceTest 14]
        U2[OpenAIClientTest 14]
        U3[ChatListCacheTest 10]
        U4[ResilientAiClientTest 8]
        U5[SendRateLimiterTest 7]
    end
    subgraph SLICE["Web slices - Spring MVC only (~5s)"]
        W1[ChatControllerTest 21]
        W2[AuthControllerTest 12]
    end
    subgraph REAL["Testcontainers - MySQL 8.4 + Redis 7 + AI stub (~35s)"]
        R1[RepositoryTest 11]
        R2[ChatFlowIntegrationTest 7]
    end
    U1 --> W1 --> R2
    U3 --> R2
    R1 --> R2
```

| Layer | Tests | Spring context | Infrastructure | Answers |
|-------|------:|----------------|----------------|---------|
| Unit | 53 | none (`MockitoExtension`) | mocks (+ JDK `HttpServer` for `OpenAIClient`) | "Are the business rules right?" |
| Web slice | 33 | `@WebMvcTest` | mocked services | "Is the HTTP contract right?" |
| Repository | 11 | `@DataJpaTest` | MySQL 8.4 container | "Is the SQL/JPA mapping right?" |
| Integration | 7 | `@SpringBootTest` | MySQL + Redis + AI stub | "Do the layers work together?" |

Why this split:

- **Fast feedback.** 53 of 104 tests run in milliseconds, so refactoring
  `MessageService` or the OpenAI mapping does not require Docker.
- **Test each layer's own contract once.** Status codes are asserted in the slice
  tests, SQL semantics in the repository tests, end-to-end behaviour once in the
  integration tests - not duplicated everywhere.
- **Where the real risk is, use the real thing.** The two places mocks lie most
  often are SQL (dialects, constraints, cascades, generated timestamps) and the
  guard chain in `ResilientAiClient`; both run for real here.

---

## 2. Unit layer - JUnit 5 + Mockito

All unit tests use `@ExtendWith(MockitoExtension.class)` (strict stubs: an unused
`when(...)` fails the test, which keeps setups honest). Where a stub is shared
across most tests (`chatRepository.findByIdAndOwner_Id(42L, 7L)`,
`transactionManager.getTransaction(...)`) it is marked `lenient()`.

### 2.1 MessageServiceTest - the send use case in isolation

`MessageService` is constructed directly with its real constructor, all
collaborators mocked:

```java
service = new MessageService(chatRepository, messageRepository, idempotencyKeyRepository,
        userRepository, messageMapper, aiClient, config, sendRateLimiter, chatListCache,
        usageEventPublisher, objectMapper, transactionManager);
```

Tricks worth knowing:

- **Transactions without a database.** `MessageService` drives TX 1 / TX 2 through
  `TransactionTemplate(transactionManager)`. The mocked `PlatformTransactionManager`
  returns `new SimpleTransactionStatus()` from `getTransaction(...)`; `commit` and
  `rollback` are void no-ops on the mock. `evictAfterCommit` sees no active
  synchronization, so it evicts immediately in unit tests.
- **JPA-generated values.** Mocked repositories do not run `@GeneratedValue` or
  `@CreationTimestamp`. The `saveAndFlush` answers assign IDs from an `AtomicLong`
  and set `createdAt` via `ReflectionTestUtils`, mirroring what Hibernate would do.
- **Capturing what left the service.** `ArgumentCaptor` checks the exact history
  sent to `AiClient` (chronological order, trimming, pending user message last) and
  the `UsageEvent` published to analytics.
- **Proving short-circuits.** `verifyNoInteractions(aiClient, messageRepository, ...)`
  on 404/409/429 paths and `never()` on `usageEventPublisher` when nothing was
  persisted.

Covered rules (14 tests): happy-path exchange + `chat.touch()` + cache evict +
usage event; chronological history; history trimming to `maxHistoryMessages`;
provider failure persists nothing; same-key replay of trimmed content (no provider
call, no quota, no new rows); 409 on same key with different body; 400 on
over-long key; blank key treated as absent; rate-limit rejection before any
provider call; `AiProviderException` status pass-through (502/503/504); missing
token usage; concurrent duplicate key (`findById` empty then winner row +
`saveAndFlush` throws `DataIntegrityViolationException`) replays the winner's
response; unknown/foreign chat -> `ResourceNotFoundException` with zero side
effects.

### 2.2 Redis wrappers - mocked template, real logic

- `ChatListCacheTest` mocks `StringRedisTemplate` + `ValueOperations`. Fail-open is
  tested by making `opsForValue()` / `set(...)` / `delete(...)` throw
  `RedisConnectionFailureException` and asserting nothing propagates. After-commit
  eviction is verified with `TransactionSynchronizationManager.initSynchronization()`
  + `getSynchronizations().forEach(TransactionSynchronization::afterCommit)`;
  `@BeforeEach` / `@AfterEach` call `clearSynchronization()` so the thread-bound
  state cannot leak into another test.
- `SendRateLimiterTest` mocks `redis.execute(RedisScript, keys, ttl)`. Sequential
  `doReturn(1L, 2L, 3L)` models the Lua counter climbing to the limit; the key
  format is asserted with a regex (`ratelimit:send:5:\d+`) and TTL arg `"70"`;
  `0`/negative limits are disabled (`verifyNoInteractions(redis)`); a `null` script
  result is treated as `0`; Redis failure fails open; exceeding the limit throws
  `RateLimitExceededException` with `Retry-After` in `1..60` and the exact message.
- `doReturn(...).when(mock).method(...)` is used instead of `when(...)` whenever
  the stubbed method is generic/varargs (`execute(RedisScript, List, Object...)`)
  or we need a sequence of different values without re-stubbing.

### 2.3 ResilientAiClientTest - real guards, fake delegate

The delegate `OpenAIClient` is mocked, but the guards come from the production
`ResilienceConfig` built with per-test `ResilienceProperties`
(`guarded(maxRetries, circuitBreaker, rateLimiter, bulkhead)`):

```java
Guarded guarded = guarded(1, relaxedCircuitBreaker(), relaxedRateLimiter(), relaxedBulkhead());
```

Why not mock the guards too? The **composition** is what Phase 6 tests rely on:
Retry(outer) around CircuitBreaker around RateLimiter around Bulkhead, and the
translation of guard exceptions to 503/429. Tuning the real guards (tiny window,
1s wait, 1 permit, 1-slot bulkhead) keeps each test fast while exercising the
actual chain.

8 tests: first-attempt success; retry then success (2 delegate calls, including
backoff honouring the `Retry-After` hint); exhausted retries rethrow the last
retryable exception (preserving its HTTP status); a non-retryable
`AiProviderException` escapes after 1 call; circuit breaker opens after failures,
fails fast with 503 without calling the delegate, then half-open probe closes it;
rate limiter rejects with 429 (`RequestNotPermitted`); bulkhead rejects with 503
while a slot is held by a parked thread (two threads + `CountDownLatch`).

---

## 3. HTTP client tests - a real stub instead of a mocked HTTP library

### 3.1 Why a local `HttpServer`?

`OpenAIClient` builds its own `RestClient` with a `JdkClientHttpRequestFactory`
(connect timeout + read timeout). Spring's `MockRestServiceServer` intercepts a
`RestClient.Builder` bean, so it cannot see that client; mocking `RestClient`
deeply would test nothing real and would skip the timeout and header parsing
code. A JDK `com.sun.net.httpserver.HttpServer` gives us a real socket with zero
extra dependencies, and it binds `127.0.0.1:0` (ephemeral port) so tests are
parallel-safe and need no network/API key.

```java
server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
port = server.getAddress().getPort();
serverExecutor = Executors.newCachedThreadPool();
server.setExecutor(serverExecutor);
server.createContext("/v1/responses", exchange -> { ... });
server.start();
```

- A `StubResponse` record (status, headers, body, `delayMillis`) held in an
  `AtomicReference` is swapped per test; `delayMillis` above the configured read
  timeout triggers a real client timeout.
- The handler records the `Authorization`, `Content-Type` and JSON body of every
  request (`CapturedRequest`) plus a request counter, so the tests assert the
  wire format (`model`, `instructions`, `store: false`, `input` array) and the
  bearer header.
- Writing the response is wrapped in `try/catch (IOException)`: when the client
  times out and disconnects, the server thread just exits instead of failing.
- `@AfterEach` does `executor.shutdownNow()` then `server.stop(0)`.

14 tests: request shape + bearer token + multi-part `output_text` joining +
usage parsing; missing usage -> null tokens; 429 -> `RetryableAiProviderException`
with `503` status and `Retry-After` hint; hint capped at 5s; unparseable hint
ignored; 500 -> retryable 502; 504 -> retryable 504; other 4xx (e.g. 401) ->
non-retryable 502; malformed JSON, missing `output`, missing assistant text ->
non-retryable 502; blank API key fails fast with 0 requests; read timeout ->
retryable 504.

### 3.2 The same stub at integration level

`ChatFlowIntegrationTest` runs an `HttpServer` for the whole class with daemon
threads and two `AtomicInteger`s: `STUB_CALLS` (provider invocations) and
`FAIL_REMAINING` (return HTTP 500 while positive). That lets an integration test
assert "idempotent replay caused **one** provider call" and "failed send + retry
caused **two**".

---

## 4. Web layer - `@WebMvcTest` + MockMvc

```java
@WebMvcTest(controllers = ChatController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(ChatControllerTest.PrincipalArgumentResolverConfig.class)
class ChatControllerTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean private ChatService chatService;
    @MockitoBean private MessageService messageService;
    @MockitoBean private JwtService jwtService;
    @MockitoBean private AppUserDetailsService appUserDetailsService;
    ...
}
```

What the slice loads: the controller under test, `@ControllerAdvice`
(`GlobalExceptionHandler`), Jackson converters, bean validation and `Filter`
beans. Services are replaced by `@MockitoBean` (the Boot 3.4+ replacement for
the deprecated `@MockBean`).

Points that make the slice work:

1. **`addFilters = false`** skips the servlet filter chain, so requests do not
   need a JWT. The tests target the controller + exception handler contract.
2. **Principal injection.** MockMvc does not run the JWT filter, so `@BeforeEach`
   puts a `UsernamePasswordAuthenticationToken(new AppUserPrincipal(user), null,
   authorities)` into `SecurityContextHolder` (cleared in `@AfterEach`). The full
   security configuration (which would register `AuthenticationPrincipalArgumentResolver`)
   is not part of this slice, so a nested `@TestConfiguration` implements
   `WebMvcConfigurer` and adds `new AuthenticationPrincipalArgumentResolver()`.
3. **The filter is still instantiated.** `JwtAuthenticationFilter` is a `Filter`
   bean and `@WebMvcTest` scans filter beans even when they are not executed.
   Its constructor needs `JwtService` and `AppUserDetailsService`, hence the two
   extra `@MockitoBean`s; without them the slice fails to start with
   `NoSuchBeanDefinitionException`.
4. **Raw JSON strings** in requests exercise real deserialization: malformed
   JSON -> 400, title > 255 chars -> 400 with `fieldErrors`, non-numeric `page`
   -> 400 via `GlobalExceptionHandler`'s type-mismatch mapping, blank credentials
   -> 400.

`ChatControllerTest` (21): create 201 + optional body + title too long 400;
list default pagination (page 0, size 20) and custom page/size + non-numeric
page 400; detail with messages + 404; send 201 with `Idempotency-Key` header
passed through, missing header -> null, blank content 400, `RateLimitExceededException`
-> 429 with `Retry-After` header, `IdempotencyConflictException` -> 409,
`ResourceNotFoundException` -> 404, `AiProviderException` 502/503/504 mappings,
`CannotCreateTransactionException` -> 503; delete 204 + 404 + 401 body shape.

`AuthControllerTest` (12): register 201 with public profile only (no password/
hash), invalid fields 400, bad username pattern 400, duplicate username/email
409, malformed JSON 400; login 200 with JWT + profile, blank credentials 400,
bad credentials 401, `InternalAuthenticationServiceException` wrapping a
`DataAccessResourceFailureException` -> 503; `/api/auth/me` 200 and 404 when the
user was deleted.

Why mock the services here? They are covered in depth by the unit and integration
tests; re-testing them through MVC would duplicate setup and slow the slice down.

---

## 5. Repository layer - `@DataJpaTest` + Testcontainers MySQL

```java
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Tag("integration")
class RepositoryTest { ... }
```

Why real MySQL instead of H2:

- `db/schema.sql` is the single source of truth (MySQL DDL, `utf8mb4`, unique
  keys, indexes, FK delete rules) and production runs with `ddl-auto: validate`.
  The test container runs the same init script and the same Hibernate validation,
  so the entity mapping is checked against the real schema on every run.
- MySQL semantics (timestamp default/on-update, collation-based uniqueness,
  `InnoDB` cascade) are what production relies on; H2 in MySQL mode approximates
  but occasionally differs.
- Testcontainers makes it cheap: one shared container per JVM, started once.

Details:

- `@DataJpaTest` replaces the datasource with an embedded one by default;
  `replace = NONE` + `@DynamicPropertySource` (URL/user/password from
  `TestInfrastructure`) point it at the container.
- Each test is wrapped in a transaction and rolled back. On top of that,
  `@BeforeEach clearTables()` deletes `idempotency_keys`, `messages`, `chats`,
  `users` (child -> parent for FKs) inside the test transaction, so the class is
  independent of execution order even though it shares the container with the
  integration test class.
- **Generated timestamps.** `@CreationTimestamp(updatable = false)` and
  `@UpdateTimestamp` cannot be set through the entity. To test ordering,
  pagination tie-breaks and `deleteOlderThan`, the tests run
  `JdbcTemplate.update("UPDATE chats SET updated_at = ? WHERE id = ?", ...)` on
  the same transaction-bound connection after `flush()`, backdating rows by hours
  or days; `entityManager.clear()` makes the next query read fresh state.
- **Flush before asserting constraint violations.** Exceptions from unique keys
  (`users.uk_users_username`, `uk_users_email`, `idempotency_keys uq(user_id,
  idempotency_key)`) are asserted with `saveAndFlush`, which forces the INSERT so
  the `DataIntegrityViolationException` surfaces inside the test.

### 5.1 The cascade-delete gotcha

`deletingChatCascadesToMessages` failed with:

```
IllegalStateException: org.hibernate.TransientObjectException:
persistent instance references an unsaved transient instance of 'Chat'
```

when the test created a `Chat`, persisted `Message`s separately, and then called
`chatRepository.delete(chat)` + `flush()` in the same persistence context. The
fix mirrors production (`ChatService.deleteChat`): the deletion happens on a
freshly loaded entity.

```java
entityManager.flush();
entityManager.clear();
Chat managed = chatRepository.findById(chat.getId()).orElseThrow();
chatRepository.delete(managed);
entityManager.flush();
entityManager.clear();
```

Lesson: when a test drives JPA delete cascades, start from a clean persistence
context, exactly like a real request would.

11 tests: user lookup by username / email / identifier; duplicate username and
email rejected; chats scoped to owner; chat list newest-first with pagination and
id-DESC tie-break on equal `updated_at`; messages chronological with tie-break,
token columns persisted, count and paginated page, `findByIdAndChat_Id` owner
check; deleting a chat leaves 0 messages; deleting a user removes chats,
messages and idempotency rows; idempotency keys scoped per user; duplicate
`(user_id, key)` rejected; `deleteOlderThan` removes only expired rows.

---

## 6. Full-stack integration - `@SpringBootTest` + MySQL + Redis + AI stub

### 6.1 One container pair per JVM

`support/TestInfrastructure` starts both containers in a static initializer:

```java
private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
        .withDatabaseName("ai_chatbot").withUsername("chatbot").withPassword("chatbot")
        .withInitScript("db/schema.sql");
private static final GenericContainer<?> REDIS =
        new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
static { MYSQL.start(); REDIS.start(); }
```

- Same images as `docker-compose.yml`; Testcontainers' Ryuk sidecar removes them
  when the JVM exits, even on failure.
- Reused by both `RepositoryTest` and `ChatFlowIntegrationTest` via
  `@DynamicPropertySource`, so MySQL boots once (~10-15s) instead of per class.
- `jdbcUrl()` appends `allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=UTC`
  (handles the `?` already present in the Testcontainers URL).

### 6.2 Test-specific configuration

```java
@SpringBootTest(properties = {
        "app.openai.api-key=test-key",
        "app.openai.model=gpt-4o-mini",
        "app.openai.max-retries=0",
        "app.openai.connect-timeout=2s",
        "app.openai.read-timeout=2s",
        "app.rate-limit.send-per-minute=3",
        "app.idempotency.cleanup-cron=-",
        "app.jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Tag("integration")
class ChatFlowIntegrationTest { ... }
```

- `max-retries=0` makes provider failures deterministic and instant: one stub
  500 -> `502` (no retry backoff).
- `send-per-minute=3` makes the per-user limit reachable in a handful of requests.
- `cleanup-cron=-` disables the `@Scheduled` cleanup job (Spring treats `-` as
  "no schedule") so it cannot race the tests; the cleanup test calls
  `cleanupJob.purgeExpiredKeys()` directly.
- `@DynamicPropertySource` points `spring.datasource.*` and `spring.data.redis.*`
  at the containers and `app.openai.base-url` at the stub
  (`http://127.0.0.1:{port}/v1`).
- Unlike the slices, this boots the full security filter chain: tests obtain real
  JWTs from `/api/auth/login` and send them as `Authorization: Bearer ...`, so
  the JWT filter, `SecurityConfig` and the principal resolver are all real.

### 6.3 Clean state between tests

`@BeforeEach resetState()` and `@AfterEach tearDownState()` both call
`clearDatabaseAndRedis()`: JDBC deletes on `idempotency_keys`, `messages`,
`chats`, `users`, then `KEYS chat:list:*` / `KEYS ratelimit:*` + `DELETE` in Redis.

- The `@AfterEach` is not decoration: before it was added, committed rows from
  this class leaked into the shared MySQL container and `RepositoryTest` failed
  with `Duplicate entry 'alice' for key 'users.uk_users_username'` (11 errors) when
  it ran second.
- The test is deliberately **not** `@Transactional`: every MockMvc request must
  commit for real so cache eviction after commit, async usage events and the DB
  cascade behave like production.

### 6.4 Scenarios (7 tests)

| Test | What it proves |
|------|----------------|
| `fullChatLifecycle_cachesEvictsReplaysAndCascades` | register (no password/hash in body) -> login (`Bearer`, `expiresIn` 900) -> empty list caches `chat:list:{userId}` -> create chat evicts it -> send with `Idempotency-Key` stores 201 with tokens 7/11/18 and sends a real Responses payload (`model`, `instructions`, `store:false`, 1 input) -> DB `request_hash` = SHA-256(`chatId\nHello`) -> replay returns the same message IDs with `STUB_CALLS` still 1 -> different body with same key -> 409 exact message -> second send carries 3-message history to the provider -> detail shows 4 ordered messages -> delete 204 evicts cache, detail 404 "Chat not found", 0 messages, empty list |
| `providerFailure_persistsNothingAndRetryWithSameKeySucceeds` | stub 500 -> 502 error "Bad Gateway", 0 messages and 0 idempotency rows -> retry with same key succeeds, `STUB_CALLS` 2, 2 messages, 1 idempotency row |
| `perUserSendRateLimit_returns429WithRetryAfterOnceExceeded` | sends until 429 (limit 3; successes allowed to be 3..6 because a fixed-window minute boundary can reset the counter), `Retry-After` 1..60, standard `ErrorResponse` shape, provider called only for successful sends, 2 messages per success |
| `cleanupJob_purgesOnlyExpiredIdempotencyRows` | inserts an old key (backdated 2 days via JDBC), `purgeExpiredKeys()` deletes only that row; the fresh key still replays its original message IDs without a new provider call |
| `unauthenticatedAndForeignRequests_areRejected` | anonymous and garbage tokens -> 401 filter message; user B cannot read/send/delete user A's chat (404 "Chat not found", 0 provider calls); A's chat untouched |
| `registrationAndLoginEdgeCases_returnProperErrors` | duplicate username/email -> 409 with exact messages; wrong password -> 401 "Invalid username/email or password" |
| `healthEndpoints_arePublicAndUp` | `/api/health` 200 `UP` (liveness) and `/actuator/health` 200 `UP` with healthy MySQL + Redis |

### 6.5 Selective runs

Both container-backed classes are tagged `@Tag("integration")`. Surefire's
`excludedGroups` skips them without touching the code:

```powershell
mvn test -DexcludedGroups=integration   # unit 53 + web slices 33 = 86 tests, no Docker
```

---

## 7. Running the suite & CI notes

```powershell
cd backend
mvn test                                # 104 tests, ~45s warm
mvn test -Dtest=MessageServiceTest      # one class
mvn test -DexcludedGroups=integration   # skip Testcontainers
mvn clean package                       # tests + executable jar
```

Observed result: `Tests run: 104, Failures: 0, Errors: 0, Skipped: 0`,
`BUILD SUCCESS` in ~45s on a warm Docker image cache (the very first run pulls
`mysql:8.4` and `redis:7-alpine` and takes a bit longer).

Tooling notes:

- Docker Desktop (or any Docker engine) must be running for the 18 Testcontainers
  tests; the other 86 need nothing but Maven/JDK.
- PowerShell pipelines that pipe Maven output can report exit code `1` when
  Mockito/Spring write `WARN` lines to stderr even though Maven printed
  `BUILD SUCCESS`. Read the surefire summary, not the shell exit code.
- GitHub Actions ubuntu runners have Docker, so `mvn test` works unchanged; the
  Testcontainers layer can be a separate job/stage if fast feedback matters.

---

## 8. What the suite does not cover

- **Real OpenAI Responses API** - by design stubbed; a live smoke test belongs to
  a manual/staging check with a real key.
- **SQS usage event delivery, S3/CloudFront, ECS** - Phases 10-11.
- **Load and concurrency limits** - bulkhead/rate-limiter rejection logic is unit
  tested; sustained throughput is not measured.
- **React frontend and real browser flows** - Phase 8.
- **CORS preflight from a real origin** - verified manually in Phase 3; could be
  added to a slice test with an `Origin` header.

---

## 9. Q&A

**Q: How do you decide whether something is a unit test, a slice test or an integration test?**
Match the test to the contract being protected. A business rule branching on
data (`MessageService`: replay vs conflict vs rate limit) is unit tested with
mocks - fast and precise. The HTTP shape (status, `ErrorResponse`, validation) is
a slice test - one controller, mocked services. SQL semantics (constraints,
ordering, cascades) need the real database (`@DataJpaTest`). Only the few
"everything wired together" journeys deserve `@SpringBootTest`, because they are
slow.

**Q: Why not test everything through `@SpringBootTest`?**
Startup cost (Spring context + containers), slower feedback, and coarser failure
localization: a broken validation message would fail a 30-second integration test
instead of a 50ms slice test. The mix keeps the full suite under a minute while
still exercising the real stack where it matters.

**Q: Why Testcontainers + MySQL instead of H2?**
Production schema and validation (`ddl-auto=validate`) are MySQL. H2 in MySQL mode
still differs in DDL support, type mapping, collation behavior and generated SQL;
a test that passes on H2 can fail on RDS. The container is the same `mysql:8.4`
image used by `docker-compose.yml`.

**Q: Why a JDK `HttpServer` stub instead of WireMock or `MockRestServiceServer`?**
`OpenAIClient` builds its own `RestClient` with a `JdkClientHttpRequestFactory`,
so `MockRestServiceServer` cannot attach. WireMock would work, but the JDK server
needs no dependency, starts in milliseconds, and let us control status, headers,
delay and body through a single `AtomicReference` - including real read-timeout
behavior.

**Q: Why `@MockitoBean` and not `@MockBean`?**
`@MockBean` is deprecated since Spring Boot 3.4. `@MockitoBean` belongs to the
new Spring Framework bean-override support, integrates cleanly with the test
context cache and is the supported way to replace a bean in slices.

**Q: Why do the slice tests mock `JwtService` and `AppUserDetailsService` when filters are disabled?**
`@WebMvcTest` still scans and instantiates `Filter` beans (`JwtAuthenticationFilter`
implements `Filter`), even though `addFilters = false` skips executing the chain.
Its constructor dependencies must exist in the context, hence the two mocks.

**Q: Why `@BeforeEach clearTables()` in a transactional `@DataJpaTest`?**
Because the MySQL container is shared with the non-transactional integration test
class. Even though that class cleans up after itself, clearing rows at the start
of each repository test makes the class independent of test ordering and of any
future class that forgets to clean up. All deletes happen inside the rolled-back
test transaction.

**Q: How do you test code that depends on database-generated timestamps without sleeping?**
Backdate rows with SQL (`UPDATE ... SET created_at = ?`) inside the same
transaction with `JdbcTemplate`, then `entityManager.clear()` so Hibernate
re-reads them. Sleep-free, deterministic even on slow CI machines.

**Q: Why did the cascade-delete test need `flush()` + `clear()` before deleting?**
The test created a `Chat` and its `Message`s separately in one persistence
context; deleting the still-managed chat with a cascade triggered Hibernate's
`TransientObjectException` on flush because of the inconsistent in-memory graph.
Production deletes within a fresh request/transaction where the loaded chat and
its messages come from the database. `flush(); clear(); findById(); delete()`
reproduces that clean state in the test.

**Q: Why can the rate-limit integration test see 3 to 6 successful sends for a limit of 3?**
The limiter is a fixed one-minute window keyed by epoch minute. If the test spans
a minute boundary, the counter resets once and up to 6 sends succeed. The test
asserts the invariant (provider calls == successful sends, then 429 with a valid
`Retry-After`), not a fragile exact count.

**Q: How would you make the suite faster?**
Already split by tags: `-DexcludedGroups=integration` for inner-loop work (86
tests without Docker). The containers start once per JVM and are shared. If the
suite grows, the next steps are parallel test execution for unit/slice classes
and a Maven/Gradle build cache; the integration class should stay serial because
it deliberately asserts end-to-end state.

**Q: What was actually flaky or wrong during this phase, and how was it fixed?**
Three real issues: (1) committed rows from the integration test broke
`RepositoryTest` on a shared container -> clean tables + Redis in both directions;
(2) Hibernate `TransientObjectException` on cascade delete -> reload fresh entity
after `flush/clear`; (3) `@WebMvcTest` context failed until the filter's
collaborators were mocked. All three are class-level design constraints of the
test types, and each is now encoded in the tests/helpers rather than in a comment.
