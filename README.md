# AI Chatbot - Java, Spring Boot, React, AWS

A production-style AI Chatbot built phase by phase to demonstrate Java backend development, Spring Boot REST APIs, OpenAI integration, MySQL/Hibernate, Spring Security + JWT, React, Docker, AWS deployment, CI/CD and system design.

> Build rules: one phase at a time, complete working code, exact commands, test after each phase, never commit secrets.

---

## 1. High-level architecture (target state)

```mermaid
flowchart LR
    U[Browser] -->|HTTPS| CF[CloudFront<br/>default cert or ACM]
    CF -->|"/* static"| S3[(S3 frontend<br/>private + OAC)]
    CF -->|"/api/* no cache"| ALB[ALB<br/>CloudFront-only + verify header]
    ALB --> ECS[ECS Fargate<br/>Spring Boot, 1-4 tasks]
    ECS --> RDS[(RDS MySQL<br/>private subnets)]
    ECS --> SM[Secrets Manager<br/>OpenAI key, JWT secret]
    ECS -->|via NAT| OAI[OpenAI Responses API]
    ECS --> CW[CloudWatch<br/>logs + alarms] --> SNS[SNS email]
    ECS -. optional .-> REDIS[(ElastiCache Redis)]
    ECS -. task role .-> SQS[SQS + DLQ]
    GH[GitHub Actions] --> ECR[ECR] --> ECS
    GH --> S3
    BUDGET[AWS Budgets] --> MAIL[alert email]
```

All of this is defined as Terraform in [`infra/terraform/`](infra/terraform/README.md) and
documented with the deploy runbook, cost estimate and cleanup in
[`docs/aws/README.md`](docs/aws/README.md) (Section 14). After the first apply, releases are
automated by two GitHub Actions workflows (`ci.yml` + `deploy.yml`) using GitHub OIDC -
no static AWS credentials (Phase 11, Section 15; [`docs/cicd/README.md`](docs/cicd/README.md)).

Local development - the Docker Compose stack (from Phase 9; MySQL from Phase 1, Redis from Phase 6) and the hot-reload dev loop:

```mermaid
flowchart LR
    U[Browser] -->|http://localhost:3000| FE[nginx container<br/>built React SPA]
    FE -->|proxy /api/**| BE[Spring Boot container :8080]
    DEV[Vite dev server :5173] -.->|direct REST /api/**| BE
    BE --> DB[(MySQL container :3306)]
    BE --> REDIS[(Redis container :6379)]
    BE -->|HTTPS| OAI[OpenAI Responses API]
```

## 2. Technology stack

| Area | Technology |
|------|------------|
| Backend | Java 17, Spring Boot 3.5.x, Spring Web, Spring Data JPA, Hibernate, Spring Security, Bean Validation, Actuator, Maven |
| Database | MySQL 8.4 (Docker locally, RDS on AWS), Redis 7 (chat-list cache + per-user rate limit, Docker locally / ElastiCache on AWS) |
| AI | OpenAI Responses API, configurable model via `OPENAI_MODEL`, token usage tracking |
| Frontend | React 19, JavaScript (JSX), Vite 7, React Router 7, Axios |
| Reliability | Resilience4j (retry with backoff, circuit breaker, rate limiter, bulkhead), timeouts, idempotency keys, async usage analytics (SQS + DLQ) |
| Observability | Micrometer (Prometheus + CloudWatch registries), Spring Boot Actuator, CloudWatch Logs / Metrics / Alarms / Dashboard, SNS email alerts, MDC request correlation (`X-Request-Id`) |
| Testing | JUnit 5, Mockito, MockMvc, AssertJ, Testcontainers (MySQL 8.4 + Redis 7), Postman |
| DevOps | Git, GitHub Actions (CI + CD via OIDC), Docker, Docker Compose, nginx, SonarQube, Terraform 1.9+ (AWS provider ~> 6.0) |
| AWS | VPC (public/private-app/private-db subnets, IGW, NAT), S3 + OAC, CloudFront, ACM, Route 53 (optional), ECR, ECS Fargate, ALB, Application Auto Scaling, RDS MySQL, ElastiCache Redis (optional), Secrets Manager, CloudWatch, SNS, SQS, IAM roles + GitHub OIDC, AWS Budgets |
| Optional | Kubernetes / EKS |

## 3. Repository structure

```
ai-assitant/
├── .env.example                # template for local secrets/env vars (copy to .env)
├── .gitignore
├── .github/
│   └── workflows/              # CI (ci.yml) + CD (deploy.yml, GitHub OIDC) - Phase 11
├── docker-compose.yml          # local stack: mysql, redis, backend, frontend (nginx) with health checks
├── README.md
├── PROGRESS.md                 # phase-by-phase checklist
├── docs/
│   ├── aws/                    # AWS architecture, deploy runbook, cost & cleanup (Phase 10)
│   ├── cicd/                   # CI/CD setup, OIDC and pipeline troubleshooting (Phase 11)
│   ├── design/                 # system design: HLD (scaling, capacity) + LLD (classes, sequences, patterns) - Phase 12
│   ├── monitoring/             # metrics catalog, Actuator access, CloudWatch alarms/dashboard (Phase 13)
│   ├── operations/             # incident playbook: severity, runbooks RB1-RB11, Logs Insights queries (Phase 13)
│   ├── interview-notes/        # per-phase interview study notes
│   └── postman/                # Postman collection (one request per endpoint)
├── infra/
│   └── terraform/              # AWS infrastructure as code (Phase 10), GitHub OIDC deploy role (Phase 11), CloudWatch dashboard + alarms (Phase 13)
├── backend/                    # Spring Boot application
│   ├── Dockerfile              # multi-stage Maven -> JRE 17 alpine, non-root (Phase 9)
│   ├── .dockerignore
│   ├── pom.xml
│   └── src/
│       ├── main/
│       │   ├── java/com/example/aichatbot/
│       │   │   ├── AiChatbotApplication.java
│       │   │   ├── controller/     # REST controllers (ChatController, AuthController, HealthController)
│       │   │   ├── service/        # business logic + @Transactional (ChatService, MessageService, AuthService, ChatListCache, SendRateLimiter)
│       │   │   ├── repository/     # Spring Data JPA interfaces
│       │   │   ├── entity/         # JPA entities (User, Chat, Message, IdempotencyKey)
│       │   │   ├── dto/            # request/response records
│       │   │   ├── config/         # OpenAIConfig, ResilienceConfig, CORS, async executor, MonitoringProperties, CloudWatchMetricsConfig
│       │   │   ├── security/       # SecurityConfig, JwtService, JwtAuthenticationFilter
│       │   │   ├── exception/      # custom exceptions + GlobalExceptionHandler
│       │   │   ├── client/         # AiClient, OpenAIClient (HTTP), ResilientAiClient (Resilience4j guards)
│       │   │   ├── analytics/      # usage events: LogUsageEventPublisher / SqsUsageEventPublisher
│       │   │   ├── observability/  # ChatbotMetrics (Micrometer meters), RequestLoggingFilter (X-Request-Id + MDC)
│       │   │   └── mapper/         # entity <-> DTO mapping
│       │   └── resources/
│       │       ├── application.yml
│       │       └── db/schema.sql   # MySQL schema (source of truth, ddl-auto=validate)
│       └── test/java/com/example/aichatbot/     # Phase 7 tests (+ Phase 13 observability tests)
│           ├── service/            # MessageServiceTest, ChatListCacheTest, SendRateLimiterTest (JUnit 5 + Mockito)
│           ├── client/             # OpenAIClientTest, ResilientAiClientTest (JDK HttpServer stub)
│           ├── config/             # MonitoringPropertiesTest (CloudWatch defaults + step clamping)
│           ├── observability/      # ChatbotMetricsTest, RequestLoggingFilterTest
│           ├── controller/         # ChatControllerTest, AuthControllerTest (@WebMvcTest + MockMvc)
│           ├── repository/         # RepositoryTest (@DataJpaTest + Testcontainers MySQL)
│           ├── integration/        # ChatFlowIntegrationTest, ObservabilityIntegrationTest (@SpringBootTest + MySQL + Redis + AI stub)
│           └── support/            # TestInfrastructure (singleton MySQL 8.4 + Redis 7 containers)
└── frontend/                   # React 19 + Vite 7 SPA (Phase 8)
    ├── Dockerfile              # node:22 build -> nginx:1.27 static + /api proxy (Phase 9)
    ├── nginx.conf              # SPA fallback, asset caching, reverse proxy to backend:8080
    ├── .dockerignore
    ├── .env.example            # VITE_API_BASE_URL=http://localhost:8080
    ├── index.html
    ├── package.json
    ├── vite.config.js          # dev server :5173 (strictPort), preview :4173
    ├── public/favicon.svg
    └── src/
        ├── main.jsx            # StrictMode > BrowserRouter > AuthProvider > App
        ├── App.jsx             # routes: /login, /register, / and /chats/:chatId (protected)
        ├── api/                # client.js (Axios + JWT interceptor), auth.js, chats.js
        ├── auth/               # AuthContext.jsx (session state machine), storage.js
        ├── components/         # AuthLayout, ChatSidebar, MessageList, MessageInput, ProtectedRoute, ConnectionScreen, LoadingScreen, Icons
        ├── pages/              # LoginPage, RegisterPage, ChatPage
        ├── styles/             # global.css (tokens/primitives), auth.css, chat.css
        └── utils/              # errors.js (toApiError), format.js (dates, tokens)
```

### Why the layered architecture?

Request flow: `Controller -> Service -> Repository -> Entity/DB`, with `Client` for external APIs and `Mapper` for conversions.

- **Controller**: HTTP only - binds/validates DTOs, returns status codes. No business logic.
- **Service**: business rules, transaction boundaries, ownership checks, orchestration.
- **Repository**: database access; derived queries and JPQL only.
- **Entity**: persistence mapping; never returned directly from controllers.
- **DTO**: stable API contract; request validation annotations live here.
- **Config**: `@Configuration` / `@ConfigurationProperties` (OpenAI settings, CORS, timeouts).
- **Security**: JWT filter chain; controllers stay unaware of auth mechanics.
- **Exception**: one `GlobalExceptionHandler` produces consistent error responses.
- **Client**: isolates the OpenAI HTTP contract behind an interface (Strategy pattern for multiple providers).
- **Mapper**: entity <-> DTO conversion.

## 4. Prerequisites

| Tool | Version | Purpose |
|------|---------|---------|
| JDK | 17 (Temurin recommended) | Compile/run backend |
| Maven | 3.9+ | Build backend (or use Maven Wrapper) |
| Node.js | 20.19+ or 22.12+ (Vite 7 requirement; Node 24 also works) | React frontend (Phase 8) |
| Docker Desktop | latest | Local stack: MySQL, Redis, backend and frontend containers |
| Git | latest | Version control |
| IDE | IntelliJ IDEA / VS Code | Development |
| Postman | latest | API testing |

Verify after installation (PowerShell):

```powershell
java -version      # expect: openjdk version "17.x"
mvn -v             # expect: Apache Maven 3.9.x, Java version: 17.x
node -v            # expect: v20.19+, v22.12+ or v24.x
npm -v
docker version     # client + server must both respond
git --version
```

### Install with winget (Windows)

Run in an **elevated** PowerShell if needed:

```powershell
winget install -e --id EclipseAdoptium.Temurin.17.JDK
winget install -e --id Apache.Maven
winget install -e --id OpenJS.NodeJS.LTS
winget install -e --id Git.Git
```

> After installing, open a **new** terminal so PATH changes take effect.
> Set `JAVA_HOME` to the JDK 17 folder (e.g. `C:\Program Files\Eclipse Adoptium\jdk-17.x.x-hotspot`). Maven requires `JAVA_HOME` even when `java` is on PATH.

## 5. Local development setup (Phase 1)

All commands are run from the project root `d:\ai-assitant` unless stated otherwise.

### Step 1 - Create your local env file

```powershell
Copy-Item .env.example .env
```

Edit `.env` and fill in `OPENAI_API_KEY` (needed from Phase 5). Keep defaults for now.

### Step 2 - Start MySQL and Redis with Docker Compose

```powershell
docker compose up -d mysql redis
docker compose ps            # STATUS should become "healthy" after ~20-30s
docker compose logs -f mysql # Ctrl+C to stop following logs
```

> From Phase 9 the whole stack (backend + frontend too) runs in containers with `docker compose up -d --build` -
> frontend on `:3000`, backend on `:8080`. Steps 2-4 below are the "infra in Docker, app from the IDE" workflow;
> see Section 13 for the containerised one.

MySQL connection (local only):

| Setting | Value |
|---------|-------|
| Host / Port | `localhost:3306` |
| Database | `ai_chatbot` |
| App user / password | `chatbot` / `chatbot` |
| Root password | `root` |

Redis (from Phase 6 - chat-list cache and per-user send rate limit):

| Setting | Value |
|---------|-------|
| Host / Port | `localhost:6379` |
| Auth | none locally (`redis:7-alpine`, AOF persistence) |

> Redis is not required for basic chat CRUD: if it is not running the backend logs warnings and
> falls back to MySQL for the chat list and allows sends (fail-open) - see Section 10.

> **Schema initialisation (Phase 2):** `backend/src/main/resources/db/schema.sql` is mounted
> into `/docker-entrypoint-initdb.d/` and runs automatically the **first time** the
> `mysql-data` volume is created. If you already had a volume from earlier, or you change
> the schema, recreate it with `docker compose down -v` then `docker compose up -d mysql`.
> The script is idempotent, so you can also apply it manually:
>
> ```powershell
> Get-Content backend/src/main/resources/db/schema.sql | docker exec -i ai-chatbot-mysql mysql -uroot -proot ai_chatbot
> ```
>
> Verify the tables:
>
> ```powershell
> docker exec ai-chatbot-mysql mysql -uchatbot -pchatbot -D ai_chatbot -e "SHOW TABLES;"
> # chats  messages  users
> ```

### Step 3 - Run the backend

Docker does not pass the root `.env` to `mvn spring-boot:run`, so set the variables in your current PowerShell session (they are optional now - defaults in `application.yml` match the Docker Compose values):

```powershell
$env:DB_URL="jdbc:mysql://localhost:3306/ai_chatbot?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
$env:DB_USERNAME="chatbot"
$env:DB_PASSWORD="chatbot"
# optional but recommended: keep JWT tokens valid across restarts
$env:JWT_SECRET=[Convert]::ToBase64String((1..48 | ForEach-Object { Get-Random -Max 256 }))

cd backend
mvn spring-boot:run
```

