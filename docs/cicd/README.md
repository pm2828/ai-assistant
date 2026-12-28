# CI/CD with GitHub Actions (Phase 11)

The pipeline is split into two workflows so that pull requests are verified without
touching AWS and only a successful run on `main` can deploy:

| Workflow | File | Trigger | AWS access |
|----------|------|---------|------------|
| **CI** | `.github/workflows/ci.yml` | every `push` / `pull_request` to `main`, manual `workflow_dispatch` | none |
| **CD** | `.github/workflows/deploy.yml` | `workflow_run` after CI succeeds on `main`, manual `workflow_dispatch` on `main` | GitHub OIDC -> short-lived role, no static keys |

```mermaid
flowchart LR
    subgraph CI["ci.yml (PR + push, no AWS)"]
        B["backend<br/>mvn verify<br/>104 tests incl. Testcontainers"]
        F["frontend<br/>npm ci + npm run build"]
        D["docker<br/>build backend + frontend images<br/>cache: gha, no push"]
        S["sonarqube (optional)<br/>vars.SONAR_ENABLED == true"]
        B --> D
        F --> D
    end
    GH[git push main] --> CI
    CI -->|"workflow_run: success"| CD
    subgraph CD["deploy.yml (main only, id-token: write)"]
        O["OIDC -> IAM role<br/>ai-chatbot-dev-github-deploy"]
        E["docker buildx --push linux/amd64<br/>ECR :sha + :latest"]
        C["aws ecs update-service --force-new-deployment<br/>aws ecs wait services-stable"]
        S3["npm run build (VITE_API_BASE_URL=/)<br/>aws s3 sync + CloudFront invalidation"]
        V["smoke test: /api/health + /login"]
        O --> E --> C
        C --> S3 --> V
    end
    O -. AssumeRoleWithWebIdentity .-> IAM[AWS IAM]
    E --> ECR[(ECR)]
    C --> ECS[ECS Fargate]
    S3 --> Bucket[(S3 frontend)]
    S3 --> CF[CloudFront]
```

Why the split:

- **No cloud credentials on pull requests.** CI runs untrusted PR code (including Docker
  builds) with `permissions: contents: read` only. AWS credentials are minted exclusively
  inside `deploy.yml` via OIDC and only for `main`.
- **Push to ECR belongs to CD.** The checklist item "Docker build, push to ECR" needs AWS
  credentials, so CI builds the images to prove the Dockerfiles work and CD builds once
  more, pushes the commit SHA + `latest` tags and deploys. Using the same GHA build cache
  (`scope=backend` / `scope=frontend`) makes the second build mostly cache hits.
- **`workflow_run` instead of chaining jobs in one workflow** keeps `id-token: write`
  scoped to the deploy job file only and gives a clean "CI failed -> nothing deploys"
  gate. `workflow_run` runs in the context of the base repository (secrets are available),
  so the deploy job additionally checks
  `github.event.workflow_run.head_repository.full_name == github.repository` and
  `head_branch == 'main'` to refuse runs originating from forks.

## 1. Workflows

### 1.1 `ci.yml`

| Job | Runs | Key details |
|-----|------|-------------|
| `backend` | `mvn -B -ntp verify` in `backend/` | JDK 17 Temurin with Maven cache; runs all 104 tests - unit, `@WebMvcTest`, and Testcontainers MySQL 8.4 + Redis 7 on the runner's Docker daemon; `verify` also packages the fat jar; on failure uploads `backend/target/surefire-reports/` |
| `frontend` | `npm ci --no-audit --no-fund` + `npm run build` with `VITE_API_BASE_URL=/` | Node 22 with npm cache keyed on `frontend/package-lock.json`; uploads `frontend/dist/` artifact (7 days) |
| `docker` | `docker/build-push-action@v6` (`push: false`) for backend and frontend | Needs `backend` + `frontend`; Buildx with `cache-from/to type=gha`; frontend build arg `VITE_API_BASE_URL=/` |
| `sonarqube` | `mvn -DskipTests test-compile` then `SonarSource/sonarqube-scan-action@v5` | **Skipped unless** repository variable `SONAR_ENABLED == 'true'`; scans `backend/src/main/java` + `frontend/src`, waits for the quality gate |

Global settings: `permissions: contents: read`; `concurrency: ci-<ref>` with
`cancel-in-progress: true` (a new push cancels the older in-progress CI run on the same
branch/PR).

