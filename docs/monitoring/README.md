# Monitoring, logging & observability (Phase 13)

How the application tells you what it is doing - and what to do when an alert
fires. Code lives in `backend/src/main/java/com/example/aichatbot/observability/`
and `config/CloudWatchMetricsConfig.java` / `MonitoringProperties.java`;
infrastructure lives in `infra/terraform/monitoring.tf` and `dashboard.tf`.
The step-by-step reaction process is in
[`docs/operations/incident-playbook.md`](../operations/incident-playbook.md).

## 1. Signal map

| Question | Signal | Where |
|----------|--------|-------|
| Is the process alive? | `GET /api/health` (liveness, no dependencies) | ECS container health check |
| Can it serve traffic? | `GET /actuator/health` (readiness: MySQL + Redis when enabled) | ALB target group health check -> `unhealthy-hosts` alarm |
| Are users getting 5xx? | ALB `HTTPCode_Target_5XX_Count`, log metric `BackendErrors` | `alb-target-5xx`, `backend-errors` alarms, dashboard row 0-1 |
| Is the AI provider failing? | `chatbot.ai.calls.count` by `outcome`, `chatbot.ai.latency` | `ai-provider-errors`, `ai-circuit-open` alarms, dashboard row 2-3 |
| Is Redis down or slow? | `chatbot.cache.errors.count`, `chatbot.cache.hits/misses`, `chatbot.rate_limiter.fail_open.count`, `AWS/ElastiCache CPUUtilization` | `redis-cache-errors`, `redis-cpu-high` alarms, dashboard row 3 + 5 |
| Is the database the bottleneck? | `AWS/RDS CPUUtilization`, `DatabaseConnections`, `FreeStorageSpace`, `FreeableMemory` | `rds-cpu-high`, `rds-connections-high`, `rds-free-storage-low` alarms, dashboard row 4 |
| Is the queue backing up? | `AWS/SQS ApproximateNumberOfMessagesVisible` (usage queue + DLQ) | `usage-dlq-not-empty` alarm, dashboard row 5 |
| What happened on one request? | `X-Request-Id` -> log lines carrying `[requestId]` | CloudWatch Logs `/aws/ecs/<prefix>/backend`, Logs Insights |
| How much did users use it? | `chatbot.messages.sent.count`, `chatbot.tokens.prompt/completion.count`, `chatbot.messages.replayed.count`, `chatbot.send.rate_limited.count`, `chatbot.idempotency.conflicts.count` | dashboard row 2-3, ad-hoc Logs Insights |

There is **no distributed tracing** (OpenTelemetry/ADOT) and **no Prometheus
server** in the deployment: the `/actuator/prometheus` endpoint is ready for a
self-hosted scrape, while AWS uses the CloudWatch export (both are listed under
"Gaps" in section 9).

## 2. Backend instrumentation

### 2.1 Business metrics (`observability/ChatbotMetrics`)

`ChatbotMetrics` is a `@Component` that takes the auto-configured
`MeterRegistry` and pre-registers every meter once at startup. Every name starts
with `chatbot.` so the CloudWatch registry can ship only these meters.

| Meter (Micrometer) | Type | Tags | Recorded when | Code |
|--------------------|------|------|---------------|------|
| `chatbot.messages.sent` | Counter | - | A chat turn committed (user + assistant message persisted) | `MessageService` after TX 2 |
| `chatbot.tokens.prompt` | Counter | - | Same, amount = `prompt_tokens` reported by the provider (skipped when null/0) | `MessageService` |
| `chatbot.tokens.completion` | Counter | - | Same, amount = `completion_tokens` (skipped when null/0) | `MessageService` |
| `chatbot.messages.replayed` | Counter | - | Send answered from a stored `Idempotency-Key` response (no provider call) | `MessageService.replay` |
| `chatbot.idempotency.conflicts` | Counter | - | Send rejected `409` because the key matched a different payload | `MessageService` |
| `chatbot.send.rate_limited` | Counter | - | Send rejected `429` by the per-user Redis limit | `MessageService` |
| `chatbot.cache.hits` | Counter | - | `GET /api/chats` served from Redis | `ChatListCache.get` |
| `chatbot.cache.misses` | Counter | - | Cache miss -> MySQL (page 1 size 20 only) | `ChatListCache.get` |
| `chatbot.cache.errors` | Counter | - | Redis get/put/evict failed and the call fell back to MySQL | `ChatListCache` |
| `chatbot.rate_limiter.fail_open` | Counter | - | Redis unreachable during the send rate-limit check -> request allowed | `SendRateLimiter` |
| `chatbot.ai.calls` | Counter | `outcome` = `success`, `error`, `circuit_open`, `bulkhead_full`, `rate_limited` | One call through `ResilientAiClient` (all five series pre-registered) | `ResilientAiClient` |
| `chatbot.ai.latency` | Timer | - | One **successful** guarded call, measured from entering the guard chain (includes retries) | `ResilientAiClient` |

