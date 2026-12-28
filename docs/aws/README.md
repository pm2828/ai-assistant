# AWS architecture, deploy runbook, cost & cleanup (Phase 10)

This is the production target architecture for the AI Chatbot and the exact
steps to deploy / destroy it. Everything is defined as code in
[`infra/terraform/`](../../infra/terraform/README.md) (Terraform >= 1.9, AWS
provider `~> 6.0`).

> **Status:** the Terraform configuration is statically validated
> (`terraform fmt -check`, `terraform init -backend=false`,
> `terraform validate` against AWS provider 6.75.0 + random 3.9.1). It has
> **not** been applied to a live AWS account in this phase - no AWS account or
> credentials are used by the build rules. The runbook below is the intended
> deploy path; anything that requires a real account is marked as such.

---

## 1. Target architecture

```mermaid
flowchart TB
    U[Browser] -->|HTTPS 443| CF["CloudFront<br/>default *.cloudfront.net cert<br/>or ACM custom domain"]
    CF -->|"/* (SPA routes, assets)"| S3["S3 frontend bucket<br/>private, OAC, SSE-S3"]
    CF -->|"/api/* (no cache)"| ALB["ALB (public subnets)<br/>SG: CloudFront prefix list only<br/>X-Origin-Verify header rule"]

    subgraph VPC["VPC 10.20.0.0/16 (2 AZs)"]
        subgraph PUB["public subnets (10.20.0-1.0/24)"]
            ALB
            NAT[NAT gateway]
        end
        subgraph APP["private app subnets (10.20.10-11.0/24)"]
            ECS["ECS Fargate service<br/>1-4 tasks, 0.5 vCPU / 1 GB"]
            DBINIT["db-init one-off task"]
        end
        subgraph DB["private db subnets (10.20.20-21.0/24, no default route)"]
            RDS[("RDS MySQL 8.4<br/>gp3, encrypted, backups")]
            REDIS[("ElastiCache Redis<br/>optional")]
        end
    end

    ALB --> ECS
    ECS --> RDS
    ECS -. optional .-> REDIS
    DBINIT --> RDS
    ECS -->|"443 via NAT"| OAI[OpenAI Responses API]
    ECS -->|"443 via NAT"| SM[Secrets Manager]
    ECS -->|"443 via NAT"| ECR[ECR]
    ECS -->|"awslogs"| CW[CloudWatch Logs + alarms]
    ECS -->|"SendMessage (task role)"| SQS[SQS usage + DLQ]
    CW --> SNS[SNS email]
    BUDGET[AWS Budgets] --> MAIL[alert_email]
    SNS --> MAIL
```

The browser only ever talks to CloudFront. CloudFront serves the React SPA
from a private S3 bucket and forwards `/api/*` to the ALB, which forwards to
ECS Fargate in private subnets. MySQL (and optionally Redis) live in isolated
subnets that have no route to the internet.

## 2. Resource inventory

| Concern | Terraform file | Resources | Notes |
|---------|----------------|-----------|-------|
| Network | `network.tf` | VPC, 6 subnets (2 public / 2 private-app / 2 private-db), IGW, 1 or 2 NAT gateways + EIPs, 3 route tables | DB route table has only the local route (isolated) |
| Security groups | `security.tf` | `alb`, `backend`, `rds`, `redis` (optional), `db_init` | Least privilege; ALB ingress only from the CloudFront origin-facing prefix list |
| Database | `database.tf` | `aws_db_subnet_group`, `aws_db_instance` | MySQL 8.4, db.t4g.micro default, gp3 20->100 GiB autoscaling, encrypted, 7-day backups, RDS-managed master password, CloudWatch error+slowquery logs, not publicly accessible |
| Redis | `elasticache.tf` | Subnet group + single-node replication group | Optional (`enable_elasticache=false` saves ~$12/month); cache + send rate limit degrade gracefully without it |
| Secrets | `secrets.tf` | 2 Secrets Manager secrets + versions, `random_password` JWT secret, random ALB origin-verify header | OpenAI key starts as `REPLACE_ME`; JWT secret generated 64 chars |
| Queue | `sqs.tf` | `usage` + `usage-dlq` queues | SSE-SQS, redrive after 5 receives, 4-day retention |
| Registry | `ecr.tf` | ECR repository + lifecycle policy | Scan on push, keep last 10 images, AES256, `force_delete` for easy cleanup |
| IAM | `iam.tf` | ECS execution role (+ managed policy + secrets inline), ECS task role (+ SQS + CloudWatch PutMetricData inline) | Execution role reads exactly 3 secrets; task role can only `sqs:SendMessage` on the usage queue and `cloudwatch:PutMetricData` for the `AiChatbot/<prefix>` namespace (Phase 13) |
| CI/CD access | `cicd.tf` | GitHub OIDC provider, IAM role `ai-chatbot-<env>-github-deploy` + inline policy | Phase 11; toggled by `enable_github_oidc`, trust pinned to `repo:<repo>:ref:refs/heads/main` |
| Storage | `storage.tf` | Frontend S3 bucket (private, versioned, SSE-S3, OAC policy) + ALB log bucket (90-day expiry) | Public access blocked everywhere, ACLs disabled |
| CDN | `cloudfront.tf` | OAC, SPA rewrite function, CloudFront distribution, optional Route 53 A records | Two origins / two behaviors (S3 default, ALB for `/api/*`) |
| Load balancer | `alb.tf` | ALB, target group, HTTP/HTTPS listeners, listener rule | Default action fixed 403; only `X-Origin-Verify` header requests are forwarded |
| Compute | `ecs.tf` | ECS cluster (Container Insights), backend task definition, service, 2 Auto Scaling policies | Fargate 512 CPU / 1024 MiB, rolling deploys 100-200%, circuit breaker rollback |
| Schema bootstrap | `db_init.tf` | One-off ECS task definition (`mysql:8.4` image) | Applies `backend/src/main/resources/db/schema.sql` to RDS |
| Observability | `monitoring.tf`, `dashboard.tf` | 2 CloudWatch log groups, SNS topic + email subscription, ERROR log metric filter, 14 alarms (12 without ElastiCache), CloudWatch dashboard `<prefix>-overview` | 5 baseline alarms (ALB 5xx x2, unhealthy hosts, RDS CPU, RDS free storage) + 9 Phase 13 alarms (backend ERROR lines, ECS CPU/memory, RDS connections, AI errors, AI circuit open, usage DLQ, Redis cache errors + Redis CPU when enabled); see section 8 and [`docs/monitoring/README.md`](../monitoring/README.md) |
| Cost control | `budget.tf` | `aws_budgets_budget` | Monthly USD budget, alerts at 50/80/100% actual + 100% forecasted |
| Outputs | `outputs.tf` | URLs, bucket/distribution/repo/cluster names, `db_bootstrap_command`, `github_actions_role_arn`, `cloudwatch_dashboard_url`, `alarms_sns_topic_arn`, `metrics_namespace`, `backend_log_group_name`, ... | Used by the runbook, Phase 11 CI/CD and the Phase 13 incident playbook |

