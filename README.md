# AI Chatbot - Java, Spring Boot, React, AWS

A production-style AI Chatbot built phase by phase to demonstrate Java backend development, Spring Boot REST APIs, OpenAI integration, MySQL/Hibernate, Spring Security + JWT, React, Docker, AWS deployment, CI/CD and system design.

> Build rules: one phase at a time, complete working code, exact commands, test after each phase, never commit secrets.

---

## 1. High-level architecture (target state)

```mermaid
flowchart LR
    U[Browser<br/>React + Vite] --> CF[CloudFront + S3<br/>static frontend]
    U --> ALB[Application Load Balancer]
    CF --> ALB
    ALB --> ECS[ECS Fargate<br/>Spring Boot]
    ECS --> RDS[(RDS MySQL)]
    ECS --> SM[Secrets Manager<br/>OpenAI key, JWT secret]
    ECS --> OAI[OpenAI Responses API]
    ECS --> CW[CloudWatch<br/>logs + metrics]
    ECS -. optional .-> REDIS[(ElastiCache Redis)]
    ECS -. async usage events .-> SQS[SQS + DLQ]
    GH[GitHub Actions] --> ECR[ECR] --> ECS
    GH --> S3
```

Local development (from Phase 9, and Phase 1 for MySQL):

```mermaid
flowchart LR
    DEV[Vite dev server :5173] -->|REST /api/**| BE[Spring Boot :8080]
    BE --> DB[(MySQL :3306<br/>Docker container)]
    BE -->|HTTPS| OAI[OpenAI Responses API]
```

## 2. Technology stack

| Area | Technology |
|------|------------|
| Backend | Java 17, Spring Boot 3.5.x, Spring Web, Spring Data JPA, Hibernate, Spring Security, Bean Validation, Actuator, Maven |
| Database | MySQL 8.4 (Docker locally, RDS on AWS), Redis (caching, later phase) |
| AI | OpenAI Responses API, configurable model via `OPENAI_MODEL`, token usage tracking |
| Frontend | React.js, JavaScript, Vite, Axios / Fetch |
| Reliability | Resilience4j (retry, circuit breaker, rate limiter, bulkhead), timeouts |
| Testing | JUnit 5, Mockito, MockMvc, Postman |
| DevOps | Git, GitHub Actions, Docker, Docker Compose, SonarQube |
| AWS | S3, CloudFront, ACM, Route 53, ECR, ECS Fargate, ALB, Auto Scaling, RDS MySQL, Secrets Manager, CloudWatch, VPC, IAM |
| Optional | Kubernetes / EKS |

## 3. Repository structure

```
ai-assitant/
├── .env.example                # template for local secrets/env vars (copy to .env)
├── .gitignore
├── docker-compose.yml          # local infra: MySQL (backend/frontend added in Phase 9)
├── README.md
├── PROGRESS.md                 # phase-by-phase checklist
├── docs/
│   ├── interview-notes/        # per-phase interview study notes
│   └── postman/                # Postman collection (one request per endpoint)
├── backend/                    # Spring Boot application
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/example/aichatbot/
│       │   ├── AiChatbotApplication.java
│       │   ├── controller/     # REST controllers (ChatController, AuthController, HealthController)
│       │   ├── service/        # business logic + @Transactional (ChatService, AuthService)
│       │   ├── repository/     # Spring Data JPA interfaces
│       │   ├── entity/         # JPA entities (User, Chat, Message)
│       │   ├── dto/            # request/response records
│       │   ├── config/         # OpenAIConfig, CORS, HTTP client beans
│       │   ├── security/       # SecurityConfig, JwtService, JwtAuthenticationFilter
│       │   ├── exception/      # custom exceptions + GlobalExceptionHandler
│       │   ├── client/         # OpenAIClient (external AI API)
│       │   └── mapper/         # entity <-> DTO mapping
│       └── resources/
│           ├── application.yml
│           └── db/schema.sql   # MySQL schema (source of truth, ddl-auto=validate)
└── frontend/                   # React + Vite app (scaffolded in Phase 8)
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
| Node.js | 20 LTS or 22 LTS | React frontend (needed from Phase 8) |
| Docker Desktop | latest | Local MySQL, later backend/frontend containers |
| Git | latest | Version control |
| IDE | IntelliJ IDEA / VS Code | Development |
| Postman | latest | API testing |

Verify after installation (PowerShell):

```powershell
java -version      # expect: openjdk version "17.x"
mvn -v             # expect: Apache Maven 3.9.x, Java version: 17.x
node -v            # expect: v20.x or v22.x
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

### Step 2 - Start MySQL with Docker Compose

