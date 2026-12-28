# Frontend - AI Chatbot (React 19 + Vite 7)

Single-page React app for the AI Chatbot. It talks only to the Spring Boot REST API
(`http://localhost:8080` by default) - the OpenAI API key never reaches the browser.

- **Stack:** React 19, Vite 7, React Router 7, Axios. Plain CSS (design tokens in
  `src/styles/global.css`), inline SVG icons (`src/components/Icons.jsx`), no CSS
  framework and no icon library.
- **Docs:** main [README](../README.md) Section 12 (frontend) and Section 13 (Docker), and
  [interview notes](../docs/interview-notes/phase-8-react-frontend.md).

## Prerequisites

- Node.js **20.19+ or 22.12+** (Vite 7 requirement; Node 24 also works) and npm
- Backend running on `http://localhost:8080` (see the main README, Section 5)
- MySQL + Redis containers: `docker compose up -d mysql redis`

## Quick start

```powershell
cd frontend
Copy-Item .env.example .env      # optional - default VITE_API_BASE_URL is http://localhost:8080
npm install
npm run dev                      # http://localhost:5173
```

| Script | What it does |
|--------|--------------|
| `npm run dev` | Vite dev server on `:5173` (`strictPort`) with hot reload and a `/api` proxy-free direct call to `VITE_API_BASE_URL` |
| `npm run build` | Production build into `dist/` (JS ~361 kB / 117 kB gzip, CSS ~21 kB) |
| `npm run preview` | Serves the built bundle on `:4173` |

## Docker

`Dockerfile` builds the bundle with Node 22 and serves it from `nginx:1.27-alpine`
(`nginx.conf`): SPA fallback, immutable caching for `/assets/`, gzip, `/healthz`, and
`/api/` reverse-proxied to `http://backend:8080` on the Compose network.

```powershell
# From the repo root: builds backend + frontend and starts the whole stack
docker compose up -d --build      # frontend on http://localhost:3000

# Frontend image alone (expects a backend reachable as "backend" on a Docker network)
docker build -t ai-chatbot-frontend:local .
```

- `VITE_API_BASE_URL` defaults to `/` in the image, so the bundle calls the API
  same-origin (`/api/...`) and nginx proxies it - no CORS involved. Override with
  `docker build --build-arg VITE_API_BASE_URL=http://localhost:8080 -t ... .` to call a
  backend directly (then allow `http://localhost:3000` in `CORS_ALLOWED_ORIGINS`).
- `proxy_set_header Host $http_host` keeps the browser's port; with `$host` Spring sees
  the proxied same-origin POST as cross-origin and answers `403 Invalid CORS request`.
- `.dockerignore` keeps `node_modules/`, `dist/` and `.env*` out of the image (the env
  file is never copied; the API base URL is the build arg).

## AWS (S3 + CloudFront)

In production the same `npm run build` output is uploaded to a **private S3 bucket** and
served by **CloudFront** instead of the nginx container. Build with
`VITE_API_BASE_URL=/` (the default in the AWS runbook): CloudFront routes `/api/*` to the
ALB and rewrites extensionless SPA routes to `/index.html` with a CloudFront Function.
Build it on the same platform-independent steps as Docker (`npm ci`, `npm run build`).
See main README Section 14 and [`docs/aws/README.md`](../docs/aws/README.md) (runbook
step 10.5) - the `Host` header is rewritten at CloudFront, so the CloudFront domain is
whitelisted in the backend's `CORS_ALLOWED_ORIGINS`.

## Environment

| Variable | Default | Notes |
|----------|---------|-------|
| `VITE_API_BASE_URL` | `http://localhost:8080` | Backend base URL. **Inlined at build time.** `VITE_*` variables are public - never put secrets in `.env`. |

The backend's CORS configuration must allow the dev origin (`http://localhost:5173`,
already set in `CORS_ALLOWED_ORIGINS`) and expose `Retry-After`.

## Project structure

