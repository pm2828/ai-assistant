# Phase 13 - Monitoring, logging & incident response (interview notes)

Phase 13 makes the running system observable and gives operators a process for
incidents. No feature behaviour changed: the chat API, its error contract and
its tests behave as in Phase 12. What changed is that the application now
publishes business + resilience metrics, correlates every log line to a
request, and ships alarms, a dashboard and a playbook around them.

Key docs and code:

- [`docs/monitoring/README.md`](../monitoring/README.md) - metrics catalog,
  Actuator access matrix, CloudWatch export, alarm + dashboard reference,
  verification table
- [`docs/operations/incident-playbook.md`](../operations/incident-playbook.md) -
  severity matrix, 11 runbooks, Logs Insights query library, postmortem
  template, alert hygiene
- Backend: `observability/ChatbotMetrics.java`,
  `observability/RequestLoggingFilter.java`,
  `config/MonitoringProperties.java`, `config/CloudWatchMetricsConfig.java`,
  instrumentation in `MessageService`, `ChatListCache`, `SendRateLimiter`,
  `ResilientAiClient`; `SecurityConfig` (ADMIN-only actuator), `application.yml`
- Infrastructure: `infra/terraform/monitoring.tf`, `dashboard.tf`, `iam.tf`
  (PutMetricData conditioned on namespace), `locals.tf` (env vars + namespace),
  `variables.tf` (`rds_connections_alarm_threshold`), `outputs.tf`
- Tests: `ChatbotMetricsTest` (6), `RequestLoggingFilterTest` (5),
  `MonitoringPropertiesTest` (4), `ObservabilityIntegrationTest` (3) plus
  metric assertions added to four existing unit test classes

**Honesty note:** everything was validated locally (122 tests, Terraform
validate). No AWS account was used: CloudWatch PutMetricData from Fargate,
SNS emails, the dashboard body and the log metric filter were not executed
live. There is **no distributed tracing** and **no Prometheus/Grafana server**
in this build - the scrape endpoint is ready, the CloudWatch export is what AWS
uses.

---

## 1. The three pillars - where each lives here

| Pillar | What it answers | This project |
|--------|-----------------|--------------|
| **Metrics** | "Is it healthy? How fast? How many?" - cheap numbers over time | Micrometer meters (`chatbot.*`) -> `/actuator/metrics` (JSON), `/actuator/prometheus` (text), CloudWatch custom namespace `AiChatbot/ai-chatbot-dev`; plus AWS native metrics (ALB/ECS/RDS/ElastiCache/SQS) |
| **Logs** | "What exactly happened on this request?" | Logback -> CloudWatch Logs `/aws/ecs/ai-chatbot-dev/backend` (14-day retention, INFo app level in AWS); every line carries `[requestId]`; ERROR lines turned into the `BackendErrors` metric by a log metric filter |
| **Traces** | "Where did the time go across services?" | **Not built.** Correlation is per-request (`X-Request-Id`) across logs, not spans across browser -> API -> OpenAI. OpenTelemetry/ADOT is the next step |

Metrics are for dashboards and alarms; logs are for diagnosis; alarms should
be driven by symptoms users feel, with cause-based alarms to speed up
localisation.

## 2. Golden signals / RED mapped to this system

| Signal | RED / golden signal | Here |
|--------|---------------------|------|
| **Rate** | Traffic | ALB `RequestCount`, `chatbot.messages.sent.count`, request log lines |
| **Errors** | Failed requests | ALB `HTTPCode_Target_5XX_Count` (`5xx` = AI 502/503/504, DB 503), `HTTPCode_ELB_5XX_Count`, `BackendErrors` log filter, `chatbot.ai.calls.count{outcome=error}` |
| **Duration** | Latency | ALB `TargetResponseTime` avg/p95, `chatbot.ai.latency` (success-only timer), request log `in N ms` |
| **Saturation** | Resource pressure | ECS CPU/memory, RDS CPU/connections/storage, ElastiCache CPU, Hikari pool; `chatbot.ai.calls.count{outcome=bulkhead_full}` |
| **USE (resources)** | Utilisation/Saturation/Errors | AWS native namespaces for ALB/ECS/RDS/Redis |