```powershell
docker compose up -d mysql
docker compose ps            # STATUS should become "healthy" after ~20-30s
docker compose logs -f mysql # Ctrl+C to stop following logs
```

MySQL connection (local only):

| Setting | Value |
|---------|-------|
| Host / Port | `localhost:3306` |
| Database | `ai_chatbot` |
| App user / password | `chatbot` / `chatbot` |
| Root password | `root` |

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

Java mapping:

| Layer | Files |
|-------|-------|
| Entities | `entity/User.java`, `entity/Chat.java`, `entity/Message.java`, `entity/Role.java`, `entity/MessageRole.java` |
| Repositories | `repository/UserRepository.java`, `repository/ChatRepository.java`, `repository/MessageRepository.java` |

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
| `GET /api/chats?page=1&size=20` | Bearer | Current user's chats, most recently active first. `page` is 1-based, `size` 1-100 -> `200` `{ content, page, size, totalElements, totalPages, last }` |
| `GET /api/chats/{chatId}` | Bearer | Chat metadata + all messages chronologically -> `200` `ChatDetailResponse` `{ ..., messages: [MessageResponse] }`; unknown or foreign chat -> `404` |
| `POST /api/chats/{chatId}/messages` | Bearer | Body `{ "content": "..." }` (required, max 4000). Calls OpenAI with the chat history, persists `USER` + `ASSISTANT` (with token usage) atomically, bumps chat `updated_at` -> `201` `SendMessageResponse` `{ chatId, userMessage, assistantMessage }`. Provider failures persist nothing: `502` / `503` / `504` (see Section 9) |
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
| OpenAI Responses API call, timeouts, retries | `client/OpenAIClient.java` |
| Send-message use case, history, token usage | `service/MessageService.java`, `dto/SendMessageResponse.java` |
| Error mapping (`502` / `503` / `504`) | `exception/AiProviderException.java`, `exception/GlobalExceptionHandler.java` |

Behavior highlights:

- **Responses API:** request `{ model, instructions: systemPrompt, input: [{ role, content }], store: false }`; reply text is the concatenation of `output_text` parts of `message` items; `usage.input_tokens` / `output_tokens` / `total_tokens` map to `promptTokens` / `completionTokens` / `totalTokens` on the assistant `Message`. User rows keep `NULL` token columns.
- **Conversation context:** the chat's messages in chronological order plus the new user message are sent, capped at the most recent `OPENAI_MAX_HISTORY_MESSAGES` (default 20, including the pending message). MySQL keeps the full history; only the provider payload is trimmed.
- **No DB transaction held during the HTTP call:** `MessageService` wraps DB work in two short `TransactionTemplate` blocks around the OpenAI call, so a slow provider never pins a HikariCP connection. The user and assistant messages are inserted in one transaction only after the provider succeeds - a provider failure persists nothing and the client can safely retry.
- **Timeouts:** connection timeout on the JDK `HttpClient` and read timeout on `JdkClientHttpRequestFactory` (`OPENAI_CONNECT_TIMEOUT` / `OPENAI_READ_TIMEOUT`).
- **Retry policy:** up to `OPENAI_MAX_RETRIES` (default 2) extra attempts for HTTP 429, 5xx and connect/read I/O errors, with exponential backoff (300ms, 600ms, ... capped at 2s) and `Retry-After` support (delta-seconds capped at 5s). Non-retryable 4xx (e.g. bad key 401), malformed JSON and responses without assistant text fail immediately.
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

## 10. Environment variables reference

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

**Secret rules:** never commit `.env`, never put `OPENAI_API_KEY` in React code, Docker images, `application.yml` or GitHub logs. On AWS the values come from Secrets Manager.

## 11. Phase plan

See [PROGRESS.md](PROGRESS.md) for the checklist. Phases:

1. Project setup, architecture, prerequisites, folder structure, local environment (this phase)
2. Database design & JPA entities
3. Spring Security, registration, login, JWT
4. Chat & Message REST APIs, validation, exception handling
5. OpenAI integration (Responses API, timeouts, token tracking)
6. Reliability: caching (Redis), rate limiting, circuit breaker, idempotency
7. Testing: JUnit 5, Mockito, integration tests, Postman
8. React frontend
9. Docker & Docker Compose
10. AWS cloud architecture (S3/CloudFront, ECR, ECS Fargate, ALB, RDS, Secrets Manager, CloudWatch)
11. GitHub Actions CI/CD
12. System design HLD & LLD at scale
13. Monitoring, logging & troubleshooting
14. Optional Kubernetes / EKS
15. Documentation & interview preparation