## 3. Network design

| Tier | Subnets (2 AZs) | Default route | What lives there |
|------|-----------------|---------------|------------------|
| public | `10.20.0.0/24`, `10.20.1.0/24` | `0.0.0.0/0` -> IGW | ALB, NAT gateway EIP |
| private-app | `10.20.10.0/24`, `10.20.11.0/24` | `0.0.0.0/0` -> NAT gateway | ECS backend tasks, db-init task |
| private-db | `10.20.20.0/24`, `10.20.21.0/24` | none (isolated route table) | RDS MySQL, ElastiCache Redis |

- `single_nat_gateway = true` (default) uses one NAT gateway in AZ-a for both
  private app subnets (~$33/month vs ~$66 for two). Set it to `false` in
  production so an AZ failure does not take out egress for the other AZ.
- Private app tasks need outbound HTTPS (443) through the NAT for OpenAI, ECR,
  CloudWatch Logs, Secrets Manager and SQS; DNS (UDP/TCP 53) to the VPC
  resolver is explicitly allowed in the security groups.
- The database tier has **no route to the internet** and no public IPs.
- Cost optimisation not implemented (documented for later): interface VPC
  endpoints for ECR (`ecr.api`, `ecr.dkr`), CloudWatch Logs, Secrets Manager and
  SQS plus the free S3 gateway endpoint would move AWS-API traffic off NAT;
  OpenAI still needs NAT or an egress proxy.

### Security group rules

| SG | Ingress | Egress |
|----|---------|--------|
| `alb` | 80 and 443 from CloudFront managed prefix list `com.amazonaws.global.cloudfront.origin-facing` | 8080 to `backend` SG |
| `backend` | 8080 from `alb` SG | 3306 to `rds` SG; 6379 to `redis` SG (if enabled); 443 to `0.0.0.0/0` (NAT); 53 UDP/TCP to VPC CIDR |
| `rds` | 3306 from `backend` SG and `db_init` SG | none |
| `redis` | 6379 from `backend` SG | none |
| `db_init` | none | 3306 to `rds` SG; 443 to `0.0.0.0/0` (NAT); 53 UDP/TCP to VPC CIDR |

## 4. Request path and the design decisions behind it

### 4.1 One origin in the browser

The SPA is built with `VITE_API_BASE_URL=/` (same as the Docker image), so it
calls `/api/...` on its own CloudFront domain. CloudFront has two behaviors:

| Path | Origin | Cache policy | Origin request policy | Function |
|------|--------|--------------|-----------------------|----------|
| `/api/*` | ALB (`alb-api`) | `Managed-CachingDisabled` (`4135ea2d-...`) | `Managed-AllViewerExceptHostHeader` (`b689b0a8-...`) | none |
| default | S3 via OAC (`s3-frontend`) | `Managed-CachingOptimized` (`658327ea-...`) | - | SPA rewrite (`viewer-request`) + `Managed-SecurityHeadersPolicy` (`67f7725c-...`) |

- `Authorization`, `Origin`, `Idempotency-Key`, cookies and JSON bodies reach
  the backend because the origin request policy forwards all viewer headers
  except `Host`, which CloudFront sets to the origin domain (ALB DNS name or
  `api_domain`).
- `Managed-CachingDisabled` guarantees authenticated API responses are never
  cached at the edge.

### 4.2 SPA fallback without `custom_error_response`

`custom_error_response` is distribution-wide in CloudFront: mapping `403` to
`/index.html` would also rewrite the backend's legitimate `403` responses
(role checks, CORS rejections) from `/api/*`. Instead a small
`cloudfront-js-2.0` viewer-request function on the **default behavior only**
rewrites any extensionless path (`/`, `/login`, `/chats/42`) to `/index.html`;
paths containing a dot (`/assets/index-abc123.js`, `/favicon.svg`) pass
through unchanged. The S3 bucket remains private and the API keeps its real
status codes.

### 4.3 CORS through CloudFront -> ALB (the Phase 9 lesson again)

Spring's `CorsFilter` compares the `Origin` header with the URL derived from
the request's `Host` header. Browsers send `Origin: https://<cloudfront-domain>`
on same-origin POSTs, CloudFront forwards that header, but the ALB sees
`Host: <alb-dns-name>` (or `api_domain`). Spring therefore classifies the
request as cross-origin and rejects it with `403 Invalid CORS request` unless
`CORS_ALLOWED_ORIGINS` contains the public CloudFront origin.

`locals.tf` builds `CORS_ALLOWED_ORIGINS` from the CloudFront distribution
domain name (and `https://<app_domain>` when a custom domain is configured).
This is the cloud equivalent of the nginx `Host $http_host` fix from Phase 9.

### 4.4 Locking down the ALB origin

Two independent layers keep the ALB private even though it sits in public
subnets (needed for CloudFront origins):

1. **Security group**: port 80/443 accept only the AWS-managed CloudFront
   origin-facing prefix list. Requests from any other IP are dropped.
