# AWS infrastructure - Terraform (Phase 10) + GitHub OIDC (Phase 11) + monitoring (Phase 13)

Infrastructure as code for the production AWS architecture:

- **Network**: VPC with two AZs, public / private-app / isolated-db subnets, IGW, NAT gateway(s)
- **Data**: RDS MySQL 8.4 in private subnets (backups, encryption, RDS-managed password), optional ElastiCache Redis
- **Compute**: ECR + ECS Fargate service behind an ALB (CloudFront-only), Application Auto Scaling
- **Frontend**: private S3 bucket + CloudFront (OAC, SPA rewrite function, `/api/*` proxy to the ALB), optional ACM + Route 53
- **Platform**: Secrets Manager, CloudWatch Logs + alarms + SNS, CloudWatch dashboard + custom app metrics, SQS usage queue + DLQ, AWS Budgets alert
- **CI/CD access**: GitHub OIDC provider + least-privilege deploy role for GitHub Actions (Phase 11)

The full architecture, cost breakdown, deploy runbook, budget alerts and cleanup
steps are in [`docs/aws/README.md`](../../docs/aws/README.md). The CI/CD workflows,
GitHub setup and pipeline troubleshooting guide are in
[`docs/cicd/README.md`](../../docs/cicd/README.md). Observability (metrics,
logs, dashboard) and the incident response playbook are in
[`docs/monitoring/README.md`](../../docs/monitoring/README.md) and
[`docs/operations/incident-playbook.md`](../../docs/operations/incident-playbook.md).

## Files

| File | Purpose |
|------|---------|
| `versions.tf`, `providers.tf` | Terraform >= 1.9, AWS provider ~> 6.0, default tags |
| `variables.tf`, `terraform.tfvars.example` | Inputs with safe demo defaults; only `alert_email` is required |
| `locals.tf` | Names, subnets, CORS origins, backend environment, schema script |
| `network.tf` | VPC, subnets, IGW, NAT, route tables |
| `security.tf` | Security groups and least-privilege ingress/egress rules |
| `database.tf` | RDS MySQL (private, encrypted, backups, managed master password) |
| `elasticache.tf` | Optional single-node Redis (toggle `enable_elasticache`) |
| `secrets.tf` | OpenAI key + generated JWT secret + ALB origin-verify header secret |
| `sqs.tf` | Usage analytics queue + DLQ |
| `ecr.tf` | Backend image repository (scan on push, lifecycle keep 10) |
| `iam.tf` | ECS execution role (ECR/logs/secrets) + task role (SQS SendMessage, CloudWatch PutMetricData in the app namespace) |
| `cicd.tf` | GitHub OIDC provider + deploy role for GitHub Actions (`enable_github_oidc`, Phase 11) |
| `storage.tf` | Frontend S3 bucket (private, OAC policy) + ALB access-log bucket |
| `cloudfront.tf` | Distribution, OAC, SPA rewrite function, optional Route 53 records |
| `alb.tf` | ALB, target group (`/actuator/health`), listeners, origin-verify rule |
| `ecs.tf` | ECS cluster, task definition, service, Auto Scaling policies |
| `db_init.tf` | One-off Fargate task definition that applies `backend/.../schema.sql` |
| `monitoring.tf` | CloudWatch log groups, SNS email subscription, ERROR log metric filter, baseline + Phase 13 alarms (ALB, ECS, RDS, Redis, SQS, AI/cache) |
| `dashboard.tf` | CloudWatch overview dashboard (ALB, ECS, RDS, Redis, SQS, custom `chatbot.*` metrics, Logs Insights ERROR widget) |
| `budget.tf` | Monthly AWS Budgets cost budget with email alerts |
| `outputs.tf` | URLs, bucket/repo/cluster names, `db_bootstrap_command`, `github_actions_role_arn`, dashboard URL/metrics namespace, ... |
| `backend.tf.example` | Optional S3 + DynamoDB remote state |

## Quick validation (no AWS account needed)

`validate.sh` runs `fmt -check`, `init -backend=false` and `validate` inside
the official Terraform image (nothing to install). Run it from the repo root:

```powershell
docker run --rm --entrypoint /bin/sh `
  -v "${PWD}/infra/terraform:/src:ro" `
  -v "${PWD}/backend/src/main/resources/db/schema.sql:/schema.sql:ro" `
  hashicorp/terraform:1.9.8 /src/validate.sh
```

`state` is never created or read by this check; the lock file
(`.terraform.lock.hcl`) pins the tested provider versions
(`hashicorp/aws` 6.75.0, `hashicorp/random` 3.9.1) with checksums for
`linux_amd64` and `windows_amd64`.

## Deploy (requires an AWS account and AWS CLI v2)

See the step-by-step runbook in [`docs/aws/README.md`](../../docs/aws/README.md):
`terraform apply` -> push the backend image to ECR -> store the OpenAI key in
Secrets Manager -> run the `db-init` task -> wait for ECS steady state -> build
and upload the SPA to S3 -> invalidate CloudFront.

Once the stack exists and the `github_actions_role_arn` output is configured in
GitHub, the Phase 11 CD workflow (`.github/workflows/deploy.yml`) automates the
image push, ECS redeploy, S3 sync and CloudFront invalidation via OIDC - no
static AWS keys. If the account already has GitHub's OIDC provider, import it
or set `enable_github_oidc = false` (see `docs/cicd/README.md` section 2).
