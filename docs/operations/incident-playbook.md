# Incident troubleshooting playbook (Phase 13)

What to do when an alarm fires or a user reports a problem. It pairs with
[`docs/monitoring/README.md`](../monitoring/README.md) (what is measured) and
[`docs/aws/README.md`](../aws/README.md) (how the stack is deployed). All
commands are PowerShell with AWS CLI v2 from the repo root; adjust the
`terraform output` variables once per shell:

```powershell
Set-Location infra/terraform
$Region    = "us-east-1"                                   # or your var.aws_region
$Cluster   = terraform output -raw ecs_cluster_name        # ai-chatbot-dev-cluster
$Service   = terraform output -raw ecs_service_name        # ai-chatbot-dev-backend
$LogGroup  = terraform output -raw backend_log_group_name  # /aws/ecs/ai-chatbot-dev/backend
$Dashboard = terraform output -raw cloudwatch_dashboard_url
$Namespace = terraform output -raw metrics_namespace       # AiChatbot/ai-chatbot-dev
Set-Location ../..
```

(The default `project_name = "ai-chatbot"`, `environment = "dev"` produce the
names shown in comments; alarms use the prefix `ai-chatbot-dev-`.)

## 1. Severity and response

| Severity | Definition | Examples | Response |
|----------|------------|----------|----------|
| **SEV1** | All users cannot use the product, or data/credentials are at risk | `alb-elb-5xx`, `unhealthy-hosts` for 5+ min, site down, leaked OpenAI key | Acknowledge within 15 min, work continuously, notify stakeholders, postmortem required |
| **SEV2** | Major feature broken or degraded for many users | `ai-circuit-open`, `ai-provider-errors` sustained, `rds-cpu-high` with 5xx, `rds-connections-high` | Acknowledge within 1 h, mitigate same day, brief postmortem |
| **SEV3** | Minor degradation / single component at risk | `ecs-memory-high`, `rds-free-storage-low`, `usage-dlq-not-empty`, single `backend-errors` email | Triage next business day, fix in normal flow |
| **SEV4** | Informational / cost | `usage` queue growing (no consumer yet), budget 50% notice | No page; review at planning |

- **Detection:** CloudWatch alarm -> SNS `ai-chatbot-dev-alarms` -> email to
  `alert_email`. A new subscription must be confirmed from the inbox.
- **Single source of alerts:** all 14 alarms in `monitoring.tf` publish to the
  same SNS topic; the email subject/body names the alarm
  (`ai-chatbot-dev-<alarm>`), which maps to a runbook below.
- **Blameless postmortems** for SEV1/SEV2 using the template in section 5.

## 2. First five minutes (triage)

```mermaid
flowchart TD
    A[Alarm email or user report] --> B{Process or edge?}
    B -->|ALB/CloudFront 5xx| C[RB1 edge / ALB]
    B -->|AI alarms| D[RB2 AI provider]
    B -->|unhealthy-hosts / task exits| E[RB3 tasks]
    B -->|ECS CPU/memory| F[RB4 compute]
    B -->|RDS alarms| G[RB5 MySQL]
    B -->|Redis alarms| H[RB6 Redis]
    B -->|DLQ alarm| I[RB7 SQS]
    B -->|429/409/401 in logs| J[RB8 auth + limits]
    C --> K[Open dashboard + Logs Insights]
    D --> K
    E --> K
    F --> K
    G --> K
    H --> K
    I --> K
    J --> K
    K --> L[Snapshot evidence: alarm state, logs, recent deploy]
    L --> M{Mitigate or roll back?}
    M -->|code/config change| N[RB9 rollback]
    M -->|secret| O[RB10 secrets]
    M -->|cost| P[RB11 cost]
```

1. Open the dashboard (`$Dashboard`) and note **what is red** and **when it
   started** (correlate with a deploy: `aws ecs describe-services` shows current
   task definition revision and deployment start time).
