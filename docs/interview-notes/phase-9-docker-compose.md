# Phase 9 - Docker & Docker Compose (interview notes)

Phase 9 packages the two applications into container images and wires the whole stack together
with `docker-compose.yml`: **mysql, redis, backend, frontend**. One command
(`docker compose up -d --build`) brings up the complete application behind a single origin
(`http://localhost:3000`) - nginx serves the built React bundle and reverse-proxies `/api/` to the
Spring Boot container. This is also the packaging the AWS phase (Phase 10) deploys: the backend
image becomes the ECS task, the frontend build becomes the S3/CloudFront artefact.

Key code:

- `backend/Dockerfile` - multi-stage: Maven + JDK 17 build -> `eclipse-temurin:17-jre-alpine`, non-root `app` (uid 10001)
- `backend/.dockerignore` - keeps `target/`, `.env*`, `.git` out of the build context
- `frontend/Dockerfile` - multi-stage: Node 22 `npm ci` + `vite build` -> `nginx:1.27-alpine`
- `frontend/nginx.conf` - SPA fallback, asset caching, gzip, `/healthz`, `/api/` reverse proxy
- `frontend/.dockerignore` - excludes `node_modules/`, `dist/`, `.env*` (keeps `nginx.conf`)
- `docker-compose.yml` - four services, health checks, `depends_on: condition: service_healthy`
- `.env.example` - new optional `BACKEND_PORT`, `FRONTEND_PORT`, `FRONTEND_API_BASE_URL`

---

## 1. What was built

```mermaid
flowchart LR
    U[Browser] -->|http://localhost:3000| F["frontend<br/>nginx :80<br/>SPA + /api proxy"]
    F -->|"proxy_pass http://backend:8080"| B["backend<br/>Spring Boot :8080<br/>uid 10001(app)"]
    B --> M[(mysql :3306)]
    B --> R[(redis :6379)]
    B -->|HTTPS| O[OpenAI Responses API]
    P[Postman :8080] --> B
```

| File | Purpose |
|------|---------|
| `backend/Dockerfile` | Build the fat jar with Maven, run it on a JRE-only Alpine image as a non-root user |
| `frontend/Dockerfile` | Build the Vite bundle with Node 22, serve it with nginx |
| `frontend/nginx.conf` | Static hosting + SPA fallback + reverse proxy + cache/security headers |
| `docker-compose.yml` | Build/run backend + frontend next to MySQL and Redis with health-gated startup |
| `.env.example` | Documents the three optional compose variables |

Runtime facts: `ai-chatbot-backend:local` 417 MB, `ai-chatbot-frontend:local` 74.1 MB.

## 2. Backend image: a multi-stage build

```dockerfile
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:17-jre-alpine AS runtime
RUN addgroup -S app && adduser -S -G app -u 10001 -H app
WORKDIR /app
COPY --from=build --chown=app:app /build/target/ai-chatbot-backend-0.0.1-SNAPSHOT.jar /app/app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
```

### 2.1 Why two stages?

- **Build tools never ship.** Maven and the JDK (~500 MB with the local repository) stay in the
  build stage; the runtime stage only carries `COPY --from=build` of the fat jar plus a JRE.
- **Smaller image, smaller attack surface.** No compiler, no Maven, no source code, no `.git` in
  the final image - only a JRE and one jar.
- **Same build in CI and locally.** The jar is produced by the same Maven command inside a pinned
  JDK 17 image, so "works on my machine" differences disappear.
- `spring-boot-maven-plugin` already produces an executable jar; no extra unpacking layer is
  needed.

### 2.2 Layer caching

Docker caches a layer until the files it was created from change. `pom.xml` is copied **before**
`src/`, so:

1. `COPY pom.xml` + `mvn dependency:go-offline` - cached until the POM changes (the expensive part:
   downloading dependencies).
2. `COPY src` + `mvn package` - reruns on every code change but resolves everything from the cached
   Maven repository layer.

Same idea for the frontend: `package.json` + `package-lock.json` first, `npm ci`, then `COPY . .`.

`-Dmaven.test.skip=true` skips test compilation and execution inside the image build: the tests in
Phase 7 need Testcontainers (a Docker daemon), which is not available inside `docker build`. CI
(Phase 11) runs the tests before building/pushing the image.

### 2.3 Non-root user

- `addgroup -S app && adduser -S -G app -u 10001 -H app` creates a system group/user without a home
  directory and with an explicit uid (helps security policies and volume permissions).