Latency gotcha: the single slowest step is the outbound OpenAI call, and the
API is synchronous - a servlet thread and an HTTP connection are held for the
whole provider call. That is why `chatbot.ai.latency` (provider time, incl.
retries), `bulkhead_full` and ALB `TargetResponseTime` are the first three
things to look at when latency rises.

## 3. Micrometer: one API, two backends

```
ChatbotMetrics / MessageService / ...  ->  MeterRegistry (CompositeMeterRegistry)
                                              |-- SimpleMeterRegistry (always; /actuator/metrics)
                                              |-- PrometheusMeterRegistry (/actuator/prometheus)
                                              |-- CloudWatchMeterRegistry (only when enabled=true)
```

- **Why Micrometer:** vendor-neutral meter API; the same counter is
  `chatbot_messages_sent_total` in Prometheus and `chatbot.messages.sent.count`
  in CloudWatch. No business code knows the backend.
- **Spring Boot auto-configuration** creates the composite registry and one
  registry per client jar on the classpath. `micrometer-registry-prometheus`
  is always on the classpath; `CloudWatchMeterRegistry` has no Boot
  auto-configuration in Boot 3.5, so `CloudWatchMetricsConfig` creates it
  behind `app.monitoring.cloudwatch.enabled=true`.
- **The composite registry fans out:** a meter registered on the composite is
  registered on every child registry. The CloudWatch child applies
  `MeterFilter.denyUnless(name.startsWith("chatbot."))`, so JVM/Tomcat/Hikari
  meters never leave the JVM - cost control by construction.
- **Naming conventions differ per registry** (important in interviews): a
  counter `chatbot.x` is `chatbot_x_total` in Prometheus (dots -> underscores,
  `_total` suffix) and `chatbot.x.count` in CloudWatch; a timer is
  `chatbot_y_seconds_{count,sum,max,bucket}` in Prometheus and
  `chatbot.y.{count,sum,avg,max}` in **milliseconds** in CloudWatch; tags become
  labels in Prometheus and dimensions in CloudWatch.
- **Prometheus client version:** Micrometer 1.15 ships
  `micrometer-registry-prometheus` on the new `io.prometheus:prometheus-metrics-*`
  1.3.x client (`io.micrometer.prometheusmetrics.PrometheusMeterRegistry`),
  not the old `simpleclient`. Boot 3.5's `PrometheusScrapeEndpoint` matches that
  package.

## 4. Metric design choices

| Choice | Why |
|--------|-----|
| `chatbot.` prefix for every business meter | single filter for the CloudWatch export; predictable cost; easy to find in `/actuator/metrics` |
| Counter for messages, tokens, replays, conflicts, 429s, cache hits/misses/errors, fail-open | monotonic events; rates/sums come from the backend (PromQL `rate`, CloudWatch `Sum`) |
| Timer for AI latency, only on **success** | "how slow is a good call" is the number users feel; failures are counted separately. Trade-off: error latency/timeouts are not in the timer |
| `outcome` tag with 5 pre-registered values | outcome is a small, bounded enum (cardinality-safe); pre-registration makes the first failure appear as a stable series instead of a one-point spike |
| No user id / chat id / request id tags | unbounded cardinality would explode metrics and cost; those belong in logs |
| `recordExchange(Integer, Integer)` tolerates null/0 tokens | providers may omit usage; unboxing null would throw inside the success path |
| Metrics never throw | increments are in-memory; instrumentation must not change request outcomes |
| Timers and counters registered in one component | one place to see every meter, descriptions included; tests construct it on a `SimpleMeterRegistry` |

`ResilientAiClient` is the natural instrumentation point for AI outcomes because
it sits outside all Resilience4j guards: success, `BulkheadFullException`
(`bulkhead_full`), `RequestNotPermitted` (`rate_limited`, our own guard),
`CallNotPermittedException` (`circuit_open`), and any other `RuntimeException`
(`error`, covering retries exhausted and non-retryable 4xx) all pass through its
try/catch.

## 5. Actuator: exposure vs access

Two independent controls, often confused:

1. **Exposure** (`management.endpoints.web.exposure.include`): which endpoints
   exist over HTTP at all. Here: `health,info,metrics,prometheus,loggers`.
   `env`, `configprops`, `heapdump`, `threaddump` are never exposed.