2. **Shared secret header**: both listeners default to a fixed `403 Forbidden`;
   only a listener rule matching the random `X-Origin-Verify` header forwards to
   the target group. CloudFront adds that header on every origin request, so
   even a request from a CloudFront IP without the header gets `403`.

### 4.5 Health checks: liveness vs readiness

| Probe | Endpoint | What it checks | Where it is used |
|-------|----------|----------------|------------------|
| Container liveness | `GET /api/health` | JVM + HTTP stack only; never touches MySQL/Redis | ECS container `healthCheck` (`wget`, 30 s interval, 45 s start period) |
| ALB readiness | `GET /actuator/health` | `db` + `redis` health indicators (HTTP 200 only when UP) | Target group health check (15 s interval, 2 healthy / 3 unhealthy, 200 matcher) |
| Startup grace | - | Spring Boot ~20-30 s start | ECS `health_check_grace_period_seconds = 60`, container `startPeriod = 45` |

When `enable_elasticache = false` the task sets
`MANAGEMENT_HEALTH_REDIS_ENABLED=false`, so a missing cache (which the app
deliberately survives, Phase 6 fail-open) does not mark tasks unhealthy and
take the service down.

### 4.6 Timeout budget

End-to-end worst case for `POST /api/chats/{id}/messages`:
SPA axios timeout **60 s**; CloudFront origin read timeout **60 s**; ALB idle
timeout **65 s**; backend OpenAI connect **5 s** / read **30 s** / **2** retries
with backoff (Resilience4j). The ALB sits slightly above CloudFront and
CloudFront equals the browser timeout, so the layer closest to the user
decides first and the backend does not get cut off prematurely.

## 5. Data tier

### 5.1 RDS MySQL 8.4

- Private DB subnets, `publicly_accessible = false`, security group only from
  `backend` and `db_init`.
- Storage: gp3 20 GiB, encrypted at rest (AWS-managed `aws/rds` key),
  autoscaling up to 100 GiB.
- Backups: automated daily backups in the `03:00-04:00` UTC window, retention
  7 days (`db_backup_retention_days`), tags copied to snapshots; point-in-time
  recovery covers the retention window.
- Maintenance window Sunday `04:30-05:30` UTC; `auto_minor_version_upgrade`.
- Master password: `manage_master_user_password = true` - RDS creates,
  stores and rotates the password in a Secrets Manager secret. No database
  password exists in Terraform code, the task definition, or Terraform state.
- `multi_az = false` by default for cost (set `true` in production: synchronous
  standby, automatic failover, roughly double the instance cost).
- `deletion_protection = false`, `skip_final_snapshot = true` by default so the
  demo can be destroyed cleanly; flip both in production.
- Database `ai_chatbot` is created by RDS (`db_name`); tables come from
  `schema.sql` via the `db-init` task.

### 5.2 Schema bootstrap (`db-init` task)

The local stack mounts `schema.sql` into the MySQL container's init directory,
but RDS has no such hook, and Hibernate runs with `ddl-auto=validate` (the SQL
file stays the single source of truth).

`db_init.tf` defines a one-off Fargate task:

- image `public.ecr.aws/docker/library/mysql:8.4` (ships the `mysql` client and `sh`),
- command: `sh -c "mysql ... <<'SCHEMA_EOF' <schema.sql> SCHEMA_EOF"`
  (quoted heredoc, no shell expansion of the SQL),
- `DB_HOST`/`DB_NAME`/`DB_USERNAME` as environment, `DB_PASSWORD` from the
  RDS-managed secret,
- private app subnets + `db_init` security group, logs to
  `/aws/ecs/<prefix>/db-init`,
- idempotent because every statement is `CREATE TABLE IF NOT EXISTS`.

Run it once after `terraform apply` with the command from
`terraform output -raw db_bootstrap_command` (section 10.5).

### 5.3 ElastiCache Redis (optional)

Single-node `cache.t4g.micro` Redis in the isolated DB subnets, reachable on
6379 only from the backend SG, at-rest encryption on (in-transit TLS off for
the demo; enabling it requires a truststore in the backend), 1-day snapshot
retention. Disable with `-var enable_elasticache=false` to save ~$12/month;
the chat-list cache and per-user send limit fail open to MySQL and the Redis
health indicator is turned off.

### 5.4 Usage analytics queue

`USAGE_ANALYTICS_SQS_ENABLED=true` and `USAGE_ANALYTICS_QUEUE_URL` point the
Phase 6 `SqsUsageEventPublisher` at the `usage` queue. The task role is allowed
`sqs:SendMessage` on that queue only (AWS SDK default credential chain picks up
the task role). Since Phase 13 the same role can also `cloudwatch:PutMetricData`
for the `AiChatbot/<prefix>` namespace only (section 8). Failures to consume by
a future worker go to `usage-dlq` after 5 receives.

## 6. Compute (ECS Fargate) and delivery

### 6.1 ECR and task definition

- `ai-chatbot-<env>-backend` repository, scan on push, keep 10 images, AES256.
- Fargate task: **0.5 vCPU / 1024 MiB** (`task_cpu = 512`, `task_memory = 1024`);
  the image entrypoint sets `-XX:MaxRAMPercentage=75.0`, so the heap scales
  with the task size (~768 MiB heap).
- Environment vs secrets:
  - plain environment: `SERVER_PORT`, `DB_URL` (with `sslMode=REQUIRED`),
    `DB_USERNAME`, `JPA_DDL_AUTO=validate`, Hikari timeouts/pool,
    `REDIS_HOST/PORT/...`, `MANAGEMENT_HEALTH_REDIS_ENABLED`, OpenAI model and
    timeouts, `JWT_EXPIRATION`, `CORS_ALLOWED_ORIGINS`,
    `USAGE_ANALYTICS_*`, `AWS_REGION`, `LOG_LEVEL_APP=INFO`,
    `IDEMPOTENCY_RETENTION`, `CLOUDWATCH_METRICS_ENABLED=true`,
    `CLOUDWATCH_METRICS_NAMESPACE=AiChatbot/<prefix>`,
    `CLOUDWATCH_METRICS_STEP=1m`.
  - injected secrets: `DB_PASSWORD` (RDS secret, JSON key `password`),
    `OPENAI_API_KEY`, `JWT_SECRET`.