- `COPY --chown=app:app` makes the jar owned by that user; `USER app` switches the process.
- Verified: `docker inspect ai-chatbot-backend:local --format '{{.Config.User}}'` -> `app`,
  `docker exec ai-chatbot-backend id` -> `uid=10001(app) gid=101(app)`.
- Why: if an attacker escapes the JVM, they are a random uid without write access to the image
  filesystem, and container breakout techniques that rely on root are blocked. Kubernetes/ECS
  `runAsNonRoot` policies also reject images that run as root.

### 2.4 JVM flags in a container

- `-XX:MaxRAMPercentage=75.0`: the JVM sizes the heap from the **container memory limit**
  (cgroup-aware since Java 10). A hard-coded `-Xmx512m` would waste memory on a larger task or be
  OOM-killed on a smaller one (ECS Fargate task sizes come in fixed memory steps).
- `ENTRYPOINT` in **exec form** (`["java", ...]`) makes the JVM PID 1 and receives `SIGTERM`
  directly, so Spring Boot's graceful shutdown works instead of waiting for `docker stop` to kill
  the shell.
- JRE Alpine instead of JDK: ~180 MB base vs ~500 MB, and the app needs no compiler at runtime.

### 2.5 Build context and `.dockerignore`

`docker build` uploads everything in the context (minus `.dockerignore`) to the daemon. Without it,
`target/` (hundreds of MB) and `.env` would be sent and could be copied into the image by
`COPY . .`. The backend context only needs `pom.xml` + `src/`, the frontend context needs
everything except `node_modules/`, `dist/`, `.env*` (but **must keep `nginx.conf`** - it is copied
in stage 2; excluding it was one of the first mistakes caught while writing the files).

## 3. Frontend image: build once, serve statically

```dockerfile
FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
ARG VITE_API_BASE_URL=/
ENV VITE_API_BASE_URL=$VITE_API_BASE_URL
RUN npm run build

FROM nginx:1.27-alpine AS runtime
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
```

- **No Node.js at runtime.** React is compiled into static files; the production container is just
  nginx + ~400 kB of assets.
- `npm ci` installs exactly the lockfile versions (reproducible) and fails if the lockfile and
  manifest disagree.
- `ARG` vs `ENV`: Vite only exposes `VITE_*` variables that exist when `vite build` runs;
  `ARG VITE_API_BASE_URL` is a build-time input, `ENV` turns it into an environment variable for
  the build process. It is inlined into the JS bundle and **not** present in the final image -
  which also makes clear why it must never hold a secret.
- Default `/`: the client (`api/client.js`) does
  `(VITE_API_BASE_URL || 'http://localhost:8080').replace(/\/+$/, '')`, so `/` becomes an empty
  base URL and Axios sends same-origin `/api/...` requests. Checked in the built bundle: zero
  occurrences of `localhost:8080`.
- The build has no `.env` file to read (excluded by `.dockerignore`), so the build arg is the only
  way to configure the API base URL.

### 3.1 nginx configuration (`frontend/nginx.conf`)

| Location | Directive | Why |
|----------|-----------|-----|
| `/healthz` | `return 200 "ok\n"` | Cheap container health check; no disk access, logs off |
| `/assets/` | `try_files $uri =404` + `Cache-Control: public, max-age=31536000, immutable` | Vite filenames contain a content hash, so a new build produces a new name; the old file can be cached forever. A missing asset returns 404 instead of `index.html` |
| `/api/` | `proxy_pass $backend_upstream` + `proxy_read_timeout 90s` | Reverse proxy to the backend container. 90s because a send can wait for the provider (30s read timeout + retries) while nginx's default is 60s |
| `/` | `try_files $uri $uri/ /index.html` + `Cache-Control: no-cache` | SPA history fallback: `/chats/42` reloads return `index.html`, React Router renders the route. `index.html` must not be cached or clients keep loading old hashed asset names after a deploy |

Also enabled: gzip for text/CSS/JS/JSON/SVG (361 kB JS -> 136 kB), and `X-Content-Type-Options:
nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`.

### 3.2 The `add_header` inheritance trap

nginx inherits `add_header` from the enclosing level **only if the location declares no
`add_header` of its own**. The server-level security headers were therefore repeated inside
`location /assets/` and `location /`. The reverse problem appeared on `/api/`: because the server
block added headers, proxied responses carried nginx's copies **plus** Spring Security's identical
headers (`x-frame-options: DENY, DENY`). Adding one `add_header Cache-Control "no-store" always;`
inside `location /api/` stops the inheritance; Spring Security's own headers remain, single.