2. **Authorization** (`SecurityConfig`): once exposed, who may call them.
   `health` and `info` are public because ALB/ECS need them without a token
   (`info` holds only name/description/version); `metrics/**`,
   `prometheus` and `loggers/**` require `ROLE_ADMIN` -> 401 anonymous, 403
   `ROLE_USER`, 200 admin.

`show-details: when_authorized` keeps health details (DB/Redis status) visible
to an admin principal but not to anonymous probes. `loggers` being ADMIN-only
is an operational feature: raise one package to DEBUG during an incident via
POST `/actuator/loggers/com.example.aichatbot` instead of redeploying.

## 6. Correlation ids and safe logging

- **MDC, not a request attribute:** SLF4J MDC is what the Logback pattern
  (`%5p [%X{requestId:-}]`) reads, so every logger in the request thread picks
  it up automatically without threading a parameter through services.
- **Filter order `HIGHEST_PRECEDENCE`:** `RequestLoggingFilter` runs before
  Spring Security's filter chain and before all other filters, so 401/403
  responses and filter-level exceptions still get an `X-Request-Id` header and
  a log line. The integration test asserts the header on a 401.
- **Input validation is a security control:** the incoming `X-Request-Id` is
  accepted only if it matches `[A-Za-z0-9._-]{8,64}`; otherwise a UUID is
  generated. Without this, a client could inject `\r\n` or fake log lines
  (CWE-117, log injection) into CloudWatch. The response echoes the *resolved*
  id, never the raw input.
- **Clear MDC in `finally`:** servlet containers reuse threads; a leaked MDC
  key would stamp the wrong request id on the next request (and on background
  lines that happen to run on that thread). `MDC.remove` runs even when the
  downstream filter throws.
- **What is deliberately not logged:** headers (the `Authorization` bearer
  token), query strings, request/response bodies (prompts, replies, passwords),
  API keys. Only method, path (truncated at 200 chars), status and duration.
  Health probes are DEBUG, so INFO stays readable and cheap.
- **CORS:** `X-Request-Id` is added to `allowedHeaders` and `exposedHeaders` so
  browser clients can send and read it.
- **Known limit:** logs are plain text, not JSON. Logs Insights queries use
  `filter @message like /.../` and a `parse` for the access-log line; the next
  step is structured JSON logging.

## 7. CloudWatch export and infrastructure as code

- **Why a custom namespace `AiChatbot/ai-chatbot-dev`:** keeps application
  metrics separate from AWS native namespaces (`AWS/ECS`, `AWS/RDS`, ...), makes
  the IAM condition trivial and lets alarms/dashboard reference one variable
  (`local.metrics_namespace`). The ERROR log metric filter, `BackendErrors`,
  writes into the **same** namespace so it appears beside the app metrics.
- **Why the task role, not the execution role:** the execution role exists for
  the ECS agent at task start (pull image, fetch secrets, ship logs); anything
  the application calls at runtime belongs to the task role. The policy allows
  only `cloudwatch:PutMetricData` with a `StringEquals` condition on
  `cloudwatch:namespace`, plus the existing `sqs:SendMessage`. No static keys:
  the AWS SDK default chain picks up the task role.
- **Step clamping:** `MonitoringProperties` clamps `step` to >= 1 minute. A
  1-second step creates high-resolution metrics that cost more; a typo should
  not silently change the bill.
- **Disabled by default:** `app.monitoring.cloudwatch.enabled=false` locally and
  in tests, so no test accidentally tries to reach AWS. `locals.tf` sets
  `CLOUDWATCH_METRICS_ENABLED=true` and the namespace on the ECS task.
- **Dashboard as code:** one `aws_cloudwatch_dashboard` with `jsonencode` body;
  the Redis widget is conditional (`concat` + `var.enable_elasticache`) because
  a disabled Redis would leave an empty graph referencing a non-existent
  replication group.