### 1.2 `deploy.yml`

One job, sequential steps on `ubuntu-latest` (each later step depends on the previous
one succeeding):

| Step | Action | What it does |
|------|--------|--------------|
| Checkout | `actions/checkout@v4` with `ref: head_sha` | Deploys the exact commit CI verified |
| AWS credentials | `aws-actions/configure-aws-credentials@v4` | Exchanges the GitHub OIDC token for temporary credentials for `secrets.AWS_ROLE_ARN`; region `vars.AWS_REGION` (default `us-east-1`) |
| Resolve ECR | shell | Splits `vars.ECR_REPOSITORY_URL` (`<account>.dkr.ecr.<region>.amazonaws.com/<repo>`) into registry + repository; fails fast with a clear message if missing |
| ECR login | `aws-actions/amazon-ecr-login@v2` | Docker login with a 12-hour token |
| Backend image | `docker/build-push-action@v6` | `platforms: linux/amd64`, pushes `<repo>:<git-sha>` and `<repo>:latest` |
| ECS deploy | AWS CLI | `aws ecs update-service --force-new-deployment` then `aws ecs wait services-stable` (the Terraform task definition points at `:latest`; the circuit breaker rolls back a bad task) |
| Frontend build | Node 22, `npm ci`, `npm run build` with `VITE_API_BASE_URL=/` | Same same-origin bundle as the Docker image |
| S3 sync | AWS CLI | `assets/*` with `Cache-Control: public,max-age=31536000,immutable`; everything else with `no-cache`; `--delete` removes obsolete hashed files (excluded from the second sync) |
| CloudFront | AWS CLI | `create-invalidation --paths "/" "/index.html"` |
| Smoke test | `curl` (only if `vars.APP_URL` is set) | `GET <APP_URL>/api/health` must succeed and `GET /login` must return `200`; `--retry 5 --retry-delay 10` |

Global settings: `permissions: contents: read` + `id-token: write`; `concurrency:
cd-main` with `cancel-in-progress: false` (deployments run one at a time, never cancelled
mid-flight).

**Immutable releases.** The deploy workflow tags every image with the full git SHA
(`:<sha>`) as well as `:latest`. For a strictly immutable release, run
`terraform apply -var-file=terraform.tfvars -var="backend_image_tag=<sha>"` so the task
definition pins the SHA instead of `:latest` (Terraform-managed task definition
revisions). The workflow keeps `:latest` + force-new-deployment as the zero-Terraform
path used in `docs/aws/README.md` section 10.4.

## 2. One-time setup

### 2.1 Provision the OIDC provider and deploy role (Terraform)

`infra/terraform/cicd.tf` creates (when `enable_github_oidc = true`, the default):

- `aws_iam_openid_connect_provider.github` for `https://token.actions.githubusercontent.com`,
  audience `sts.amazonaws.com`;
- IAM role `ai-chatbot-<env>-github-deploy` whose trust policy only allows
  `sts:AssumeRoleWithWebIdentity` for
  `repo:<github_repository>:ref:refs/heads/<github_branch>` (default
  `pm2828/ai-assistant` @ `main`);
- inline least-privilege policy: ECR login/push to the backend repository, read-only ECS
  describes + `ecs:UpdateService` on the backend service ARN, list/read/write/delete in
  the frontend bucket, `cloudfront:CreateInvalidation`/`GetInvalidation` on the
  distribution.

```powershell
terraform -chdir=infra/terraform apply -var-file=terraform.tfvars
terraform -chdir=infra/terraform output -raw github_actions_role_arn
```

If the AWS account already has GitHub's OIDC provider, either
`terraform import aws_iam_openid_connect_provider.github arn:aws:iam::<account>:oidc-provider/token.actions.githubusercontent.com`
before apply, or set `enable_github_oidc = false` and manage the role yourself. The
variable list (`github_repository`, `github_branch`, `github_oidc_thumbprints`) is in
`variables.tf`.

### 2.2 GitHub repository configuration

In GitHub: **Settings -> Secrets and variables -> Actions**.

**Secrets**

| Name | Value | Notes |
|------|-------|-------|
| `AWS_ROLE_ARN` | `terraform output -raw github_actions_role_arn` | Required by `deploy.yml`; not a secret by nature but kept as a secret so it is not echoed in logs/config globally |
| `SONAR_TOKEN` | SonarQube user token | Only when `SONAR_ENABLED = true` |

