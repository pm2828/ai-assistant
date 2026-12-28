# Phase 11 - CI/CD with GitHub Actions (interview notes)

Phase 11 wires the repository to GitHub Actions with two workflows and no static cloud
credentials: **`ci.yml`** compiles, tests, scans and builds images on every push and pull
request without touching AWS; **`deploy.yml`** runs after CI succeeds on `main`, assumes a
short-lived IAM role through **GitHub OIDC**, pushes the backend image to ECR, redeploys the
ECS Fargate service, syncs the React bundle to S3, invalidates CloudFront and optionally
smoke-tests the public URL.

Key code and docs:

- `.github/workflows/ci.yml` - backend (104 tests incl. Testcontainers), frontend build,
  Docker image builds, optional SonarQube job
- `.github/workflows/deploy.yml` - OIDC login, ECR push, ECS rolling deploy, S3 sync,
  CloudFront invalidation, smoke test
- `infra/terraform/cicd.tf` - GitHub OIDC provider + trust policy +
  `ai-chatbot-<env>-github-deploy` role and least-privilege inline policy
- `infra/terraform/variables.tf` / `outputs.tf` - `enable_github_oidc`,
  `github_repository`, `github_branch`, `github_oidc_thumbprints`,
  `github_actions_role_arn`
- `docs/cicd/README.md` - setup steps, secrets/variables tables, troubleshooting guide

**Honesty note:** both workflows and the Terraform change were validated statically
(`actionlint` exit 0, `terraform validate` success), but **no GitHub Actions run and no AWS
call** happened in this build - the OIDC token exchange, ECR push, ECS rollout, S3 sync and
CloudFront invalidation are the intended behaviour, verified only in a real repository with
the setup from `docs/cicd/README.md` section 2 applied.

---

## 1. Pipeline overview

```mermaid
flowchart LR
    P[push / pull_request] --> CI
    subgraph CI["ci.yml - permissions: contents: read"]
        B[backend<br/>mvn -B -ntp verify<br/>104 tests + Testcontainers]
        F[frontend<br/>npm ci + npm run build]
        D[docker<br/>build images, push: false<br/>cache: gha]
        S[sonarqube<br/>if vars.SONAR_ENABLED]
        B --> D
        F --> D
    end
    CI -->|"workflow_run completed + success + main"| CD
    subgraph CD["deploy.yml - permissions: id-token: write"]
        O[OIDC -> AssumeRoleWithWebIdentity]
        ECR[docker buildx --push linux/amd64<br/>ECR :sha + :latest]
        ECS[ecs update-service --force-new-deployment<br/>ecs wait services-stable]
        WEB[npm run build VITE_API_BASE_URL=/<br/>s3 sync + CloudFront invalidation]
        SMK[curl /api/health + /login]
        O --> ECR --> ECS --> WEB --> SMK
    end
```

### 1.1 Why two workflows instead of one

| Concern | How it is handled |
|---------|-------------------|
| Untrusted PR code must not reach AWS | `ci.yml` has `permissions: contents: read` only and never runs `configure-aws-credentials` |
| `id-token: write` should be scoped narrowly | Only `deploy.yml` requests an OIDC token, and it only runs for `main` |
| "CI failed -> nothing deploys" | `deploy.yml` triggers on `workflow_run` of `CI` with `conclusion == success`; a red CI leaves AWS untouched |
| Fork PRs cannot trick CD into using repo secrets | `workflow_run` runs in the base repository context (secrets available), so the deploy job's `if` additionally requires `head_repository.full_name == github.repository` and `head_branch == 'main'` |
| Two pushes in a row | CI `concurrency: ci-<ref>` cancels the older run (`cancel-in-progress: true`); CD `concurrency: cd-main` queues instead (`cancel-in-progress: false`) so a deployment is never killed mid-flight |

The checklist item says "CI: ... Docker build, push to ECR". **Pushing to ECR needs AWS
credentials**, so the split is: CI builds both images with `push: false` to prove the
Dockerfiles, and CD rebuilds with the same `type=gha` cache (mostly cache hits) and pushes.
The alternative - a single workflow with a job-level `if: github.ref == 'refs/heads/main'` -
works too, but then the workflow file itself holds `id-token: write` for PR runs and the
deploy gate is implicit rather than a separate event.