- **Alarm design:**
  - `treat_missing_data = "notBreaching"`: no false alarm before the first
    metric/data point.
  - Statistic matches the question: `Sum` for error counts (was it more than N
    in the window?), `Average` for utilisation, `Maximum` for "at least one"
    conditions (unhealthy hosts, DLQ not empty).
  - Period/evaluation periods encode persistence: `ai-circuit-open` is
    1 x 60 s for 3 minutes; `rds-cpu-high` is an average over 10 minutes.
  - Symptom alarms (edge) plus cause alarms (AI, Redis, RDS, ECS, DLQ).
  - `backend-errors`: a Logs metric filter `pattern = "ERROR"` -> metric
    `BackendErrors` -> alarm on Sum >= 1 in 5 minutes. One exception class of
    issue (unexpected 500s logged by `GlobalExceptionHandler.handleUnexpected`)
    becomes a metric without code changes. Trade-off: matches any ERROR line,
    including startup failures; the dashboard + Logs Insights widget show the
    actual text.
  - `usage-dlq-not-empty` only for the DLQ, not the usage queue: the queue has
    no consumer yet (messages expire after 4 days), the DLQ receives messages
    only when a consumer fails 5 times.
  - `rds_connections_high` threshold is a variable (default 60) derived from
    the pool ceiling: 10 connections x 4 tasks = 40, plus `db-init` and rolling
    deploys.

## 8. The test gotcha: Spring Boot tests disable observability

A real debugging story from this phase: `ObservabilityIntegrationTest` got
**404** from `GET /actuator/prometheus` as ADMIN while `/actuator/metrics`
worked. The condition report (`debug=true`) showed:

```text
PrometheusMetricsExportAutoConfiguration:
   Did not match:
      - @ConditionalOnEnabledMetricsExport management.defaults.metrics.export.enabled is considered false
```

Spring Boot 3's test support (`ObservabilityContextCustomizerFactory`) adds
inlined properties `management.defaults.metrics.export.enabled=false` and
`management.simple.metrics.export.enabled=true` to every `@SpringBootTest`
unless the test is annotated `@AutoConfigureObservability`. With the default
`simple` registry only, `PrometheusMeterRegistry` and the
`PrometheusScrapeEndpoint` are never created, so the URL does not exist (404),
not forbidden (403). Fix: annotate the integration test with
`@AutoConfigureObservability`. Lesson: when an actuator endpoint 404s although
it is in `exposure.include`, print the condition evaluation report before
suspecting security or YAML.

## 9. Incident response

- **Severity first:** SEV1 all users down / data or credential risk; SEV2 major
  degradation; SEV3 minor; SEV4 informational (e.g. budget notice). Response
  time and postmortem requirement follow severity.
- **Detect -> triage -> mitigate -> verify -> postmortem.** Mitigate before
  fully understanding: roll back, rotate a secret, scale, then analyse with the
  evidence (logs expire after 14 days).
- **Runbooks are per alarm.** Every alarm description points to
  `docs/operations/incident-playbook.md`; the runbook lists exact AWS CLI
  commands, the expected log strings, and the verification step.
- **Evidence by request id:** the ALB access log / error response gives a time
  and path; the app log line gives the `X-Request-Id`; Logs Insights Q2 pulls
  every line of that request.
- **Rollback path:** ECS deployment circuit breaker rolls back failed
  deployments; manual rollback is either an immutable Terraform apply with the
  previous image tag or `update-service --task-definition <previous revision>`
  followed by `wait services-stable`. Frontend rollback uses S3 versioning +
  CloudFront invalidation.
- **Secret rotation:** OpenAI key via Secrets Manager + `--force-new-deployment`
  (old tasks keep the old value until replaced); JWT secret rotation logs
  everyone out by design; RDS-managed DB password is injected at task start.
- **Blameless postmortem:** timeline with MTFD/MTTD/MTTR, root cause with 5
  whys, what went well/poorly, action items typed prevent/detect/mitigate with
  owner and due date.
- **Alert hygiene:** confirm the SNS email subscription after apply; tune
  thresholds with real data; do not alarm on optional components; remove or
  fix noisy alarms instead of ignoring email.

## 10. Interview Q&A

**Q1. What are the golden signals and how does this project measure them?**
Latency, traffic, errors, saturation. Traffic = ALB `RequestCount` and
`chatbot.messages.sent.count`; errors = ALB 5xx, `BackendErrors`, AI error
counter; latency = ALB `TargetResponseTime` and `chatbot.ai.latency`; saturation
= ECS CPU/mem, RDS CPU/connections, Redis CPU, bulkhead full counter.