**Variables**

| Name | Value (`terraform output -raw ...`) | Notes |
|------|-------------------------------------|-------|
| `AWS_REGION` | `us-east-1` (or your `aws_region`) | Workflow defaults to `us-east-1` if unset |
| `ECR_REPOSITORY_URL` | `ecr_repository_url` | `<account>.dkr.ecr.<region>.amazonaws.com/ai-chatbot-dev-backend` |
| `ECS_CLUSTER_NAME` | `ecs_cluster_name` | `ai-chatbot-dev-cluster` |
| `ECS_SERVICE_NAME` | `ecs_service_name` | `ai-chatbot-dev-backend` |
| `FRONTEND_BUCKET_NAME` | `frontend_bucket_name` | `ai-chatbot-dev-frontend-<account>` |
| `CLOUDFRONT_DISTRIBUTION_ID` | `cloudfront_distribution_id` | |
| `APP_URL` | `frontend_url` | Optional; enables the CD smoke test |
| `SONAR_ENABLED` | `true` | Optional; when unset/false the SonarQube job is skipped |
| `SONAR_HOST_URL` | e.g. `https://sonar.example.com` or `https://sonarcloud.io` | Optional |
| `SONAR_PROJECT_KEY` | defaults to `ai-chatbot` | Optional |

No AWS access key IDs or secrets are stored in GitHub - only the role ARN.

### 2.3 Branch protection (recommended)

Require the CI checks (`Backend - compile + tests`, `Frontend - build`,
`Docker - build images`, and `SonarQube` when enabled) to pass before merging to `main`.
Since CD is triggered by CI completing on `main`, this makes "merge = deploy".

### 2.4 AWS prerequisites before the first CD run

`deploy.yml` assumes the stack already exists (performed once by the manual runbook in
`docs/aws/README.md` section 10): Terraform applied, the real OpenAI key stored in
Secrets Manager, the `db-init` task run, and at least one ECR image or the first CD push
itself. If the first deployment fails to become healthy because the schema was never
created, run `db-init` first (step 10.3 in that guide).

## 3. OIDC trust and permissions

GitHub Actions can request an OIDC token (`id-token: write`) containing claims such as
`repository`, `ref`, `workflow`, `aud`. `configure-aws-credentials` sends it to
`sts:AssumeRoleWithWebIdentity`; AWS verifies the token against the registered provider
and applies the role's trust policy:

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

- No static keys: nothing in GitHub can be stolen to access AWS outside a running job;
  credentials expire with the job (role session max 1 hour, `max_session_duration =
  3600`).
- The `sub` condition restricts assumption to the `main` branch of this repository. To
  further restrict to an approval-gated environment, add a `production` GitHub
  Environment and also allow `repo:<repo>:environment:production` in the trust policy
  (note: adding `environment:` to a job changes the default `sub` claim).
- The role policy (statement by statement) is `EcrLogin`, `EcrPushBackendImage`,
  `EcsReadForDeploy`, `EcsUpdateBackendService`, `FrontendBucketList`,
  `FrontendBucketObjects`, `CloudFrontInvalidation` in `cicd.tf`.
- Do not print AWS credentials or full env in workflow steps; `configure-aws-credentials`
  masks them, and no step here echoes them.

## 4. Pipeline troubleshooting guide

### 4.1 CI workflow failures