### 3.3 nginx runs workers unprivileged

The official nginx image starts a root master (needed to bind port 80) that drops privileges for
the worker processes (`docker top ai-chatbot-frontend` shows worker processes under a non-root
account). For stricter environments use `nginxinc/nginx-unprivileged` on port 8080.

## 4. Reverse proxy vs CORS (a real bug found in verification)

### 4.1 How Spring decides "this is CORS"

Spring's `CorsFilter` looks at the request URL (scheme + host + port **as the server sees it**) and
the `Origin` header. If they differ, the request is cross-origin and `CorsConfiguration` must allow
the origin; otherwise Spring answers **`403 Invalid CORS request`**.

Key detail: browsers send `Origin` not only for cross-origin requests. A **same-origin POST**
also carries `Origin: http://localhost:3000` (Fetch spec), so it must be classified correctly.

### 4.2 The bug: `Host: $host` drops the port

The first nginx config contained:

```nginx
proxy_set_header Host $host;      # "localhost"  (no port!)
```

nginx's `$host` is the host name without the port. The backend therefore believed its own URL was
`http://localhost/api/auth/register` (port 80), saw `Origin: http://localhost:3000`, treated the
request as cross-origin and rejected it - only `http://localhost:5173` is in
`CORS_ALLOWED_ORIGINS`.

Symptom: `GET /api/health` from curl worked (no `Origin` header), `GET`s from the browser worked
(no `Origin` on same-origin `GET`), but **every browser POST** (`register`, `login`, `send`)
returned `403 Invalid CORS request`. The API script had missed it because curl does not send
`Origin`.

Fix:

```nginx
proxy_set_header Host $http_host;  # client's Host header verbatim: "localhost:3000"
proxy_set_header X-Forwarded-Proto $scheme;
```

`$http_host` is the raw `Host` header sent by the client (host **and** port). The backend now sees
`http://localhost:3000`, identical to the `Origin`, so the request is same-origin and never enters
the CORS check at all.

### 4.3 Alternatives and why not

- **Add `http://localhost:3000` to `CORS_ALLOWED_ORIGINS`.** Works, but then every deployment
  host/port (staging, custom domain, another port) has to be listed, and the stack still pays for
  CORS classification on every request. Forwarding the correct `Host` is the root-cause fix.
- **`X-Forwarded-Host` with `server.forward-headers-strategy=framework`.** Also valid: Spring then
  builds the request URL from forwarded headers. More moving parts than `$http_host`.
- **`proxy_set_header Host backend:8080`.** Wrong for the same reason - the backend would see a
  different host than the browser's origin.

Same-origin proxying has further benefits: no preflight `OPTIONS` round-trips, one TLS certificate
in production (ALB/CloudFront domain), and the backend never needs to be publicly reachable.

## 5. Docker networking and service discovery

### 5.1 Service names are DNS names

Compose creates a user-defined bridge network where each service is resolvable by its name:
`backend`, `mysql`, `redis`. That is why the backend runs with
`DB_URL=jdbc:mysql://mysql:3306/...` and `REDIS_HOST=redis` - **inside a container `localhost` is
the container itself**, not the host. Compose fixes these two values in `docker-compose.yml`
instead of reading `DB_URL`/`REDIS_HOST` from `.env` (those point to `localhost:3306/6379` for
IDE runs).

Host-published ports (`3306`, `6379`, `${BACKEND_PORT:-8080}`, `${FRONTEND_PORT:-3000}`) are only
for tools on the host (Postman, browser, MySQL client).

### 5.2 nginx resolving the backend (container recreation)

With a plain `proxy_pass http://backend:8080;`, nginx resolves `backend` **once at startup** and
caches the IP for the lifetime of the worker. Recreating the backend container (new container =
new IP) would leave nginx sending traffic to a dead address until nginx is restarted - a classic
Compose "502 after `docker compose up -d backend`" bug.

```nginx
resolver 127.0.0.11 valid=10s ipv6=off;   # Docker's embedded DNS
set $backend_upstream http://backend:8080;
proxy_pass $backend_upstream;             # variable -> resolved per request
```

- `127.0.0.11` is Docker's embedded DNS server inside containers attached to a user-defined network.
- `proxy_pass` with a **variable** defers resolution from config load to request time; nginx
  re-resolves when the cached TTL (`10s`) expires, and also starts cleanly even if the backend is
  not up yet.
