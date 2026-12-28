# Phase 10 - AWS architecture (interview notes)

Phase 10 turns the local Docker Compose stack into a production AWS architecture described
as code in `infra/terraform/`: **CloudFront + private S3** for the React SPA, **ALB + ECS
Fargate + Application Auto Scaling** for Spring Boot, **RDS MySQL** (and optional
**ElastiCache Redis**) in isolated private subnets, **Secrets Manager** for credentials,
**CloudWatch** logs/alarms + **SNS** email, **AWS Budgets** cost alerts, and a **3-tier
VPC** with public / private-app / private-db subnets.

Key code and docs:

- `infra/terraform/*.tf` - 20 files: network, security groups, RDS, ElastiCache, secrets,
  SQS, ECR, IAM, S3, CloudFront, ALB, ECS, `db-init`, monitoring, budget, outputs
- `infra/terraform/.terraform.lock.hcl` - provider checksums (aws 6.75.0, random 3.9.1)
- `infra/terraform/validate.sh` - static check (`fmt`, `init -backend=false`, `validate`)
- `infra/terraform/terraform.tfvars.example`, `backend.tf.example`
- `docs/aws/README.md` - architecture, deploy runbook, cost estimate, cleanup

**Honesty note:** the configuration is statically validated and reviewed, but
`terraform apply` was **not** run (no AWS account/credentials in this build). Everything
below that only exists at apply time (ACM issuance, Route 53, live health checks) is
described as the intended behaviour, and `docs/aws/README.md` section 10 is the runbook to
verify it in a sandbox account.

---

## 1. Target architecture

```mermaid
flowchart TB
    U[Browser] -->|HTTPS| CF[CloudFront]
    CF -->|"/* static"| S3[(S3 frontend<br/>private + OAC)]
    CF -->|"/api/* no cache"| ALB[ALB in public subnets]
    subgraph VPC["VPC 10.20.0.0/16, 2 AZs"]
        subgraph PUB[public subnets]
            ALB
            NAT[NAT gateway]
        end
        subgraph APP[private-app subnets]
            ECS[ECS Fargate<br/>backend 1-4 tasks]
            DBINIT[db-init task]
        end
        subgraph DB[private-db subnets, no internet route]
            RDS[(RDS MySQL 8.4)]
            REDIS[(ElastiCache Redis optional)]
        end
    end
    ALB --> ECS
    ECS --> RDS
    ECS -.-> REDIS
    DBINIT --> RDS
    ECS -->|443 via NAT| OAI[OpenAI API]
    ECS -->|443 via NAT| SM[Secrets Manager]
    ECS -->|443 via NAT| ECR[ECR]
    ECS --> CW[CloudWatch Logs + alarms] --> SNS[SNS email]
    ECS -->|task role| SQS[SQS usage + DLQ]
    BUDGET[AWS Budgets] --> MAIL[alert_email]
```

Local Compose -> AWS mapping:

| Compose (Phase 9) | AWS (Phase 10) |
|-------------------|----------------|
| `mysql` + `schema.sql` init | RDS MySQL (private) + one-off `db-init` ECS task |
| `redis` | ElastiCache Redis (optional, fail-open) |
| `backend` container | ECS Fargate service behind ALB, container Insights, Auto Scaling |
| `frontend` nginx serving `dist` + `/api` proxy | S3 + CloudFront (OAC, SPA rewrite function, `/api/*` -> ALB) |
| `.env` | Secrets Manager (secrets) + task definition environment (config) |
| Compose healthcheck `/api/health` | container liveness `/api/health`; ALB readiness `/actuator/health` |

## 2. Network: a real 3-tier VPC

| Tier | CIDR (2 AZs) | Route | Contents |
|------|--------------|-------|----------|
| public | `10.20.0/24`, `10.20.1.0/24` | IGW | ALB, NAT gateway |
| private-app | `10.20.10.0/24`, `10.20.11.0/24` | NAT (for 443) | ECS tasks, db-init task |
| private-db | `10.20.20.0/24`, `10.20.21.0/24` | **none** (isolated) | RDS, ElastiCache |