> If `JWT_SECRET` is not set, the backend logs a warning and uses a random ephemeral key;
> existing tokens then become invalid on every restart.

Compile only / package:

```powershell
cd backend
mvn -q clean compile       # compile
mvn clean package          # compile + run tests + build the executable jar in target/
```

Run the packaged jar instead:

```powershell
java -jar target/ai-chatbot-backend-0.0.1-SNAPSHOT.jar
```

### Step 4 - Verify the application is up

In a second terminal:

```powershell
curl.exe -i http://localhost:8080/actuator/health
```

Expected: **`HTTP/1.1 200`** with body `{"status":"UP"}`. `/actuator/health`, `/actuator/info` and `/api/health` are public; every other endpoint except `/api/auth/register` and `/api/auth/login` requires a JWT (Phase 3).

Also check the startup logs for:

```
Started AiChatbotApplication in ... seconds
Tomcat started on port 8080 (http)
```

> From Phase 3 there is no auto-generated Spring Security password any more: authentication
> goes through the `users` table and JWT (`/api/auth/register` and `/api/auth/login`).

### Step 5 - Stop everything

```powershell
# Ctrl+C in the terminal running Spring Boot
docker compose down        # stop MySQL, keep data
docker compose down -v     # stop MySQL and delete data volume (clean slate)
```

## 6. Database design (Phase 2)

Schema: [`backend/src/main/resources/db/schema.sql`](backend/src/main/resources/db/schema.sql).
Hibernate runs with `ddl-auto: validate`: the SQL script is the single source of truth and
Spring only checks that the entities match the tables at startup (fails fast on mismatch).

| Table | Purpose | Key columns / constraints |
|-------|---------|---------------------------|
| `users` | Registered accounts | `id` PK; unique `username`, `email`; `password_hash`; `role` (`USER`/`ADMIN`); timestamps |
| `chats` | Conversations | `id` PK; `user_id` FK -> `users.id` (`ON DELETE CASCADE`); index `(user_id, updated_at)` |
| `messages` | Chat messages | `id` PK; `chat_id` FK -> `chats.id` (`ON DELETE CASCADE`); `role` (`USER`/`ASSISTANT`/`SYSTEM`); `content TEXT`; nullable token counters; index `(chat_id, created_at)` |
| `idempotency_keys` | Stored results of idempotent message sends (Phase 6) | `id` PK; unique `(user_id, idempotency_key)`; `chat_id`; `request_hash` (SHA-256 of chatId + content); `response_body LONGTEXT`; index `(created_at)`; FK `user_id` -> `users.id` (`ON DELETE CASCADE`) |

Java mapping:

| Layer | Files |
|-------|-------|
| Entities | `entity/User.java`, `entity/Chat.java`, `entity/Message.java`, `entity/IdempotencyKey.java`, `entity/Role.java`, `entity/MessageRole.java` |
| Repositories | `repository/UserRepository.java`, `repository/ChatRepository.java`, `repository/MessageRepository.java`, `repository/IdempotencyKeyRepository.java` |

Highlights:

- 1:N `User -> Chat` and `Chat -> Message`; owning side is `@ManyToOne` (`Chat.owner`, `Message.chat`), all associations `LAZY`.
- `Chat.messages` uses `cascade = ALL, orphanRemoval = true` and `@OrderBy("createdAt ASC, id ASC")`.
- Repository queries already include ownership (`findByIdAndOwner_Id`) and paginated listings (`Page<Chat>`).
- `@CreationTimestamp` / `@UpdateTimestamp` fill `created_at` / `updated_at` automatically.
- Enum columns are stored as `VARCHAR` via `@JdbcTypeCode(SqlTypes.VARCHAR)`; `content` is `TEXT` via `SqlTypes.LONGVARCHAR` - matching the SQL schema for `validate`.
- Interview notes: [`docs/interview-notes/phase-2-database-design.md`](docs/interview-notes/phase-2-database-design.md) (keys, relationships, lazy/eager, transactions, pagination).

Verify Phase 2:

```powershell
docker compose up -d mysql              # wait until STATUS = healthy
docker exec ai-chatbot-mysql mysql -uchatbot -pchatbot -D ai_chatbot -e "SHOW TABLES;"

cd backend
mvn -q -DskipTests compile
mvn spring-boot:run                     # logs: Started AiChatbotApplication; no validation errors
```

## 7. Security & authentication (Phase 3)

Spring Security with stateless JWT (HS256, jjwt 0.12.6) and BCrypt password hashing.

| Endpoint | Auth | Description |
|----------|------|-------------|
| `POST /api/auth/register` | public | Create account (`username`, `email`, `password`) -> `201` `UserResponse`; duplicate username/email -> `409`; invalid input -> `400` with `fieldErrors` |
| `POST /api/auth/login` | public | Body `{ "usernameOrEmail": "...", "password": "..." }` -> `200` `{ accessToken, tokenType: "Bearer", expiresIn, user }`; bad credentials -> `401` |
| `GET /api/auth/me` | Bearer token | Current user's profile; used by clients to check whether a stored token is still valid |
| `GET /api/admin/ping` | Bearer token, role `ADMIN` | Role-authorization demo: `USER` -> `403`, `ADMIN` -> `200` |
| `GET /actuator/health` | public | `{"status":"UP"}` |

Key files:

| Concern | Files |
|---------|-------|
| Filter chain, CORS, `PasswordEncoder`, `AuthenticationManager` | `security/SecurityConfig.java`, `config/CorsProperties.java` |
| JWT create/verify | `security/JwtService.java`, `config/JwtProperties.java` |
| Per-request JWT authentication | `security/JwtAuthenticationFilter.java`, `security/AppUserDetailsService.java`, `security/AppUserPrincipal.java` |
| JSON 401/403 responses | `security/RestAuthenticationEntryPoint.java`, `security/RestAccessDeniedHandler.java` |
| Auth use cases / endpoints | `service/AuthService.java`, `controller/AuthController.java`, `controller/AdminController.java` |
| DTOs / mapping / errors | `dto/RegisterRequest.java`, `dto/LoginRequest.java`, `dto/AuthResponse.java`, `dto/UserResponse.java`, `mapper/UserMapper.java`, `exception/*` |

How it works:

- Passwords are stored only as BCrypt hashes (`password_hash`, `$2a$10$...`).
- Login authenticates via `AuthenticationManager` (`AppUserDetailsService` accepts username or email), then issues a signed JWT with claims `sub=username`, `uid`, `role`, `iss=ai-chatbot`, `iat`, `exp` (default 15m).
- `JwtAuthenticationFilter` verifies signature/issuer/expiry, reloads the user from MySQL (so deleted users and role changes apply immediately), and sets the `SecurityContext`.
- Public paths: `/api/auth/register`, `/api/auth/login`, `/actuator/health`, `/actuator/info`, `OPTIONS /**`. Everything else needs `Authorization: Bearer <token>`. Method security (`@EnableMethodSecurity`) enables `@PreAuthorize`.
- Missing/invalid token -> `401`; authenticated but insufficient role -> `403`, both in the same JSON error shape as other errors.
- Interview notes: [`docs/interview-notes/phase-3-security-jwt.md`](docs/interview-notes/phase-3-security-jwt.md) (authN vs authZ, complete JWT flow, token hardening).

Try it (PowerShell, backend running):

```powershell
$base = "http://localhost:8080"

# 1. Register
$body = @{ username = "alice"; email = "alice@example.com"; password = "Password123!" } | ConvertTo-Json
Invoke-RestMethod -Uri "$base/api/auth/register" -Method Post -ContentType "application/json" -Body $body

# 2. Login and keep the token
$login = Invoke-RestMethod -Uri "$base/api/auth/login" -Method Post -ContentType "application/json" `
  -Body (@{ usernameOrEmail = "alice"; password = "Password123!" } | ConvertTo-Json)
$token = $login.accessToken