- **Caveat:** `proxy_pass` with a variable and **no URI part** forwards the original request URI
  unchanged (`/api/health` -> `http://backend:8080/api/health`), which is exactly what we want;
  adding a path (e.g. `http://backend:8080/`) would replace it.
- Verified: after deleting and recreating the backend container, `http://localhost:3000/api/health`
  answered `200` again without touching nginx.

### 5.3 Failure isolation

nginx serves the SPA from its own filesystem; only `/api/` depends on the backend. With the
backend container stopped:

| Request | Result |
|---------|--------|
| `GET /` (SPA) | `200` from nginx |
| `GET /healthz` | `200`, frontend container stays `healthy` |
| `GET /api/health` | `502 Bad Gateway` from nginx (fast error, not a hang) |

After `docker start ai-chatbot-backend` the proxy answered `200` again automatically.

## 6. Compose orchestration: health checks and startup order

```yaml
backend:
  depends_on:
    mysql:
      condition: service_healthy
    redis:
      condition: service_healthy
  healthcheck:
    test: ["CMD", "wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/api/health"]
    interval: 10s
    timeout: 5s
    retries: 10
    start_period: 30s

frontend:
  depends_on:
    backend:
      condition: service_healthy
```

- Plain `depends_on` only waits for the container to **start**, not to be ready. The backend is
  fail-fast on MySQL (`ddl-auto=validate`, Hikari 3s timeout) and would crash-loop while MySQL
  initialises (30s+ on a fresh volume). `condition: service_healthy` makes Compose wait until the
  dependency's health check passes - MySQL gets its own 30s `start_period` for first-time init.
- `start_period`: during this window a failing probe does not count against `retries`; Spring Boot
  takes ~20-25s to start in the container, so probes failing then are expected.
- **Liveness vs readiness.** The backend health check calls `/api/health`, which touches **no
  dependency** - the container is healthy as soon as the JVM serves HTTP. `/actuator/health`
  reports `DOWN` when MySQL *or Redis* is unreachable; using it here would mark the backend
  unhealthy during a Redis outage even though the app degrades gracefully (Phase 6), and Compose
  does not restart unhealthy containers anyway. `/actuator/health` stays the readiness endpoint for
  the ALB/ECS target group in Phase 10 (where an unhealthy target **is** removed from rotation).
- Probes use `wget` from BusyBox, already present in both Alpine images - no extra `curl` layer.
- `restart: unless-stopped`: services come back after a Docker Desktop restart; explicitly stopped
  containers stay stopped.

## 7. Configuration and secrets

- **Interpolation, not injection.** Compose reads the root `.env` only to substitute
  `${VAR:-default}` placeholders in `docker-compose.yml`. Every backend setting is listed with its
  default, mirroring `.env.example`, so the compose file documents the contract.
- **Precedence.** Shell environment variables override `.env` values during interpolation. That is
  how verification pointed the backend at a local stub without editing `.env`:
  `$env:OPENAI_API_KEY='test-key'; $env:OPENAI_BASE_URL='http://host.docker.internal:18080/v1'; docker compose up -d`.
  (After recreating a single service, pass the overrides again - the container keeps the env it
  was created with.)
- **Nothing secret in images.** `OPENAI_API_KEY` and `JWT_SECRET` arrive as runtime environment
  variables. `docker inspect <image>` shows no application env; they only appear in the container's
  runtime config, which is where ECS task definitions / Secrets Manager inject them in Phase 10.
  Never pass secrets as `ARG`/`ENV` in a Dockerfile: build args are recorded in image history.
- `host.docker.internal` resolves to the host from inside a Docker Desktop container (used only in
  verification to reach the stub; production uses `https://api.openai.com/v1`).
- New optional variables: `BACKEND_PORT` (default `8080`), `FRONTEND_PORT` (default `3000`),
  `FRONTEND_API_BASE_URL` (default `/`).

## 8. Verification