2. Snapshot evidence before changing anything (logs expire after 14 days):
   ```powershell
   aws cloudwatch describe-alarms --region $Region --state-value ALARM `
     --query "MetricAlarms[?starts_with(AlarmName,'ai-chatbot-dev')].[AlarmName,StateUpdatedTimestamp,StateReason]" --output table
   aws logs tail $LogGroup --region $Region --since 15m --filter-pattern "ERROR"
   ```
3. Get one recent failed request and its `X-Request-Id`, then pull every line
   for that id (section 4, query Q2).
4. Mitigate first (roll back, scale, fix secret), diagnose fully afterwards.
5. When resolved: confirm the alarm returns to `OK` and the dashboard counters
   move again; write the postmortem.

## 3. Runbooks

Each runbook: **alarm(s)** -> **what it means** -> **diagnose** -> **mitigate**
-> **verify** -> **prevent**.

### RB1 - Edge / ALB 5xx (`alb-elb-5xx`, `alb-target-5xx`)

- **Means:** `alb-elb-5xx` = ALB itself answered 5xx (no healthy target,
  listener/target-group problem, 503/504 from the ALB). `alb-target-5xx` = the
  backend answered 5xx (AI 503/504/502, DB outage, unexpected exception).
- **Diagnose:**
  ```powershell
  aws elbv2 describe-target-health --region $Region `
    --query "TargetHealthDescriptions[].{target:Target.Id,state:TargetHealth.State,reason:TargetHealth.StateReason,desc:TargetHealth.Description}" `
    --target-group-arn (aws elbv2 describe-target-groups --region $Region --names ai-chatbot-dev-backend-tg --query "TargetGroups[0].TargetGroupArn" --output text) --output table
  aws logs tail $LogGroup --region $Region --since 15m --filter-pattern "ERROR"
  ```
  - If `alb-elb-5xx` without `alb-target-5xx`: check target health and ECS
    service (`RB3`). Remember the ALB default action returns **403** for any
    request without CloudFront's `X-Origin-Verify` header - that is expected
    origin protection, not an incident, and would show up as 4xx, not 5xx.
  - If `404` on `/api/*`: check that the backend image is running
    (`aws ecs describe-services`), not an error in CloudFront routing.
  - Browser `403 Invalid CORS request`: origin not in `CORS_ALLOWED_ORIGINS`
    (see `docs/aws/README.md` section 10.7).
- **Mitigate:** roll back the deploy (RB9) if it started with a release;
  scale tasks up if overloaded; if CloudFront/S3 path is broken for static
  assets, re-sync `dist` and invalidate (section 10.5 of `docs/aws/README.md`).
- **Verify:** target health `healthy`, `alb-target-5xx` sum back to 0, login +
  send works in browser.
- **Prevent:** keep the smoke test in the CD workflow (`APP_URL` variable).

### RB2 - AI provider errors (`ai-provider-errors`, `ai-circuit-open`)

- **Means:** `ai-provider-errors` = more than 5 calls with `outcome=error` in 10
  minutes (timeouts, 429/5xx after retries, non-retryable 4xx -> 502/504).
  `ai-circuit-open` = the Resilience4j circuit breaker to OpenAI has been open
  for 3 minutes (`outcome=circuit_open`, users receive **503** "AI provider is
  temporarily unavailable (circuit open)").
- **Diagnose:**
  ```powershell
  # custom metrics (namespace AiChatbot/ai-chatbot-dev)
  aws cloudwatch get-metric-statistics --region $Region --namespace $Namespace `
    --metric-name chatbot.ai.calls.count --dimensions Name=outcome,Value=error `
    --start-time (Get-Date).AddHours(-1).ToUniversalTime() --end-time (Get-Date).ToUniversalTime() `
    --period 300 --statistics Sum --output table
  aws cloudwatch get-metric-statistics --region $Region --namespace $Namespace `
    --metric-name chatbot.ai.calls.count --dimensions Name=outcome,Value=circuit_open `
    --start-time (Get-Date).AddHours(-1).ToUniversalTime() --end-time (Get-Date).ToUniversalTime() `
    --period 300 --statistics Sum --output table
  aws logs tail $LogGroup --region $Region --since 30m --filter-pattern "OpenAI"
  ```
  - Distinguish causes in the logs: provider 429/5xx/timeout (OpenAI status
    page, provider outage, quota/tier), `401`/invalid key (key revoked or
    `REPLACE_ME`), circuit open (secondary effect of the above), self rate
    limiter (429 from our own guard), bulkhead full (503 - too many concurrent
    calls per task).
  - Check `chatbot_ai_latency` on the dashboard: a rising avg/max with errors
    points at provider slowness; errors with normal latency point at auth/4xx.
- **Mitigate:**
  - Provider outage: wait; the circuit half-opens after 15 s and closes after
    3 successful probes (`AI_CB_WAIT_DURATION`, `AI_CB_HALF_OPEN_CALLS`).
    Scaling tasks does **not** help the provider, but each task has its own
    circuit (a new task starts closed).
  - Our own guard (`bulkhead_full`, `rate_limited`): raise
    `AI_BULKHEAD_MAX_CONCURRENT` / `AI_RATE_LIMIT_PER_SECOND` in the task
    definition, or scale tasks (limits are per task).
  - Bad/missing key: update `OPENAI_API_KEY` in Secrets Manager (RB10) and
    force a new deployment.
  - Cost/quota: switch `openai_model`, reduce history, raise the OpenAI tier.
- **Verify:** `outcome=success` counter moves, `circuit_open` stays 0 for 5+
  min, a manual chat send returns 201.
- **Prevent:** alarm on provider latency; consider a provider fallback key
  (not built - see HLD).

### RB3 - Unhealthy targets / tasks (`unhealthy-hosts`, task exits)

- **Means:** ALB target group reports at least one target unhealthy for 2
  minutes - the container's `/actuator/health` readiness check is failing (or
  the task is stopped). `/api/health` is a liveness check without dependencies;
  `/actuator/health` reports DOWN when MySQL (or Redis when enabled) is
  unreachable.
- **Diagnose:**
  ```powershell
  aws ecs describe-services --region $Region --cluster $Cluster --services $Service `
    --query "services[0].{desired:desiredCount,running:runningCount,pending:pendingCount,deployments:deployments[].{status:status,taskDef:taskDefinition,rollout:rolloutState,updated:updatedAt},events:events[0:10].[createdAt,message]}" `
    --output json
  $tasks = (aws ecs list-tasks --region $Region --cluster $Cluster --service-name $Service --desired-status STOPPED --query "taskArns[]" --output text) -split "\s+"
  foreach ($t in $tasks) { aws ecs describe-tasks --region $Region --cluster $Cluster --tasks $t `
      --query "tasks[0].{stoppedAt:stoppedAt,reason:stoppedReason,containers:containers[].[name,lastStatus,exitCode,reason]}" }
  aws logs tail $LogGroup --region $Region --since 30m --filter-pattern "ERROR"
  ```
  - Exit code `137` = OOM kill (raise `task_memory` or investigate a leak;
    see RB4); exit code `1` with `Table not found` = `db-init` not run; with
    `Access denied`/`ResourceInitializationError` = execution role or secret
    problem; `HikariPool ... timeout` = MySQL unreachable (RB5);
    `Redis` errors alone must not fail readiness if Redis is intentionally
    disabled (`MANAGEMENT_HEALTH_REDIS_ENABLED=false` when
    `enable_elasticache=false`).
  - Rolling deployment stuck: `deployments` shows two entries with `PRIMARY`
    and `ACTIVE`; ECS events explain why the new task cannot start. The
    deployment circuit breaker rolls back automatically on failed deployments
    once a task starts and fails health checks.
- **Mitigate:** fix the root cause (secret/DB/subnet/SG/memory) and force a new
  deployment (`aws ecs update-service --force-new-deployment` or roll back,
  RB9). With `desired_count=1` the single task is a SPOF - scale to 2 during
  investigation if budget allows.
- **Verify:** `runningCount == desiredCount`, target health `healthy`,
  `unhealthy-hosts` OK.
- **Prevent:** keep `desired_count >= 2` in production; enable RDS Multi-AZ.

### RB4 - Compute saturation (`ecs-cpu-high`, `ecs-memory-high`)

- **Means:** service-average CPU or memory > 85% for 10 minutes. Auto Scaling
  target tracking scales out at 60% CPU / 75% memory (up to `max_capacity=4`),
  so an alarm above that means scaling is not keeping up (or is disabled /
  capped).
- **Diagnose:**
  ```powershell
  aws application-autoscaling describe-scaling-activities --region $Region `
    --service-namespace ecs --resource-id service/$Cluster/$Service --max-items 10 `
    --query "ScalingActivities[].[startTime,statusMessage,cause]" --output table
  aws logs tail $LogGroup --region $Region --since 30m --filter-pattern "ERROR"
  ```
  Check dashboard row 1 (CPU/mem, Running vs Desired tasks, Pending tasks).
  Pending tasks > 0 means capacity/quota/ENI/az issues, not CPU.
- **Mitigate:** raise `max_capacity` (default 4) and re-apply if tasks are
  capped; check a leak - memory climbing steadily after deploys is a leak
  (restart tasks via force-new-deployment, collect heap evidence); CPU spikes
  with traffic are expected - check for a cheaper `openai_model`, the
  bulkhead (5 concurrent AI calls per task) and the DB pool.
- **Verify:** CPU/mem drop below target, Running == Desired, latency normal.
- **Prevent:** load test before raising traffic; add JVM heap-alarm (gap: only
  ECS service memory is alarmed).

### RB5 - MySQL (`rds-cpu-high`, `rds-connections-high`, `rds-free-storage-low`)

- **Means:** RDS CPU > 80% for 10 min; average connections >
  `rds_connections_alarm_threshold` (default 60) for 10 min; free storage <
  2 GiB. The app fails `GET /api/health`-independent requests with **503** when
  Hikari cannot get a connection within 3 s (`DB_CONNECTION_TIMEOUT=3000`), and
  readiness (`/actuator/health`) goes DOWN.
- **Diagnose:**
  ```powershell
  aws rds describe-db-instances --region $Region `
    --query "DBInstances[?contains(DBInstanceIdentifier,'ai-chatbot')].[DBInstanceIdentifier,DBInstanceClass,DBInstanceStatus,MultiAZ,AllocatedStorage,MaxAllocatedStorage]" --output table
  aws logs tail "/aws/rds/instance/ai-chatbot-dev-mysql/slowquery" --region $Region --since 30m
  ```
  (The RDS instance identifier is `ai-chatbot-dev-mysql`; adjust if you changed
  the name. Slow query and error logs are exported by `database.tf`.)
  - Connections high: pool per task is 10 (`DB_POOL_MAX_SIZE`), so 4 tasks =
    40 connections + `db-init`. A sudden increase means tasks grew (auto
    scaling) or connections leak (long transactions / blocked queries).
  - CPU high: slow queries (full table scans), missing index, or deletion of a
    large chat / user cascade.
  - Storage low: `messages` and `idempotency_keys` grow; gp3 autoscales up to
    `max_allocated_storage=100` GiB, the alarm fires below 2 GiB free before
    autoscaling completes. Check table sizes with `aws rds` or the `db-init`
    style one-off task; the cleanup job purges `idempotency_keys` older than
    24 h at 03:00 UTC **per running replica**.
- **Mitigate:**
  - Emergency: scale ECS down to 1 task (fewer connections), or increase
    `db_instance_class` (`terraform apply -var="db_instance_class=db.t4g.small"`,
    a reboot/instance change), raise `db_max_allocated_storage`.
  - High CPU from a runaway query: RDS console -> Performance Insights is not
    enabled (gap); use the slow query log and `SHOW PROCESSLIST` through a
    one-off ECS exec/task if needed.
  - Availability: enable `db_multi_az=true` for production (`database.tf`);
    the demo is single-AZ.
- **Verify:** CPU < 70%, connections near tasks x 10, free storage > 5 GiB,
  `/actuator/health` UP.
- **Prevent:** add indexes before adding query patterns; partition/archive
  `messages` at scale (HLD); tune `rds_connections_alarm_threshold` if you
  increase pool size or max tasks.

### RB6 - Redis (`redis-cache-errors`, `redis-cpu-high`, fail-open counters)

- **Means:** ElastiCache CPU > 80% for 10 min; or the app recorded > 5
  `chatbot.cache.errors` in 5 min. Redis is **fail-open** by design: a cache
  error falls back to MySQL, and a failed rate-limit check allows the send
  (`chatbot.rate_limiter.fail_open.count`). Users see higher latency and the
  per-user 429 limit is temporarily disabled - not an outage, but a cost and
  abuse risk.
- **Diagnose:** dashboard row 3 (cache hits/misses/errors, fail-open) and row 5
  (Redis CPU + connections); logs:
  ```powershell
  aws logs tail $LogGroup --region $Region --since 30m --filter-pattern "Redis"
  aws elasticache describe-replication-groups --region $Region `
    --query "ReplicationGroups[?contains(ReplicationGroupId,'ai-chatbot')].[ReplicationGroupId,Status]" --output table
  ```
- **Mitigate:** single-node ElastiCache has no failover: if it is unhealthy,
  either wait for AWS recovery or set `enable_elasticache=false` and re-apply
  (disables the Redis health indicator and the Redis alarms; the app runs
  without cache/rate limit). With CPU high, check connection count and key
  size (`chat:list:{userId}` values are one cached JSON page; TTL 60 s).
- **Verify:** `cache.errors` flat, `cache.hits` > 0, fail-open 0, latency back
  to normal.
- **Prevent:** production uses a multi-AZ replication group; alarm on
  fail-open count (dashboard only today).

### RB7 - Usage analytics DLQ (`usage-dlq-not-empty`)

- **Means:** the DLQ `ai-chatbot-dev-usage-dlq` has at least one message. The
  queue has **no consumer in this build**, so with only the backend publishing
  the DLQ should stay empty; messages arrive there only after a consumer has
  received a message 5 times (`maxReceiveCount = 5`). Analytics loss never
  affects chat.
- **Diagnose:**
  ```powershell
  $Dlq = terraform -chdir=infra/terraform output -raw sqs_usage_dlq_url
  aws sqs get-queue-attributes --region $Region --queue-url $Dlq `
    --attribute-names ApproximateNumberOfMessages
  aws sqs receive-message --region $Region --queue-url $Dlq --max-number-of-messages 5 `
    --visibility-timeout 0 --message-attribute-names All
  ```
- **Mitigate:** inspect the failing consumer logs (not part of this repo),
  fix the bug, then redrive: start a message-move task or re-publish the
  payloads (they are JSON `UsageEvent` with `eventId` for dedupe). Purge the
  DLQ only after deciding the events are expendable (analytics only):
  `aws sqs purge-queue --queue-url $Dlq`.
- **Verify:** DLQ messages visible = 0, alarm OK.
- **Prevent:** add a DLQ consumer later (Phase 12 roadmap); alarm on
  `ApproximateNumberOfMessagesVisible` of the main queue once a consumer is
  expected to drain it.

### RB8 - Auth, limits and idempotency anomalies (no dedicated alarm)

- **Symptoms:** spikes of `401`, `403`, `429`, `409` in logs / ALB 4xx or on
  the dashboard counters.
- **429 (`chatbot.send.rate_limited.count`):** per-user limit
  `SEND_RATE_LIMIT_PER_MINUTE=30` (Redis fixed window). One user hitting it is
  normal; many users means a bug or abuse. If Redis is down the counter
  `chatbot.rate_limiter.fail_open.count` rises instead (RB6). Response carries
  `Retry-After`.
- **409 (`chatbot.idempotency.conflicts.count`):** same `Idempotency-Key` with
  a different body - a client bug, not a server incident.
- **401 spike:** `JWT_SECRET` changed (rotation or bad deploy) invalidates
  every token; users are sent back to login. Also check `JWT_EXPIRATION`
  (`15m`) and clock skew. A bad deploy that changes the secret without
  intending to is a rollback (RB9).
- **403:** a `ROLE_USER` calling `/actuator/metrics` (expected) or an
  `@PreAuthorize("hasRole('ADMIN')")` endpoint; not actionable server-side.
  ALB `403` for direct requests without `X-Origin-Verify` is by design.
- **503 on login/register with `CannotCreateTransactionException` / Hikari
  timeouts:** MySQL is down - see RB5.

### RB9 - Failed deployment and rollback

- **Symptoms:** CD workflow failed, `aws ecs wait services-stable` timed out,
  new tasks keep stopping, or a bad release is live.
- **Diagnose:**
  ```powershell
  aws ecs describe-services --region $Region --cluster $Cluster --services $Service `
    --query "services[0].{taskDef:taskDefinition,deployments:deployments[].{status:status,taskDef:taskDefinition,rollout:rolloutState,reason:rolloutStateReason}}" --output json
  aws ecs describe-task-definition --region $Region --task-definition ai-chatbot-dev-backend `
    --query "taskDefinition.{revision:revision,image:containerDefinitions[0].image}" --output table
  ```
  - The ECS deployment circuit breaker rolls a failed deployment back
    automatically, but only after a task starts and fails health checks; a
    task that cannot start at all (image pull, secret fetch) keeps failing
    and shows as a stuck deployment.
- **Mitigate (backend):** redeploy the previous image/task-definition:
  ```powershell
  # Option A: immutable release through Terraform (preferred)
  terraform -chdir=infra/terraform apply -var="backend_image_tag=<previous-commit-sha>"

  # Option B: the previous task definition revision
  $prev = (aws ecs describe-task-definition --region $Region --task-definition ai-chatbot-dev-backend `
    --query "taskDefinition.revision" --output text)
  aws ecs update-service --region $Region --cluster $Cluster --service $Service `
    --task-definition "ai-chatbot-dev-backend:$($prev - 1)"
  aws ecs wait services-stable --region $Region --cluster $Cluster --services $Service
  ```
  (Terraform option A keeps the state accurate; option B is faster but a
  later `terraform apply` resets the task definition to the configured tag.
  The GitHub CD workflow runs `update-service --force-new-deployment` with the
  `:latest` tag, so a re-run of an older commit is the clean fix.)
- **Mitigate (frontend):** S3 versioning keeps previous objects; list versions
  and restore `index.html` and `assets/*`, then create a CloudFront
  invalidation. If only `index.html` is stale, `aws cloudfront
  create-invalidation --paths "/" "/index.html"`.
- **Verify:** `deployments` shows a single `PRIMARY/COMPLETED`, targets
  healthy, smoke check (`/api/health`, `/login`), dashboard counters moving.
- **Prevent:** immutable SHA tags in CD (already), smoke test gate (already),
  add graceful shutdown (`server.shutdown=graceful` is a known gap).

### RB10 - Secrets: rotation and suspected leak

- **OpenAI key leaked or revoked:** replace the value out-of-band (never in
  Terraform state) and force a new deployment so containers pick up the new
  secret:
  ```powershell
  $SecretArn = terraform -chdir=infra/terraform output -raw openai_secret_arn
  aws secretsmanager put-secret-value --region $Region --secret-id $SecretArn --secret-string "<new-key>"
  aws ecs update-service --region $Region --cluster $Cluster --service $Service --force-new-deployment
  ```
  Then revoke the old key in the OpenAI dashboard and watch
  `ai-provider-errors` (old tasks keep using the old key until replaced).
- **JWT secret rotation:** `JWT_SECRET` is generated by Terraform
  (`random_password`, 64 chars). Changing it invalidates every access token
  (users log in again) - expected, communicate it. Rotate with
  `terraform apply -replace="random_password.jwt_secret"` and a forced
  deployment; or update the secret value in Secrets Manager if you manage it
  manually.
- **DB password:** generated and rotated by RDS in Secrets Manager
  (`manage_master_user_password`); ECS injects `DB_PASSWORD` from the
  `:password::` key at task start. After an RDS rotation, new tasks get the
  new password; running tasks keep working through the old one until RDS
  closes it - force a deployment if connections start failing.
- **Suspected wider compromise:** rotate all three secrets, review CloudTrail
  for unusual API calls and check the budget (RB11). Terraform state contains
  the generated JWT secret and ALB verify header - keep it private (S3 backend
  example in `backend.tf.example`).

### RB11 - Cost anomaly (AWS Budgets notification)

- **Means:** budget alert at 50/80/100% actual or 100% forecasted
  (`monthly_budget_usd`, default 100). Not from CloudWatch alarms.
- **Diagnose:** Billing -> Cost Explorer grouped by service/tag
  (`Project=ai-chatbot`); check dashboard token counters
  (`chatbot.tokens.prompt.count` / `completion.count`) and whether
  `rate_limiter.fail_open` is high (limit disabled during a Redis outage ->
  abuse possible); check for forgot-to-destroy resources (NAT gateways and
  ALB are the biggest fixed costs).
- **Mitigate:** destroy the demo stack (`docs/aws/README.md` section 11.2);
  lower `max_capacity`; switch `openai_model`; revoke the OpenAI key if abuse
  is suspected.
- **Verify:** Cost Explorer flat next day; budget alert resets at month start.
- **Prevent:** keep `alert_email` on the budget; tag-filtered budgets (HLD).

## 4. CloudWatch Logs Insights query library

Run in the CloudWatch console for the log group `$LogGroup` (Logs Insights), or
via `aws logs start-query` / `get-query-results`. The app log format is
`<timestamp>  <LEVEL> [<requestId>] <pid> --- [ai-chatbot] [<thread>] <logger> : <message>`,
so free-text `filter @message like /.../` is the portable approach.

| # | Goal | Query |
|---|------|-------|
| Q1 | Recent ERROR lines | `fields @timestamp, @message \| filter @message like / ERROR / \| sort @timestamp desc \| limit 50` |
| Q2 | Everything for one request | `fields @timestamp, @message \| filter @message like /3f6c2a3e-91b4-4d3f-9a41-2b7d7a0f6c11/ \| sort @timestamp asc` |
| Q3 | Slow requests (> 2 s) | `fields @timestamp, @message \| filter @message like /RequestLoggingFilter/ and @message like / in [0-9]{4,} ms/ \| parse @message / -> (?<status>\d{3}) in (?<ms>\d+) ms/ \| filter ms > 2000 \| sort ms desc \| limit 50` |
| Q4 | 5xx request lines | `fields @timestamp, @message \| filter @message like /RequestLoggingFilter/ and @message like / -> 5[0-9][0-9] in / \| sort @timestamp desc \| limit 100` |
| Q5 | AI provider warnings | `fields @timestamp, @message \| filter @message like /OpenAI/ or @message like /circuit breaker/ or @message like /bulkhead/ \| sort @timestamp desc \| limit 100` |
| Q6 | Redis problems | `fields @timestamp, @message \| filter @message like /Redis/ \| sort @timestamp desc \| limit 100` |
| Q7 | 429 / 409 bursts | `fields @timestamp, @message \| filter @message like / -> 429 in / or @message like / -> 409 in / \| sort @timestamp desc \| limit 100` |
| Q8 | Auth failures | `fields @timestamp, @message \| filter @message like / -> 401 in / or @message like / -> 403 in / \| sort @timestamp desc \| limit 100` |
| Q9 | Startup / shutdown lines | `fields @timestamp, @message \| filter @message like /Started AiChatbotApplication/ or @message like /Shutting down/ or @message like /Tomcat started/ \| sort @timestamp desc \| limit 20` |
| Q10 | Requests per minute (volume) | `fields @timestamp, @message \| filter @message like /RequestLoggingFilter/ \| stats count(*) as requests by bin(1m)` |

CLI example for Q1:

```powershell
$qid = aws logs start-query --region $Region --log-group-name $LogGroup `
  --start-time ([DateTimeOffset]::UtcNow.AddHours(-1).ToUnixTimeSeconds()) `
  --end-time ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) `
  --query-string 'fields @timestamp, @message | filter @message like / ERROR / | sort @timestamp desc | limit 50' `
  --query queryId --output text
Start-Sleep -Seconds 3
aws logs get-query-results --region $Region --query-id $qid --output json
```

Note: query results show the request id inside `@message`; the dashboard's
Logs Insights widget runs the equivalent of Q1 every refresh.

## 5. Postmortem template

```markdown
# Incident: <short title> (<YYYY-MM-DD>)

## Summary
One paragraph: what happened, for whom, for how long, business impact.

## Impact
- Start / detection / mitigation / resolution (UTC + local), total duration
- Users/requests affected, error rate, failed sends, data loss (yes/no)
- SLO/error-budget impact (if measured)

## Timeline (UTC)
- HH:MM change deployed / first error in logs
- HH:MM alarm `ai-chatbot-dev-...` fired -> SNS email
- HH:MM acknowledged, dashboard + Logs Insights query used
- HH:MM mitigation applied (exact command/change)
- HH:MM verified fixed (alarm OK, metric back to normal, smoke test)

## Root cause
Technical cause + contributing factors (5 whys). Link the failing request id
and relevant logs/dashboard screenshot.

## Detection and response
- What detected it (alarm / user report)? MTTD, MTTR
- What made it harder (missing metric, unclear alarm, slow rollback)?
- What went well?

## Action items
| Action | Type (prevent/detect/mitigate) | Owner | Due | Ticket |
|--------|--------------------------------|-------|-----|--------|
| ...    | ...                            | ...   | ... | ...    |

## Lessons / playbook updates
Which runbook or alarm threshold changed as a result?
```

## 6. Alert hygiene and escalation

- **Confirm the SNS email subscription** after every fresh `terraform apply`;
  an unconfirmed subscription silently drops every alarm.
- **Tune thresholds with data, not fear:** the baseline alarms (5xx counts,
  RDS CPU 80%) and Phase 13 alarms are tuned for the demo's single task.
  Raising `max_capacity` or making the service busier means re-checking
  `rds_connections_alarm_threshold` (60) and the 5xx thresholds.
- **`treat_missing_data = notBreaching`** means a metric that stops being
  published (e.g. Redis disabled) does not alarm; that is intentional for
  optional components, and the conditional alarms are not created at all.
- **Silence during maintenance:** disable the relevant alarms or expect noise
  when you destroy/resize RDS or redeploy with one task (a rolling deploy of a
  single task briefly has one target in `initial`/`draining`, which can trip
  `unhealthy-hosts` only if health checks actually fail).
- **Runbook first:** every `alarm_description` points back to this document;
  when adding an alarm in `monitoring.tf`, also add a runbook section here and
  a dashboard widget in `dashboard.tf`.
- **Log level during an incident:** raise one package at runtime via
  `/actuator/loggers/{name}` (ADMIN token) instead of redeploying with
  `LOG_LEVEL_APP=DEBUG`; reset it afterwards - DEBUG lines cost CloudWatch
  ingestion.

## 7. Related documents

- [`docs/monitoring/README.md`](../monitoring/README.md) - metrics catalog,
  endpoint access, CloudWatch export, alarm/dashboard reference, verification.
- [`docs/interview-notes/phase-13-monitoring-logging.md`](../interview-notes/phase-13-monitoring-logging.md) -
  interview notes and Q&A.
- [`docs/aws/README.md`](../aws/README.md) - deploy runbook (section 10),
  troubleshooting table (10.7), cleanup (section 11).
- [`docs/cicd/README.md`](../cicd/README.md) - pipeline failures and OIDC
  setup.