- Logs: `awslogs` driver to `/aws/ecs/<prefix>/backend` (14-day retention).
- Health: container liveness `/api/health`; ALB readiness `/actuator/health`.

### 6.2 Service, deployments and Auto Scaling

- One service in the private app subnets (`assign_public_ip = false`) behind
  the ALB target group on port 8080.
- Rolling deployment: `deployment_minimum_healthy_percent = 100`,
  `deployment_maximum_percent = 200` (a new task becomes healthy before an
  old one is drained), `deregistration_delay = 30` s, `stopTimeout = 30` s
  (Spring Boot handles SIGTERM gracefully).
- Deployment circuit breaker enabled with rollback: a new task definition that
  never becomes healthy is rolled back automatically.
- `wait_for_steady_state = false` so the first `terraform apply` succeeds
  before the image and schema exist; wait manually with
  `aws ecs wait services-stable`.
- Application Auto Scaling target tracking on the ECS service:
  CPU target 60% and memory target 75%, min 1 / max 4 tasks
  (`min_capacity`, `max_capacity`), scale-out cooldown 60 s, scale-in 120 s.
  `desired_count` is ignored after creation because Auto Scaling owns it.
- Startup failure modes are visible in CloudWatch Logs: missing schema
  (Hibernate validation error), wrong secret/binding (no tables), bad
  `DB_URL`/SG (`Connection timed out`).

### 6.3 Frontend delivery (S3 + CloudFront)

- `frontend` build: Node 22, `npm ci`, `npm run build` with
  `VITE_API_BASE_URL=/`. Upload `dist/assets/*` (hashed, `Cache-Control:
  public,max-age=31536000,immutable`) and the rest (`index.html`,
  `favicon.svg`, `no-cache`) to the private bucket, then invalidate `/` and
  `/index.html`.
- S3 bucket blocks all public access and allows reads only from this
  distribution's OAC (`Principal: cloudfront.amazonaws.com`, condition on
  `AWS:SourceArn`), including `s3:ListBucket` so a missing file returns 404
  instead of 403.
- CloudFront certificate: default `*.cloudfront.net` in demo mode; when
  `app_domain`/`api_domain` + `acm_certificate_arn` are set, CloudFront uses
  the ACM certificate (must live in `us-east-1`) with TLS 1.2+ and SNI, and
  CloudFront -> ALB switches to HTTPS on `api_domain` (ALB listener 443 +
  HTTP->HTTPS 301). Route 53 alias records are created only when
  `route53_zone_id` is provided; otherwise create DNS records manually
  (CloudFront alias -> distribution domain, `api_domain` -> ALB alias).

## 7. IAM, secrets and security summary

| Item | Implementation |
|------|----------------|
| ECS execution role | `AmazonECSTaskExecutionRolePolicy` (ECR pull, CloudWatch Logs) + inline `secretsmanager:GetSecretValue` on exactly the OpenAI secret, JWT secret and RDS-managed secret |
| ECS task role | `sqs:SendMessage` on the usage queue and `cloudwatch:PutMetricData` conditioned on `cloudwatch:namespace = AiChatbot/<prefix>` (Phase 13); the running app has no DB or secret permissions |
| GitHub Actions deploy | `cicd.tf` (Phase 11): OIDC federation only (no static keys), trust pinned to `repo:<repo>:ref:refs/heads/main`; ECR push on the backend repo, `ecs:UpdateService` on the backend service ARN, S3 object RW/delete on the frontend bucket, CloudFront invalidation on this distribution |
| OpenAI key | Secrets Manager secret, injected by the ECS agent; placeholder `REPLACE_ME` until the operator puts the real key; `ignore_changes` stops Terraform from overwriting it |
| JWT secret | Generated 64-char random secret stored in Secrets Manager (not in image or task env) |
| DB password | RDS-managed secret, never handled by Terraform code |
| Network | 3-tier VPC, DB tier isolated; SGs least privilege; ALB only from CloudFront prefix list + shared-secret header; DB not publicly accessible |
| Data at rest | RDS encrypted, ElastiCache at-rest encrypted, S3 SSE-S3, SQS SSE-SQS, ECR AES256, CloudWatch Logs default encryption |
| Data in transit | Browser <-> CloudFront HTTPS (TLS 1.2+ with ACM; default cert is HTTPS too), CloudFront <-> ALB HTTPS when custom domain configured, backend <-> RDS `sslMode=REQUIRED`, OpenAI HTTPS |
| Frontend bucket | Public access blocked, ACLs disabled, readable only through OAC |
| Secrets in images | None: images contain no `OPENAI_API_KEY`, `JWT_SECRET` or DB password |

**Production hardening checklist (not enabled by default to keep cost/scope down):**
custom domain + ACM cert (enables HTTPS to the ALB), `enable_elasticache`
with in-transit TLS + truststore, Multi-AZ RDS + deletion protection + final
snapshot, `single_nat_gateway = false`, per-AZ NAT, interface VPC endpoints,
KMS customer-managed keys, RDS parameter group with `require_secure_transport`
and `rds.force_ssl`, ECR immutable tags, `secret_recovery_window_days >= 7`,
remote Terraform state with encryption/locking, AWS WAF on CloudFront, VPC
Flow Logs, CloudTrail, GuardDuty, ALB access logs already enabled.

Note: Terraform state contains the generated JWT secret and the ALB verify
header value (OpenAI key is not in state because it is updated out-of-band).
Local state is git-ignored; use the S3 backend example for team use.

## 8. Observability