- Subnets come from `cidrsubnet(var.vpc_cidr, 8, offset)` - a `/16` split into `/24`s:
  offsets 0-1 public, 10-11 app, 20-21 db, one per AZ. Changing the VPC CIDR re-addresses
  everything consistently.
- **Private app tasks still need internet egress** for OpenAI, ECR, CloudWatch Logs,
  Secrets Manager and SQS, which is what the NAT gateway is for. Security groups allow 443
  out plus DNS (53 UDP/TCP) to the VPC resolver; without the DNS rule the AWS SDK cannot
  resolve `api.openai.com` or the service endpoints.
- **The database tier has no default route at all.** Even if someone opened a security
  group, RDS/Redis cannot initiate outbound traffic - defence in depth on top of SG rules.
- `single_nat_gateway = true` by default (~$33/month instead of ~$66). Trade-off: one NAT
  is a shared failure point for egress across AZs; production sets it to `false`.
- Cost optimisation left as a named follow-up: interface VPC endpoints (ECR, Logs,
  Secrets Manager, SQS) + the free S3 gateway endpoint would take AWS API traffic off NAT.

### 2.1 Security groups (least privilege, explicit rule resources)

| SG | Ingress | Egress |
|----|---------|--------|
| `alb` | 80/443 from the AWS-managed CloudFront prefix list only | 8080 to `backend` SG |
| `backend` | 8080 from `alb` SG | 3306 to `rds` SG; 6379 to `redis` SG; 443 to world (NAT); 53 to VPC |
| `rds` | 3306 from `backend` and `db_init` SGs | none |
| `redis` | 6379 from `backend` SG | none |
| `db_init` | none | 3306 to `rds` SG; 443 to world (NAT); 53 to VPC |

- Rules are separate `aws_vpc_security_group_ingress_rule` / `egress_rule` resources (not
  inline `ingress`/`egress` blocks) to avoid the classic "inline block wipes rules added
  by other resources" conflict, and referencing another SG by `referenced_security_group_id`
  keeps rules correct when SG IDs change.
- RDS references **security groups**, never CIDR ranges: only the backend service and the
  one-off db-init task can reach MySQL.

## 3. Request path: one public origin

```
Browser -> CloudFront (HTTPS)
            |-- /*        -> S3 (OAC) with viewer-request SPA rewrite function
            |-- /api/*    -> ALB (custom header X-Origin-Verify) -> ECS target group :8080
```

### 3.1 Why the browser talks only to CloudFront

- One HTTPS origin for SPA and API: the SPA is built with `VITE_API_BASE_URL=/` (same as
  the Docker image), so all requests are same-origin from the browser's point of view.
- No CORS preflight, one certificate, no mixed content, and the ALB can be locked down.

### 3.2 S3 + OAC and the SPA fallback

- The bucket blocks all public access, has ACLs disabled (`BucketOwnerEnforced`),
  versioning on, SSE-S3, and a bucket policy that allows only
  `cloudfront.amazonaws.com` with `AWS:SourceArn = <this distribution>` to `GetObject` on
  `bucket/*` and `ListBucket` on the bucket.
- Why `ListBucket` matters: without it, a missing key returns **403** (no permission to
  even evaluate existence) instead of **404**.
- **SPA rewrite with a CloudFront Function instead of `custom_error_response`.**
  `custom_error_response` is distribution-wide: mapping 403/404 to `/index.html` would also
  rewrite the API's legitimate 401/403/404 responses coming from `/api/*`. The
  `cloudfront-js-2.0` viewer-request function runs only on the default behavior: a URI
  ending in `/` gets `index.html` appended; an extensionless URI (`/login`, `/chats/42`)
  becomes `/index.html`; anything with a dot (`/assets/index-abc.js`, `/favicon.svg`) passes
  through untouched. Real 403/404 from the backend survive.

### 3.3 Two behaviors