```
frontend/
├── Dockerfile              # node:22 build -> nginx:1.27 static + /api proxy
├── nginx.conf              # SPA fallback, asset cache, reverse proxy to backend:8080
├── .dockerignore
├── .env.example            # VITE_API_BASE_URL=http://localhost:8080
├── index.html
├── package.json
├── vite.config.js          # dev :5173 strictPort, preview :4173
├── public/favicon.svg
└── src/
    ├── main.jsx            # StrictMode > BrowserRouter > AuthProvider > App (imports global.css first)
    ├── App.jsx             # routes: /login, /register, / (protected), /chats/:chatId (protected), * -> /
    ├── api/
    │   ├── client.js       # Axios instance: base URL, 60s timeout, JWT request interceptor, global 401 handler
    │   ├── auth.js         # register, login, fetchMe
    │   └── chats.js        # listChats, createChat, getChat, sendMessage (Idempotency-Key), deleteChat
    ├── auth/
    │   ├── AuthContext.jsx # session state machine + login/register/logout/retryBootstrap
    │   └── storage.js      # localStorage token/user with in-memory fallback
    ├── components/
    │   ├── AuthLayout.jsx        # split brand panel + form card
    │   ├── ProtectedRoute.jsx    # checking -> spinner, unreachable -> retry screen, anonymous -> /login
    │   ├── ConnectionScreen.jsx  # "Can't reach the server" + Try again (keeps stored token)
    │   ├── LoadingScreen.jsx
    │   ├── ChatSidebar.jsx       # chat list, new chat, inline delete confirm, user chip, mobile drawer
    │   ├── MessageList.jsx       # bubbles, typing dots, failed-exchange card, auto-scroll
    │   ├── MessageInput.jsx      # auto-grow textarea (max 4000), Enter sends, Shift+Enter newline
    │   └── Icons.jsx             # inline SVG icon set
    ├── pages/
    │   ├── LoginPage.jsx
    │   ├── RegisterPage.jsx
    │   └── ChatPage.jsx    # chat workspace state owner
    ├── styles/
    │   ├── global.css      # tokens, reset, buttons, spinners, banners, status screens
    │   ├── auth.css        # login / register
    │   └── chat.css        # sidebar + conversation + composer, responsive at 820px
    └── utils/
        ├── errors.js       # toApiError -> { status, message, fieldErrors, retryAfter }
        └── format.js       # message/chat time, token tooltip, initials
```

## How it works

### Session flow

`AuthProvider` tracks `status`:

| `status` | Meaning | UI |
|----------|---------|----|
| `checking` | Stored token is being verified with `GET /api/auth/me` | Full-screen spinner |
| `authenticated` | Token and profile are valid | Routes render |
| `anonymous` | No token, logout, or a real `401` | `/login` |
| `unreachable` | Token exists but backend is `503` / unreachable | "Can't reach the server" + **Try again**; token is kept |

- Token and user live in `localStorage` (`ai-chatbot.token`, `ai-chatbot.user`).
- The Axios request interceptor adds `Authorization: Bearer <token>`.
- On `401` from any endpoint **except** `/api/auth/login` and `/api/auth/register`, the
  response interceptor clears storage and emits `UNAUTHORIZED_EVENT`; `AuthContext` logs
  out with a "session expired" notice. Wrong credentials stay a form error.
- `ProtectedRoute` redirects to `/login` with `state.from`; a successful login returns to
  that internal path.

### Sending a message

1. Enter (or the send button) clears the composer and shows a pending user bubble
   ("Sending...") plus typing dots immediately. A `crypto.randomUUID()` key becomes the
   `Idempotency-Key`.
2. `POST /api/chats/{chatId}/messages`.
3. On `201` the pending bubbles are replaced by the persisted `userMessage` /
   `assistantMessage` (deduplicated by id); the chat moves to the top of the sidebar.
4. On failure (`502` / `503` / `504` / `429` / network) the bubble stays and is marked
   "Not sent" with an alert card: message, optional `Retry-After` hint, **Retry** and
   **Dismiss**.
   - **Retry** reuses the **same** `Idempotency-Key` with the same content: a failed
     provider call stored nothing, so the server tries again; a request that actually
     committed is replayed instead of duplicating messages.
   - **Dismiss** restores the text into the composer when it is empty.

### Error and loading states

Sidebar skeleton while the list loads; inline error + Try again if it fails; "Loading
chat..." while opening a chat; error panel with Try again / Back to start if the chat
cannot be loaded; inline field errors on forms (server `fieldErrors` merged); banners for
create/delete failures; a global 401 handler. See the table in the main README, Section
12.6.

### Responsive layout

Above 820px the sidebar is a fixed 300px dark column. At 820px and below it becomes an
off-canvas drawer opened by the header hamburger (backdrop click or Escape closes it;
focus moves to the drawer when opened). `prefers-reduced-motion` disables decorative
animations. All buttons/inputs have `:focus-visible` rings; errors use `role="alert"`.

## Convention

`src/styles/global.css` is imported first in `main.jsx` so page stylesheets
(`auth.css`, `chat.css`) come later in the bundle and can override shared primitives
such as `.icon-button`. Importing a page stylesheet before `global.css` once caused
`.icon-button { display: inline-flex }` to win over `.menu-button { display: none }`
and show the hamburger on desktop - keep global styles first.

## Verified flows

`npm run build` plus a browser end-to-end run against the real backend with a local
OpenAI Responses API stub:

- logged-out redirect -> register (validation errors) -> auto-login -> dashboard
- new chat -> send -> assistant reply with token count
- simulated provider failure -> "Not sent" + error card -> Retry succeeds, no duplicate
- reload keeps the session and messages
- second chat + sidebar switching
- delete chat with inline confirmation -> welcome panel
- mobile 390x844 off-canvas sidebar
- logout -> wrong-password banner -> re-login with chats restored

In the Docker Compose stack (main README Section 13) the same flows were re-checked in a
browser against `http://localhost:3000` (nginx serving the built bundle, `/api` proxied
to the backend container, stub OpenAI provider): register -> new chat -> send -> reply ->
reload keeps all 4 messages, with no console errors and only same-origin requests.

There are no automated frontend unit/E2E tests in this phase (verification was manual +
browser-driven); adding Vitest + Playwright is a natural follow-up.