| Check | Result |
|-------|--------|
| `docker compose config` | valid; services mysql, redis, backend, frontend |
| `docker compose build backend frontend` | both images built; backend 417 MB, frontend 74.1 MB |
| `docker compose up -d` | all four services `healthy` (backend ~25s first start, ~18-24s on restart) |
| Backend non-root | image `User=app`; `id` -> `uid=10001(app)`; jar owned by `app`; no secrets in image env |
| Static via nginx | `/` 200 `no-cache` + security headers; `/chats/42` 200 SPA fallback; hashed JS 200 `immutable`; gzip 361 kB -> 136 kB; missing asset 404; `/healthz` 200 |
| API via proxy | 401 without token; register 201 -> login -> `/me` -> create chat -> send -> stub reply (32 tokens) -> same-key replay returns same assistant id -> detail 2 messages -> delete 204 |
| Browser (Playwright, composed stack) | redirect to `/login`, register + auto-login, new chat, send, reply, reload keeps 4 messages; all requests same-origin `/api/...`; no console errors |
| Failure isolation | backend stopped -> `/` and `/healthz` 200, `/api/health` 502, frontend healthy; backend started -> 200 without nginx reload |
| Stub provider | host Node stub on `:18080`; backend container reaches it via `host.docker.internal:18080` |

Bugs found and fixed during verification:

1. **Same-origin POST rejected with 403 `Invalid CORS request`** - `Host: $host` dropped `:3000`;
   fixed with `Host: $http_host` (Section 4).
2. **Duplicated security headers on `/api/`** - nginx inherited server-level `add_header`s onto
   proxied responses that already carried Spring Security's; fixed with an `add_header` in
   `location /api/` (Section 3.2).

Not re-tested: initialising a brand-new `mysql-data` volume (the local volume already contained
data from earlier phases); the init path was covered in Phase 2.

Test data left in the local MySQL: users `dock_ui_2812a` (created by an `Origin`-header curl test)
and `dock_ui_2812b` with chat 32 (4 messages).

## 9. Pitfalls checklist

- `COPY` the manifest before the sources, or every code change re-downloads dependencies.
- Never put `.env` in the build context; check `.dockerignore` (and that it does not exclude files
  the runtime stage copies, like `nginx.conf`).
- Do not run as root; `COPY --chown` so the non-root user owns its files.
- Use exec-form `ENTRYPOINT` for signal handling; size the heap with `MaxRAMPercentage`.
- Inside a container `localhost` is the container: use service names, and expose host ports only for
  host-side tools.
- When a reverse proxy sits in front of Spring, forward `Host` **with the port** (`$http_host`) and
  `X-Forwarded-For`/`X-Forwarded-Proto`.
- `proxy_pass http://service:port;` caches DNS at startup; use `resolver` + a variable when
  containers are recreated.
- SPA: fallback to `index.html` for unknown paths, no-cache the HTML, cache hashed assets forever.
- Health check = liveness for the container, dependency-aware readiness only where the load
  balancer needs it.
- Verify from a browser, not only curl: CORS, cookies and `Origin` behaviour only show up there.

## 10. Q&A

**Q1. Why multi-stage builds instead of one Dockerfile stage?**
The build needs Maven/JDK and downloads ~hundreds of MB of dependencies; runtime only needs a JRE
and the jar. Two stages keep the final image small and remove compilers and source code, reducing
the attack surface while giving the same reproducible build locally and in CI.

**Q2. Why copy `pom.xml` before `src/`?**
Layer caching: dependency resolution is the slow step and depends only on the POM. Copying sources
afterwards means code edits reuse the cached dependency layer.

**Q3. Why run the container as a non-root user and how is it done?**
Least privilege: a compromised process should not have root inside the container (and cannot write
to the image filesystem). `addgroup/adduser` create `app` with uid 10001, `COPY --chown=app:app`
puts the jar under that user, `USER app` switches to it before `ENTRYPOINT`.

**Q4. Why `-XX:MaxRAMPercentage` instead of `-Xmx`?**
It derives the heap limit from the container memory limit (cgroup-aware JVM). The same image can
run on different task sizes (512 MB - 4 GB on ECS) without rebuilding or tuning flags, and it
avoids the OOM-kill that follows an `-Xmx` larger than the container limit.

**Q5. How does the frontend image avoid Node.js at runtime?**
Stage 1 (Node 22) runs `npm ci` + `vite build`, producing static files in `dist/`. Stage 2 copies
only `dist/` and `nginx.conf` into `nginx:alpine`. React runs in the browser; the server only
serves files.

**Q6. `ARG` vs `ENV` in the frontend Dockerfile - why both `VITE_API_BASE_URL`?**
`ARG` accepts a value at build time (`--build-arg` / compose `build.args`). `ENV` makes it visible
to the `RUN npm run build` process, where Vite inlines `VITE_*` into the bundle. The value does not
land in the final image, which is also why it must be public data.

**Q7. Why does the browser not need CORS in this stack?**
nginx serves the SPA and proxies `/api/` from the same scheme/host/port, so every request is
same-origin. CORS is a browser cross-origin mechanism; same-origin requests skip it entirely.

