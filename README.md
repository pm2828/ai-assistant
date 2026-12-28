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
│   └── interview-notes/        # per-phase interview study notes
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

Edit `.env` and fill in `OPENAI_API_KEY` when you reach Phase 5. Keep defaults for now.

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

cd backend
mvn spring-boot:run
```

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

Expected: **`HTTP/1.1 200`** with body `{"status":"UP"}` (verified on Spring Boot 3.5.16: the security default permits the health endpoint; other endpoints stay protected until `SecurityConfig` in Phase 3).

Also check the startup logs for:

```
Started AiChatbotApplication in ... seconds
Tomcat started on port 8080 (http)
```

To call the endpoint with the auto-generated password from the logs (`Using generated security password: ...`):

```powershell
curl.exe -u user:<generated-password> http://localhost:8080/actuator/health
# {"status":"UP"}
```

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

## 7. Environment variables reference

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
| `JWT_SECRET` | *(empty)* | Phase 7 |
| `JWT_EXPIRATION` | `15m` | Phase 7 |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173` | Phase 8 |

**Secret rules:** never commit `.env`, never put `OPENAI_API_KEY` in React code, Docker images, `application.yml` or GitHub logs. On AWS the values come from Secrets Manager.

## 8. Phase plan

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