**Q2. Counter vs gauge vs histogram/timer - why these choices?**
Counters for monotonic event counts (messages, tokens, 429s); timers for
durations (AI latency) because Micrometer computes count/sum/max and
Prometheus exposes buckets; gauges for point-in-time values - here left to AWS
native metrics (connections, CPU, queue depth) instead of re-exporting them.

**Q3. Why Micrometer and not CloudWatch SDK calls directly?**
Vendor-neutral API, one line of instrumentation feeds JSON, Prometheus and
CloudWatch; registry-specific naming/ batching is handled by Micrometer; tests
use `SimpleMeterRegistry` with no mocks.

**Q4. Why does `chatbot.ai.calls` pre-register all outcome series?**
CloudWatch and dashboards treat a new dimension value as a new metric; the
first failure would create a series that appears late and may confuse
`treat_missing_data`. Pre-registration means the series exist from startup, and
a counter with a fixed tag enum is cardinality-safe.

**Q5. Why only ship `chatbot.*` to CloudWatch?**
Cost and signal-to-noise. JVM/GC/Tomcat/Hikari meters are numerous and AWS
native metrics already cover infrastructure; a prefix filter keeps the custom
metric count around 19 and the bill predictable. They remain on
`/actuator/prometheus` for a self-hosted Prometheus.

**Q6. Why is `/actuator/prometheus` ADMIN-only while `/actuator/health` is
public?**
Health is needed by ALB/ECS without credentials and exposes only UP/DOWN (plus
authorised detail). Metrics expose internal names, JVM state and traffic
volumes; Prometheus scraping from outside would also let anyone time requests.
In a real self-hosted setup the scrape would run inside the VPC or via a
network allowlist; here the endpoint is protected and CloudWatch pull replaces
it.

**Q7. How do you correlate a user report to logs without logging PII?**
Every response has `X-Request-Id` (client-supplied if safe, else generated).
Logs carry `[requestId]` via MDC; no headers/bodies/query strings are logged,
so prompts, passwords and bearer tokens never reach CloudWatch. Support reads
the id from the browser network tab / error response.

**Q8. What stops a client from injecting fake log lines through
`X-Request-Id`?**
Strict allowlist regex `[A-Za-z0-9._-]{8,64}`; anything else is replaced by a
UUID, and the echoed header is the resolved value, not the input. That blocks
CRLF/log forging and oversized headers.

**Q9. Why run the logging filter at `HIGHEST_PRECEDENCE`?**
To cover requests rejected by Spring Security (401/403) and exceptions in the
filter chain, and to have the MDC id available to security logs too. The trade
off: it executes for every request incl. static/probe paths - probes are
DEBUG-logged to keep volume low.

**Q10. Why clear MDC in `finally`?**
Threads are pooled; a leftover `requestId` would appear on unrelated later log
lines (or background tasks). `MDC.remove` in `finally` makes correlation
correct under thread reuse, even on exceptions.

**Q11. Why a log metric filter for ERROR lines instead of just an alarm on 5xx?**
5xx counts tell you users are affected; `BackendErrors` tells you the app threw
an unexpected exception (e.g. a bug producing 500s) even below the 5xx alarm
threshold. It converts unstructured logs into a metric without changing code;
the dashboard Logs Insights widget shows the actual ERROR text.

**Q12. How do you alarm on an optional Redis without false positives?**
`enable_elasticache=false` removes the Redis alarms (`count = 0`) and the
dashboard widget, and sets `MANAGEMENT_HEALTH_REDIS_ENABLED=false` so readiness
does not depend on it. Cache errors/fail-open remain visible on the dashboard
as counters; in the fail-open design they are expected, not an outage.

**Q13. What is the difference between `/api/health` and `/actuator/health`?**
`/api/health` is liveness - the process answers, no dependencies (used by the
ECS container health check). `/actuator/health` is readiness - includes MySQL
(and Redis when enabled), so the ALB stops routing to a task that cannot serve.
The `unhealthy-hosts` alarm fires on the readiness check.