| Symptom (job / log) | Likely cause | Fix |
|---------------------|--------------|-----|
| Workflow does not exist / not listed | YAML in `.github/workflows` invalid or pushed to a non-default branch | GitHub shows invalid workflow errors under Actions; validate locally with Docker actionlint (section 5). Workflows only run from the default branch or PRs targeting it |
| `backend`: `Could not find a valid Docker environment` / Testcontainers fails at startup | Runner Docker daemon unavailable or Testcontainers cannot reach it | On `ubuntu-latest` this is usually transient (runner in bad state) - re-run the job. Do not disable Ryuk; check if a huge Docker pull timed out (`mysql:8.4` + `redis:7-alpine` on a cold cache) |
| `backend`: Hibernate validation / `Table not found` | `schema.sql` changed without updating entities or vice versa | Tests use `schema.sql` + `ddl-auto=validate`; run `mvn test` locally and fix the SQL/entity mismatch - the same test runs in CI |
| `backend`: 401/403/500 in `@WebMvcTest` | Missing `@MockitoBean` for a filter dependency | Reproduce locally with `mvn test -Dtest=AuthControllerTest`; mock the new dependency |
| `backend`: `mvn` dependency download timeout / 429 | Maven Central throttling on a cold cache | Re-run the job; caching (`cache: maven`) avoids redownloads on later runs |
| `frontend`: `npm ci` fails with lockfile out of sync | `package.json` changed without updating `package-lock.json` | Run `npm install` locally and commit the updated `frontend/package-lock.json` |
| `frontend`: build fails with Node engine error | Node version mismatch (Vite 7 needs 20.19+ / 22.12+) | Workflow pins Node 22; keep `engines`/local Node aligned |
| `docker`: build fails on `COPY`/context | New file excluded by `.dockerignore` or referenced outside context | Fix `.dockerignore` or the Dockerfile; reproduce with `docker build backend` locally |
| `docker`: frontend build fails on `VITE_API_BASE_URL` | Build arg value/pass-through changed | The workflow passes `VITE_API_BASE_URL=/`; check `frontend/Dockerfile` still declares `ARG` + `ENV` |
| `sonarqube` job skipped | `vars.SONAR_ENABLED` not `'true'` | Expected by default. Set the variable to enable it |
| `sonarqube`: `Not authorized` / 401 | `SONAR_TOKEN` missing/expired or `SONAR_HOST_URL` wrong | Re-create the token, check the host URL (no trailing slash) |
| `sonarqube`: `Quality gate failed` | Gate failure (`sonar.qualitygate.wait=true`) | Fix the reported issues or adjust the gate in SonarQube; job fails on purpose |
| CI passes locally but fails only in Actions | Different JDK patch / OS line endings / missing committed file | JDK 17 Temurin + Ubuntu; check `.gitattributes`/CRLF-sensitive files and that everything needed is committed (`git status`) |

### 4.2 CD workflow failures

| Symptom | Likely cause | Fix |
|---------|--------------|-----|
| CD never runs after CI passes | CI workflow name changed (the `workflow_run.workflows` list is `[CI]`), or CI ran on a non-`main` branch | Keep `name: CI`; CD only triggers for successful CI runs on `main`; or run `workflow_dispatch` manually on `main` |
| `Credentials could not be loaded` / `configure-aws-credentials` fails | `AWS_ROLE_ARN` secret missing, or workflow missing `id-token: write` | Re-add the secret from `terraform output -raw github_actions_role_arn`; keep `permissions: id-token: write` in `deploy.yml` |
| `Not authorized to perform sts:AssumeRoleWithWebIdentity` | Trust policy `sub`/`aud` mismatch: wrong repo/branch in `github_repository`/`github_branch`, role from another repo, or an `environment:` was added to the job without updating the trust policy | Compare the error's `sub` claim with `cicd.tf` (`repo:<owner>/<repo>:ref:refs/heads/main`); re-apply Terraform |
| `EntityAlreadyExists` during `terraform apply` for the OIDC provider | Account already has `token.actions.githubusercontent.com` | `terraform import` the existing provider or set `enable_github_oidc=false` |
| ECR login fails (`Cannot perform an interactive login` / 403) | `ECR_REPOSITORY_URL` variable missing/malformed, or role lacks `ecr:GetAuthorizationToken`/push | Check the variable format `<account>.dkr.ecr.<region>.amazonaws.com/<repo>`; the role in `cicd.tf` has `EcrLogin` + `EcrPushBackendImage` |
| `docker push` denied | Wrong registry/repo, or role policy not applied | Verify `ECR_REPOSITORY_URL`; re-apply Terraform so the inline policy exists |
| `ecs update-service` AccessDenied | Service ARN in the role policy does not match the cluster/service names (`ECS_CLUSTER_NAME`/`ECS_SERVICE_NAME`) | The policy is scoped to `${cluster}/${service}` from Terraform; re-apply if names changed |
| `aws ecs wait services-stable` exits with `Waiter ... failed: Max attempts exceeded` | New tasks fail readiness: schema missing, Secrets Manager values missing (OpenAI key `REPLACE_ME` is fine for health but DB secret must resolve), bad DB URL/SG, or task cannot pull the image | Check ECS service events + `/aws/ecs/<prefix>/backend` logs; run `db-init` (docs/aws/README.md 10.3); confirm the task definition's execution role has secret access. The deployment circuit breaker rolls back the bad revision |
| S3 sync AccessDenied | Bucket variable wrong or role policy scoped to another bucket | Use `terraform output -raw frontend_bucket_name`; re-apply Terraform |
| CloudFront invalidation AccessDenied | Wrong distribution ID, or role missing `cloudfront:CreateInvalidation` | Use `terraform output -raw cloudfront_distribution_id`; check `cicd.tf` |
| Smoke test fails `curl: (22)` / non-200 `/login` | CloudFront/S3 just updated (propagation), ECS tasks not yet healthy, or `APP_URL` wrong | `aws ecs wait services-stable` already ran; check CloudFront behaviour and S3 paths (`index.html` at bucket root); `curl --retry` covers short propagation; set `APP_URL=terraform output frontend_url` |
| Deploy succeeded but site still shows old version | CloudFront cache for `index.html` or invalidation path mismatch | The step invalidates `/` and `/index.html`; wait for invalidation complete; check `Cache-Control: no-cache` on `index.html` (the workflow syncs it with `--cache-control no-cache`) |
| Two deployments overlap / one is skipped | `concurrency: cd-main` (`cancel-in-progress: false`) queues them | Expected: deployments serialize; a queued run waits for the current one |
| Manual `workflow_dispatch` deploys but secrets/role missing | Dispatch is allowed only from `main` and requires the same secrets/variables | Run from `main` after section 2 setup |