# 3. Call protected endpoints
Invoke-RestMethod -Uri "$base/api/auth/me" -Headers @{ Authorization = "Bearer $token" }
Invoke-RestMethod -Uri "$base/api/admin/ping" -Headers @{ Authorization = "Bearer $token" }  # 403 for a normal USER
```

Make a user an `ADMIN` locally (role changes apply on the next request, even with an existing token):

```powershell
docker exec -e MYSQL_PWD=chatbot ai-chatbot-mysql mysql -uchatbot -D ai_chatbot -e "UPDATE users SET role='ADMIN' WHERE username='alice';"
```

## 8. Chat & message APIs (Phase 4)

All `/api/chats/**` endpoints require `Authorization: Bearer <token>`. The authenticated user id comes
from the JWT principal (`AppUserPrincipal`) - never from the request body or query string.

| Endpoint | Auth | Description |
|----------|------|-------------|
| `GET /api/health` | public | Lightweight liveness probe -> `200` `{ status: "UP", service: "ai-chatbot", timestamp }` |
| `POST /api/chats` | Bearer | Optional body `{ "title": "..." }` (max 255). Missing/blank title -> `"New chat"`. -> `201` `ChatResponse` `{ id, title, createdAt, updatedAt }` |
| `GET /api/chats?page=1&size=20` | Bearer | Current user's chats, most recently active first. `page` is 1-based, `size` 1-100 -> `200` `{ content, page, size, totalElements, totalPages, last }`. Page 1 with `size=20` is cached in Redis (Section 10) |
| `GET /api/chats/{chatId}` | Bearer | Chat metadata + all messages chronologically -> `200` `ChatDetailResponse` `{ ..., messages: [MessageResponse] }`; unknown or foreign chat -> `404` |
| `POST /api/chats/{chatId}/messages` | Bearer | Body `{ "content": "..." }` (required, max 4000). Calls OpenAI with the chat history, persists `USER` + `ASSISTANT` (with token usage) atomically, bumps chat `updated_at` -> `201` `SendMessageResponse` `{ chatId, userMessage, assistantMessage }`. Provider failures persist nothing: `502` / `503` / `504` (see Section 9). Optional `Idempotency-Key` header replays the first response on retry (`409` if reused with a different body); per-user limit exceeded -> `429` with `Retry-After` (Section 10) |
| `DELETE /api/chats/{chatId}` | Bearer | Deletes the chat and (by cascade) its messages -> `204`; unknown or foreign chat -> `404` |

Key files:

| Concern | Files |
|---------|-------|
| Endpoints | `controller/ChatController.java`, `controller/HealthController.java` |
| Use cases, ownership, pagination | `service/ChatService.java`, `service/MessageService.java` |
| DTOs | `dto/CreateChatRequest.java`, `dto/ChatResponse.java`, `dto/ChatDetailResponse.java`, `dto/SendMessageRequest.java`, `dto/SendMessageResponse.java`, `dto/MessageResponse.java`, `dto/PageResponse.java`, `dto/HealthResponse.java` |
| Mapping | `mapper/ChatMapper.java`, `mapper/MessageMapper.java` |
| Errors | `exception/BadRequestException.java`, `exception/GlobalExceptionHandler.java` |

Behavior highlights:

- **Ownership (IDOR protection):** every single-chat operation goes through `ChatRepository.findByIdAndOwner_Id(chatId, userId)`. Another user's chat id returns the same `404 "Chat not found"` as a non-existent id (no existence leak). Lists are scoped by `findByOwner_Id`.
- **Sidebar ordering:** sorted by `updatedAt DESC, id DESC` (matches index `idx_chats_user_updated_at`). Sending a message persists the exchange and calls `Chat.touch()`, so the chat jumps to the top.
- **Pagination:** API `page` is 1-based and converted to Spring's 0-based `PageRequest`; `page < 1`, `size < 1` or `size > 100` -> `400`. The response uses our own `PageResponse` record, not Spring's `PageImpl` JSON.
- **Cascade delete:** removing a chat deletes its messages through JPA `cascade = ALL, orphanRemoval = true` and the DB `ON DELETE CASCADE` constraint.
- **Validation & errors:** Bean Validation on DTOs -> `400` with `fieldErrors`; malformed JSON -> `400`; wrong `Content-Type` -> `415`; non-numeric path/query params -> `400`; all errors share the `ErrorResponse` JSON shape.
- **AI replies (Phase 5):** `POST /api/chats/{chatId}/messages` calls OpenAI (Section 9). A provider failure returns `502` / `503` / `504` in the same error shape and persists neither message, so the client can retry.
- **Postman:** [`docs/postman/ai-chatbot.postman_collection.json`](docs/postman/ai-chatbot.postman_collection.json) has one request per endpoint (plus error examples). Run `Auth / Login` first - it stores `{{token}}`; `Chats / Create chat` stores `{{chatId}}`.
- **Interview notes:** [`docs/interview-notes/phase-4-chat-message-apis.md`](docs/interview-notes/phase-4-chat-message-apis.md) (ownership/IDOR, pagination, dirty checking, cascade, error contract).

Try it (PowerShell, backend running, `alice` registered as in Section 7). Sending a message now calls OpenAI, so the backend needs `OPENAI_API_KEY` (Section 9); without it the send request returns `503`:

```powershell
$base = "http://localhost:8080"
$headers = @{ Authorization = "Bearer $token" }   # $token from Section 7 login

# 1. Create a chat
$chat = Invoke-RestMethod -Uri "$base/api/chats" -Method Post -Headers $headers -ContentType "application/json" `
  -Body (@{ title = "Trip planning" } | ConvertTo-Json)

# 2. Send a message, read the chat back, list chats
Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)/messages" -Method Post -Headers $headers -ContentType "application/json" `
  -Body (@{ content = "Plan a 3-day trip to Kyoto" } | ConvertTo-Json)
Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)" -Headers $headers
Invoke-RestMethod -Uri "$base/api/chats?page=1&size=20" -Headers $headers

# 3. Delete the chat (204 No Content)
Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)" -Method Delete -Headers $headers
```

> `POST /api/chats` works with no body via `curl.exe -X POST -H "Authorization: Bearer $token" http://localhost:8080/api/chats`,
> or send `{}` as JSON. A body-less `Invoke-WebRequest` in PowerShell 5.1 sends `Content-Type: application/x-www-form-urlencoded`
> and gets `415` - use `-ContentType "application/json" -Body "{}"` instead.

## 9. OpenAI integration (Phase 5)

`POST /api/chats/{chatId}/messages` performs a full conversation turn. The browser never talks to OpenAI directly - the API key stays on the server:

```mermaid
sequenceDiagram
    participant R as React (Phase 8) / Postman
    participant C as ChatController
    participant M as MessageService
    participant DB as MySQL
    participant O as OpenAI Responses API
    R->>C: POST /api/chats/{chatId}/messages + Bearer JWT
    C->>M: sendMessage(ownerId, chatId, request)
    M->>DB: TX 1 - ownership check + load history (trim to last N)
    M->>O: POST {OPENAI_BASE_URL}/responses {model, instructions, input, store:false}
    O-->>M: output[].content[].text + usage {input_tokens, output_tokens, total_tokens}
    M->>DB: TX 2 - save USER + ASSISTANT (with token usage), touch chat.updated_at
    M-->>C: SendMessageResponse {chatId, userMessage, assistantMessage}
    C-->>R: 201 JSON
```

Key files:

| Concern | Files |
|---------|-------|
| Config (`app.openai.*`, defaults, validation) | `config/OpenAIConfig.java`, `application.yml`, `.env.example` |
| Provider abstraction (Strategy pattern) | `client/AiClient.java`, `client/AiMessage.java`, `client/AiCompletion.java` |
| OpenAI Responses API call, timeouts (retries via Resilience4j, Section 10) | `client/OpenAIClient.java`, `client/ResilientAiClient.java` |
| Send-message use case, history, token usage | `service/MessageService.java`, `dto/SendMessageResponse.java` |
| Error mapping (`502` / `503` / `504`) | `exception/AiProviderException.java`, `exception/GlobalExceptionHandler.java` |

Behavior highlights:

- **Responses API:** request `{ model, instructions: systemPrompt, input: [{ role, content }], store: false }`; reply text is the concatenation of `output_text` parts of `message` items; `usage.input_tokens` / `output_tokens` / `total_tokens` map to `promptTokens` / `completionTokens` / `totalTokens` on the assistant `Message`. User rows keep `NULL` token columns.
- **Conversation context:** the chat's messages in chronological order plus the new user message are sent, capped at the most recent `OPENAI_MAX_HISTORY_MESSAGES` (default 20, including the pending message). MySQL keeps the full history; only the provider payload is trimmed.
- **No DB transaction held during the HTTP call:** `MessageService` wraps DB work in two short `TransactionTemplate` blocks around the OpenAI call, so a slow provider never pins a HikariCP connection. The user and assistant messages are inserted in one transaction only after the provider succeeds - a provider failure persists nothing and the client can safely retry.
- **Timeouts:** connection timeout on the JDK `HttpClient` and read timeout on `JdkClientHttpRequestFactory` (`OPENAI_CONNECT_TIMEOUT` / `OPENAI_READ_TIMEOUT`).
- **Retry policy:** up to `OPENAI_MAX_RETRIES` (default 2) extra attempts for HTTP 429, 5xx and connect/read I/O errors, with exponential backoff (300ms, 600ms, ... capped at 2s) and `Retry-After` support (delta-seconds capped at 5s). Non-retryable 4xx (e.g. bad key 401), malformed JSON and responses without assistant text fail immediately. From Phase 6 the retry loop is executed by Resilience4j (`ResilientAiClient`, Section 10); `OpenAIClient` performs a single attempt and raises `RetryableAiProviderException` for transient errors.
- **Error mapping:** all provider failures use the standard `ErrorResponse` shape. `503` = `OPENAI_API_KEY` missing ("AI provider is not configured. Set OPENAI_API_KEY.") or upstream 429 after retries; `502` = upstream 4xx / 5xx after retries / unreachable / malformed or empty reply; `504` = read timeout after retries. Upstream response bodies are never forwarded, and the API key is never logged.
- **Security & cost:** `OPENAI_API_KEY` comes only from the environment (`.env` locally, Secrets Manager on AWS) - never from React, Docker images, `application.yml` or git. Auth, validation and ownership failures short-circuit before any provider call. Token usage is persisted per assistant message for later analytics.
- **Interview notes:** [`docs/interview-notes/phase-5-openai-integration.md`](docs/interview-notes/phase-5-openai-integration.md) (end-to-end flow, Responses API contract, retries/timeouts, transaction boundaries, token tracking, Q&A).

Try it (PowerShell, backend running with `OPENAI_API_KEY` set, `$chat` and `$headers` from Section 8):

```powershell
# Full turn: returns both persisted messages; assistantMessage carries token usage
$exchange = Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)/messages" -Method Post -Headers $headers -ContentType "application/json" `
  -Body (@{ content = "Plan a 3-day trip to Kyoto" } | ConvertTo-Json)
$exchange.assistantMessage

# Without OPENAI_API_KEY the same call returns 503 with the standard ErrorResponse shape
```

## 10. Reliability & caching (Phase 6)

Phase 6 makes the chat endpoint production-grade: every outbound AI call is guarded by Resilience4j, message sends are idempotent, Redis caches the sidebar query and enforces a per-user send limit, usage events are emitted asynchronously, and infrastructure outages degrade to fast `503`s instead of hanging requests.

```mermaid
flowchart LR
    REQ["POST /api/chats/:id/messages"] --> IDEM{"Idempotency-Key already stored?"}
    IDEM -->|same request| REPLAY["replay stored 201 (no provider call)"]
    IDEM -->|different request| E409["409 Conflict"]
    IDEM -->|new key| RL["Redis per-user send limit"]
    RL -->|over limit| E429["429 + Retry-After"]
    RL --> R["Retry (ResilientAiClient)"]
    R --> CB["CircuitBreaker"] --> PRL["RateLimiter"] --> BH["Bulkhead"] --> OAI["OpenAIClient"]
    OAI --> OPENAI["OpenAI Responses API"]
    OAI -->|success| TX2["TX 2: messages + idempotency row"]
    TX2 --> EVICT["evict chat:list cache + async usage event"]
```

### 10.1 Resilience4j guards around the AI call

`ResilientAiClient` (`@Primary AiClient`) wraps `OpenAIClient` in a fixed decorator order:

`Retry( CircuitBreaker( RateLimiter( Bulkhead( OpenAIClient ) ) ) )`

- Retry is outermost, so every attempt passes through the other guards (each failed attempt counts for the circuit breaker and consumes a rate-limiter permit).
- The circuit breaker sits outside the rate limiter and bulkhead: when it is open, calls fail fast with `503` without touching any guard or the network.
- The beans are built programmatically in `config/ResilienceConfig` (not annotations) so the composition order is explicit in one place.

| Guard | Default | Env vars | Behaviour |
|-------|---------|----------|-----------|
| Retry | 3 total attempts (`OPENAI_MAX_RETRIES=2`) | `OPENAI_MAX_RETRIES` | Retries only `RetryableAiProviderException` (HTTP 429, 5xx, connect/read timeout). Backoff = provider `Retry-After` (delta-seconds capped at 5s) or exponential 300ms x 2^(n-1) capped at 2s. |
| Circuit breaker | count window 40, min 20 calls, 50% failure rate, open 15s, 3 half-open probes | `AI_CB_SLIDING_WINDOW_SIZE`, `AI_CB_MINIMUM_CALLS`, `AI_CB_FAILURE_RATE_THRESHOLD`, `AI_CB_WAIT_DURATION`, `AI_CB_HALF_OPEN_CALLS` | Counts only retryable provider errors; ignores the other guards' rejections (`RequestNotPermitted`, `BulkheadFullException`, `CallNotPermittedException`). Transitions are logged (`OpenAI circuit breaker transition: CLOSED -> OPEN`). |
| Rate limiter | 10 calls / 1s, no waiting | `AI_RATE_LIMIT_PER_SECOND`, `AI_RATE_LIMIT_REFRESH_PERIOD` | Protects the provider quota across all users. Rejections are not queued (timeout 0) -> `429 "Too many AI requests. Please slow down and try again."`. |
| Bulkhead | 5 concurrent calls, no waiting | `AI_BULKHEAD_MAX_CONCURRENT`, `AI_BULKHEAD_MAX_WAIT` | Caps in-flight provider calls so a burst cannot pile up threads -> `503 "AI provider is busy. Please try again shortly."`. |

Why these defaults? A 40/20 window is wide enough that a few transient failures never open the circuit breaker, while a sustained outage does. The bulkhead (5) is independent of the HikariCP pool (10) because no DB connection is held during the HTTP call; it bounds provider concurrency so a slow provider cannot consume every Tomcat request thread.

### 10.2 Error contract (what the client sees)

| Condition | Status | Message |
|-----------|--------|---------|
| `OPENAI_API_KEY` empty | `503` | `AI provider is not configured. Set OPENAI_API_KEY.` |
| Circuit breaker open | `503` | `AI provider is temporarily unavailable (circuit open). Please try again shortly.` |
| Bulkhead full | `503` | `AI provider is busy. Please try again shortly.` |
| Provider rate limiter | `429` | `Too many AI requests. Please slow down and try again.` |
| Per-user send limit | `429` + `Retry-After` | `Too many messages sent. Please wait N seconds and try again.` |
| `Idempotency-Key` reused with a different body | `409` | `Idempotency-Key '...' was already used with a different request` |
| `Idempotency-Key` longer than 100 chars | `400` | `Idempotency-Key must be at most 100 characters` |
| Upstream 429 after retries | `503` | `AI provider is temporarily unavailable (HTTP 429)` |
| Upstream 4xx / 5xx after retries / malformed reply | `502` | as in Section 9 |
| Read timeout after retries | `504` | `AI provider timed out` |
| MySQL or Redis unreachable | `503` | `A backing service is temporarily unavailable. Please retry shortly.` |

All of them use the standard `ErrorResponse` shape. `429` always means "you are sending too fast" (per-user limit -> `Retry-After` header; provider limiter has no header), `409` means the idempotency key was reused for a different request, and `503` / `504` are dependency-side failures.

### 10.3 Idempotent message send

`POST /api/chats/{chatId}/messages` accepts an optional `Idempotency-Key` header (trimmed, max 100 chars). The client generates one key per user action (not per HTTP attempt) and resends the same key on retries/timeouts.

How it works:

1. **TX 1** (short read): ownership check, then lookup `(user_id, idempotency_key)`.
   - Found and the SHA-256 hash of `chatId + "\n" + content` matches the stored `request_hash` -> return the stored `SendMessageResponse` (`201`) directly. No OpenAI call, no new rows, and no send-limit quota consumed.
   - Found but the hash differs -> `409 Conflict` (key reused for a different request).
2. Per-user send limit is checked (Redis).
3. OpenAI is called (guarded by Resilience4j).
4. **TX 2**: both messages, `chat.touch()` and the `idempotency_keys` row commit atomically. The row stores the serialized response so a later retry can replay it exactly.
5. Concurrent duplicate: the unique `(user_id, idempotency_key)` constraint rejects the second TX 2; `MessageService` catches `DataIntegrityViolationException` (the transaction was rolled back, so no duplicate messages exist) and replays the winner's stored response.
6. Failed sends (provider errors) insert no idempotency row, so the client can retry the same key and the call is attempted again.

Retention: rows older than `IDEMPOTENCY_RETENTION` (24h) are deleted daily at 03:00 by `IdempotencyCleanupJob` (`IDEMPOTENCY_CLEANUP_CRON`) with one range delete on `idx_idempotency_created_at`. Keys are scoped per user: two users using the same key never collide.

Why MySQL and not Redis? The idempotency row must commit atomically with the messages (same ACID transaction), survive a Redis flush and be queryable. A Redis record would add a dual-write consistency problem for a low-volume write.

### 10.4 Redis: chat-list cache and per-user send limit

Redis is a pure accelerator: every Redis call is wrapped in try/catch, logs a warning and falls back (fail-open). If Redis is down the API keeps working from MySQL and sends are allowed.

| Feature | Key | TTL | Notes |
|---------|-----|-----|-------|
| Chat-list cache (`ChatListCache`) | `chat:list:{userId}` | `CHAT_LIST_CACHE_TTL` (60s) | Only `GET /api/chats?page=1&size=20` (the sidebar query) is cached; other pages/sizes always hit MySQL. Stored as `PageResponse<ChatResponse>` JSON. Evicted after commit on create/delete and after a successful send, so the sidebar is never stale to the writer. |
| Per-user send limit (`SendRateLimiter`) | `ratelimit:send:{userId}:{epochMinute}` | 70s | Fixed window per calendar minute; `SEND_RATE_LIMIT_PER_MINUTE` (default 30, `0` disables). `INCR` and the first `EXPIRE` run in one Lua script so the key can never exist without a TTL. Over the limit -> `429` with `Retry-After` set to the seconds left in the minute. |

Details:

- `evictAfterCommit` registers a `TransactionSynchronization.afterCommit` callback so a concurrent list read cannot re-cache the pre-commit state.
- The limit is checked **after** the idempotent replay check, so client retries with the same key cost no quota.
- Fixed windows allow a burst of up to 2x the limit across a minute boundary; that is acceptable for a user-facing "slow down" limit (the provider rate limiter and bulkhead protect real capacity). A sliding window or token bucket removes the boundary burst if needed.
- Why Redis and not an in-memory counter? Cache and limits must be shared across all backend instances; an in-memory counter would allow N times the limit with N instances.

### 10.5 Async usage analytics (log or SQS)

After a successful exchange `MessageService` builds a `UsageEvent` (`eventId` UUID, `eventType: "message.usage"`, `userId`, `chatId`, `assistantMessageId`, `model`, `promptTokens`, `completionTokens`, `totalTokens`, `occurredAt`) and calls `UsageEventPublisher.publish(...)`. The call is fire-and-forget on a dedicated `analyticsExecutor` (`@Async("analyticsExecutor")`, 1-2 threads, bounded queue 200), so a slow or broken sink never delays or fails the chat response.

| `USAGE_ANALYTICS_SQS_ENABLED` | Publisher | Sink |
|-------------------------------|-----------|------|
| `false` (default, local) | `LogUsageEventPublisher` | JSON line in the application log (`usage event {...}` on an `analytics-N` thread) - a log shipper / CloudWatch Logs metric filter can aggregate it |
| `true` (AWS) | `SqsUsageEventPublisher` | JSON message to `USAGE_ANALYTICS_QUEUE_URL` via AWS SDK v2; credentials come from the default provider chain (env, profile, task IAM role) |

Events carry identifiers and token counters only - never message content - so they can feed billing or dashboards without exposing conversations. Delivery is best effort: publish failures are logged and swallowed. The SQS queue is expected to have a redrive policy (`maxReceiveCount` -> DLQ) so a message that keeps failing does not block the queue, and an at-least-once consumer deduplicates on `eventId`. A transactional outbox would be the next step if events must never be lost (Phase 12 design, Section 16).

### 10.6 Graceful degradation

| Dependency down | What happens |
|-----------------|--------------|
| OpenAI | Send returns `502` / `503` / `504` (Section 9); after repeated failures the circuit breaker opens and later sends fail fast with `503` without a network call. Auth, chat CRUD, listing and health still work. |
| Redis | Cache reads/writes/evictions log `Redis chat-list cache ... failed` and fall through to MySQL; the send limiter logs `Redis send rate limiter unavailable, allowing request` and allows the send. When Redis returns, the cache repopulates on the next list call. |
| MySQL | HikariCP fails fast: `connection-timeout` = `DB_CONNECTION_TIMEOUT` (3000 ms) and `validation-timeout` = `DB_VALIDATION_TIMEOUT` (2000 ms) - Hikari binds both as plain **milliseconds**, not `Duration` strings. Requests answer `503` within ~3s instead of hanging. `JwtAuthenticationFilter` returns `503` (not `401`) when a token is valid but the user store cannot be reached. `GlobalExceptionHandler` maps `CannotCreateTransactionException`, `DataAccessResourceFailureException`, `QueryTimeoutException`, `RedisConnectionFailureException` and wrapped `AuthenticationException` causes to `503 "A backing service is temporarily unavailable. Please retry shortly."`. |

Pool exhaustion (all 10 connections busy) surfaces as a Hikari connection timeout and the same `503`. This is why Phase 5 keeps the AI HTTP call outside any transaction: a 30s provider call holding a connection would exhaust a pool of 10 with 10 concurrent slow chats and stall the whole API.

Health endpoints:

- `GET /api/health` - always `200 {"status":"UP",...}`: a liveness probe that touches no dependency.
- `GET /actuator/health` - `200 UP` only while MySQL and Redis are reachable; returns `503` with `status: "DOWN"` when a dependency is down (readiness probe for ALB / ECS).

Key files:

| Concern | Files |
|---------|-------|
| Resilience4j beans & config | `config/ResilienceConfig.java`, `config/ResilienceProperties.java`, `application.yml` (`app.resilience.*`) |
| Guarded AI client | `client/ResilientAiClient.java`, `client/OpenAIClient.java`, `exception/RetryableAiProviderException.java` |
| Idempotency | `controller/ChatController.java`, `service/MessageService.java`, `entity/IdempotencyKey.java`, `repository/IdempotencyKeyRepository.java`, `exception/IdempotencyConflictException.java`, `service/IdempotencyCleanupJob.java` |
| Redis cache & per-user limit | `service/ChatListCache.java`, `service/SendRateLimiter.java`, `config/CacheProperties.java`, `config/RateLimitProperties.java`, `exception/RateLimitExceededException.java` |
| Async usage analytics | `analytics/UsageEvent.java`, `analytics/UsageEventPublisher.java`, `analytics/LogUsageEventPublisher.java`, `analytics/SqsUsageEventPublisher.java`, `config/AsyncConfig.java`, `config/AnalyticsProperties.java`, `config/SchedulingConfig.java` |
| Graceful degradation (`503`) | `exception/GlobalExceptionHandler.java`, `security/JwtAuthenticationFilter.java`, `application.yml` (Hikari ms timeouts) |

- **Postman:** the Phase 6 requests are in `docs/postman/ai-chatbot.postman_collection.json` (idempotent send + replay, 409 and 400 error examples).
- **Interview notes:** [`docs/interview-notes/phase-6-reliability-caching.md`](docs/interview-notes/phase-6-reliability-caching.md) (503s vs 502s vs 504s, pool exhaustion, timeout budgets, circuit breaker semantics, idempotency, fail-open, Q&A).

Try it (PowerShell, backend running, `$token` from Section 7 and `$chat` from Section 8):

```powershell
$base = "http://localhost:8080"

# 1. Idempotent send: same key + same body replays the first 201 (no second OpenAI call)
$key = [guid]::NewGuid().ToString()
$idem = @{ Authorization = "Bearer $token"; "Idempotency-Key" = $key }
$first = Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)/messages" -Method Post -Headers $idem -ContentType "application/json" `
  -Body (@{ content = "Hello again" } | ConvertTo-Json)
$replay = Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)/messages" -Method Post -Headers $idem -ContentType "application/json" `
  -Body (@{ content = "Hello again" } | ConvertTo-Json)
$first.assistantMessage.id -eq $replay.assistantMessage.id   # True

# 2. Same key with a different body -> 409 Conflict (standard ErrorResponse shape)
try {
  Invoke-RestMethod -Uri "$base/api/chats/$($chat.id)/messages" -Method Post -Headers $idem -ContentType "application/json" `
    -Body (@{ content = "Different text" } | ConvertTo-Json)
} catch { $_.Exception.Response.StatusCode.value__ }   # 409

# 3. Inspect the Redis side (cache entry + per-minute send counter)
docker exec ai-chatbot-redis redis-cli KEYS "chat:list:*"
docker exec ai-chatbot-redis redis-cli KEYS "ratelimit:send:*"
```

> The chat list is cached for `CHAT_LIST_CACHE_TTL` (60s); creates, sends and deletes evict it immediately.

## 11. Testing (Phase 7)

Tests live in `backend/src/test/java` and are split into three layers - fast unit tests first, then web slices, then real-infrastructure tests:

| Layer | Classes | Tests | Runs against |
|-------|---------|------:|--------------|
| Unit (JUnit 5 + Mockito) | `MessageServiceTest` 14, `OpenAIClientTest` 14, `ChatListCacheTest` 10, `ResilientAiClientTest` 8, `SendRateLimiterTest` 7 | 53 | Mocks + real Resilience4j guards; `OpenAIClient` hits a local JDK `HttpServer` stub |
| Web slices (`@WebMvcTest` + MockMvc) | `ChatControllerTest` 21, `AuthControllerTest` 12 | 33 | Controller + validation + `GlobalExceptionHandler`; services mocked with `@MockitoBean` |
| Repository + integration (Testcontainers) | `RepositoryTest` 11 (`@DataJpaTest`), `ChatFlowIntegrationTest` 7 (`@SpringBootTest`) | 18 | Real MySQL 8.4 (init `db/schema.sql`, `ddl-auto=validate`) + Redis 7; AI provider stubbed by a local `HttpServer` |

**Total: 104 tests.**

What each layer proves:

- **Unit** - business rules in isolation: idempotent replay / `409` conflict / max-length key, per-user rate limit `429` + `Retry-After` (and fail-open when Redis fails), provider retry + circuit-breaker/bulkhead/rate-limiter rejections, request body and usage parsing of the Responses API, cache hit/evict/evict-after-commit.
- **Web slice** - the HTTP contract: status codes, `ErrorResponse` shape, validation messages, JSON (de)serialization, `Idempotency-Key` header handling and `AuthenticationPrincipal` wiring, without starting JPA or Redis.
- **Repository** - the SQL contract: derived queries, owner scoping, ordering + pagination tie-breaks, `@CreationTimestamp` columns, cascade deletes, unique constraints. Uses `TestEntityManager` + JDBC to backdate timestamps.
- **Integration** - the full stack in one flow: register -> login (JWT) -> create chat -> cached list -> send -> provider failure recovery -> replay/conflict -> history sent to the provider -> delete cascade -> per-user rate limit -> cleanup job -> ownership isolation -> health endpoints.

Supporting pieces:

- `support/TestInfrastructure` starts one MySQL 8.4 and one Redis 7 container per test JVM (Testcontainers; Ryuk removes them at exit) and is shared by `RepositoryTest` and `ChatFlowIntegrationTest` via `@DynamicPropertySource`.
- Integration classes are tagged `@Tag("integration")` and clear tables + Redis keys between tests, so test order does not matter.
- `OpenAIClientTest` and the integration test stub `POST /v1/responses` with `com.sun.net.httpserver.HttpServer` on `127.0.0.1:0` - no external network, no API key, assertions on the exact JSON body and call count.

### Commands

Docker Desktop must be running for the Testcontainers layer (the first run pulls `mysql:8.4` and `redis:7-alpine`).

```powershell
cd backend
mvn test                                   # all 104 tests (~45s warm)
mvn test -Dtest=MessageServiceTest         # one class
mvn test -DexcludedGroups=integration      # skip Testcontainers (unit + web slices only)
mvn clean package                          # tests + executable jar
```

- **Postman:** [`docs/postman/ai-chatbot.postman_collection.json`](docs/postman/ai-chatbot.postman_collection.json) covers every endpoint manually (auth, chats, messages with `Idempotency-Key`, health).
- **Interview notes:** [`docs/interview-notes/phase-7-testing.md`](docs/interview-notes/phase-7-testing.md) (test pyramid, unit vs integration trade-offs, Testcontainers, MockMvc slices, Mockito pitfalls, Q&A).

## 12. React frontend (Phase 8)

Single-page app in `frontend/` built with **React 19, Vite 7, React Router 7 and Axios** (no CSS framework, no icon library). It talks only to the REST API from Sections 7-8 - the OpenAI key never reaches the browser.

### 12.1 Run it locally

Requires Node.js **20.19+ or 22.12+** (Vite 7), a running backend on `:8080` and MySQL/Redis (`docker compose up -d mysql redis`).

```powershell
cd frontend
Copy-Item .env.example .env      # optional - the default VITE_API_BASE_URL is http://localhost:8080
npm install
npm run dev                      # http://localhost:5173
```

Other scripts:

```powershell
npm run build                    # production bundle in frontend/dist/ (used by Phase 9 Dockerfile / S3)
npm run preview                  # serve the built bundle on http://localhost:4173
```

> To run the built frontend together with the backend, MySQL and Redis in containers see Section 13.

> `VITE_API_BASE_URL` is **inlined into the bundle at build time** and `VITE_*` variables are public by definition - never put secrets in `frontend/.env`.

### 12.2 Routes

| Route | Access | Description |
|-------|--------|-------------|
| `/login` | public (redirects to `/` when already signed in) | `usernameOrEmail` + password; shows the "session expired" notice after a `401`; returns to the page the user originally requested |
| `/register` | public | Same rules as `RegisterRequest` (username 3-50 `[a-zA-Z0-9_]`, valid email, password 8-72, confirm match); server `fieldErrors` and `409` duplicates are mapped back onto the fields; signs in automatically after success |
| `/` | protected | Welcome panel ("Start a new chat") + sidebar |
| `/chats/:chatId` | protected | Conversation view with messages, composer and loading/error states; a non-numeric id redirects to `/` |

### 12.3 Architecture

```
Browser
  └── main.jsx  StrictMode > BrowserRouter > AuthProvider > App
        ├── AuthContext   session state: checking | authenticated | anonymous | unreachable
        ├── api/client.js Axios instance: VITE_API_BASE_URL, Bearer interceptor, global 401 handling
        ├── pages/        LoginPage, RegisterPage, ChatPage (owns chats, active chat, pending send, draft)
        ├── components/   ChatSidebar, MessageList, MessageInput, ProtectedRoute, ConnectionScreen, LoadingScreen, Icons
        └── utils/        toApiError (ErrorResponse -> UI error), date/token formatters
```

| Concern | Files | Notes |
|---------|-------|-------|
| Session state | `auth/AuthContext.jsx`, `auth/storage.js` | Token + user in `localStorage` (`ai-chatbot.token`, `ai-chatbot.user`) with an in-memory fallback if storage is blocked |
| HTTP layer | `api/client.js`, `api/auth.js`, `api/chats.js` | Axios instance, 60s timeout, request interceptor adds `Authorization: Bearer <token>`; `sendMessage` passes the `Idempotency-Key` header |
| Error normalisation | `utils/errors.js` | `toApiError(error)` -> `{ status, message, fieldErrors, retryAfter }` from the backend `ErrorResponse` (also handles timeout and "cannot reach server") |
| Chat workspace | `pages/ChatPage.jsx` | Single state owner for the sidebar list (page size 20, "Load older chats"), active chat, optimistic exchange, draft, create/delete errors; request-id guards drop stale responses |
| Sidebar | `components/ChatSidebar.jsx` | Dark sidebar; off-canvas drawer below 820px (hamburger, backdrop, Escape); skeleton, empty and error states; inline delete confirmation; user chip + sign out |
| Conversation | `components/MessageList.jsx`, `components/MessageInput.jsx` | Bubbles with token usage tooltip, typing dots, failed-exchange card, auto-scroll; auto-grow textarea, Enter to send, Shift+Enter newline, 4000-char counter |
| Styling | `styles/global.css`, `styles/auth.css`, `styles/chat.css` | CSS variables + shared primitives; `global.css` is imported first in `main.jsx` so page stylesheets can override shared classes |

### 12.4 Session handling

`AuthProvider` exposes a small state machine:

| `status` | Meaning | What the user sees |
|----------|---------|--------------------|
| `checking` | A stored token is being verified with `GET /api/auth/me` | Full-screen spinner "Checking your session..." |
| `authenticated` | `/me` returned `200` | Routes render |
| `anonymous` | No token, after logout, or after a real `401` | `/login` (with a "Your session has expired..." notice when it was a `401`) |
| `unreachable` | Token exists but the backend answered `503` or could not be reached | "Can't reach the server" card with **Try again** - the stored token is kept |

- Only a real `401` clears the session. A `503` or network failure during bootstrap does **not** log the user out (Section 10.6 error contract).
- The Axios response interceptor clears storage and broadcasts an `unauthorized` event on `401` - **except** for `/api/auth/login` and `/api/auth/register`, so a wrong password shows a form error instead of a "session expired" notice.
- `ProtectedRoute` sends unauthenticated users to `/login` with `state.from`; after a successful login `LoginPage` navigates back to that internal path (never to an external URL).
- Any component can call `logout(message)` via `useAuth()`; the sidebar sign-out button calls it and navigates to `/login`.

### 12.5 Sending a message: optimistic UI + idempotent retry

1. **Send** - the composer clears and a local "pending" exchange renders immediately: the user bubble ("Sending...") plus an animated typing indicator. A UUID is generated per user action (`crypto.randomUUID()` with a fallback) as the `Idempotency-Key`.
2. **Request** - `POST /api/chats/{chatId}/messages` with `{ content }` and the `Idempotency-Key` header.
3. **Success (`201`)** - the pending bubbles are replaced by the persisted `userMessage` / `assistantMessage` (deduplicated by id), the chat jumps to the top of the sidebar with the new `updatedAt`, and the header message count updates.
4. **Failure (`502` / `503` / `504` / `429` / network)** - the bubble is kept and marked "Not sent", and an alert card shows the server's message (plus a `Retry-After` hint for `429`) with **Retry** and **Dismiss**.
   - **Retry** re-sends the same content with the **same `Idempotency-Key`**. Provider failures persist nothing (Section 9), so the server simply tries again; if the first attempt actually committed and only the response was lost, the backend replays the stored `201` instead of creating duplicate messages (Section 10.3).
   - **Dismiss** discards the failed exchange and restores the text into the composer (when the composer is empty).

### 12.6 Loading and error states

| Situation | UI |
|-----------|----|
| Initial chat list | Sidebar skeleton rows |
| Chat list request fails | Sidebar inline error + **Try again** |
| Opening a chat | "Loading chat..." spinner in the main panel |
| Chat load fails (`404`, `503`, network) | "Couldn't open this chat" panel with **Try again** and **Back to start** |
| Create chat fails | Error banner (in the sidebar or welcome panel, wherever the action was triggered) |
| Delete fails | Sidebar alert with dismiss; a `404` removes the row locally (already gone server-side) |
| Send fails | Failed bubble + alert card with Retry / Dismiss (Section 12.5) |
| Invalid form input | Inline field errors; server `fieldErrors` merged into fields |
| Wrong credentials | Red banner with the backend message (`Invalid username/email or password`) |
| `401` on any authenticated request | Session cleared, redirected to `/login` with notice |
| Backend unreachable at startup | "Can't reach the server" + Try again; token kept |

### 12.7 Key files

| File | Purpose |
|------|---------|
| `frontend/package.json`, `vite.config.js`, `index.html` | Vite 7 + React 19 setup; dev server `:5173` (`strictPort`), preview `:4173` |
| `frontend/.env.example` | `VITE_API_BASE_URL=http://localhost:8080` |
| `frontend/src/main.jsx`, `App.jsx` | Providers + routes (`/login`, `/register`, `/`, `/chats/:chatId`, `*` -> `/`) |
| `frontend/src/api/client.js`, `auth.js`, `chats.js` | Axios instance with JWT interceptor; one function per backend endpoint |
| `frontend/src/auth/AuthContext.jsx`, `storage.js` | Session state machine, localStorage persistence, unauthorized event |
| `frontend/src/pages/LoginPage.jsx`, `RegisterPage.jsx`, `ChatPage.jsx` | Screens + chat workspace |
| `frontend/src/components/*` | AuthLayout, ChatSidebar, MessageList, MessageInput, ProtectedRoute, ConnectionScreen, LoadingScreen, Icons |
| `frontend/src/utils/errors.js`, `format.js` | `toApiError`, time/date/token formatting |
| `frontend/src/styles/*` | Design tokens, auth layout, chat layout (responsive at 820px) |

### 12.8 Security notes

- The JWT is kept in `localStorage` for simplicity. That is readable by JavaScript, so a successful XSS could steal it; mitigations here are React's default output escaping (message text is rendered as text, never `dangerouslySetInnerHTML`), a short 15-minute token lifetime and the global `401` handler. A production hardening step is an HttpOnly `SameSite` cookie (or access token in memory + refresh cookie) - a common interview follow-up.
- No secret is shipped to the browser: `OPENAI_API_KEY` and `JWT_SECRET` live only on the backend; `VITE_*` variables end up in the bundle and are treated as public.
- CORS on the backend allows only `http://localhost:5173` and exposes `Retry-After` (Section 7).

### 12.9 Verification

- `npm run build` succeeds: Vite 7.3.8, 120 modules, JS 361 kB (117 kB gzip), CSS 21 kB (4.9 kB gzip).
- Browser end-to-end run against the real backend + a local Responses API stub (no real OpenAI key): logged-out redirect, register with validation errors, auto-login, new chat, send + reply with token count, simulated provider `500` -> failed bubble + error card -> **Retry** succeeds without duplicating the message, reload keeps the session and messages, second chat + sidebar switching, inline-confirm delete, mobile 390x844 off-canvas sidebar, logout, wrong-password banner, re-login with chats restored.
- The browser run caught one real bug: `global.css` was bundled **after** `chat.css`, so `.icon-button { display: inline-flex }` overrode `.menu-button` / `.sidebar-close { display: none }` and showed the hamburger and close buttons on desktop. Fixed by importing `global.css` first in `main.jsx`; computed styles were re-verified (`none` at 1280px, visible at 390px).
- **Interview notes:** [`docs/interview-notes/phase-8-react-frontend.md`](docs/interview-notes/phase-8-react-frontend.md) (SPA architecture, auth state machine, optimistic updates + idempotency, error handling, CSS pitfalls, Q&A).

## 13. Docker & Docker Compose (Phase 9)

The whole application runs locally with one command. Two images are built from this repo - a multi-stage Spring Boot image and an nginx image serving the built React bundle - and wired to MySQL and Redis by `docker-compose.yml`.

```mermaid
flowchart LR
    U[Browser :3000] --> F[frontend<br/>nginx :80<br/>SPA + /api proxy]
    F -->|/api/**| B[backend<br/>Spring Boot :8080<br/>non-root uid 10001]
    B --> M[(mysql :3306)]
    B --> R[(redis :6379)]
    B -->|HTTPS| O[OpenAI Responses API]
    P[Postman / curl :8080] --> B
```

### 13.1 Run the full stack

```powershell
Copy-Item .env.example .env      # once; fill in OPENAI_API_KEY (keep defaults for the rest)
docker compose up -d --build     # mysql, redis, backend, frontend
docker compose ps                # wait until every service shows "healthy"
```

| URL | What |
|-----|------|
| `http://localhost:3000` | React app served by nginx; `/api/...` is reverse-proxied to the backend (same origin, no CORS) |
| `http://localhost:8080` | Backend directly (Postman / curl) - `/api/health`, `/actuator/health` |
| `localhost:3306` / `localhost:6379` | MySQL / Redis (host ports from Section 5) |

```powershell
docker compose logs -f backend   # follow one service
docker compose down              # stop everything, keep the data volumes
docker compose down -v           # stop everything and delete the data volumes
```

Running only the infra in Docker and the apps from the IDE (Sections 5 and 12: `docker compose up -d mysql redis`, `mvn spring-boot:run`, `npm run dev`) still works exactly as before.

### 13.2 Images

| Image | Build stage | Runtime stage | Size |
|-------|-------------|---------------|------|
| `ai-chatbot-backend:local` (`backend/Dockerfile`) | `maven:3.9-eclipse-temurin-17` - `pom.xml` copied first, `mvn -B -q dependency:go-offline` (cached dependency layer), then `src/` + `mvn -B -q -Dmaven.test.skip=true package` | `eclipse-temurin:17-jre-alpine`, group/user `app` (uid 10001), `--chown` jar at `/app/app.jar`, `USER app`, `ENTRYPOINT java -XX:MaxRAMPercentage=75.0 -jar /app/app.jar` | 417 MB |
| `ai-chatbot-frontend:local` (`frontend/Dockerfile`) | `node:22-alpine` - `npm ci --no-audit --no-fund` (cached layer), `COPY . .`, `npm run build` with build arg `VITE_API_BASE_URL=/` | `nginx:1.27-alpine` - `nginx.conf` + `dist/` only | 74 MB |

Why the details matter:

- **Layer caching:** manifests (`pom.xml`, `package.json` + lockfile) are copied before the sources, so code changes rebuild in seconds without re-downloading dependencies.
- **Tests are not run inside the image build** (`-Dmaven.test.skip=true`): they need Testcontainers/Docker; CI runs them (Phase 11).
- **Non-root backend:** the container process runs as `uid=10001(app)` (`docker exec ai-chatbot-backend id`); the jar is the only file the user owns.
- **JVM memory:** `-XX:MaxRAMPercentage=75.0` sizes the heap from the container memory limit instead of a hard-coded `-Xmx` - relevant on ECS Fargate (Phase 10).
- **No secrets in images:** `OPENAI_API_KEY` and `JWT_SECRET` are injected at runtime by Compose; `docker inspect` of both images shows no application secrets, and `.dockerignore` keeps `.env*`, `target/`, `node_modules/`, `dist/` out of the build context.
- **Static serving:** the frontend image is the Vite `dist/` folder plus nginx - no Node.js at runtime.

### 13.3 nginx in the frontend container

`frontend/nginx.conf` (copied to `/etc/nginx/conf.d/default.conf`):

- **SPA fallback:** `try_files $uri $uri/ /index.html` - deep links such as `/chats/42` return `index.html` (200) and React Router takes over. `index.html` is sent with `Cache-Control: no-cache` so a new deploy is picked up immediately.
- **Hashed assets:** `/assets/*` (content-hashed by Vite) is cached for a year with `immutable`; gzip shrinks the 361 kB JS bundle to ~136 kB.
- **Reverse proxy:** `/api/` -> `http://backend:8080` with `proxy_read_timeout 90s` (a send can wait on the provider: 30s read timeout + retries).
- **Service discovery:** `resolver 127.0.0.11 valid=10s` (Docker's embedded DNS) plus a variable `proxy_pass` - nginx re-resolves `backend` per request instead of caching the IP at startup, so a recreated backend container needs no nginx restart. When the backend is down, `/api/` answers `502` while the SPA and `/healthz` keep working.
- **`Host` header:** `proxy_set_header Host $http_host` - the client's `Host: localhost:3000` is forwarded with its port. With `$host` (port stripped) Spring sees `http://localhost/...` while the browser sends `Origin: http://localhost:3000` and rejects the same-origin POST with `403 Invalid CORS request` (only `:5173` is in `CORS_ALLOWED_ORIGINS`).
- **Security headers:** `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` on static responses. `/api/` responses rely on Spring Security's own headers; a location with its own `add_header` (`Cache-Control: no-store`) does not inherit the server-level ones, so they are not duplicated.
- **Health endpoint:** `GET /healthz` -> `200 ok` (used by the Compose health check).

### 13.4 Compose services, health checks and startup order

```mermaid
flowchart LR
    M[mysql<br/>mysqladmin ping<br/>start_period 30s] -->|service_healthy| B[backend<br/>wget /api/health<br/>start_period 30s]
    R[redis<br/>redis-cli ping] -->|service_healthy| B
    B -->|service_healthy| F[frontend<br/>wget /healthz]
```

| Service | Image / build | Host port | Health check | Notes |
|---------|---------------|-----------|--------------|-------|
| `mysql` | `mysql:8.4` | `3306` | `mysqladmin ping` | Volume `mysql-data`; `db/schema.sql` mounted into `/docker-entrypoint-initdb.d/` (first start only) |
| `redis` | `redis:7-alpine` | `6379` | `redis-cli ping` | AOF persistence, volume `redis-data`; cache and rate limit degrade gracefully when it is down |
| `backend` | build `./backend` -> `ai-chatbot-backend:local` | `${BACKEND_PORT:-8080}` | `wget -q -O /dev/null http://127.0.0.1:8080/api/health` (liveness) | Starts only after MySQL and Redis are healthy. `/api/health` touches no dependency; `/actuator/health` remains the readiness endpoint for ALB/ECS (Phase 10) |
| `frontend` | build `./frontend` -> `ai-chatbot-frontend:local` | `${FRONTEND_PORT:-3000}` | `wget -q -O /dev/null http://127.0.0.1/healthz` | Starts only after the backend is healthy |

All services use `restart: unless-stopped` and reach each other over the default Compose network by service name (`mysql`, `redis`, `backend`).

### 13.5 Configuration in Compose

- `docker-compose.yml` passes every backend setting from the root `.env` with a default (`${OPENAI_MODEL:-gpt-4o-mini}`, ...), mirroring Section 18. `DB_URL` and `REDIS_HOST` are **fixed in the compose file** to `mysql` and `redis`: inside a container `localhost` is the container itself, not the host.
- `.env` is read by Compose for interpolation only; it is never copied into an image.
- Frontend build arg `FRONTEND_API_BASE_URL` (default `/`) controls the API base URL inlined into the bundle. `/` means same-origin; set it to e.g. `http://localhost:8080` only if the browser should call the backend directly (then add `http://localhost:3000` to `CORS_ALLOWED_ORIGINS`).
- Extra host ports: `BACKEND_PORT` and `FRONTEND_PORT` in `.env` (defaults `8080` and `3000`).

### 13.6 Verification (local)

- `docker compose config` valid; `docker compose build backend frontend` builds both images; `docker compose up -d` -> all four services `healthy`.
- Non-root: `docker inspect ai-chatbot-backend:local --format '{{.Config.User}}'` -> `app`; `docker exec ai-chatbot-backend id` -> `uid=10001(app)`; image env holds no application secrets.
- Static via nginx: `/` 200 (`no-cache`, `X-Frame-Options: DENY`, `nosniff`, `no-referrer`), `/chats/42` 200 (SPA fallback), hashed JS 200 (`immutable`, gzip 361 kB -> 136 kB), `/assets/nope.js` 404, `/healthz` 200.
- API through the proxy (`http://localhost:3000/api`): 401 without a token, register 201 -> login -> `/api/auth/me` -> create chat -> send -> reply from a local Responses API stub on the host (`host.docker.internal:18080`, shell env `OPENAI_API_KEY=test-key` overrides `.env`) -> replay with the same `Idempotency-Key` returns the same assistant message id -> chat detail 2 messages -> delete 204.
- Browser (Playwright) against `http://localhost:3000`: redirect to `/login`, register + auto-login, new chat, send, assistant reply, reload keeps the session and all 4 messages; every request same-origin (`/api/...`); no console errors.
- Failure isolation: with the backend stopped the SPA and `/healthz` still return 200, `/api/health` returns 502, the frontend container stays healthy; after starting the backend the proxy answers 200 again without reloading nginx.
- Two bugs were found by this verification and fixed: `Host: $host` dropped the port (Spring 403 `Invalid CORS request` on same-origin POSTs) -> `$http_host`; duplicated security headers on `/api/` responses -> `add_header Cache-Control "no-store"` in `location /api/`.
- Not re-tested: initialising a brand-new `mysql-data` volume (the local volume holds data from earlier phases); the init script was verified in Phase 2.

**Interview notes:** [`docs/interview-notes/phase-9-docker-compose.md`](docs/interview-notes/phase-9-docker-compose.md) (multi-stage builds, layer caching, non-root containers, reverse proxy vs CORS, nginx DNS re-resolution, health checks, Q&A).

## 14. AWS architecture (Phase 10)

The production target from Section 1 is defined as code in [`infra/terraform/`](infra/terraform/README.md) (Terraform >= 1.9, AWS provider `~> 6.0`, `random ~> 3.6`). The complete architecture, deploy runbook, cost breakdown, budget alerts and cleanup steps are in [`docs/aws/README.md`](docs/aws/README.md); this section summarises the design and the decisions behind it.

> **Status:** statically validated (`terraform fmt -check`, `terraform init -backend=false`, `terraform validate`) and reviewed - **not applied to a live AWS account** in this phase. The runbook in `docs/aws/README.md` section 10 is the intended (unverified) deploy path.

### 14.1 Infrastructure files

| File | Contents |
|------|----------|
| `versions.tf`, `providers.tf`, `variables.tf`, `locals.tf` | Provider pins, default tags (`Project`, `Environment`, `ManagedBy`), inputs (only `alert_email` is required), computed wiring (names, CORS origins, backend env, db-init script) |
| `network.tf`, `security.tf` | VPC `10.20.0.0/16`, 2 AZs, public / private-app / private-db subnets, IGW, 1 or 2 NAT gateways, route tables, 5 security groups with explicit rule resources |
| `database.tf`, `elasticache.tf`, `db_init.tf` | RDS MySQL 8.4 (private, gp3, encrypted, backups, RDS-managed master password), optional single-node ElastiCache Redis, one-off Fargate `db-init` task |
| `secrets.tf`, `sqs.tf`, `iam.tf` | OpenAI key + generated JWT secret + ALB origin-verify header secret, usage queue + DLQ, ECS execution role vs task role |
| `ecr.tf`, `ecs.tf`, `alb.tf` | Backend repository, ECS cluster/task/service + Auto Scaling, ALB + target group + listeners + header rule |
| `storage.tf`, `cloudfront.tf` | Private frontend bucket + OAC policy, ALB log bucket, CloudFront distribution + SPA rewrite function, optional ACM aliases + Route 53 records |
| `cicd.tf` | GitHub OIDC provider, trust policy and least-privilege deploy role for the CD workflow (Phase 11) |
| `monitoring.tf`, `dashboard.tf`, `budget.tf`, `outputs.tf` | Log groups, SNS + 14 alarms (12 without Redis), ERROR log metric filter, CloudWatch dashboard (Phase 13), monthly AWS Budget with email alerts, outputs incl. `db_bootstrap_command`, `github_actions_role_arn`, `cloudwatch_dashboard_url`, `metrics_namespace` |
| `validate.sh`, `.terraform.lock.hcl`, `terraform.tfvars.example`, `backend.tf.example` | Static check, provider checksums (aws 6.75.0 / random 3.9.1), sample variables, optional S3 remote state |

### 14.2 Network and security groups

```mermaid
flowchart TB
    subgraph VPC["VPC 10.20.0.0/16 (2 AZs)"]
        subgraph PUB["public 10.20.0-1.0/24 -> IGW"]
            ALB[ALB]
            NAT[NAT gateway]
        end
        subgraph APP["private-app 10.20.10-11.0/24 -> NAT"]
            ECS[ECS Fargate tasks]
            DI[db-init task]
        end
        subgraph DB["private-db 10.20.20-21.0/24, no default route"]
            RDS[(RDS MySQL)]
            REDIS[(Redis optional)]
        end
    end
    CF[CloudFront] --> ALB --> ECS --> RDS
    ECS -.-> REDIS
    DI --> RDS
    ECS --> NAT
    DI --> NAT
```

| SG | Ingress | Egress |
|----|---------|--------|
| `alb` | 80/443 only from the CloudFront prefix list `com.amazonaws.global.cloudfront.origin-facing` | 8080 to `backend` SG |
| `backend` | 8080 from `alb` SG | 3306 to `rds`; 6379 to `redis` (if enabled); 443 to world (NAT); 53 UDP/TCP to VPC |
| `rds` | 3306 from `backend` and `db_init` SGs | none |
| `redis` | 6379 from `backend` SG | none |
| `db_init` | none | 3306 to `rds`; 443 to world (NAT); 53 UDP/TCP to VPC |

- The DB tier has **no route to the internet** (isolated route table) in addition to SG rules.
- `single_nat_gateway = true` by default (~$33/month instead of ~$66); production uses two.
- Interface VPC endpoints for ECR/Logs/Secrets/SQS are documented as a cost optimisation, not created.

### 14.3 Request path and design decisions

- **One public origin.** The browser talks only to CloudFront. `/api/*` has behavior `Managed-CachingDisabled` + `Managed-AllViewerExceptHostHeader` -> ALB; the default behavior serves the private S3 bucket through **OAC** (`Managed-CachingOptimized`, SecurityHeadersPolicy). The SPA is built with `VITE_API_BASE_URL=/`.
- **SPA fallback with a CloudFront Function, not `custom_error_response`.** `custom_error_response` is distribution-wide and would rewrite legitimate API 403/404s; the `cloudfront-js-2.0` viewer-request function rewrites extensionless paths to `/index.html` on the default behavior only.
- **CORS through CloudFront -> ALB.** CloudFront rewrites `Host` to the origin domain, so Spring sees the public CloudFront origin as cross-origin; `locals.tf` puts `https://<cloudfront-domain>` (and `https://<app_domain>` if set) into `CORS_ALLOWED_ORIGINS` - the cloud repeat of the Phase 9 nginx `$host` lesson.
- **ALB origin lockdown.** Security group accepts only the CloudFront managed prefix list, and the listener's default action is a fixed `403`; only requests with the random `X-Origin-Verify` header (added by CloudFront's origin custom header) reach the target group.
- **Health checks.** Container liveness = `/api/health` (`wget`, 30 s, start period 45 s); ALB target group readiness = `/actuator/health` (db + redis indicators, 15 s, 2 healthy / 3 unhealthy). When `enable_elasticache = false` the task sets `MANAGEMENT_HEALTH_REDIS_ENABLED=false` so the optional cache can never pull tasks out of rotation.
- **Timeout budget.** SPA axios 60 s >= CloudFront `origin_read_timeout` 60 s > ALB `idle_timeout` 65 s > backend OpenAI 5 s connect / 30 s read x2 retries - the layer closest to the user times out first.

### 14.4 Data tier

- **RDS MySQL 8.4** in the isolated subnets, `publicly_accessible = false`, gp3 20 -> 100 GiB autoscaling, encrypted, 7-day automated backups (03:00-04:00 UTC), maintenance window, error + slowquery logs exported. `manage_master_user_password = true` lets RDS create/rotate the password in Secrets Manager - no DB password in code, variables or state. Demo defaults: `db.t4g.micro`, single-AZ, `skip_final_snapshot = true`; production flips `db_multi_az`, `db_deletion_protection`, `db_skip_final_snapshot`.
- **Schema bootstrap.** RDS has no init-script hook and Hibernate uses `ddl-auto=validate`, so `db_init.tf` defines a one-off Fargate task (`public.ecr.aws/docker/library/mysql:8.4`) that pipes `backend/src/main/resources/db/schema.sql` (read directly by Terraform via `file()`, same source of truth as local) through a quoted heredoc into `mysql`. It is idempotent (`CREATE TABLE IF NOT EXISTS`) and run via `terraform output -raw db_bootstrap_command`.
- **ElastiCache Redis** is optional (`enable_elasticache=false` saves ~$12/month): the app's cache and rate limiter fail open and the Redis health indicator is disabled.
- **SQS** usage queue + DLQ (redrive after 5 receives, 4-day retention, SSE-SQS) wired to the existing `SqsUsageEventPublisher`; the task role can `sqs:SendMessage` on that queue and, since Phase 13, `cloudwatch:PutMetricData` for the `AiChatbot/<prefix>` namespace only.

### 14.5 Compute and delivery

- **ECR** repository (scan on push, keep 10 images, `force_delete` for cleanup).
- **ECS Fargate** service in private app subnets (`assign_public_ip = false`): 0.5 vCPU / 1 GiB default (the image's `-XX:MaxRAMPercentage=75.0` scales with task size), config as plain environment, `DB_PASSWORD`/`OPENAI_API_KEY`/`JWT_SECRET` injected from Secrets Manager by the execution role, `awslogs` to CloudWatch.
- **Deployments:** rolling 100-200% with deregistration delay 30 s and `stopTimeout = 30`; deployment circuit breaker with rollback; `wait_for_steady_state = false` so the first apply works before the image/schema exist.
- **Auto Scaling:** Application Auto Scaling target tracking on service CPU 60% and memory 75%, min 1 / max 4 tasks; `desired_count` is ignored after creation because Auto Scaling owns it.
- **Frontend delivery:** `npm run build` with `VITE_API_BASE_URL=/`, hashed `dist/assets/*` uploaded `immutable`, `index.html` `no-cache`, CloudFront invalidation. Default `*.cloudfront.net` certificate; setting `app_domain`/`api_domain` + `acm_certificate_arn` (+ optional `route53_zone_id`) switches CloudFront to ACM with TLS 1.2+ and CloudFront -> ALB to HTTPS on `api_domain`.
- **IAM:** execution role = ECR pull + logs + `secretsmanager:GetSecretValue` on exactly 3 secrets; task role = `sqs:SendMessage` on the usage queue + `cloudwatch:PutMetricData` conditioned on `cloudwatch:namespace = AiChatbot/<prefix>` (Phase 13). No static AWS credentials anywhere. The GitHub Actions deploy role (`cicd.tf`) follows the same principle: OIDC federation instead of keys (Section 15).

### 14.6 Observability, cost and cleanup

- CloudWatch log groups (14-day retention), Container Insights, ALB access logs (90-day expiry bucket), RDS error/slowquery logs, `X-Request-Id` correlation on every log line (Phase 13).
- `chatbot.*` business/resilience metrics (Micrometer) exposed on `/actuator/metrics` + `/actuator/prometheus` (ADMIN only) and exported to the CloudWatch namespace `AiChatbot/<prefix>`; an ERROR log metric filter feeds `BackendErrors`; a dashboard (`<prefix>-overview`) and 14 alarms (12 with ElastiCache disabled) publish to an SNS email topic - details in Section 17.
- AWS Budgets: monthly cost budget (default 100 USD) with email alerts at 50/80/100% actual + 100% forecasted.
- Estimated cost of the demo defaults: **~$100-111/month** (NAT ~$33, ALB ~$17-20, Fargate ~$18, RDS ~$14, Redis ~$12 optional, CloudWatch ~$6-8 incl. the dashboard and custom metrics); **~$88-99** without ElastiCache; production profile (2 tasks, Multi-AZ, 2 NAT) ~$250-350. OpenAI usage is billed separately.
- Cleanup: `terraform -chdir=infra/terraform destroy -var-file=terraform.tfvars` removes everything with the default demo flags (ECR `force_delete`, S3 `force_destroy`, `skip_final_snapshot`, secret recovery window 0), followed by the tag-based leftovers check in `docs/aws/README.md` section 11.

### 14.7 Runbook and verification

Deploy steps (PowerShell, from the repo root) - full detail in [`docs/aws/README.md`](docs/aws/README.md) section 10:

1. `terraform init` / `plan` / `apply` in `infra/terraform` with `terraform.tfvars` (`alert_email` required).
2. Put the real OpenAI key: `aws secretsmanager put-secret-value --secret-id <openai_secret_arn> --secret-string "sk-..."` (Terraform creates the secret with `REPLACE_ME` and ignores later changes).
3. Run the `db-init` task with the printed `db_bootstrap_command`.
4. `docker build --platform linux/amd64 -t <ecr-url>:latest backend`, push, `aws ecs update-service --force-new-deployment`, `aws ecs wait services-stable`.
5. Build the frontend with `VITE_API_BASE_URL=/`, `aws s3 sync` assets + rest with the right `Cache-Control`, `aws cloudfront create-invalidation`.

Steps 4-5 are automated by the GitHub Actions CD workflow once the OIDC role is applied and the GitHub secret/variables are configured (Section 15).

| Check (no AWS account needed) | Result |
|------|--------|
| `infra/terraform/validate.sh` in the `hashicorp/terraform:1.9.8` image | `fmt -check` clean; `init -backend=false` installed aws **6.75.0** + random **3.9.1** from the lock file; `validate` -> `Success! The configuration is valid.` |
| Lock file | 4 `h1:` checksums (`linux_amd64` + `windows_amd64`) |
| `local.db_init_script` via `terraform console` | 4186 bytes, 4 `CREATE TABLE IF NOT EXISTS`, quoted heredoc intact, passes `sh -n` |
| CloudFront SPA function | passes `node --check` |
| Not verified | `terraform plan`/`apply`, live CloudFront/ALB/RDS, ACM/Route 53, SNS/Budgets emails, real OpenAI calls from Fargate |

**Interview notes:** [`docs/interview-notes/phase-10-aws-architecture.md`](docs/interview-notes/phase-10-aws-architecture.md) (network design, OAC vs public buckets, SPA fallback, CORS/Host, ALB lockdown, RDS-managed password, db-init, ECS roles/scaling, cost, Q&A).

## 15. CI/CD (Phase 11)

Two GitHub Actions workflows in [`.github/workflows/`](.github/workflows/) build, test, scan and release the monorepo. Setup steps, the secret/variables tables, the OIDC trust policy and the pipeline troubleshooting guide live in [`docs/cicd/README.md`](docs/cicd/README.md). **CI never touches AWS; only CD assumes a short-lived IAM role through GitHub OIDC - no AWS access keys are stored in GitHub.**

> **Status:** workflows validated statically with `actionlint` (exit 0) and `terraform validate` (incl. `cicd.tf`); **not executed on live GitHub/AWS** in this phase. `docs/cicd/README.md` section 2 is the one-time setup.

```mermaid
flowchart LR
    GH[push / pull_request] --> CI
    subgraph CI["ci.yml - permissions: contents: read"]
        B["backend<br/>mvn -B -ntp verify<br/>104 tests incl. Testcontainers"]
        F["frontend<br/>npm ci + npm run build"]
        D["docker<br/>build images, push: false"]
        S["sonarqube<br/>opt-in via vars.SONAR_ENABLED"]
        B --> D
        F --> D
    end
    CI -->|"workflow_run: success on main"| CD
    subgraph CD["deploy.yml - permissions: id-token: write"]
        O["OIDC -> IAM role"] --> ECR["ECR :sha + :latest"] --> ECS["ECS force-new-deployment<br/>wait services-stable"] --> WEB["npm run build<br/>S3 sync + CloudFront invalidation"] --> SMK["smoke test<br/>/api/health + /login"]
    end
```

### 15.1 Workflows

| Workflow | Trigger | Jobs / steps |
|----------|---------|--------------|
| [`ci.yml`](.github/workflows/ci.yml) (`name: CI`) | `push` / `pull_request` to `main`, `workflow_dispatch`; `concurrency: ci-<ref>` cancels superseded runs | `backend` - JDK 17 Temurin + Maven cache, `mvn -B -ntp verify` (all 104 tests + jar packaging), surefire reports uploaded on failure; `frontend` - Node 22 + npm cache, `npm ci --no-audit --no-fund`, `npm run build` with `VITE_API_BASE_URL=/`, `dist/` artifact; `docker` - `build-push-action@v6` for both images with `push: false` and `type=gha` cache; `sonarqube` - only when `vars.SONAR_ENABLED == 'true'`, compiles tests and runs `sonarqube-scan-action@v5` with `sonar.qualitygate.wait=true` |
| [`deploy.yml`](.github/workflows/deploy.yml) (`name: CD`) | `workflow_run` of `CI` (`completed`, `main`) + `workflow_dispatch` on `main`; `concurrency: cd-main` queues, never cancels | checkout of `workflow_run.head_sha` -> `configure-aws-credentials@v4` (`secrets.AWS_ROLE_ARN`) -> resolve ECR registry/repo from `vars.ECR_REPOSITORY_URL` -> `amazon-ecr-login@v2` -> build `linux/amd64` backend image, push `:<git-sha>` and `:latest` -> `aws ecs update-service --force-new-deployment` + `aws ecs wait services-stable` -> frontend build (`VITE_API_BASE_URL=/`) -> `aws s3 sync` (hashed `assets/*` `immutable` with `--delete`, rest `no-cache` excluding `assets/*`) -> `aws cloudfront create-invalidation --paths "/" "/index.html"` -> optional smoke test when `vars.APP_URL` is set |

Why split CI and CD:

- **No cloud credentials on pull requests.** CI runs untrusted PR code with `permissions: contents: read` only; `id-token: write` exists solely in `deploy.yml`.
- **"CI failed -> nothing deploys".** CD listens for a successful `CI` run on `main` and checks out the exact verified commit (`workflow_run.head_sha`).
- **Fork protection.** `workflow_run` runs in the base-repo context with secrets available, so the deploy job also requires `head_repository.full_name == github.repository` and `head_branch == 'main'`.
- **ECR push lives in CD** because it needs AWS credentials; CI proves both Dockerfiles build and shares the `type=gha` cache with CD.

### 15.2 GitHub OIDC instead of static AWS keys

`infra/terraform/cicd.tf` (toggled by `enable_github_oidc`, default `true`) creates GitHub's OIDC provider (`https://token.actions.githubusercontent.com`, audience `sts.amazonaws.com`), the role `ai-chatbot-<env>-github-deploy` (1-hour max session) and its inline policy. The trust policy allows `sts:AssumeRoleWithWebIdentity` only when `aud` is `sts.amazonaws.com` and `sub` matches `repo:<github_repository>:ref:refs/heads/<github_branch>` - defaults `pm2828/ai-assistant` @ `main`.

| Policy statement | Grants |
|------------------|--------|
| `EcrLogin` | `ecr:GetAuthorizationToken` on `*` (the one action that cannot be resource-scoped) |
| `EcrPushBackendImage` | push/pull layer + manifest actions on the backend repository ARN only |
| `EcsReadForDeploy` | `ecs:Describe*` / `ListTasks` read-only |
| `EcsUpdateBackendService` | `ecs:UpdateService` on the computed backend service ARN only |
| `FrontendBucketList` / `FrontendBucketObjects` | list, get, put, delete in the frontend bucket only |
| `CloudFrontInvalidation` | `CreateInvalidation` + `GetInvalidation` on this distribution only |

The role cannot read Secrets Manager, touch RDS/IAM, register task definitions or change infrastructure - it can only push the image, redeploy the existing service and publish the frontend. Output `github_actions_role_arn` is the only AWS identity stored in GitHub (as the `AWS_ROLE_ARN` secret). If the account already has GitHub's OIDC provider, `terraform import` it or set `enable_github_oidc = false`.

### 15.3 One-time setup

1. `terraform -chdir=infra/terraform apply -var-file=terraform.tfvars` -> `terraform -chdir=infra/terraform output -raw github_actions_role_arn`.
2. GitHub **Settings -> Secrets and variables -> Actions**: secret `AWS_ROLE_ARN` (+ optional `SONAR_TOKEN`); variables `ECR_REPOSITORY_URL`, `ECS_CLUSTER_NAME`, `ECS_SERVICE_NAME`, `FRONTEND_BUCKET_NAME`, `CLOUDFRONT_DISTRIBUTION_ID` (+ optional `AWS_REGION`, `APP_URL`, `SONAR_ENABLED`, `SONAR_HOST_URL`, `SONAR_PROJECT_KEY`).
3. Branch protection on `main` requiring the CI checks (`Backend - compile + tests`, `Frontend - build`, `Docker - build images`, optional `SonarQube - static analysis`).
4. AWS prerequisites from Section 14.7 steps 2-3 (OpenAI key stored in Secrets Manager, `db-init` task run) before the first CD rollout needs healthy tasks.

### 15.4 Deployment, rollback and troubleshooting

- **Rolling ECS deploy:** `aws ecs update-service --force-new-deployment` makes ECS pull the fresh `:latest`; `aws ecs wait services-stable` blocks until the new task passes `/actuator/health` and the old task is drained. The Phase 10 deployment circuit breaker rolls back a task that never becomes healthy.
- **Immutable alternative:** every image is also tagged `:<git-sha>`; `terraform apply -var-file=terraform.tfvars -var="backend_image_tag=<sha>"` pins that SHA in a new task definition revision for strictly immutable, auditable releases.
- **Frontend cache strategy:** hashed `assets/*` are immutable for a year and old hashes are pruned; `index.html` is `no-cache` and invalidated at CloudFront so a deploy is visible immediately. Trade-off: deleting old hashed files immediately leaves a small window where a cached old `index.html` could request a removed chunk - acceptable because `index.html` is `no-cache` + invalidated.
- **Smoke test:** when `APP_URL` is set, CD retries `GET /api/health` and requires `GET /login` to return `200` with `curl --retry 5 --retry-delay 10 --retry-all-errors`.
- **Failed pipeline troubleshooting:** [`docs/cicd/README.md` section 4](docs/cicd/README.md) maps every common symptom (Testcontainers/Docker on the runner, schema/entity drift, `@WebMvcTest` mocks, lockfile drift, OIDC `AssumeRoleWithWebIdentity` denials, existing OIDC provider, ECR/S3/CloudFront AccessDenied, `ecs wait` timeouts, stale site after invalidation, smoke-test failures) to cause and fix, plus how to read failures (failing step + annotation, `backend-surefire-reports` artifact, ECS service events, CloudWatch `/aws/ecs/<prefix>/backend`, ALB target health).

### 15.5 Verification

| Check (no GitHub / AWS account needed) | Result |
|------|--------|
| `rhysd/actionlint` (Docker) on `.github/workflows/` | exit 0 - YAML, expressions, contexts and embedded shell scripts are valid |
| `infra/terraform/validate.sh` (incl. `cicd.tf`, variables, output) | `fmt -check` clean; init installed aws 6.75.0 + random 3.9.1 from the lock file; `validate` -> `Success! The configuration is valid.` |
| Static review | no AWS access keys anywhere; `id-token: write` only in `deploy.yml`; trust `sub`/`aud` pinned; role policy scoped to one repo/service/bucket/distribution |
| Not verified | a live Actions run, OIDC token exchange with AWS STS, ECR push, ECS rollout/rollback, S3 sync, CloudFront invalidation, SonarQube scan against a real server, the public smoke test |

**Interview notes:** [`docs/interview-notes/phase-11-cicd.md`](docs/interview-notes/phase-11-cicd.md) (CI/CD split, OIDC deep dive, deployment strategies, rollback, security hardening, pitfalls, Q&A).

## 16. System design: HLD & LLD (Phase 12)

Phase 12 is a design phase - no runtime code changed. It documents the system **as built in Phases 1-11** and how it scales from **1k to 10k to 100k monthly active users**, grounded in the actual classes, schema, config and Terraform.

| Document | What it covers |
|----------|----------------|
| [`docs/design/HLD.md`](docs/design/HLD.md) | System context, logical + AWS topology, data architecture (MySQL / Redis / SQS / S3), capacity model with assumptions, bottlenecks B1-B14, tier plans (1k / 10k / 100k incl. async pipeline + outbox), reliability/DR, security, SLOs, cost drivers, as-built vs roadmap |
| [`docs/design/LLD.md`](docs/design/LLD.md) | Package map, ER diagram, class diagrams, sequence diagrams (register/login, send message, list chats), resilience chain detail, error contract, API summary, concurrency invariants, patterns catalogue (Strategy, Decorator, Adapter, Repository, Mapper, Chain of Responsibility, Cache-Aside, ...), frontend design, configuration surface, known gaps |
| [`docs/interview-notes/phase-12-system-design.md`](docs/interview-notes/phase-12-system-design.md) | Scaling playbook, bottleneck deep dives, deploy without downtime, 18 Q&As, pitfalls checklist, verification map |

> **Status:** analytical design - capacity numbers are estimates from stated assumptions and Little's law (DAU/MAU 20%, 10 messages per active user per day, 10x peak factor, 3 s average AI latency), **not** load-test results. Roadmap items (async send pipeline, transactional outbox, RDS Proxy, read replicas, partitions, `server.shutdown=graceful`, WAF) are explicitly marked as not built.

```mermaid
flowchart LR
    subgraph T1["1k MAU - as built"]
        A1["1 task 0.5 vCPU"] --> D1[(RDS db.t4g.micro<br/>single-AZ)]
        A1 --> R1[(Redis optional)]
        A1 --> O1[OpenAI Responses API]
        A1 --> Q1[[SQS usage + DLQ]]
    end
    subgraph T2["10k MAU - sizing only"]
        A2["2-4 tasks"] --> D2[(t4g.small/medium<br/>Multi-AZ)]
        A2 --> R2[(Redis + replica)]
        A2 --> O2["OpenAI - higher TPM tier"]
    end
    subgraph T3["100k MAU - target architecture"]
        API["Send API 202"] --> OB[(outbox + RDS r6g.large<br/>Multi-AZ + Proxy)]
        OB --> Q3[[SQS send jobs]]
        Q3 --> W["worker pool<br/>scale on queue depth"]
        W --> O3["OpenAI + quota strategy"]
    end
    T1 --> T2 --> T3
```

### 16.1 Capacity model

| Metric | 1k MAU | 10k MAU | 100k MAU |
|--------|--------|---------|----------|
| DAU (20%) | 200 | 2,000 | 20,000 |
| Messages / day | 2,000 | 20,000 | 200,000 |
| Avg -> peak msg/s (10x) | 0.023 -> 0.23 | 0.23 -> 2.31 | 2.31 -> **23.1** |
| Concurrent AI calls (3 s, Little's law) | 0.7 | 7 | **69** |
| ECS tasks at bulkhead 5 | 1 | 2 | **14 min, 18-20 for headroom** |
| Worst-case DB connections (10/task) | 10 | 20 | **140 > ~85 on db.t4g.micro** |
| Message rows / month (~1 KB each) | 120k | 1.2M | **12M (~12 GB/month)** |
| Peak prompt tokens / min (1k-3k per turn) | 14k-41k | 139k-416k | **1.4M-4.2M** |
| OpenAI cost / month (list-price estimate) | ~$20-40 | ~$200-400 | **~$2k-3.8k** |

### 16.2 Bottlenecks and scaling levers

| Bottleneck | Bites at | Lever |
|------------|----------|-------|
| OpenAI tokens-per-minute quota | 10k-100k (1.4M-4.2M prompt TPM peak) | Higher TPM tier, multiple keys/projects, history summarization, cheaper model, prompt caching |
| Resilience4j state per JVM | 10k+ | Size per task (limits multiply by task count); shared Redis token bucket for a strict global cap |
| Servlet thread held for the whole AI call | 100k | Async send: 202 + outbox -> SQS jobs -> workers -> polling/SSE (or streaming) |
| DB connections vs RDS `max_connections` | 100k | RDS Proxy, larger class, small pool (TXs are short), read replicas |
| Table growth + cleanup on every replica | 100k | Partitions/archiving, batched purge, ShedLock or ECS scheduled task |
| Full history loaded then trimmed in Java | long chats | SQL `LIMIT` query, cursor pagination on chat detail, rolling summary |
| Retry envelope vs 60 s edge timeouts | slow provider | Total deadline across attempts, stream/async |

### 16.3 LLD highlights (as built)

- **Send path:** TX1 (ownership, idempotency replay, history snapshot) -> Redis per-user rate limit -> `Retry(CircuitBreaker(RateLimiter(Bulkhead(OpenAIClient))))` -> TX2 atomic persist (user + assistant message, `chat.touch()`, idempotency row) -> cache evict -> async usage event.
- **Two transactions around the provider call** keep Hikari connections held for milliseconds; provider failure persists nothing.
- **Idempotency race:** unique `(user_id, idempotency_key)` is the arbiter; concurrent loser rolls back and replays the winner's stored response; request hash mismatch -> 409.
- **Fail-open Redis:** `chat:list:{userId}` TTL 60 s and `ratelimit:send:{userId}:{epochMinute}` (Lua INCR+EXPIRE, 70 s) degrade to MySQL / unlimited with a warning.
- **Patterns:** Strategy (`AiClient`, `UsageEventPublisher`), Decorator (`ResilientAiClient`), Adapter (`OpenAIClient`), Repository (ownership-scoped derived queries), Mapper, Chain of Responsibility (security filter chain), Cache-Aside, Idempotency Key, fail-open degradation.
- **Frontend:** optimistic pending bubble, `crypto.randomUUID()` `Idempotency-Key` reused on retry, failed bubble Retry/Dismiss, 401 -> logout via `UNAUTHORIZED_EVENT`.

### 16.4 Deploy without downtime

As built: rolling ECS deployment (100-200%), ALB health checks `/actuator/health` with 60 s grace period, 30 s deregistration delay, `stopTimeout` 30 s, deployment circuit breaker rollback, immutable hashed assets with no-cache `index.html` + CloudFront invalidation, and safe client retries via `Idempotency-Key`.

**Gap:** `application.yml` does not set `server.shutdown=graceful` (default `immediate`), so in-flight requests can be cut on SIGTERM. Fix (roadmap): `server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=25s`, ALB deregistration delay 40-60 s, plus Flyway expand-contract migrations for schema changes.

### 16.5 Verification

| Check | Result |
|-------|--------|
| Source grounding | HLD/LLD facts verified against `MessageService`, `ChatService`, `ChatListCache`, `SendRateLimiter`, `ResilientAiClient`, `OpenAIClient`, `ResilienceConfig`, `JwtAuthenticationFilter`, `SecurityConfig`, `GlobalExceptionHandler`, `IdempotencyCleanupJob`, `SqsUsageEventPublisher`, `AsyncConfig`, entities, `schema.sql`, `application.yml`, `infra/terraform/` |
| Links and anchors | Checked relative links and section cross-references in the three new docs and README |
| Not verified | Load tests, Redis/MySQL benchmarks, provider token quota measurements, live AWS behaviour at 10k/100k (numbers are analytical estimates with assumptions stated) |

**Interview notes:** [`docs/interview-notes/phase-12-system-design.md`](docs/interview-notes/phase-12-system-design.md) (capacity math, bottlenecks, scaling playbook, deploy without downtime, Q&A).

## 17. Monitoring, logging & incident response (Phase 13)

Phase 13 makes the running application observable: business and resilience counters are published with Micrometer (Actuator Prometheus scrape + CloudWatch custom namespace), every log line carries the request's `X-Request-Id`, and the infrastructure as code adds a dashboard, 14 alarms and an ERROR log metric filter on top of the Phase 10 baseline. No API contract changed.

| Document | What it covers |
|----------|----------------|
| [`docs/monitoring/README.md`](docs/monitoring/README.md) | Signal map, `ChatbotMetrics` meter catalog, `RequestLoggingFilter` behaviour, Actuator access matrix (401/403/200), Prometheus vs CloudWatch names, CloudWatch export config, 14 alarms + dashboard rows, local verification, gaps |
| [`docs/operations/incident-playbook.md`](docs/operations/incident-playbook.md) | Severity matrix, triage flow, 11 runbooks (RB1-RB11) with diagnose/mitigate/verify/prevent PowerShell commands, Logs Insights query library Q1-Q10, postmortem template, alert hygiene |
| [`docs/interview-notes/phase-13-monitoring-logging.md`](docs/interview-notes/phase-13-monitoring-logging.md) | Three pillars, golden signals/RED, Micrometer registries and naming, metric design choices, MDC/log injection, IaC alarm design, the test-side `@AutoConfigureObservability` gotcha, incident response, 18 Q&As, pitfalls |

> **Status:** validated locally (`mvn -B test` -> **122 tests, 0 failures**; `terraform validate` -> success). **Not verified live:** no AWS account was used - `PutMetricData` from Fargate, SNS alarm emails, the rendered dashboard and the log metric filter are untested in a real account. There is **no distributed tracing** and no Prometheus/Grafana server; `/actuator/prometheus` is ready for a scrape.

### 17.1 What is measured

| Signal | Where it comes from |
|--------|---------------------|
| Traffic / business | `chatbot.messages.sent`, `chatbot.tokens.prompt/completion`, `chatbot.messages.replayed`, `chatbot.idempotency.conflicts`, `chatbot.send.rate_limited` |
| AI provider | `chatbot.ai.calls` tagged `outcome` (`success`, `error`, `circuit_open`, `bulkhead_full`, `rate_limited` - all pre-registered), `chatbot.ai.latency` timer (successful calls) |
| Cache / degradation | `chatbot.cache.hits/misses/errors`, `chatbot.rate_limiter.fail_open` |
| Unexpected errors | `ERROR` log lines -> log metric filter -> `BackendErrors` in the custom namespace |
| Request correlation | `RequestLoggingFilter` (highest precedence): safe `X-Request-Id` or UUID, echoed header, MDC `requestId` in the log pattern `%5p [%X{requestId:-}]`, one `METHOD PATH -> status in N ms` line per request; no headers, bodies or query strings |

Flow: `ChatbotMetrics` -> `MeterRegistry` (composite) -> `SimpleMeterRegistry` (`/actuator/metrics`), `PrometheusMeterRegistry` (`/actuator/prometheus`), `CloudWatchMeterRegistry` (only when `app.monitoring.cloudwatch.enabled=true`, which Terraform sets). A `MeterFilter` exports only `chatbot.*` meters to CloudWatch; step is clamped to >= 1 minute. Metrics are incremented in `MessageService`, `ChatListCache`, `SendRateLimiter` and `ResilientAiClient` (success, `bulkhead_full`, `rate_limited`, `circuit_open`, `error`).

Actuator access: `/actuator/health` and `/actuator/info` public (ALB/ECS probes), `/actuator/metrics/**`, `/actuator/prometheus`, `/actuator/loggers/**` require `ROLE_ADMIN` (401 anonymous, 403 USER, 200 ADMIN); `health` details only for authorized callers; `env`, `configprops`, `heapdump`, `threaddump` are not exposed. CloudFront routes only `/api/*` to the ALB, so `/actuator/*` is not reachable through the public edge.

### 17.2 Alarms and dashboard

14 alarms (`monitoring.tf`, 12 when `enable_elasticache=false`), all to the SNS topic `ai-chatbot-<env>-alarms` with an email subscription for `alert_email` (`treat_missing_data = notBreaching`):

| Group | Alarms |
|-------|--------|
| Edge | `alb-elb-5xx`, `alb-target-5xx`, `unhealthy-hosts` |
| Compute | `ecs-cpu-high`, `ecs-memory-high` |
| Database | `rds-cpu-high`, `rds-connections-high` (`rds_connections_alarm_threshold`, default 60), `rds-free-storage-low` |
| AI | `ai-provider-errors` (`outcome=error`), `ai-circuit-open` (`outcome=circuit_open`) |
| Cache | `redis-cache-errors` (`chatbot.cache.errors.count`), `redis-cpu-high` (both ElastiCache only) |
| Queue / logs | `usage-dlq-not-empty`, `backend-errors` (ERROR log filter) |

Dashboard `ai-chatbot-<env>-overview` (`dashboard.tf`, `terraform output -raw cloudwatch_dashboard_url`): ALB traffic/errors/latency, ECS CPU/memory + task counts + `BackendErrors`, business counters and AI outcomes, AI latency / cache / tokens, RDS CPU/connections/storage, SQS (and Redis when enabled), recent ERROR log lines.

### 17.3 Verification

| Check | Result |
|-------|--------|
| `mvn -B test` | **122 tests, 0 failures, 0 errors** - `ChatbotMetricsTest` 6, `RequestLoggingFilterTest` 5, `MonitoringPropertiesTest` 4, `ObservabilityIntegrationTest` 3 (actuator access matrix + Prometheus scrape of chat metrics + `X-Request-Id` echoed/generated and present on 401) plus metric assertions added to `MessageServiceTest` 14, `ChatListCacheTest` 10, `SendRateLimiterTest` 7, `ResilientAiClientTest` 8 and the existing controller/repository/flow tests |
| `infra/terraform/validate.sh` in `hashicorp/terraform:1.9.8` | `fmt -check` clean; init from the lock file (aws 6.75.0, random 3.9.1); `validate` -> `Success! The configuration is valid.` |
| Not verified | Live AWS: `PutMetricData` from Fargate, SNS alarm emails, rendered dashboard widgets, log metric filter; no tracing or Prometheus server |

**Test gotcha:** Spring Boot's test support disables non-simple metric exports for `@SpringBootTest` by default (`management.defaults.metrics.export.enabled=false`), so `/actuator/prometheus` returned 404 until `ObservabilityIntegrationTest` was annotated `@AutoConfigureObservability`.

**Interview notes:** [`docs/interview-notes/phase-13-monitoring-logging.md`](docs/interview-notes/phase-13-monitoring-logging.md) (three pillars, Micrometer registries and naming, metric design, log correlation and injection, alarm design, Q&A).

## 18. Environment variables reference

| Variable | Default | Used from |
|----------|---------|-----------|
| `SERVER_PORT` | `8080` | Phase 1 |
| `DB_URL` | `jdbc:mysql://localhost:3306/ai_chatbot?...` | Phase 1 |
| `DB_USERNAME` / `DB_PASSWORD` | `chatbot` / `chatbot` | Phase 1 |
| `MYSQL_ROOT_PASSWORD` | `root` | Phase 1 (Docker only) |
| `JPA_DDL_AUTO` | `validate` | Phase 2 (schema owned by `db/schema.sql`) |
| `OPENAI_API_KEY` | *(empty)* | Phase 5 |
| `OPENAI_MODEL` | `gpt-4o-mini` | Phase 5 |
| `OPENAI_BASE_URL` | `https://api.openai.com/v1` | Phase 5 |
| `OPENAI_CONNECT_TIMEOUT` / `OPENAI_READ_TIMEOUT` | `5s` / `30s` | Phase 5 |
| `OPENAI_MAX_RETRIES` | `2` | Phase 5 |
| `OPENAI_SYSTEM_PROMPT` | `You are a helpful assistant.` | Phase 5 |
| `OPENAI_MAX_HISTORY_MESSAGES` | `20` | Phase 5 |
| `JWT_SECRET` | *(empty -> ephemeral dev key)* | Phase 3 |
| `JWT_EXPIRATION` | `15m` | Phase 3 |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173` | Phase 3 |
| `VITE_API_BASE_URL` | `http://localhost:8080` | Phase 8 (frontend `frontend/.env`; inlined into the bundle at build time; the Docker build passes `/`) |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Phase 6 |
| `REDIS_TIMEOUT` / `REDIS_CONNECT_TIMEOUT` | `2s` / `2s` | Phase 6 |
| `CHAT_LIST_CACHE_TTL` | `60s` | Phase 6 |
| `SEND_RATE_LIMIT_PER_MINUTE` | `30` (`0` disables) | Phase 6 |
| `DB_CONNECTION_TIMEOUT` / `DB_VALIDATION_TIMEOUT` | `3000` / `2000` (milliseconds) | Phase 6 (HikariCP) |
| `DB_POOL_MAX_SIZE` / `DB_POOL_MIN_IDLE` | `10` / `2` | Phase 6 (HikariCP) |
| `AI_CB_SLIDING_WINDOW_SIZE` / `AI_CB_MINIMUM_CALLS` | `40` / `20` | Phase 6 |
| `AI_CB_FAILURE_RATE_THRESHOLD` / `AI_CB_WAIT_DURATION` / `AI_CB_HALF_OPEN_CALLS` | `50` / `15s` / `3` | Phase 6 |
| `AI_RATE_LIMIT_PER_SECOND` / `AI_RATE_LIMIT_REFRESH_PERIOD` | `10` / `1s` | Phase 6 |
| `AI_BULKHEAD_MAX_CONCURRENT` / `AI_BULKHEAD_MAX_WAIT` | `5` / `0ms` | Phase 6 |
| `IDEMPOTENCY_RETENTION` / `IDEMPOTENCY_CLEANUP_CRON` | `24h` / `0 0 3 * * *` | Phase 6 |
| `USAGE_ANALYTICS_SQS_ENABLED` | `false` | Phase 6 |
| `USAGE_ANALYTICS_QUEUE_URL` / `AWS_REGION` | *(empty)* / `us-east-1` | Phase 6 |
| `CLOUDWATCH_METRICS_ENABLED` | `false` (the Terraform task definition sets `true` in AWS) | Phase 13 |
| `CLOUDWATCH_METRICS_NAMESPACE` | `AiChatbot/local` (Terraform: `AiChatbot/<prefix>`) | Phase 13 |
| `CLOUDWATCH_METRICS_STEP` | `1m` (clamped to >= 1 minute) | Phase 13 |
| `BACKEND_PORT` / `FRONTEND_PORT` | `8080` / `3000` | Phase 9 (host ports of the Compose app containers) |
| `FRONTEND_API_BASE_URL` | `/` | Phase 9 (build arg for `frontend/Dockerfile`; `/` = same-origin through nginx) |

**Secret rules:** never commit `.env`, never put `OPENAI_API_KEY` in React code, Docker images, `application.yml` or GitHub logs. On AWS the values come from Terraform variables (non-secret settings), AWS Secrets Manager (OpenAI key, JWT secret, RDS-managed DB password) and the ECS task definition; the real OpenAI key is set with the AWS CLI after apply and never stored in Terraform state. GitHub Actions holds no AWS credentials - only the role ARN (`AWS_ROLE_ARN`, a secret by hygiene) and non-secret repository variables; the CD job obtains temporary credentials with OIDC. To generate `JWT_SECRET` locally: `[Convert]::ToBase64String((1..48 | ForEach-Object { Get-Random -Max 256 }))`.

## 19. Phase plan

See [PROGRESS.md](PROGRESS.md) for the checklist. Phases:

1. Project setup, architecture, prerequisites, folder structure, local environment (this phase)
2. Database design & JPA entities
3. Spring Security, registration, login, JWT
4. Chat & Message REST APIs, validation, exception handling
5. OpenAI integration (Responses API, timeouts, token tracking)
6. Reliability: Resilience4j, Redis caching & rate limits, idempotency, async usage analytics, graceful degradation
7. Testing: JUnit 5, Mockito, integration tests, Postman
8. React frontend
9. Docker & Docker Compose
10. AWS cloud architecture (S3/CloudFront, ECR, ECS Fargate, ALB, RDS, Secrets Manager, CloudWatch)
11. GitHub Actions CI/CD
12. System design HLD & LLD at scale
13. Monitoring, logging & troubleshooting
14. Optional Kubernetes / EKS
15. Documentation & interview preparation