**Q14. How does the CloudWatch export authenticate and stay least-privilege?**
ECS task role via the AWS SDK default provider chain; IAM grants
`cloudwatch:PutMetricData` only with `cloudwatch:namespace = AiChatbot/<prefix>`.
No access keys anywhere; the execution role (secrets, ECR, logs) is separate.

**Q15. Why is `step` clamped to one minute?**
Micrometer's CloudWatch registry supports a 1-second step (high-resolution
metrics) which costs more; clamping protects against a misconfiguration
unexpectedly raising the bill.

**Q16. Why did the Prometheus test fail with 404 and how did you fix it?**
Spring Boot tests disable non-simple metric exports by default
(`management.defaults.metrics.export.enabled=false`), so no
`PrometheusMeterRegistry`/`PrometheusScrapeEndpoint`. Debugging with the
condition report (`debug=true`) showed the condition; fix is
`@AutoConfigureObservability` on the integration test.

**Q17. What is the incident process and what happens after an incident?**
Severity assignment -> triage with dashboard + Logs Insights -> mitigate
first (rollback / rotate / scale) -> verify alarm OK + smoke test -> blameless
postmortem with timeline, root cause, and typed action items (prevent/detect/
mitigate). Any missing signal discovered becomes a new metric/alarm/runbook
entry.

**Q18. What monitoring is still missing?**
Distributed tracing (OpenTelemetry/ADOT), structured JSON logs, SLO/error
budget burn-rate alerts, a synthetic canary, 4xx-spike and task-stop alarms,
failure-latency timer, per-task breakdown for cleanup/rate limiting, JVM heap
alarm, and live validation on a real AWS account.

## 11. Pitfalls checklist

- Do not expose `env`/`configprops`/`heapdump` on Actuator; expose only what
  you need and protect operational endpoints with a role.
- Do not put unbounded values (user id, chat id, request id) in metric tags.
- Do not log tokens, API keys, prompts, bodies or query strings.
- Validate any client-supplied header that ends up in logs or response headers.
- Clear MDC in `finally`; servlet threads are reused.
- Use `treat_missing_data = notBreaching` on new alarms; confirm SNS email
  subscriptions.
- Clamp/sanity-check exporter intervals; filter what you ship to paid backends.
- Remember Spring Boot tests disable Prometheus export by default
  (`@AutoConfigureObservability`).
- Keep alarm thresholds in sync with pool sizes / task counts (see
  `rds_connections_alarm_threshold`).
- A 404 on an actuator endpoint usually means "not exposed/auto-configured",
  a 401/403 means "security" - check the condition report before changing
  security config.
- Don't alarm on optional components when they are disabled; make resources
  and alarms conditional on the same toggle.

## 12. Where to verify each claim

| Claim | Where |
|-------|-------|
| Meter names, tags, pre-registration, null-token safety | `observability/ChatbotMetrics.java`, `ChatbotMetricsTest` |
| AI outcomes and latency timer semantics | `client/ResilientAiClient.java`, `ResilientAiClientTest` |
| Request id rules, MDC, health-probe DEBUG, no body logging | `observability/RequestLoggingFilter.java`, `RequestLoggingFilterTest` |
| Actuator exposure and ADMIN-only endpoints, CORS header | `application.yml`, `security/SecurityConfig.java`, `ObservabilityIntegrationTest` |
| CloudWatch registry, prefix filter, step clamp | `config/CloudWatchMetricsConfig.java`, `config/MonitoringProperties.java`, `MonitoringPropertiesTest` |
| Namespace, task env, IAM condition | `infra/terraform/locals.tf`, `iam.tf` |
| 14 alarms, log metric filter, thresholds | `infra/terraform/monitoring.tf`, `variables.tf` |
| Dashboard widgets, conditional Redis widget | `infra/terraform/dashboard.tf` |
| Outputs used by the playbook | `infra/terraform/outputs.tf` |
| Runbooks, Logs Insights queries, postmortem template | `docs/operations/incident-playbook.md` |
| Verification numbers (122 tests, Terraform validate) | `PROGRESS.md` Phase 13, `docs/monitoring/README.md` section 7 |

Related: [`docs/design/HLD.md`](../design/HLD.md) (observability + SLO
roadmap), [`docs/design/LLD.md`](../design/LLD.md) (send-path sequence where
the metrics are recorded), [`docs/aws/README.md`](../aws/README.md).