## 2. CI workflow (`ci.yml`)

Triggers: `push` and `pull_request` on `main`, plus `workflow_dispatch`. Global:
`permissions: contents: read`, `concurrency: ci-${{ github.ref }}`.

| Job | Steps that matter | Why |
|-----|-------------------|-----|
| `backend` | `actions/setup-java@v4` (Temurin 17, `cache: maven`, `cache-dependency-path: backend/pom.xml`) -> `mvn -B -ntp verify` | `verify` runs all 104 tests (unit, `@WebMvcTest`, Testcontainers MySQL 8.4 + Redis 7 on the runner's Docker daemon) **and** packages the jar, so a broken packaging step fails CI too. `-B` batch mode and `-ntp` (no transfer progress) keep logs readable |
| `backend` on failure | `actions/upload-artifact@v4` of `backend/target/surefire-reports/` with `if: failure()` | Failing-test detail is visible without digging through the log stream |
| `frontend` | `actions/setup-node@v4` (Node 22, `cache: npm`, `cache-dependency-path: frontend/package-lock.json`) -> `npm ci --no-audit --no-fund` -> `npm run build` with `VITE_API_BASE_URL: /` | `npm ci` installs exactly the lockfile (fails if `package.json` drifted). The build proves the SPA still compiles with the **production** same-origin base URL, not the dev default `http://localhost:8080` |
| `docker` | `needs: [backend, frontend]`, `docker/setup-buildx-action@v3`, `docker/build-push-action@v6` for `backend` and `frontend`, `push: false`, `cache-from/to: type=gha` | Proves both Dockerfiles build on a clean machine. The frontend image gets `build-args: VITE_API_BASE_URL=/`. GHA cache scopes (`backend` / `frontend`) match `deploy.yml` so the CD rebuild reuses layers |
| `sonarqube` | `if: ${{ vars.SONAR_ENABLED == 'true' }}`; `checkout` with `fetch-depth: 0`; `mvn -B -ntp -DskipTests test-compile`; `SonarSource/sonarqube-scan-action@v5` | Sonar needs full git history for blame/new-code detection and compiled classes for Java analysis. The job is **opt-in** so the default repo needs no Sonar server; `sonar.qualitygate.wait=true` makes the job fail on a red gate |

SonarQube composite invocation notes:

- `SONAR_TOKEN` (secret) and `SONAR_HOST_URL` (variable) are passed as env to the scan step.
- `sonar.sources` spans both halves of the monorepo
  (`backend/src/main/java,frontend/src`), `sonar.tests=backend/src/test/java`,
  `sonar.java.binaries=backend/target/classes,backend/target/test-classes`,
  exclusions `**/node_modules/**,**/dist/**,**/target/**`.
- `sonar.projectKey` is `vars.SONAR_PROJECT_KEY || 'ai-chatbot'`.

## 3. CD workflow (`deploy.yml`)

Trigger: `workflow_run` (`workflows: [CI]`, `types: [completed]`, `branches: [main]`) and
manual `workflow_dispatch`. Permissions: `contents: read` + `id-token: write`. Concurrency:
`cd-main` with `cancel-in-progress: false`.

```yaml
if: >-
  (github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main') ||
  (github.event_name == 'workflow_run' &&
   github.event.workflow_run.conclusion == 'success' &&
   github.event.workflow_run.head_repository.full_name == github.repository &&
   github.event.workflow_run.head_branch == 'main')
```

Step by step:

| Step | Detail | Reason |
|------|--------|--------|
| Checkout | `actions/checkout@v4` with `ref: ${{ github.event.workflow_run.head_sha || github.sha }}` | `workflow_run` runs on the default branch tip, **not** the commit CI tested; checking out `head_sha` deploys exactly the verified commit |
| AWS credentials | `aws-actions/configure-aws-credentials@v4`, `role-to-assume: secrets.AWS_ROLE_ARN`, `role-session-name: github-${{ github.run_id }}`, `aws-region: env.AWS_REGION` | OIDC exchange; the session name makes each run identifiable in CloudTrail. Region comes from `vars.AWS_REGION` (fallback `us-east-1`) |
| Resolve ECR | shell: `registry="${ECR_REPOSITORY_URL%%/*}"`, `repository="${ECR_REPOSITORY_URL#*/}"`, writes `registry`/`repository` to `$GITHUB_OUTPUT`; fails fast with a `::error::` annotation if the variable is empty or has no `/` | `build-push-action` needs `tags: <registry>/<repo>:<tag>`; deriving both parts avoids duplicating the variable |
| ECR login | `aws-actions/amazon-ecr-login@v2` (`registry: steps.ecr.outputs.registry`) | Docker login with a 12-hour ECR token |
| Backend image | `docker/setup-buildx-action@v3` + `build-push-action@v6`, `context: backend`, `platforms: linux/amd64`, `push: true`, `tags: <registry>/<repo>:${{ env.DEPLOY_SHA }}, :latest`, `cache-from/to: type=gha,scope=backend` | Fargate runs x86_64 (Phase 10 lesson). Two tags: the immutable commit SHA for traceability/rollback and `latest` because the Terraform task definition currently points at `:latest` |
| ECS deploy | `aws ecs update-service --cluster ... --service ... --force-new-deployment` then `aws ecs wait services-stable`; both names checked with `: "${VAR:?message}"` so a missing variable fails with a readable message | Force-new-deployment pulls the fresh `:latest` without a Terraform apply; `wait services-stable` blocks until the new task is running and healthy (or fails). The deployment circuit breaker from Phase 10 rolls back a task that never becomes healthy |
| Frontend build | Node 22, `npm ci --no-audit --no-fund`, `npm run build` with `VITE_API_BASE_URL: /` in `working-directory: frontend` | Same-origin bundle for CloudFront (same as the Docker image) |
| S3 sync | `aws s3 sync frontend/dist/assets s3://$BUCKET/assets --delete --cache-control "public,max-age=31536000,immutable"` then `aws s3 sync frontend/dist s3://$BUCKET --delete --exclude "assets/*" --cache-control "no-cache"` (`FRONTEND_BUCKET_NAME` checked with `: "${BUCKET:?}"`) | Hashed files are immutable for a year; `index.html` and the rest are revalidated every time. The second sync excludes `assets/*` so it does not overwrite the immutable header or delete those files; the first sync's `--delete` prunes obsolete hashes |
| CloudFront | `aws cloudfront create-invalidation --distribution-id ... --paths "/" "/index.html" --query 'Invalidation.Id' --output text` | Picks up the new `index.html` immediately instead of waiting for TTL |
| Smoke test | `if: ${{ vars.APP_URL != '' }}`: `curl --fail --silent --show-error --retry 5 --retry-delay 10 --retry-all-errors "$APP_URL/api/health"` must succeed, then a second `curl` must return HTTP `200` for `/login` (`test "$status" = "200"`) | `--fail` fails on HTTP >= 400, `--retry-all-errors` retries connection resets too. Skipped unless `APP_URL` is configured |

## 4. OIDC deep dive (no long-lived AWS keys)

### 4.1 The problem with static keys

Creating an IAM user with an access key and storing it in GitHub Secrets means a credential
that never expires lives in GitHub and may leak via logs, a compromised action, or a
maintainer's laptop. Rotating it is manual; deleting it breaks the pipeline. GitHub's OIDC
provider replaces it with a trust relationship: every job gets a short-lived token signed by
GitHub for **that run**, and AWS STS redeems it for temporary credentials valid only for
the job.

```mermaid
sequenceDiagram
    participant J as GitHub Actions job
    participant GH as token.actions.githubusercontent.com
    participant STS as AWS STS
    participant AWS as ECR / ECS / S3 / CloudFront
    J->>GH: request OIDC token (id-token: write)
    GH-->>J: signed JWT (iss, aud, sub=repo:pm2828/ai-assistant:ref:refs/heads/main, ...)
    J->>STS: AssumeRoleWithWebIdentity(role=ai-chatbot-dev-github-deploy, token)
    STS->>STS: verify signature against OIDC provider, check trust policy aud + sub
    STS-->>J: temporary credentials (max_session_duration 3600s)
    J->>AWS: API calls allowed by the role's inline policy
```

### 4.2 Trust policy

`cicd.tf` creates the provider and the role (both gated on `enable_github_oidc`):

```json
{
  "Effect": "Allow",
  "Principal": { "Federated": "arn:aws:iam::<account>:oidc-provider/token.actions.githubusercontent.com" },
  "Action": "sts:AssumeRoleWithWebIdentity",
  "Condition": {
    "StringEquals": { "token.actions.githubusercontent.com:aud": "sts.amazonaws.com" },
    "StringLike": { "token.actions.githubusercontent.com:sub": "repo:pm2828/ai-assistant:ref:refs/heads/main" }
  }
}
```

- `aud` must be `sts.amazonaws.com` - the audience `configure-aws-credentials` requests.
- `sub` is pinned to the exact repository **and** branch. Without the `sub` condition any
  GitHub repository in the world could assume the role (the classic OIDC misconfiguration).
  `StringLike` is used so the value can be parameterised, but the default value is a single
  exact branch ref.
- Do not use `StringLike` with wildcards like `repo:org/*` for a deploy role - that lets any
  branch or fork in the org deploy to production. If a review gate is needed, add a GitHub
  **Environment** and require `environment:production` in `sub` (the job's `sub` claim then
  changes to `repo:...:environment:production`).
- The provider thumbprint list is a variable (GitHub's current documented SHA-1
  thumbprints); AWS no longer relies on thumbprints for GitHub OIDC but the API requires
  the field.
- If the AWS account already has the provider (very common), `terraform apply` fails with
  `EntityAlreadyExists`; `docs/cicd/README.md` 2.1 gives the `terraform import` command and
  the `enable_github_oidc = false` escape hatch.

### 4.3 Least-privilege role policy

| Statement | Actions | Resource |
|-----------|---------|----------|
| `EcrLogin` | `ecr:GetAuthorizationToken` | `*` (the only account-level ECR action; cannot be scoped) |
| `EcrPushBackendImage` | ECR layer/upload/manifest write + read | the backend repository ARN only |
| `EcsReadForDeploy` | `ecs:Describe*`, `ecs:List*` | `*` (read-only; these APIs often do not support resource scoping) |
| `EcsUpdateBackendService` | `ecs:UpdateService` | exactly `arn:aws:ecs:<region>:<account>:service/<cluster>/<service>` |
| `FrontendBucketList` | `s3:ListBucket` | frontend bucket ARN |
| `FrontendBucketObjects` | `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject` | `frontend-bucket-arn/*` |
| `CloudFrontInvalidation` | `cloudfront:CreateInvalidation`, `cloudfront:GetInvalidation` | the distribution ARN |

The role cannot read secrets (Secrets Manager appears in no statement), cannot touch RDS,
IAM or logging, and cannot invalidate other distributions. Its ECR permissions cover only
the backend repository (login token + push/pull on that repo). It also cannot
`ecs:RegisterTaskDefinition` - it can only force a new deployment of the existing task
definition, so a compromised workflow cannot change the application configuration or
secrets. It cannot create or modify infrastructure either; provisioning stays with a
human running Terraform.

The ECS service ARN in the policy is built from the Terraform resources
(`aws_ecs_cluster.this.name`, `aws_ecs_service.backend.name`), so renaming the service in
Terraform updates the policy automatically.

## 5. Deployment strategy and release flow

### 5.1 Backend: rolling deployment with `:latest`

- `docker build --platform linux/amd64` produces the image Fargate can run; the same build
  is pushed as `:<git-sha>` (audit trail) and `:latest` (what the task definition pulls).
- `aws ecs update-service --force-new-deployment` tells ECS to start a new deployment with
  the current task definition. ECS pulls `:latest` for the new task, starts it alongside the
  old one (Terraform sets `deployment_minimum_healthy_percent = 100`,
  `deployment_maximum_percent = 200`), waits for the ALB target group health check
  `/actuator/health` to go healthy, then drains old tasks (deregistration delay 30 s,
  `stopTimeout = 30`).
- `aws ecs wait services-stable` is the pipeline's gate: the job does not go green until
  the new task is healthy and the old one is gone (or the circuit breaker rolls back).
- **Rollback:** the deployment circuit breaker (Phase 10) automatically rolls back a task
  definition whose tasks never become healthy. For an application bug that is *healthy* but
  wrong, roll back by re-running the deploy workflow on the previous commit (or
  `aws ecs update-service --task-definition <previous-revision>`) - the `:latest` tag
  itself is mutable, which is why the SHA tag is pushed too.

### 5.2 Immutable releases (the stricter alternative)

Relying on `:latest` has two weaknesses: two pushes close together race on the tag, and
"which image is running?" is not answerable from the task definition alone. The stricter
flow already supported by Terraform is:

```powershell
docker build --platform linux/amd64 -t <ecr>/<repo>:<sha> backend   # or the CI artifact
terraform apply -var-file=terraform.tfvars -var="backend_image_tag=<sha>"
```

`backend_image_tag` is an existing Terraform variable; the task definition then pins
`:<sha>` and `terraform apply` registers a new task definition revision, which ECS rolls
out with the same circuit breaker. That gives an immutable, auditable task definition per
release, at the cost of running Terraform in the pipeline (needs remote state + a role
allowed to register task definitions and update the service). The workflow implements the
zero-Terraform path documented in `docs/aws/README.md` 10.4 and documents the immutable
option.

### 5.3 Frontend: immutable assets + instant HTML

- `VITE_API_BASE_URL=/` is baked in at build time, so the bundle is origin-relative.
- Vite writes content-hashed files to `dist/assets/`; those are uploaded with
  `Cache-Control: public,max-age=31536000,immutable` and old ones are deleted
  (`--delete`).
- `index.html` is uploaded with `no-cache`; CloudFront invalidation of `/` and
  `/index.html` makes the new HTML visible immediately.
- Trade-off: deleting old hashed assets immediately means a browser holding a cached old
  `index.html` (before invalidation propagated) could request a removed chunk. `index.html`
  is `no-cache` and invalidated, which keeps the window tiny; a zero-risk setup would keep
  the previous release's assets for one deploy or use versioned prefixes
  (`s3://bucket/<sha>/`) with CloudFront origin path switching - not implemented here.

## 6. Security hardening checklist

- No AWS access keys anywhere in the repo, GitHub secrets or workflow files - only
  `AWS_ROLE_ARN` (not a credential).
- `permissions: contents: read` at workflow level in CI; `contents: read` +
  `id-token: write` in CD, nothing else.
- `id-token: write` only on `deploy.yml`; deploy job `if` blocks forks and non-`main`
  branches.
- OIDC trust `sub` pinned to `repo:<owner>/<repo>:ref:refs/heads/main`; `aud` pinned to
  `sts.amazonaws.com`.
- Role policy scoped to the one ECR repo, the one ECS service, the one S3 bucket, the one
  CloudFront distribution; no `iam:*`, no `secretsmanager:*`, no `ecs:RegisterTaskDefinition`.
- No step prints environment variables or credentials; `configure-aws-credentials` masks
  the temporary credentials and the smoke test only prints the public `/api/health` body
  and the `/login` status code.
- `SONAR_TOKEN` is a secret, only read by the SonarQube job; Sonar step is skipped unless
  enabled.
- Third-party actions pinned to major versions (`@v4`, `@v6`, `@v5`, `@v3`). For stricter
  supply-chain security, pin to full commit SHAs and let Dependabot update them.
- Branch protection requiring the CI checks on `main` means no direct pushes and
  "merge = deploy" after review.
- `VITE_*` values are public by definition; the workflow never passes secrets into the
  frontend build.
- Terraform state (local by default) holds the JWT/header secrets - keep it out of git and
  switch to the remote backend in `backend.tf.example` when Terraform runs in a team/CI.

## 7. Failure modes and how the guide helps

`docs/cicd/README.md` section 4 maps symptoms to causes and fixes. The main groups:

- **CI**: Docker/Testcontainers on the runner (transient, re-run; do not disable Ryuk),
  schema/entity drift (`ddl-auto=validate` fails the same way locally), `@WebMvcTest`
  missing mocks, `npm ci` lockfile out of sync, Docker context/`.dockerignore` issues,
  Sonar token/quality-gate failures.
- **CD**: missing `AWS_ROLE_ARN` or `id-token: write`; OIDC trust mismatch (`sub`/`aud`
  error names the claim - compare with `cicd.tf`); ECR URL malformed; `ecs update-service`
  AccessDenied when cluster/service names differ from Terraform; `ecs wait` timeout when
  tasks fail readiness (run `db-init`, check Secrets Manager and logs); S3/CloudFront
  AccessDenied on wrong IDs; smoke test fails on propagation or `APP_URL`.
- **Reading a failure**: failing step + annotation, `backend-surefire-reports` artifact,
  ECS service events, CloudWatch `/aws/ecs/<prefix>/backend`, ALB target health.

## 8. Verification

| Check | Result |
|-------|--------|
| `rhysd/actionlint` (Docker) on `.github/workflows/` | exit 0 - YAML, expressions, contexts and embedded shell scripts valid (bundled shellcheck/pyflakes) |
| `infra/terraform/validate.sh` with `cicd.tf` | fmt clean, init from lock file (aws 6.75.0, random 3.9.1), `Success! The configuration is valid.` |
| Static review | trust `sub`/`aud` pinned; role statements scoped to the one repo/service/bucket/distribution; no static AWS credentials in repo |

**Not verified (needs GitHub + AWS):** an actual Actions run, OIDC token exchange with
AWS STS, ECR push, ECS deployment/rollback, S3 sync, CloudFront invalidation, SonarQube
scan against a real server, and the public smoke test. The first push to `main` after the
setup in `docs/cicd/README.md` section 2 exercises CD.

## 9. Pitfalls checklist

- `workflow_run` checks out the default branch, not the tested commit - check out
  `github.event.workflow_run.head_sha` explicitly.
- `workflow_run` runs with base-repo secrets even when the triggering PR is from a fork;
  always check `head_repository.full_name == github.repository` and `head_branch == 'main'`.
- `workflow_run.workflows` matches the **workflow `name:`**, not the file name - renaming
  `name: CI` silently stops CD.
- `permissions: id-token: write` is mandatory; without it `configure-aws-credentials`
  cannot request the OIDC token.
- OIDC trust policy without a `sub` condition (or with a wildcard repo/org) is a
  privilege-escalation hole.
- Adding a GitHub `environment:` to the deploy job changes the `sub` claim to
  `repo:...:environment:<name>` and breaks the original trust policy until updated.
- Existing GitHub OIDC provider in the account -> `terraform import` or
  `enable_github_oidc = false`.
- `aws s3 sync` order matters: assets first (immutable, `--delete`), then the rest with
  `--exclude "assets/*"` so the `no-cache` header does not overwrite the asset header.
- The ECR URL is registry + repository; splitting it in a shell step avoids a duplicated
  variable and the step fails with a `::error::` annotation on an empty/malformed value.
- `:latest` is mutable: tag every push with the commit SHA too, and know that ECS
  `--force-new-deployment` (not `terraform apply`) is what makes the service pick it up.
- Cancel in CI (`cancel-in-progress: true`) but never cancel CD (`false`) - a half-finished
  deploy is worse than a queued one.
- Smoke test needs `curl --retry-all-errors`, not just `--retry`, to tolerate connection
  resets right after CloudFront/S3 updates.

## 10. Q&A

**Q1. Why GitHub OIDC instead of storing AWS access keys as repository secrets?**
Static keys never expire, must be rotated by hand, and one leak (log, fork, compromised
action) grants long-term access. OIDC mints a short-lived token per run; AWS STS issues
credentials scoped to the role and the session, valid only for the job. Nothing durable
exists in GitHub to steal.

**Q2. What stops another repository from assuming the same role?**
The trust policy conditions on both `aud` (`sts.amazonaws.com`) and `sub`
(`repo:pm2828/ai-assistant:ref:refs/heads/main`). A token from another repo or branch has
a different `sub` and STS rejects it.

**Q3. Why is CD a separate workflow triggered by `workflow_run` instead of a second job in
CI?**
It keeps `id-token: write` and AWS access out of the workflow that runs on PRs, gives an
explicit "only after CI succeeds on `main`" event, and lets CI and CD have different
concurrency policies (cancel vs queue). The fork guard in the deploy job closes the
`workflow_run` secrets pitfall.

**Q4. Where is the "Docker build, push to ECR" checklist item?**
The build runs in CI (`push: false`) and the push runs in CD because it requires
credentials. Both use `type=gha` cache scopes so the CD rebuild reuses the CI layers.

**Q5. Why push both `:<sha>` and `:latest`?**
`:latest` matches the Terraform task definition, so `aws ecs update-service
--force-new-deployment` works without Terraform. `:<sha>` identifies the exact commit in
ECR for audit and rollback. The immutable alternative is
`terraform apply -var="backend_image_tag=<sha>"`, which pins the SHA in the task
definition.

**Q6. How does the deploy know the new tasks are healthy?**
`aws ecs wait services-stable` polls the service until the new deployment reaches steady
state. ECS only counts tasks healthy after the ALB target group health check
(`/actuator/health`) passes, and the circuit breaker rolls back a revision that never gets
there.

**Q7. Why does the S3 sync run twice?**
Hashed assets need `Cache-Control: public,max-age=31536000,immutable`, while
`index.html` must be revalidated (`no-cache`). Two syncs apply the right header to each
set; the second one excludes `assets/*` so it neither overwrites the immutable header nor
deletes the assets. The first sync's `--delete` removes obsolete hashed files.

**Q8. Why invalidate `/` and `/index.html` instead of everything (`/*`)?**
Hashed assets never change content for the same name, so only the HTML entry point needs
invalidating. Invalidating `/*` wastes invalidation quota and CDN work.

**Q9. Why is SonarQube an opt-in job?**
The repo should work without a Sonar server. Setting `SONAR_ENABLED = true` and
`SONAR_TOKEN`/`SONAR_HOST_URL` enables it; `sonar.qualitygate.wait=true` makes the job fail
when the quality gate fails, so it acts as a real merge gate when enabled.

**Q10. How would you make the pipeline faster?**
The caches (`setup-java` maven, `setup-node` npm, `type=gha` Docker layers) already cut
most of the time. Next steps: parallelize the two Docker builds, skip Docker/frontend
builds for docs-only changes with `paths` filters, and move the long Testcontainers tests
behind a matrix or nightly run if PR latency becomes an issue.

**Q11. What would you change for a multi-environment setup (dev/staging/prod)?**
Separate Terraform workspaces or directories per environment with their own OIDC role and
`sub` pinned per branch (e.g. `main` -> prod, `develop` -> staging), GitHub Environments
with required reviewers for prod, `environment:` in the trust policy, and a deploy pipeline
that promotes the same SHA-tagged image rather than rebuilding per environment.

**Q12. How do you roll back a bad release?**
For unhealthy tasks the ECS circuit breaker rolls back automatically. For a healthy but
buggy release, re-run `deploy.yml` on the previous commit (`workflow_dispatch` from that
SHA or revert the commit) or update the service to the previous task definition revision.
For the frontend, re-upload the previous `dist/` (or revert the commit) and invalidate
`/index.html`.

**Q13. Why pin third-party actions only to major versions?**
Major tags (`@v4`) get security patches automatically and are readable. The stricter
option is pinning full commit SHAs with Dependabot updates; that trades readability for
supply-chain immutability.

**Q14. What in Phase 11 is still unverified, and how would you verify it?**
Live GitHub runs, the OIDC exchange, ECR push, ECS rollout, S3/CloudFront steps and the
smoke test. Verification path: apply Terraform in a sandbox account, configure the
secret/variables from `docs/cicd/README.md` section 2, push a trivial commit to `main`,
watch CD go green, then break a health check on purpose to see the circuit breaker roll
back.