**Q8. What exactly went wrong with `Host: $host` and why did curl not notice?**
`$host` is the host name without the port; the backend saw `http://localhost/api/...` while the
browser sent `Origin: http://localhost:3000`, so Spring treated same-origin browser POSTs as
cross-origin and answered 403. curl sends no `Origin` header, so scripted tests passed. Fix:
`proxy_set_header Host $http_host`. Lesson: verify in a browser, and notice that browsers attach
`Origin` to POSTs even same-origin.

**Q9. Could you have fixed it by adding the origin to `CORS_ALLOWED_ORIGINS`?**
Yes, but it treats the symptom: every new host/port (staging, custom domain) would need to be
listed. Forwarding the correct `Host` makes the request genuinely same-origin, needs no CORS
configuration, and removes preflight requests.

**Q10. Why does nginx need `resolver` + a variable `proxy_pass`?**
A literal upstream name is resolved once when nginx starts; a recreated backend container gets a new
IP and nginx would keep hitting the old one until restarted. With Docker's embedded DNS
(`127.0.0.11`) and a variable, nginx re-resolves per request and honours `valid=10s`.

**Q11. Why is `/api/health` used as the Compose health check instead of `/actuator/health`?**
`/api/health` is liveness: it never touches MySQL or Redis, so the container is healthy as soon as
Spring Boot serves requests. `/actuator/health` includes dependencies and would mark the backend
unhealthy during a Redis outage even though chat keeps working (graceful degradation, Phase 6).
Readiness that includes dependencies belongs on the load balancer / orchestrator (ALB in Phase 10).

**Q12. Why `depends_on: condition: service_healthy` rather than plain `depends_on`?**
Plain `depends_on` waits only for container start; the backend would start against a MySQL that is
still initialising and crash (fail-fast datasource). The healthy condition waits for `mysqladmin
ping` / `redis-cli ping` to pass.

**Q13. How are secrets kept out of the images?**
`.env` is excluded from both build contexts and is only used by Compose for interpolation; the
backend receives `OPENAI_API_KEY`/`JWT_SECRET` as runtime environment variables. Build args are
visible in image history, so secrets are never passed as `ARG`/`ENV`. `docker inspect` of the
images shows no application secrets.

**Q14. Why configure `Cache-Control: no-cache` for `index.html` and `immutable` for `/assets/`?**
Vite outputs content-hashed filenames under `/assets/` - a changed file gets a new name, so the old
one can be cached forever. `index.html` references the current hashes; if it were cached, clients
would request deleted asset names after a deploy. `no-cache` (revalidate) makes every deploy
visible on the next page load.

**Q15. Why does putting a backend behind nginx change nothing for the SPA routing?**
The SPA uses client-side routes (`/chats/42`); a page reload sends that path to nginx, which has no
such file. `try_files $uri $uri/ /index.html` returns the app shell, and React Router reads the URL
and renders the right screen. Assets that miss return 404 instead of HTML.

**Q16. What is the difference between the container health check and the `depends_on` condition?**
The health check is a recurring probe that marks the container `healthy`/`unhealthy` in Compose
(and in ECS for the ALB). `depends_on: condition: service_healthy` consumes that state once at
startup to order the boot. A service can be `healthy` and later `unhealthy` (e.g. backend stopped)
without Compose restarting it - `restart: unless-stopped` only reacts to process exit.

**Q17. How would this compose stack differ in production (Phase 10)?**
Same backend image pushed to ECR and run on ECS Fargate behind an ALB (health check
`/actuator/health`), MySQL replaced by RDS in private subnets, Redis by ElastiCache (optional),
secrets injected from Secrets Manager, logs to CloudWatch. The frontend is not an nginx container
on AWS: `npm run build` output goes to S3, served by CloudFront, with `/api/*` routed to the ALB
(same-origin again, no CORS). The multi-stage Dockerfile is the artefact CI builds and pushes.

**Q18. What would you improve next?**
Split the backend image into Spring Boot layertools layers (`jarmode=tools` or `layertools`) for
faster cacheable rebuilds and smaller diffs; add an image vulnerability scan (Trivy) and SBOM in CI;
run the frontend container as `nginx-unprivileged`; add a `.env`-independent `docker compose
--profile` for tests; pin base images by digest and add Renovate/Dependabot; add a `HEALTHCHECK`
instruction or rely on Compose/ECS as here; test the fresh-volume initialisation in CI.