### 4.3 Reading failures quickly

- **Job log**: first failing step; GitHub annotations show the exact line.
- **Test report artifact**: `backend-surefire-reports` is uploaded on backend failure
  (Actions -> run -> Artifacts).
- **AWS side**: ECS service events
  (`aws ecs describe-services --cluster <c> --services <s> --query 'services[0].events[:5]'`),
  CloudWatch logs `/aws/ecs/<prefix>/backend`, ALB target health
  (`aws elbv2 describe-target-health --target-group-arn ...`).

## 5. Local validation (no GitHub / AWS account needed)

```powershell
# 1. Lint both workflow files (actionlint + shellcheck inside the image)
docker run --rm --entrypoint /bin/sh -v "${PWD}:/repo:ro" -w /repo rhysd/actionlint:latest `
  -c 'actionlint -color; echo "exit=$?"'

# 2. Validate the Terraform change (OIDC provider + role)
docker run --rm --entrypoint /bin/sh `
  -v "${PWD}/infra/terraform:/src:ro" `
  -v "${PWD}/backend/src/main/resources/db/schema.sql:/schema.sql:ro" `
  hashicorp/terraform:1.9.8 /src/validate.sh

# 3. Run the same CI commands locally (Docker Desktop must be running)
#    Backend: all 104 tests incl. Testcontainers
cd backend; mvn -B -ntp verify; cd ..
#    Frontend: production build with same-origin API base
cd frontend; $env:VITE_API_BASE_URL="/"; npm ci --no-audit --no-fund; npm run build; Remove-Item Env:VITE_API_BASE_URL; cd ..
```

## 6. What is verified in this phase

- `rhysd/actionlint` (via Docker) on `.github/workflows/`: exit 0 - workflow syntax,
  expressions, contexts and embedded shell commands are valid.
- `terraform fmt -check` + `terraform validate` with the new `cicd.tf` (OIDC provider,
  trust policy, role, inline policy, output): `Success! The configuration is valid.`
  (AWS provider 6.75.0, random 3.9.1 from the committed lock file).
- Static review of the trust policy (`sub` pinned to repo + branch, `aud` pinned to
  `sts.amazonaws.com`), the least-privilege role policy, and the absence of any
  long-lived AWS credentials in the repository.

**Not verified (needs GitHub + AWS):** an actual Actions run, OIDC token exchange against
AWS, image push, ECS deployment, S3 sync, CloudFront invalidation, SonarQube scan against
a real server, and the smoke test against a deployed stack. `docs/aws/README.md` section
10 covers the first manual deploy; the first push to `main` after setup exercises CD.

## 7. Interview notes

See [`docs/interview-notes/phase-11-cicd.md`](../interview-notes/phase-11-cicd.md) for
pipeline design, OIDC deep dive, deployment strategies, security hardening and Q&A.