**Logs and correlation (Phase 13).** `/aws/ecs/<prefix>/backend` and
`/aws/ecs/<prefix>/db-init` (14-day retention), RDS error + slowquery exports,
Container Insights on the ECS cluster, ALB access logs to the private logs
bucket under `alb/` (90 days). Every request passes through
`RequestLoggingFilter` (`Ordered.HIGHEST_PRECEDENCE`): it accepts a safe
`X-Request-Id` (`[A-Za-z0-9._-]{8,64}`) or generates a UUID, echoes it on the
response, puts it into the SLF4J MDC, and the Logback pattern
`%5p [%X{requestId:-}]` stamps every line of that request. Each request logs
`METHOD PATH -> status in N ms` (health probes at DEBUG); headers, query
strings and bodies are never logged. In AWS `LOG_LEVEL_APP=INFO`.

**Application metrics (Phase 13).** `observability/ChatbotMetrics` registers
Micrometer meters on the composite registry, all under `chatbot.*`:

- counters: `chatbot.messages.sent`, `chatbot.tokens.prompt`,
  `chatbot.tokens.completion`, `chatbot.messages.replayed`,
  `chatbot.idempotency.conflicts`, `chatbot.send.rate_limited`,
  `chatbot.cache.hits/misses/errors`, `chatbot.rate_limiter.fail_open`,
  `chatbot.ai.calls` tagged `outcome` (`success`, `error`, `circuit_open`,
  `bulkhead_full`, `rate_limited`);
- timer: `chatbot.ai.latency` (successful provider calls).

They are exposed at `/actuator/metrics` and `/actuator/prometheus` (both
`ROLE_ADMIN` only; `/actuator/health` and `/actuator/info` are public) and,
with `CLOUDWATCH_METRICS_ENABLED=true` (set in the task definition),
exported by the `CloudWatchMeterRegistry` from `config/CloudWatchMetricsConfig`
to the custom namespace `AiChatbot/<prefix>`. A `MeterFilter` allows only
`chatbot.*` meters, so JVM/Tomcat/Hikari meters never leave the JVM; the
export step is clamped to >= 1 minute. Naming: counter `chatbot.x` ->
`chatbot.x.count`, timer `chatbot.y` -> `chatbot.y.count/.sum/.avg/.max`
(milliseconds). Full catalog: [`docs/monitoring/README.md`](../monitoring/README.md).

**Error metric.** Log metric filter `<prefix>-backend-errors` (pattern `ERROR`)
on the backend log group increments `BackendErrors` in the same
`AiChatbot/<prefix>` namespace; the `ERROR` lines are the unexpected
exceptions logged by `GlobalExceptionHandler.handleUnexpected` and the
filter's logs.

| Alarm (`<prefix>-...`) | Metric / dimension | Trigger |
|-------|--------|---------|
| `alb-elb-5xx` | `AWS/ApplicationELB HTTPCode_ELB_5XX_Count` (per ALB) | > 5 in 1 min for 5 min (no healthy target, listener problem) |
| `alb-target-5xx` | `AWS/ApplicationELB HTTPCode_Target_5XX_Count` (per ALB) | > 10 in 1 min for 5 min (AI 5xx, DB outage) |
| `unhealthy-hosts` | `AWS/ApplicationELB UnHealthyHostCount` (ALB + target group) | >= 1 for 2 min (readiness failing) |
| `backend-errors` | custom `BackendErrors` (ERROR log filter) | Sum >= 1 in 5 min |
| `ecs-cpu-high` | `AWS/ECS CPUUtilization` (cluster, service) | > 85% avg for 10 min |
| `ecs-memory-high` | `AWS/ECS MemoryUtilization` (cluster, service) | > 85% avg for 10 min |
| `rds-cpu-high` | `AWS/RDS CPUUtilization` | > 80% avg for 10 min |
| `rds-connections-high` | `AWS/RDS DatabaseConnections` | > `rds_connections_alarm_threshold` (default 60) avg for 10 min |
| `rds-free-storage-low` | `AWS/RDS FreeStorageSpace` | < 2 GiB |
| `ai-provider-errors` | custom `chatbot.ai.calls.count`, `outcome=error` | Sum > 5 in 5 min for 10 min |
| `ai-circuit-open` | custom `chatbot.ai.calls.count`, `outcome=circuit_open` | Sum >= 1 in 1 min for 3 min |
| `redis-cache-errors` (ElastiCache only) | custom `chatbot.cache.errors.count` | Sum > 5 in 5 min |
| `redis-cpu-high` (ElastiCache only) | `AWS/ElastiCache CPUUtilization` (replication group) | > 80% avg for 10 min |
| `usage-dlq-not-empty` | `AWS/SQS ApproximateNumberOfMessagesVisible` (`usage-dlq`) | Max >= 1 in 5 min |

That is 14 alarms with ElastiCache and 12 with `enable_elasticache=false` (the
two Redis alarms are not created). All alarms publish to the SNS topic
`ai-chatbot-<env>-alarms`; an email subscription is created for `alert_email`.
**Confirm the subscription** from the inbox before relying on it.
`treat_missing_data = notBreaching` avoids false alarms before metrics exist.

**Dashboard.** `dashboard.tf` creates `ai-chatbot-<env>-overview`
(`terraform output -raw cloudwatch_dashboard_url`): row 0 ALB requests / 4xx /
5xx and target response time avg + p95; row 1 ECS CPU/memory with the
scaling targets, Running/Desired/Pending tasks, `BackendErrors`; row 2
messages / replays / 429s / 409s and AI calls by outcome; row 3 AI latency
avg/max, cache hits/misses/errors + fail-open, token usage; row 4 RDS
CPU/connections and free storage/memory; row 5 SQS usage + DLQ (Redis
CPU/connections when enabled); row 6 recent ERROR lines via Logs Insights.

**Runbooks.** [`docs/operations/incident-playbook.md`](../operations/incident-playbook.md)
maps every alarm to diagnose / mitigate / verify / prevent steps plus a Logs
Insights query library.

## 9. Cost estimate (us-east-1 list prices, demo defaults)