| Path | Origin | Cache policy | Origin request policy |
|------|--------|--------------|-----------------------|
| `/api/*` | ALB | Managed-CachingDisabled (`4135ea2d-...`) | Managed-AllViewerExceptHostHeader (`b689b0a8-...`) |
| default | S3 via OAC | Managed-CachingOptimized (`658327ea-...`) | - (+ SecurityHeadersPolicy, SPA function) |

`Managed-CachingDisabled` guarantees authenticated responses are never cached, and
`AllViewerExceptHostHeader` forwards `Authorization`, `Origin`, `Idempotency-Key`, cookies
and bodies while letting CloudFront set `Host` to the origin domain (ALB DNS name or
`api_domain`).

### 3.4 CORS: the Phase 9 lesson in the cloud

Spring's `CorsFilter` compares `Origin` with the URL derived from `Host`. Through
CloudFront the browser sends `Origin: https://<cloudfront-domain>` while the ALB sees
`Host: <alb-dns-name>` (or `api_domain`), so Spring treats same-origin POSTs as
cross-origin and returns **`403 Invalid CORS request`** unless the CloudFront origin is
whitelisted. `locals.tf` computes `CORS_ALLOWED_ORIGINS` from the CloudFront distribution
domain (plus `https://<app_domain>` when configured).

