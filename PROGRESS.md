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
- [ ] `OpenAIConfig` (`@ConfigurationProperties`), `OpenAIClient` (Responses API)
- [ ] Configurable `OPENAI_MODEL`, API key via env var only
- [ ] Connect/read timeouts, rate-limit & failure handling, retry policy
- [ ] Token usage tracking persisted on messages
- [ ] End-to-end chat flow explanation (React -> Spring -> OpenAI -> back)

## Phase 6 - Reliability & caching (Sections 12, 14)
- [ ] Resilience4j: retry with backoff, circuit breaker, rate limiter, bulkhead
- [ ] Redis caching where it helps (e.g. chat metadata / rate limits)
- [ ] Async usage analytics via SQS (optional deploy) + DLQ
- [ ] Idempotency for message send
- [ ] Graceful degradation when OpenAI/MySQL is down
- [ ] Interview notes: 503s, pool exhaustion, timeouts

## Phase 7 - Testing (Section 17)
- [ ] JUnit 5 + Mockito service unit tests
- [ ] Controller tests (MockMvc), repository tests, integration tests
- [ ] Postman collection
- [ ] Interview notes: unit vs integration testing

## Phase 8 - React frontend (Section 8)
- [ ] Vite + React scaffold in `frontend/`
- [ ] Register, login, dashboard, sidebar, new chat, messages, loading/error states
- [ ] Axios instance with JWT interceptor, `VITE_API_BASE_URL`
- [x] CORS configured for `http://localhost:5173` (done and verified in Phase 3)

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