Approximate, pay-as-you-go, 730 hours/month; prices change - check the AWS
pricing calculator. OpenAI API usage is billed separately by OpenAI.

| Item | Configuration | Approx. monthly |
|------|---------------|-----------------|
| NAT gateway | 1 gateway ($0.045/h) + light data processing | ~$33 |
| Application Load Balancer | $0.0225/h + LCU | ~$17-20 |
| ECS Fargate | 1 task x 0.5 vCPU / 1 GiB (24/7) | ~$18 |
| RDS MySQL | db.t4g.micro, single-AZ, 20 GiB gp3 | ~$14 |
| ElastiCache Redis | cache.t4g.micro, single node (optional) | ~$12 |
| S3 + CloudFront | small static site, PriceClass_100 | ~$1-2 |
| ECR | ~0.2 GB stored | < $0.10 |
| CloudWatch | logs (~14-day retention), 2 log groups, 14 alarms (first 10 free), 1 dashboard ($3), ~15 custom metrics (first 10 free at $0.30 each), PutMetricData requests | ~$6-8 |
| Secrets Manager | 3 secrets | ~$1.20 |
| SQS, SNS email, Budgets | free tier / negligible | ~$0 |
| Route 53 (optional) | hosted zone + queries | ~$0.50 |
| **Total (demo defaults)** | | **~$100-111 / month** |
| **Without ElastiCache** | `enable_elasticache=false` | **~$88-99 / month** |

Production profile (`desired_count=2`, Multi-AZ RDS, 2 NAT gateways,
`db.r6g.large` or larger, ElastiCache multi-AZ, custom domain) is roughly
**$250-350/month** before OpenAI usage. The NAT gateway and ALB are the
largest fixed costs of the demo; `terraform destroy` after testing (section
11) is the intended way to keep the project free.

## 10. Deploy runbook (requires an AWS account)

Prerequisites: AWS CLI v2 configured (`aws sts get-caller-identity` works),
Terraform 1.9+ on PATH (or use the Docker image), Docker Desktop, Node 22 and
an OpenAI API key. Commands are PowerShell from the repo root.

### 10.1 Configure and apply

```powershell
Set-Location infra\terraform
Copy-Item terraform.tfvars.example terraform.tfvars
# Edit terraform.tfvars: set alert_email (required), check region/names/costs.
terraform init
terraform validate
terraform plan  -var-file=terraform.tfvars   # review: ~85 resources, first apply 15-25 min
terraform apply -var-file=terraform.tfvars
Set-Location ..\..
```

Confirm the SNS subscription email sent to `alert_email` (click the link).

### 10.2 Store the OpenAI key

```powershell
$SecretArn = terraform -chdir=infra/terraform output -raw openai_secret_arn
aws secretsmanager put-secret-value --secret-id $SecretArn --secret-string "sk-your-key"
```

### 10.3 Create the schema (`db-init` task)

```powershell
# Print the exact aws ecs run-task command (contains subnet/SG IDs):
terraform -chdir=infra/terraform output -raw db_bootstrap_command
# Run the printed command, e.g.:
aws ecs run-task --region us-east-1 --cluster ai-chatbot-dev-cluster `
  --launch-type FARGATE --task-definition ai-chatbot-dev-db-init `
  --network-configuration "awsvpcConfiguration={subnets=[subnet-aaa,subnet-bbb],securityGroups=[sg-xxx],assignPublicIp=DISABLED}"
```

Wait for the task to stop and confirm `exitCode = 0`; logs are in
`/aws/ecs/ai-chatbot-dev/db-init`:

```powershell
aws logs tail /aws/ecs/ai-chatbot-dev/db-init --follow --region us-east-1
```

Re-running is safe (`CREATE TABLE IF NOT EXISTS`). Without the schema the
backend fails at startup with Hibernate validation errors and the ALB target
stays unhealthy.

### 10.4 Build, push and deploy the backend

```powershell
$EcrUrl = terraform -chdir=infra/terraform output -raw ecr_repository_url
$Registry = ($EcrUrl -split "/")[0]
aws ecr get-login-password --region us-east-1 | docker login --username AWS --password-stdin $Registry
docker build --platform linux/amd64 -t "${EcrUrl}:latest" backend
docker push "${EcrUrl}:latest"

# The service is already pointing at :latest; force a fresh deployment:
aws ecs update-service --cluster ai-chatbot-dev-cluster --service ai-chatbot-dev-backend --force-new-deployment --region us-east-1
aws ecs wait services-stable --cluster ai-chatbot-dev-cluster --services ai-chatbot-dev-backend --region us-east-1
```

For an immutable release, build with a SHA tag and apply with
`terraform apply -var-file=terraform.tfvars -var="backend_image_tag=<sha>"`.
The Phase 11 CD workflow pushes each image with both `:<sha>` and `:latest` tags
and keeps the task definition on `:latest`, so this Terraform flag remains the
optional immutable-release path.

### 10.5 Build, upload the frontend and invalidate CloudFront

```powershell
$env:VITE_API_BASE_URL = "/"
Set-Location frontend
npm ci
npm run build
Set-Location ..
Remove-Item Env:VITE_API_BASE_URL

$Bucket = terraform -chdir=infra/terraform output -raw frontend_bucket_name
$DistId = terraform -chdir=infra/terraform output -raw cloudfront_distribution_id
aws s3 sync frontend/dist/assets "s3://$Bucket/assets" --cache-control "public,max-age=31536000,immutable"
aws s3 sync frontend/dist "s3://$Bucket" --delete --exclude "assets/*" --cache-control "no-cache"
aws cloudfront create-invalidation --distribution-id $DistId --paths "/" "/index.html"
```

### 10.6 Verify