Why not forward the original `Host`? Switching the origin request policy to
`Managed-AllViewer` (which forwards the viewer's `Host` instead of rewriting it) is the
cloud equivalent of nginx `$http_host` and would also make Spring see the public origin,
but it couples the backend's URL handling to the edge host and complicates a later
custom `api_domain`. Computing `CORS_ALLOWED_ORIGINS` from the distribution domain (plus
`https://<app_domain>` when set) keeps the backend configuration explicit and reviewable
in the task definition, and it is exactly the list the app already consumes.

### 3.5 Locking down the ALB origin

The ALB must be public (CloudFront origins are reached over the internet), so it is
protected in two layers:

1. **SG**: ingress 80/443 only from the CloudFront managed prefix list
   `com.amazonaws.global.cloudfront.origin-facing` (resolved at plan time via
   `data.aws_ec2_managed_prefix_list`).
2. **Shared secret header**: every listener's default action is a fixed `403 Forbidden`;
   a listener rule matches `X-Origin-Verify = <random 32 chars>` and forwards to the
   target group. CloudFront adds that header on every origin request. Even a request from
   a CloudFront IP without the header gets 403.

The random value lives in Terraform state (git-ignored; remote state with encryption is
the production answer).

### 3.6 Timeout budget

```
axios timeout 60s >= CloudFront origin_read_timeout 60s > ALB idle_timeout 65s > backend OpenAI 5s connect / 30s read x2 retries
```

Aligning the layers matters: if the ALB idle timeout were the default 60s and CloudFront
higher, the ALB would cut a long AI call first with a 504; if CloudFront were below axios,
the browser would see a CloudFront error page instead of the backend's JSON error. The
layer closest to the user decides first.

## 4. Compute: ECS Fargate, ALB, Auto Scaling

- **ECR**: `ai-chatbot-<env>-backend`, scan on push, lifecycle keep last 10, AES256,
  `force_delete` for clean destroy.
- **Task definition**: Fargate 0.5 vCPU / 1024 MiB default. The image entrypoint uses
  `-XX:MaxRAMPercentage=75.0` so the heap scales with the task size (a Phase 9 design
  choice paying off).
- **Config vs secrets**: plain `environment` entries for every setting from
  `application.yml` (DB URL with `sslMode=REQUIRED`, Hikari, Redis, OpenAI model/timeouts,
  CORS, SQS, log level, `IDEMPOTENCY_RETENTION`); `secrets` pulls `DB_PASSWORD`
  (RDS-managed secret JSON key `password`), `OPENAI_API_KEY`, `JWT_SECRET` from Secrets
  Manager via the execution role.
- **Logging**: `awslogs` to `/aws/ecs/<prefix>/backend` (14-day retention).
- **Health**:
  - container `healthCheck` = `wget /api/health` (liveness; never touches MySQL/Redis);
  - ALB target group health check = `/actuator/health` (readiness; includes `db` + `redis`
    indicators).
  - When `enable_elasticache = false`, the task sets `MANAGEMENT_HEALTH_REDIS_ENABLED=false`
    so the missing optional cache does not mark every task unhealthy (fail-open design from
    Phase 6).
- **Service**: private app subnets, `assign_public_ip = false`, rolling deployment
  100%/200% (`deployment_minimum_healthy_percent/maximum_percent`), deregistration delay
  30s, `stopTimeout = 30` so Spring Boot drains in-flight requests on SIGTERM, deployment
  circuit breaker with rollback (a bad image never replaces healthy tasks),
  `wait_for_steady_state = false` so the first apply succeeds before an image exists.
- **Auto Scaling**: `aws_appautoscaling_target` (min/max tasks) + target tracking policies
  on ECS service CPU 60% and memory 75%, scale-out cooldown 60s / scale-in 120s.
  `desired_count` is in `lifecycle { ignore_changes }` because Auto Scaling owns it after
  creation.
- **ALB**: public subnets, idle timeout 65s, `drop_invalid_header_fields = true`, HTTP/2,
  access logs to the private logs bucket (90-day expiry). With `api_domain` +
  `acm_certificate_arn`, CloudFront -> ALB uses HTTPS (listener 443 + HTTP->HTTPS 301);
  otherwise HTTP 80. Target group `ip` type (required for Fargate `awsvpc`), port 8080,
  `/actuator/health`, 15s interval, 5s timeout, 2 healthy / 3 unhealthy, matcher 200.

## 5. Data tier

### 5.1 RDS MySQL 8.4

- Private DB subnets, `publicly_accessible = false`, SG only from `backend`/`db_init`.
- gp3 20 GiB, encrypted at rest, storage autoscaling to 100 GiB, 7-day automated backups
  (03:00-04:00 UTC), maintenance window, tags copied to snapshots, `auto_minor_version_upgrade`,
  error + slowquery logs exported to CloudWatch Logs.
- **RDS-managed master password**: `manage_master_user_password = true` makes RDS create
  and rotate the password in Secrets Manager. No DB password appears in Terraform code,
  variables, task definition, or state - the task definition interpolates the secret ARN
  with `:password::` so ECS injects the `password` JSON key.
- `db_name = "ai_chatbot"` creates the database itself; tables come from `schema.sql`.
- Demo flags (`multi_az=false`, `deletion_protection=false`, `skip_final_snapshot=true`)
  keep cost and destroy clean; production flips all three.

### 5.2 Schema bootstrap: the `db-init` task

Compose mounts `schema.sql` into MySQL's `/docker-entrypoint-initdb.d`; RDS has no such
hook, and Hibernate runs `ddl-auto=validate` (the SQL file is the single source of truth).
`db_init.tf` defines a one-off Fargate task with `public.ecr.aws/docker/library/mysql:8.4`
that feeds the file through a **quoted heredoc**:

```sh
mysql --protocol=TCP -h "$DB_HOST" -P 3306 -u "$DB_USERNAME" -p"$DB_PASSWORD" "$DB_NAME" <<'SCHEMA_EOF'
<contents of backend/src/main/resources/db/schema.sql>
SCHEMA_EOF
```

- Quoted delimiter: the SQL (which contains backticks in comments and `--` comments) is
  never shell-expanded.
- `DB_PASSWORD` comes from the RDS secret; `DB_HOST`/`DB_NAME`/`DB_USERNAME` are env vars.
- Idempotent (`CREATE TABLE IF NOT EXISTS`), so it can be re-run from the output command
  `terraform output -raw db_bootstrap_command`.
- Runs in private app subnets with the `db_init` SG; output in its own log group.

### 5.3 ElastiCache Redis (optional)

Single-node `cache.t4g.micro` Redis 7.1 in the isolated subnets, at-rest encryption,
reachable only from the backend SG. `enable_elasticache = false` saves ~$12/month; the app
degrades gracefully (cache miss + rate limiter fail-open) and the Redis health indicator is
disabled. In-transit TLS is left off for the demo (it needs a truststore in the JVM) and is
listed in the production hardening checklist.

### 5.4 SQS usage analytics

The Phase 6 `SqsUsageEventPublisher` is switched on with `USAGE_ANALYTICS_SQS_ENABLED=true`
and the queue URL. The ECS task role has only `sqs:SendMessage` on that queue; the AWS SDK
default credential chain picks up the task role automatically (no static keys anywhere in
the task). A DLQ with `maxReceiveCount = 5` catches poison events when a consumer is added.

## 6. Secrets and IAM

- **OpenAI key**: Secrets Manager secret created with placeholder `REPLACE_ME`, then
  updated out-of-band (`aws secretsmanager put-secret-value`). `lifecycle ignore_changes`
  on `secret_string` ensures a later `terraform apply` never overwrites the real key - and
  the key is never stored in Terraform state.
- **JWT secret**: `random_password` length 64 (no special chars because `JwtService`
  base64-or-UTF8-decodes it and requires >= 32 bytes), stored in Secrets Manager.
- **Two roles, not one**:
  - execution role: ECR pull + CloudWatch Logs (`AmazonECSTaskExecutionRolePolicy`) plus
    inline `secretsmanager:GetSecretValue` on exactly three secret ARNs;
  - task role: only `sqs:SendMessage` on the usage queue. The running application has no
    database or secrets-manager API permissions.
- S3 frontend bucket policy restricts to the distribution ARN; logs bucket policy allows
  only ELB log delivery.
- Data at rest: RDS encrypted, ElastiCache at rest, S3 SSE-S3, SQS SSE-SQS, ECR AES256.
- All resources carry `default_tags`: `Project`, `Environment`, `ManagedBy = terraform`,
  which enables cost allocation and `resourcegroupstaggingapi` cleanup checks.

## 7. Observability, cost control and cleanup

- CloudWatch Logs log groups with retention (default 14 days), Container Insights,
  ALB access logs, RDS error/slowquery exports.
- Five alarms to an SNS topic with an email subscription (`alert_email` is the only
  required variable; confirm the subscription email):
  ELB 5xx, target 5xx, unhealthy hosts, RDS CPU > 80%, RDS free storage < 2 GiB.
  `treat_missing_data = notBreaching` avoids noisy alarms before metrics exist.
- **AWS Budgets**: monthly COST budget (default $100) with email alerts at 50/80/100%
  actual + 100% forecasted. Budgets lag (refreshed a few times a day), so they are a safety
  net, not a kill switch.
- **Cost drivers (demo default ~$95-105/month)**: NAT gateway ~$33, ALB ~$17-20, Fargate
  ~$18, RDS ~$14, optional Redis ~$12. This is why the guide documents
  `terraform destroy` in detail and why the Terraform defaults disable protections that
  would block deletion (ECR `force_delete`, S3 `force_destroy`, `skip_final_snapshot`,
  secret recovery window 0).

## 8. Terraform design decisions

- **Single flat module** (20 small files grouped by concern) - this project deploys one
  stack; modules would add indirection without reuse. Splitting by concern keeps each file
  readable and reviewable.
- **`locals.tf` computes wiring** (`api_origin_domain`, `api_listener_arn`,
  `cors_allowed_origins`, `backend_environment`, `db_init_script`) so dependent resources
  agree on one value.
- **`schema.sql` is read directly from the backend resources folder** (`file(...)`), so the
  deployed schema cannot drift from the locally tested one.
- **Providers pinned with a lock file** covering `linux_amd64` + `windows_amd64`; a
  `terraform init` on either platform reuses the same tested checksums.
- **State**: local by default (git-ignored, contains the JWT + header secrets);
  `backend.tf.example` shows the S3 + DynamoDB (or `use_lockfile`) remote backend for team
  / CI use. GitHub Actions (Phase 11) will use OIDC, not static keys.

## 9. Verification

| Check | Result |
|-------|--------|
| `terraform fmt -check -recursive` | clean |
| `terraform init -backend=false` | aws 6.75.0, random 3.9.1 installed from the lock file |
| `terraform validate` | `Success! The configuration is valid.` |
| lock file | 4 `h1:` checksums (2 providers x linux_amd64 + windows_amd64) |
| `db_init_script` evaluated via `terraform console` | 4186 bytes, 4 `CREATE TABLE IF NOT EXISTS`, quoted heredoc intact, passes `sh -n` |
| CloudFront function JS | passes `node --check` |
| Static review | private RDS, no public S3, encryption everywhere, SG/IAM least privilege |

**Not verified (needs a real AWS account):** `terraform plan`/`apply`, live CloudFront/ALB
routing, ACM certificate validation, Route 53 records, SNS/Budget email delivery, real
OpenAI calls from Fargate. Those are the steps in `docs/aws/README.md` section 10.

## 10. Pitfalls checklist

- `custom_error_response` is distribution-wide - use a CloudFront Function on the SPA
  behavior instead so API errors keep their status codes.
- Reaching an ALB through CloudFront changes `Host`: add the public CloudFront origin to
  `CORS_ALLOWED_ORIGINS` (the cloud version of the nginx `$host` bug).
- Never expose an ALB publicly without a restriction: CloudFront prefix list SG + shared
  secret header, default listener action 403.
- ECS `awsvpc` target groups must use `target_type = "ip"`, not `instance`.
- Without `MANAGEMENT_HEALTH_REDIS_ENABLED=false` an intentionally disabled Redis makes
  `/actuator/health` DOWN and pulls every task out of rotation.
- Docker images are built on the host (`amd64` Mac/ARM included): build with
  `--platform linux/amd64` for Fargate x86.
- RDS has no init-script hook: apply `schema.sql` with a one-off task before the service
  can become healthy.
- Avoid `manage_master_user_password` alternatives that put passwords in `.tfvars`/state;
  let RDS own the secret.
- Keep the timeout chain ordered (browser >= CloudFront > ALB > backend provider timeout).
- Terraform state is sensitive (JWT/header secrets): ignore it in git and use a remote
  backend with encryption for teams.
- Budgets email is not instant; confirm the SNS subscription; destroy the demo stack when
  finished.

## 11. Q&A

**Q1. Why CloudFront in front of the ALB instead of exposing the ALB directly?**
One HTTPS origin for SPA and API (no CORS preflight, no mixed content), edge TLS and
caching for static assets, and the ALB can be restricted to CloudFront's IP range plus a
shared-secret header. The ALB DNS name is never given to users.

**Q2. Why an S3 private bucket with OAC instead of a public bucket or an nginx container?**
OAC signs CloudFront requests with SigV4; the bucket stays private and only this
distribution's ARN can read it. No server to patch (no nginx container), static files are
served from the edge, and the same Vite build artefact is used.

**Q3. How does SPA deep-link refresh work without `custom_error_response`?**
A viewer-request CloudFront Function rewrites extensionless paths to `/index.html` on the
default behavior only. `custom_error_response` would also map 403/404 responses from the
API behavior to HTML, hiding real API errors.

**Q4. Why did you need CORS at all when the browser only calls CloudFront?**
CloudFront forwards the browser's `Origin: https://<cloudfront-domain>` header but the ALB
sees `Host: <alb-dns>` (or `api_domain`). Spring treats them as different origins and
rejects POSTs with 403 unless the CloudFront origin is in `CORS_ALLOWED_ORIGINS`.

**Q5. How do you stop someone from bypassing CloudFront and hitting the ALB directly?**
Two layers: the ALB SG only accepts traffic from the CloudFront managed prefix list, and
the listener's default action is a fixed 403 - only requests with the random
`X-Origin-Verify` header (added by CloudFront's origin custom header) are forwarded.

**Q6. Why VPC endpoints are not enabled, and when would you?**
NAT data processing is small at demo volume; interface endpoints cost ~$7-15/month each.
At higher traffic or for compliance, ECR/Logs/Secrets Manager/SQS endpoints plus the free
S3 gateway endpoint remove NAT data charges for AWS API calls (OpenAI still needs egress).

**Q7. Why are databases in a separate subnet tier from the ECS tasks?**
Least privilege and blast radius: the DB route table has no IGW/NAT route, so instances
cannot initiate outbound connections even if misconfigured; SG rules reference the backend
SG, not CIDRs, so only the service can reach port 3306.

**Q8. Why `manage_master_user_password = true`?**
RDS creates and rotates the password in Secrets Manager, so no password exists in
Terraform code, variables, state or the task definition - the ECS agent resolves the
secret ARN at task start. Manual rotation is then an RDS action, not a config change.

**Q9. How is the database schema applied on AWS when RDS has no init hook?**
A one-off ECS task (`db-init`) runs the `mysql` CLI against RDS with `schema.sql` piped
through a quoted heredoc using the RDS secret. Hibernate runs `ddl-auto=validate`, so the
SQL file remains the only source of truth and the task is idempotent.

**Q10. Why container liveness `/api/health` but ALB readiness `/actuator/health`?**
`/api/health` is cheap and dependency-free (JVM/HTTP alive). `/actuator/health` includes
DB and Redis indicators - that is what should decide routing. When Redis is intentionally
disabled, the Redis health indicator is turned off so readiness does not fail.

**Q11. Why does the ECS service have `wait_for_steady_state = false` and a deployment
circuit breaker?**
The first `terraform apply` happens before the backend image is pushed and before the
schema exists; waiting for steady state would time out. The circuit breaker with rollback
protects later deployments: a task definition that never becomes healthy is rolled back
automatically instead of looping.

**Q12. Why is `desired_count` ignored in lifecycle but min/max are still Terraform
inputs?**
Application Auto Scaling changes `desired_count` based on CPU/memory; without
`ignore_changes` every `terraform apply` would fight the autoscaler and reset the count.
The scaling bounds remain managed by the appautoscaling resources.

**Q13. Why a separate ECS execution role and task role?**
The execution role is used by the ECS agent to pull the image, write logs and resolve
`secrets` before the app starts. The task role is what the application code can call - it
only needs `sqs:SendMessage`. Splitting them means compromised application code cannot
read secrets from the Secrets Manager API or pull arbitrary images.

**Q14. How do you keep the OpenAI key out of Terraform state?**
The secret is created with placeholder `REPLACE_ME` and updated with the AWS CLI after
apply; `lifecycle { ignore_changes = [secret_string] }` prevents Terraform from managing
(and storing) the real value. The ECS task definition references only the secret ARN.

**Q15. What happens to requests when a task is being replaced during a deployment?**
The ALB deregistration delay (30s) plus ECS `stopTimeout = 30` give the Spring Boot
process time to finish in-flight requests after SIGTERM; `deployment_minimum_healthy_percent
= 100` ensures new tasks are healthy before old ones are stopped.

**Q16. What is the biggest cost risk of this design and how do you mitigate it?**
The always-on pieces: NAT gateway, ALB, RDS/RDS storage, Fargate tasks (and ElastiCache if
enabled) - roughly $95-105/month for the demo defaults. Mitigations: single NAT gateway,
optional Redis, single-AZ micro RDS, 14-day log retention, AWS Budgets alerts, and
`terraform destroy` when not in use.

**Q17. Why `--platform linux/amd64` when building the backend image?**
Fargate tasks run x86_64 by default; Docker Desktop on Apple Silicon or ARM Windows builds
arm64 images by default, which fail with `exec format error` on Fargate. The build must
target the platform declared in the task definition.

**Q18. What would you add for production readiness (Phase 11+ / hardening)?**
Custom domain + ACM (HTTPS to ALB), Multi-AZ RDS with deletion protection and final
snapshot, 2 NAT gateways, VPC endpoints, KMS customer-managed keys, ElastiCache in-transit
TLS with a truststore, WAF on CloudFront, VPC Flow Logs/CloudTrail/GuardDuty, remote
Terraform state with locking, GitHub Actions with OIDC for image build/deploy, and
CloudWatch dashboards/runbooks (Phase 13).