Design notes:

- **Pre-registered outcome series.** `ai.calls` registers all five `outcome`
  values at startup, so the first 503 (`circuit_open`) shows up on the dashboard
  and alarms immediately instead of appearing as a single point and vanishing.
- **Success-only latency.** Failed calls increment `outcome=error/...`; their
  latency is not recorded. This keeps the timer meaningful ("how slow is a good
  call") at the cost of not seeing timeout durations - they are visible in logs
  and ALB `TargetResponseTime`.
- **Token counters, not histograms.** Token usage is only needed as a sum per
  period for cost tracking; a counter avoids extra metric cardinality.
- All methods are cheap in-memory increments and never throw; they are called on
  the request/analytics path without extra try/catch.

### 2.2 Request logging and correlation (`observability/RequestLoggingFilter`)

A `OncePerRequestFilter` at `Ordered.HIGHEST_PRECEDENCE` (outside Spring
Security, so 401/403 and even filter-thrown exceptions still get an id):

1. Reads `X-Request-Id`. A caller value is reused only if it matches
   `[A-Za-z0-9._-]{8,64}`; anything else (too short, spaces, newlines, `%0d`)
   is replaced by a fresh UUID, so a client cannot inject log content or header
   breaks.
2. Puts the id into SLF4J MDC under `requestId`, echoes it as the response
   header `X-Request-Id`, and times the request with `System.nanoTime()`.
3. After the response is written logs one line:
   `METHOD PATH -> status in N ms`. `/api/health` and `/actuator/health` are
   logged at DEBUG so probes do not flood INFO. Paths are truncated at 200
   chars; **headers, query strings and bodies are never logged** (no JWTs,
   prompts or message content in CloudWatch).
4. Clears the MDC key in `finally` so thread reuse cannot leak an id to the
   next request.

`application.yml` puts the id on every application log line via
`logging.pattern.level: "%5p [%X{requestId:-}]"`:

```text
2026-12-28T19:02:15.412+05:30  INFO [3f6c2a3e-91b4-4d3f-9a41-2b7d7a0f6c11] 39000 --- [ai-chatbot] [nio-8080-exec-3] c.example.aichatbot.service.MessageService : ...
2026-12-28T19:02:15.430+05:30  INFO [3f6c2a3e-91b4-4d3f-9a41-2b7d7a0f6c11] 39000 --- [ai-chatbot] [nio-8080-exec-3] c.e.a.observability.RequestLoggingFilter : POST /api/chats/42/messages -> 201 in 1420 ms
```

The id also crosses CORS boundaries: `X-Request-Id` is in the allowed and
exposed headers in `SecurityConfig`, so a browser client (or the support
workflow) can send an id and read it back on errors.

What is logged at which level (unchanged outside the filter):

| Level | Examples |
|-------|----------|
| `WARN` | AI provider 429/timeout alarms, circuit breaker open, rate limiter rejected, Redis unreachable (fail-open), usage event publish failure |
| `ERROR` | Unexpected exceptions in `GlobalExceptionHandler.handleUnexpected` (these are what the `BackendErrors` metric filter counts) |
| `INFO` | Request completion line, application startup |
| `DEBUG` | Health probes, `com.example.aichatbot` internals (`LOG_LEVEL_APP`, default `DEBUG`) |

## 3. Actuator endpoints and access control

`management.endpoints.web.exposure.include` exposes only
`health,info,metrics,prometheus,loggers` (never `env`, `configprops`, `heapdump`
or `threaddump`). `SecurityConfig` makes the operational endpoints ADMIN-only:

| Endpoint | Access | Purpose |
|----------|--------|---------|
| `GET /actuator/health` | public (`show-details: when_authorized`) | ALB/ECS readiness. 503 `DOWN` when MySQL is down (or Redis when `MANAGEMENT_HEALTH_REDIS_ENABLED=true`) |
| `GET /actuator/info` | public | `app.name`, `app.description`, `app.version` (Maven-filtered `@project.version@`) |
| `GET /actuator/metrics`, `/actuator/metrics/{name}` | `ROLE_ADMIN` | JSON view of every Micrometer meter (JVM, Tomcat, Hikari, `chatbot.*`) |
| `GET /actuator/prometheus` | `ROLE_ADMIN` | Prometheus text format scrape for a self-hosted Prometheus/Grafana |
| `GET/POST /actuator/loggers/**` | `ROLE_ADMIN` | Inspect and change log levels at runtime (e.g. raise a package to DEBUG during an incident without redeploying) |

Anonymous -> 401 JSON, `ROLE_USER` -> 403 JSON, `ROLE_ADMIN` -> 200. The
integration test asserts all three cases for every endpoint.

Local check (registered users are `ROLE_USER`, so promote one first):

```powershell
# docker exec ai-chatbot-mysql mysql -uroot -proot ai_chatbot -e "UPDATE users SET role='ADMIN' WHERE username='alice';"
$token = (Invoke-RestMethod -Method Post http://localhost:8080/api/auth/login `
  -ContentType application/json `
  -Body '{"usernameOrEmail":"alice","password":"password123"}').accessToken
$h = @{ Authorization = "Bearer $token" }

# JSON metrics
Invoke-RestMethod http://localhost:8080/actuator/metrics/chatbot.messages.sent -Headers $h | ConvertTo-Json -Depth 5
# Prometheus scrape
(Invoke-WebRequest http://localhost:8080/actuator/prometheus -Headers $h).Content -split "`n" |
  Select-String '^chatbot_'
# Runtime log level for one package
Invoke-RestMethod http://localhost:8080/actuator/loggers/com.example.aichatbot `
  -Headers $h -ContentType application/json -Method Post -Body '{"configuredLevel":"DEBUG"}'
```

## 4. Metric names in the two backends

Micrometer creates the meters; the registry decides the wire name.

| Meter | Prometheus (`/actuator/prometheus`) | CloudWatch (custom namespace) |
|-------|--------------------------------------|-------------------------------|
| counter `chatbot.messages.sent` | `chatbot_messages_sent_total` | `chatbot.messages.sent.count` |
| counter `chatbot.ai.calls{outcome=success}` | `chatbot_ai_calls_total{outcome="success"}` | `chatbot.ai.calls.count` dimension `outcome=success` |
| timer `chatbot.ai.latency` | `chatbot_ai_latency_seconds_count`, `_sum`, `_max`, buckets | `chatbot.ai.latency.count`, `.sum`, `.avg`, `.max` (milliseconds) |
| counter `chatbot.cache.hits` | `chatbot_cache_hits_total` | `chatbot.cache.hits.count` |

Prometheus converts `.` to `_` and appends `_total` to counters; the CloudWatch
registry (`CloudWatchNamingConvention`) keeps dots, turns tags into dimensions
and appends the statistic suffix (`count`, `sum`, `avg`, `max`).
Alarms and dashboard widgets use the CloudWatch names; tests assert the
Prometheus names.

## 5. CloudWatch export

`CloudWatchMetricsConfig` is created only when
`app.monitoring.cloudwatch.enabled=true` (default `false`, so local runs and
tests never call AWS). It wires `CloudWatchMeterRegistry` with the AWS SDK v2
`CloudWatchAsyncClient` and a `MeterFilter.denyUnless(name.startsWith("chatbot."))`:

- JVM, Tomcat, Hikari and HTTP-server meters stay on `/actuator/prometheus`
  only; AWS native ALB/ECS/RDS/ElastiCache/SQS metrics cover the
  infrastructure layer. This keeps the custom-metric bill to roughly 19
  time series (10 simple counters, 5 `outcome` series, 4 timer statistics).
- Credentials come from the ECS **task role** through the default AWS SDK
  provider chain - no keys in code or env. `iam.tf` grants
  `cloudwatch:PutMetricData` on `*` **conditioned** on
  `cloudwatch:namespace = local.metrics_namespace` (`AiChatbot/<name_prefix>`),
  so the task cannot write into arbitrary namespaces.
- `MonitoringProperties` (`app.monitoring.cloudwatch.*`) clamps `step` to at
  least `1m` (the registry otherwise supports 1-second resolution, which costs
  more and produces high-resolution metrics) and trims/blank-defaults namespace
  and region.
- `locals.tf` sets `CLOUDWATCH_METRICS_ENABLED=true` and
  `CLOUDWATCH_METRICS_NAMESPACE=local.metrics_namespace` on the backend task
  definition; `AWS_REGION` is already there.

Namespace and step are configurable per environment:

| Env var | Default | Notes |
|---------|---------|-------|
| `CLOUDWATCH_METRICS_ENABLED` | `false` | `true` in ECS (set by Terraform) |
| `CLOUDWATCH_METRICS_NAMESPACE` | `AiChatbot/local` | ECS: `AiChatbot/ai-chatbot-dev` (must match the IAM condition and the alarms) |
| `CLOUDWATCH_METRICS_STEP` | `1m` | Clamped to >= 1 minute |
| `AWS_REGION` | `us-east-1` | CloudWatch + SQS region |

## 6. Terraform: alarms, filter, dashboard

### 6.1 Alarms (`infra/terraform/monitoring.tf`)

Every alarm publishes to the SNS topic `ai-chatbot-<env>-alarms` (email to
`alert_email`; **confirm the subscription** after apply) and uses
`treat_missing_data = "notBreaching"` so a new environment does not alarm
before metrics exist.

| Alarm (`ai-chatbot-<env>-...`) | Namespace / metric | Trigger |
|--------------------------------|--------------------|---------|
| `alb-elb-5xx` | `AWS/ApplicationELB HTTPCode_ELB_5XX_Count` | Sum > 5 per 60 s, 5 periods |
| `alb-target-5xx` | `AWS/ApplicationELB HTTPCode_Target_5XX_Count` | Sum > 10 per 60 s, 5 periods |
| `unhealthy-hosts` | `AWS/ApplicationELB UnHealthyHostCount` | Max >= 1 per 60 s, 2 periods |
| `rds-cpu-high` | `AWS/RDS CPUUtilization` | Avg > 80% per 300 s, 2 periods |
| `rds-free-storage-low` | `AWS/RDS FreeStorageSpace` | Avg < 2 GiB, 1 period |
| `backend-errors` | `AiChatbot/<prefix> BackendErrors` (log metric filter) | Sum >= 1 per 300 s, 1 period |
| `ecs-cpu-high` | `AWS/ECS CPUUtilization` (cluster + service) | Avg > 85% per 300 s, 2 periods |
| `ecs-memory-high` | `AWS/ECS MemoryUtilization` (cluster + service) | Avg > 85% per 300 s, 2 periods |
| `rds-connections-high` | `AWS/RDS DatabaseConnections` | Avg > `rds_connections_alarm_threshold` (default 60) per 300 s, 2 periods |
| `ai-provider-errors` | `chatbot.ai.calls.count` dim `outcome=error` | Sum > 5 per 300 s, 2 periods |
| `ai-circuit-open` | `chatbot.ai.calls.count` dim `outcome=circuit_open` | Sum >= 1 per 60 s, 3 periods |
| `redis-cache-errors` (only when `enable_elasticache`) | `chatbot.cache.errors.count` | Sum > 5 per 300 s, 1 period |
| `usage-dlq-not-empty` | `AWS/SQS ApproximateNumberOfMessagesVisible` (DLQ) | Max >= 1 per 300 s, 1 period |
| `redis-cpu-high` (only when `enable_elasticache`) | `AWS/ElastiCache CPUUtilization` | Avg > 80% per 300 s, 2 periods |

Why these choices:

- **Symptom-based edge alarm first** (`alb-elb-5xx`, `alb-target-5xx`,
  `unhealthy-hosts`), **cause-based alarms second** (`ai-*`, `cache-*`,
  `rds-*`, `ecs-*`). The first tells you users are affected; the second tells
  you where to look.
- `BackendErrors` is a CloudWatch Logs metric filter (`pattern = "ERROR"`)
  writing into the same custom namespace, so one ERROR-level exception produces
  a countable metric, the dashboard shows the metric, and Logs Insights shows
  the line.
- The Redis alarms are conditional on `enable_elasticache`: with Redis disabled
  `REDIS_HOST` points at `127.0.0.1`, cache errors and fail-open are expected.
- The **usage queue** is not alarmed (no consumer exists yet; events expire
  after 4 days). Only the **DLQ** is alarmed - messages reach it only when a
  consumer fails 5 receives.
- `rds_connections_high` uses the variable `rds_connections_alarm_threshold`
  (default 60). The ceiling with `DB_POOL_MAX_SIZE=10` and `max_capacity=4` is
  ~40 connections, so 60 leaves headroom for `db-init` and rolling deploys.

### 6.2 Dashboard (`infra/terraform/dashboard.tf`)

`aws_cloudwatch_dashboard.main` (`<prefix>-overview`, one `jsonencode` body)
lays out:

| Row | Widgets |
|-----|---------|
| 0 | ALB requests / 5xx / 4xx; ALB target response time avg + p95 |
| 1 | ECS service CPU + memory with scale-out target annotations (60% / 75%); Container Insights running/desired/pending tasks; ERROR log lines (`BackendErrors`) |
| 2 | Chatbot activity (`messages.sent`, `messages.replayed`, `send.rate_limited`, `idempotency.conflicts`); AI calls by outcome (all five series) |
| 3 | AI provider latency avg/max (ms); Redis cache hits/misses/errors + rate-limit fail-open; token usage (prompt/completion) |
| 4 | RDS CPU + connections (right axis); RDS free storage + freeable memory |
| 5 | SQS usage queue visible/in-flight + DLQ visible; ElastiCache Redis CPU + connections (conditional on `enable_elasticache`) |
| 6 | Logs Insights table: last 20 `ERROR` lines from the backend log group |

New outputs in `outputs.tf`: `cloudwatch_dashboard_name`,
`cloudwatch_dashboard_url`, `alarms_sns_topic_arn`, `metrics_namespace`,
`backend_log_group_name`.

## 7. Local verification

| Check | Result |
|-------|--------|
| `mvn -B test` (JBR 25 as `JAVA_HOME`, Maven 3.9.16) | 122 tests, 0 failures, 0 errors, BUILD SUCCESS |
| New unit tests | `ChatbotMetricsTest` 6 (all meters registered, exchange/tokens/null tokens, every outcome, latency timer, replay/conflict/rate-limit/cache counters), `RequestLoggingFilterTest` 5 (id echo + MDC cleanup, missing/unsafe/short/long/newline id replaced, exception still cleans MDC, 8/64 char boundaries), `MonitoringPropertiesTest` 4 (defaults, blank values, step clamp to 1 minute, trimming) |
| Updated unit tests | `MessageServiceTest` 14, `ChatListCacheTest` 10, `SendRateLimiterTest` 7, `ResilientAiClientTest` 8 now inject a `SimpleMeterRegistry` and assert the business metric on each path |
| Integration test | `ObservabilityIntegrationTest` 3 against MySQL 8.4 + Redis 7 (Testcontainers) and a local Responses API stub: actuator exposure/security matrix (401/403/200), Prometheus scrape contains the expected counters and pre-registered outcome series after chat/list/replay/conflict, `X-Request-Id` echoed/generated/sanitised and present on 401 |
| Terraform | `infra/terraform/validate.sh` in `hashicorp/terraform:1.9.8`: `fmt -check` clean, `init -backend=false` from the lock file, `terraform validate` -> `Success! The configuration is valid.` |
| Not verified | No real AWS account was used: CloudWatch publishing from Fargate, dashboard rendering, SNS alarm emails and the Logs Insights widget were not executed live (validated statically and through Terraform validation) |

**Test gotcha (`@AutoConfigureObservability`).** Spring Boot 3 tests disable
non-simple metrics export by default: `ObservabilityContextCustomizerFactory`
adds inlined properties `management.defaults.metrics.export.enabled=false`
and `management.simple.metrics.export.enabled=true`. Without
`@AutoConfigureObservability` on the test class, `PrometheusMeterRegistry` and
the `PrometheusScrapeEndpoint` are never created and `/actuator/prometheus`
answers 404. The condition report (`debug=true`) shows it as:
`PrometheusMetricsExportAutoConfiguration: Did not match - @ConditionalOnEnabledMetricsExport management.defaults.metrics.export.enabled is considered false`.

## 8. Configuration reference

| Setting | Default | Where |
|---------|---------|-------|
| `management.endpoints.web.exposure.include` | `health,info,metrics,prometheus,loggers` | `application.yml` |
| `management.endpoint.health.show-details` | `when_authorized` | `application.yml` |
| `management.info.env.enabled` | `true` | `application.yml` (enables `info.*` on `/actuator/info`) |
| `logging.pattern.level` | `%5p [%X{requestId:-}]` | `application.yml` |
| `LOG_LEVEL_APP` | `DEBUG` | `application.yml` (`com.example.aichatbot`); `INFO` on AWS via `var.log_level` |
| `CLOUDWATCH_METRICS_ENABLED` / `_NAMESPACE` / `_STEP` | `false` / `AiChatbot/local` / `1m` | `application.yml` (`app.monitoring.cloudwatch.*`), ECS env in `locals.tf` |
| `rds_connections_alarm_threshold` | `60` | `infra/terraform/variables.tf` |

## 9. Gaps and next steps

- **No tracing.** Correlation is per-request (`X-Request-Id` in logs), not
  distributed (no spans from browser -> API -> OpenAI). OpenTelemetry + AWS
  X-Ray/ADOT is the natural next step; the CloudWatch export would then also
  carry EMF/OTLP traces.
- **Logs are plain text, not JSON.** Logs Insights queries use `filter
  @message like /.../` instead of parsing fields. Structured JSON logging
  (logstash-logback-encoder or ECS JSON) would allow indexed queries by
  `requestId`, `status` and `path` without regex.
- **Static thresholds, not SLOs.** There is no error-budget or burn-rate
  alerting and no synthetic canary; alarms are per-resource thresholds tuned for
  the demo profile.
- **No alert on 4xx spikes, task stops, or ALB 5xx<5.** A single failed request
  is visible on the dashboard/Logs Insights but does not page anyone.
- **Success-only AI latency timer** hides slow failures; add a separate failure
  timer or histogram if tail latency of errors matters.
- **Cleanup job and rate limiting are per task** (from Phase 6/12): metrics
  show the symptom (connections, fail-open) but not per-task breakdown.
- **Dashboard is manual refresh** (default); no CloudWatch Synthetics, no
  Grafana. `/actuator/prometheus` is ready for a real Prometheus server when
  self-hosting.

## 10. Related documents

- [`docs/operations/incident-playbook.md`](../operations/incident-playbook.md) -
  severity matrix, runbooks per alarm, Logs Insights library, postmortem
  template.
- [`docs/interview-notes/phase-13-monitoring-logging.md`](../interview-notes/phase-13-monitoring-logging.md) -
  metrics vs logs vs traces, golden signals, alarm design, test gotcha, Q&A.
- [`docs/aws/README.md`](../aws/README.md) - architecture, resource inventory,
  cost and deploy runbook.
- [`infra/terraform/README.md`](../../infra/terraform/README.md) - file map and
  `validate.sh`.