```powershell
$AppUrl = terraform -chdir=infra/terraform output -raw frontend_url
curl.exe -i "$AppUrl/api/health"                  # 200 {"status":"UP",...}
curl.exe -s -o NUL -w "%{http_code}`n" "$AppUrl/login"   # 200 (SPA fallback via CloudFront function)
```

Then in a browser: open `$AppUrl`, register, log in, create a chat, send a
message, reload and confirm the conversation persisted; check
`/aws/ecs/ai-chatbot-dev/backend` logs and the SQS queue receives usage
events (`aws sqs get-queue-attributes --queue-url <url> --attribute-names
ApproximateNumberOfMessages`). Also check the ALB DNS name directly returns
`403 Forbidden` (origin protection).

Phase 13 smoke checks: open the dashboard (`terraform -chdir=infra/terraform
output -raw cloudwatch_dashboard_url`) and confirm the `chatbot.*` widgets
move after a send; list alarms (`aws cloudwatch describe-alarms --state-value
ALARM --query "MetricAlarms[?starts_with(AlarmName,'ai-chatbot')].[AlarmName,StateValue]"`);
check a request log line and the response header:
`curl.exe -i "$AppUrl/api/health"` returns an `X-Request-Id` header and
`aws logs tail /aws/ecs/ai-chatbot-dev/backend --since 5m` shows
`... [<same-id>] /api/health -> 200 in N ms`. Note that CloudFront only routes
`/api/*` to the ALB; `/actuator/*` is not exposed through the public edge, so
the admin scrape (`/actuator/prometheus`, `/actuator/metrics`) is a task-local
call (or the local check in [`docs/monitoring/README.md`](../monitoring/README.md)).

### 10.7 Troubleshooting

| Symptom | Likely cause | Fix |
|---------|--------------|-----|
| ECS task stops: `ResourceInitializationError` / secret fetch | Execution role missing secret permission or secret ARN wrong | `terraform apply` again; inspect the execution role policy |
| Task stops: Hibernate `Table not found` | `db-init` not run yet | Run 10.3 |
| Task stops / unhealthy: DB connection timeout | Wrong subnet/SG; RDS still creating | Check RDS status, `backend` SG egress 3306 -> `rds` SG |
| ALB target unhealthy, app logs show Redis connection errors | Redis unreachable/disabled mismatch | Set `enable_elasticache=false` (disables health indicator) or fix Redis SG/subnet |
| Browser `403 Invalid CORS request` on POST | Origin not in `CORS_ALLOWED_ORIGINS` | Access via the CloudFront/custom domain; re-apply so the env var matches |
| CloudFront returns `403` for all SPA paths | S3 bucket policy/OAC or wrong distribution | Re-apply; check bucket policy SourceArn |
| API `504` from CloudFront/ALB | Backend longer than 60 s (OpenAI retries) | Check backend logs/OpenAI status; timeouts in section 4.6 |
| `terraform apply` fails on ECS service | Usually missing ALB listener rule dependency or IAM | Re-run `terraform apply`; provider retries idempotently |
| `db-init` task fails with access denied | DB security group or RDS secret not yet propagated | Re-run the task after RDS is `available` |
| Alarm email never arrives | SNS email subscription not confirmed, or alarm is in `INSUFFICIENT_DATA` | Confirm the subscription from `alert_email`; check `aws cloudwatch describe-alarms` state |
| No `chatbot.*` metrics in CloudWatch | `CLOUDWATCH_METRICS_ENABLED` not `true`, task role missing `PutMetricData`, or no traffic yet | Check the task definition env, the `publish-app-metrics` policy, and the dashboard after a send; `notBreaching` hides missing data |
| AI/DB/Redis/cache alarms during an incident | See the matching runbook RB1-RB11 | Follow [`docs/operations/incident-playbook.md`](../operations/incident-playbook.md) |

## 11. Cleanup & budget alerts

### 11.1 Budget alerts (already created by Terraform)

`aws_budgets_budget.monthly` creates a monthly COST budget for
`monthly_budget_usd` (default 100 USD) covering the whole account, with email
notifications to `alert_email` at 50%, 80% and 100% actual spend plus 100%
forecasted. Budget data is refreshed a few times per day, so a budget alert
is a safety net, not a real-time kill switch - combine it with the CloudWatch
alarms and destroy the stack when you are done. You can add a cost filter on
tag `Project = ai-chatbot` later in the AWS console (or in `budget.tf`) now
that all resources carry the tag. All resources are also tagged
`Project`, `Environment`, `ManagedBy = terraform`.

### 11.2 Destroy the stack

With the default demo flags (`db_deletion_protection=false`,
`db_skip_final_snapshot=true`, `force_destroy_buckets=true`,
`enable_deletion_protection=false`, `secret_recovery_window_days=0`,
`force_delete` on ECR) a single command removes everything:

```powershell
terraform -chdir=infra/terraform destroy -var-file=terraform.tfvars
```

(With `-chdir`, relative paths such as `-var-file=terraform.tfvars` are
resolved inside `infra/terraform`.)

If you enabled production protections, override them on destroy (or flip them
back in `terraform.tfvars` first):

```powershell
terraform -chdir=infra/terraform destroy -var-file=terraform.tfvars `
  -var="db_deletion_protection=false" -var="db_skip_final_snapshot=true" `
  -var="force_destroy_buckets=true" -var="enable_deletion_protection=false" `
  -var="secret_recovery_window_days=0"
```

Notes:

- CloudFront deletion can take 10-20 minutes; RDS deletion takes a few
  minutes. The destroy command waits.
- `aws_db_instance` with `skip_final_snapshot=true` leaves **no** snapshot;
  change `db_skip_final_snapshot=false` if you want a final snapshot before
  deleting (then delete the snapshot manually afterwards).
- ECR `force_delete` removes the repository even with images; S3
  `force_destroy` empties both buckets.
- Secrets with recovery window 0 are deleted immediately; with a positive
  window they stay scheduled for deletion (and still count for name reuse until
  the window passes).
- Locally, delete the git-ignored `infra/terraform/.terraform/`,
  `terraform.tfstate*` (state contains the generated JWT secret and header
  secret) if you are completely done. Both are git-ignored.

### 11.3 Verify nothing is left behind

```powershell
# Everything tagged Project=ai-chatbot
aws resourcegroupstaggingapi get-resources --region us-east-1 `
  --tag-filters Key=Project,Values=ai-chatbot `
  --query "ResourceTagMappingList[].ResourceARN" --output table

# Quick spot checks
aws ecs list-clusters --region us-east-1
aws rds describe-db-instances --region us-east-1 --query "DBInstances[?contains(DBInstanceIdentifier,'ai-chatbot')].[DBInstanceIdentifier,DBInstanceStatus]"
aws elasticache describe-replication-groups --region us-east-1 --query "ReplicationGroups[?contains(ReplicationGroupId,'ai-chatbot')].ReplicationGroupId"
aws ec2 describe-nat-gateways --region us-east-1 --filter "Name=tag:Project,Values=ai-chatbot" --query "NatGateways[?State!='deleted'].[NatGatewayId,State]"
aws cloudfront list-distributions --query "DistributionList.Items[?Comment.contains(@,'ai-chatbot')].[Id,Comment]"
aws s3 ls | Select-String ai-chatbot
```

Also check the Billing / Cost Explorer page a day later (billing data lags)
and confirm the SNS email subscription/budget notifications stop. If you
created anything manually (e.g. a test ACM certificate or Route 53 hosted
zone outside Terraform), delete it by hand.

## 12. Local Docker Compose -> AWS mapping

| Local (Phase 9) | AWS (Phase 10) |
|-----------------|----------------|
| `mysql` container + `schema.sql` init | RDS MySQL in private DB subnets + one-off `db-init` ECS task |
| `redis` container | ElastiCache Redis (optional; app fails open) |
| `backend` container (compose healthcheck `/api/health`) | ECS Fargate task (container liveness `/api/health`, ALB readiness `/actuator/health`) |
| `frontend` nginx container serving `dist` + proxying `/api/` | S3 private bucket + CloudFront (OAC, SPA function) with `/api/*` behavior -> ALB |
| `docker-compose.yml` env from root `.env` | Secrets Manager for secrets + task definition environment for plain config |
| Docker network DNS `mysql` / `redis` / `backend` | VPC subnets + security groups + ALB target group; RDS/ElastiCache endpoints |
| `docker compose logs` | CloudWatch Logs log groups + Container Insights + alarms |
| `restart: unless-stopped` | ECS service desired count + deployment circuit breaker rollback + Auto Scaling |
| host port 3000 / 8080 | CloudFront domain (single HTTPS origin); ALB only reachable via CloudFront |

## 13. Verification done in this phase

- `infra/terraform/validate.sh` run in the official `hashicorp/terraform:1.9.8`
  image from the repo root:
  - `terraform fmt -check -recursive -diff` - clean.
  - `terraform init -backend=false` - AWS provider **6.75.0**, random provider
    **3.9.1** installed from the committed `.terraform.lock.hcl` (4 `h1:`
    checksums: both providers for `linux_amd64` and `windows_amd64`).
  - `terraform validate` - **Success! The configuration is valid.**
- Extra static checks on the evaluated configuration (`terraform console` +
  Node 24 + Git `sh`):
  - `local.db_init_script` evaluates to 4186 bytes with 4
    `CREATE TABLE IF NOT EXISTS` statements, the quoted `SCHEMA_EOF` heredoc is
    intact and the script passes `sh -n`.
  - The CloudFront SPA-rewrite function passes `node --check`.
- Static review of: private RDS (`publicly_accessible = false`), no public S3
  access, encrypted volumes/buckets/queues/repos, least-privilege SG rules
  (ALB only from the CloudFront prefix list), IAM scoped to the 3 secrets and
  the single SQS queue, `db-init` script generated from the same
  `backend/src/main/resources/db/schema.sql` used locally.
- **Not verified (needs a real AWS account, out of scope for this phase):**
  `terraform plan`/`apply` against AWS, live CloudFront/ALB/RDS behaviour,
  Route 53/ACM certificate issuance, AWS Budgets email delivery, and real
  OpenAI calls from Fargate. Run the section 10 runbook in a sandbox account
  and destroy with section 11 afterwards. Phase 11 adds the GitHub Actions
  pipelines (`.github/workflows/ci.yml`, `deploy.yml`) and `cicd.tf` (GitHub
  OIDC provider + least-privilege deploy role) that automate steps 10.4-10.5
  with OIDC instead of static AWS keys - see
  [`docs/cicd/README.md`](../cicd/README.md).

## 14. Phase 13 additions (monitoring & logging)

- `monitoring.tf`: ERROR log metric filter (`BackendErrors`), 9 new alarms on
  top of the 5 baseline alarms (14 total with ElastiCache), all to the same
  SNS topic; `dashboard.tf`: CloudWatch dashboard `<prefix>-overview`;
  `variables.tf`: `rds_connections_alarm_threshold`; `locals.tf`: task env
  `CLOUDWATCH_METRICS_ENABLED=true`, `CLOUDWATCH_METRICS_NAMESPACE=AiChatbot/<prefix>`,
  `CLOUDWATCH_METRICS_STEP=1m`; `iam.tf`: task role `cloudwatch:PutMetricData`
  scoped to that namespace; `outputs.tf`: `cloudwatch_dashboard_name`,
  `cloudwatch_dashboard_url`, `alarms_sns_topic_arn`, `metrics_namespace`,
  `backend_log_group_name`.
- Backend: `observability/ChatbotMetrics` + `RequestLoggingFilter`,
  `config/MonitoringProperties` + `CloudWatchMetricsConfig`, actuator exposure
  (`metrics`, `prometheus`, `loggers`) restricted to `ROLE_ADMIN`.
- Validated locally: `terraform fmt -check` + `terraform init -backend=false`
  + `terraform validate` in `hashicorp/terraform:1.9.8` -> `Success! The
  configuration is valid.`; backend `mvn -B test` -> 122 tests, 0 failures.
  **Still not verified live** (no AWS account): `PutMetricData` from Fargate,
  SNS email delivery, the rendered dashboard body and the log metric filter.
  Use the section 10.6 smoke checks after a sandbox deploy.
