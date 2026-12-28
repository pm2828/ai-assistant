# Phase 8 - React frontend (interview notes)

Phase 8 adds the single-page client in `frontend/`: **React 19 + Vite 7 + React Router 7 +
Axios**, plain CSS with design tokens and hand-written inline SVG icons (no CSS framework, no
icon library). It covers registration, login with a JWT session, the chat dashboard (sidebar
with pagination, new chat, message list, composer), and every loading/error state produced by
the backend's error contract from Phases 5-6.

Key code:

- `frontend/package.json`, `vite.config.js`, `index.html`, `.env.example` - Vite 7 scaffold, dev `:5173` (`strictPort`)
- `src/api/client.js` - Axios instance: `VITE_API_BASE_URL`, 60s timeout, Bearer request interceptor, global 401 handler
- `src/api/auth.js`, `src/api/chats.js` - one function per backend endpoint (`sendMessage` sends `Idempotency-Key`)
- `src/auth/storage.js`, `src/auth/AuthContext.jsx` - localStorage token/user + four-state session machine
- `src/utils/errors.js` - `toApiError` maps `ErrorResponse` to `{ status, message, fieldErrors, retryAfter }`
- `src/pages/LoginPage.jsx`, `src/pages/RegisterPage.jsx` - auth screens with validation and redirect-back
- `src/pages/ChatPage.jsx` - chat workspace: sidebar list, active chat, optimistic exchange, draft, errors
- `src/components/ChatSidebar.jsx`, `MessageList.jsx`, `MessageInput.jsx`, `AuthLayout.jsx`, `ProtectedRoute.jsx`, `ConnectionScreen.jsx`, `LoadingScreen.jsx`, `Icons.jsx`
- `src/styles/global.css`, `auth.css`, `chat.css` - tokens/primitives, auth layout, chat layout (breakpoint 820px)
- `src/utils/format.js` - local-time formatting, token tooltips, avatar initials

---

## 1. What was built

```mermaid
flowchart LR
    subgraph Browser["Browser - React SPA (Vite :5173)"]
        R[React Router] --> P[Login / Register / ChatPage]
        P --> AC[AuthContext]
        P --> AX[Axios client]
        AX --> LS[(localStorage token)]
    end
    AX -->|"Authorization: Bearer ..."| API["Spring Boot REST API :8080"]
    API --> DB[(MySQL)]
    API --> REDIS[(Redis cache + rate limit)]
    API -->|"server-side only"| OAI[OpenAI Responses API]
```

- Routes: `/login`, `/register`, `/` (protected, welcome state), `/chats/:chatId` (protected, conversation), `*` -> `/`.
- The browser only ever sees the REST API. The OpenAI key and JWT signing secret stay on the server.
- No state library and no CSS framework: the app is small enough that one page component owning
  the workspace state plus a context for the session is simpler to reason about than Redux.

## 2. Architecture and state ownership

### 2.1 Where does state live?

| State | Where | Why |
|-------|-------|-----|
| Session (`user`, `token`, `status`, `notice`) | `AuthContext` | Needed by routes, pages and the Axios interceptor; changes rarely |
| Chat list, active chat, pending exchange, draft, sidebar open, action errors | `ChatPage` (`useState` + refs) | All interactive chat state is used by one screen; keeping it in one place avoids prop-drilling stores and stale copies between sidebar and conversation |
| Form fields | `LoginPage` / `RegisterPage` local state | Page-local, thrown away on navigation |

`ChatPage` passes plain props and callbacks down (`ChatSidebar`, `MessageList`, `MessageInput`).
The children are presentational; they never call the API themselves. That makes it easy to
later lift state into a reducer or React Query without touching the components.

### 2.2 Dependency direction

```
pages -> components -> api / utils
pages -> auth (useAuth)
api/client -> auth/storage (token read, clear on 401)
```

The API layer never imports React; the session module never imports Axios. The 401 bridge is a
DOM custom event (`ai-chatbot:unauthorized`) so `client.js` stays framework-free.

## 3. Authentication in the SPA

### 3.1 Token storage trade-off

The JWT is stored in `localStorage` (`ai-chatbot.token`) together with the cached profile
(`ai-chatbot.user`).

| Option | Pros | Cons |
|--------|------|------|
| `localStorage` (chosen) | Survives reloads and tabs, trivial to send as `Authorization: Bearer` | Readable by any script on the origin -> XSS can steal it |
| Memory only | Not readable after page load | Lost on every refresh; needs refresh-token flow |
| HttpOnly `SameSite` cookie | Not readable by JS, CSRF mitigated by `SameSite` | Needs CSRF strategy (`SameSite=Lax/Strict` + CSRF token for cross-site), different auth flow |

Mitigations in this app: React escapes all rendered content (messages are rendered as text
nodes with `white-space: pre-wrap`, never `dangerouslySetInnerHTML`), the token lives 15 minutes
(`JWT_EXPIRATION`), and any `401` immediately clears storage and returns to `/login`. In a
production hardening pass I would move to an HttpOnly cookie or a short-lived access token in
memory plus a refresh cookie.

`storage.js` wraps every `localStorage` call in try/catch with an in-memory fallback, because
private-mode browsers or strict settings can throw on access.

### 3.2 The four-state session machine

```mermaid
stateDiagram-v2
    [*] --> anonymous: no stored token
    [*] --> checking: stored token found
    checking --> authenticated: GET /api/auth/me 200
    checking --> anonymous: 401 (session expired notice)
    checking --> unreachable: 503 / network error
    unreachable --> checking: Try again
    authenticated --> anonymous: logout() / 401 interceptor
    anonymous --> authenticated: login / register success
```

- `checking`: a stored token is being validated with `GET /api/auth/me` (never trust a cached
  token blindly - the user may have been deleted or the role changed, and the token may be
  expired or signed with an old ephemeral key).
- `unreachable`: a **503 or network failure must not clear the session**. The token is kept
  and a "Can't reach the server" screen offers Try again. This mirrors the backend contract:
  only `401` means "credentials invalid".
- `anonymous`: no token, explicit logout, or a real `401`. The notice "Your session has expired.
  Please sign in again." is shown once on `/login`.

### 3.3 Axios interceptors

```js
// request: attach the bearer token when present
if (getToken()) config.headers.Authorization = `Bearer ${token}`;

// response: on 401 from an authenticated endpoint, drop the session
if (status === 401 && !isCredentialEndpoint(config.url) && getToken()) {
  clearAuth();
  emitUnauthorized();
}
```

`AuthProvider` listens for `UNAUTHORIZED_EVENT` and calls `logout(SESSION_EXPIRED_MESSAGE)`.
Any request failing with `401` - list, get chat, send, delete, `/api/auth/me` - therefore ends
in the same place.

### 3.4 Why exclude `/api/auth/login` and `/api/auth/register`?

A wrong password returns `401` from `/api/auth/login`. If the interceptor treated every `401`
the same, the login screen would show "Your session has expired" and swallow the real message
("Invalid username/email or password"). Excluding the two credential endpoints lets the form
show the backend message. Registration is excluded for symmetry (a future `401` there would
also be a form-level problem).

### 3.5 Protected routes and redirect-back

`ProtectedRoute` returns:

- `<LoadingScreen />` while `status === 'checking'`
- `<ConnectionScreen onRetry={retryBootstrap} />` while `status === 'unreachable'`
- `<Navigate to="/login" replace state={{ from: location }} />` when anonymous
- the children when authenticated

`LoginPage` reads `location.state.from` and navigates back after login, accepting only
internal paths that start with `/` and are not `/login` or `/register` (open-redirect guard).

### 3.6 StrictMode double effects

In development React 19 `StrictMode` mounts, unmounts and remounts components, so effects run
twice. `verifySession` uses a `bootstrapRun` ref: each call increments the run id and a
response is applied only if it is still the latest. The same pattern guards chat list and chat
detail loads. Without it, an earlier slow response could overwrite a newer one.

## 4. API layer and error contract

### 4.1 `VITE_API_BASE_URL`

`import.meta.env.VITE_API_BASE_URL` (default `http://localhost:8080`, trailing slashes stripped)
is **inlined by Vite at build time**. Two implications to mention in interviews:

- Changing the URL requires a rebuild, not a server restart.
- Anything `VITE_*` is visible in the bundle. Only public configuration (base URLs, feature
  flags) belongs there - never API keys.

### 4.2 `toApiError` - one error shape for the UI

The backend returns the same `ErrorResponse` for every failure (`status`, `error`, `message`,
`path`, optional `fieldErrors`). `toApiError(axiosError)` produces:

```js
{ status, message, fieldErrors, retryAfter }
```

- `message` comes from `data.message` (human-readable, safe to display).
- `fieldErrors` maps Bean Validation fields to messages (used by forms).
- `retryAfter` reads the `Retry-After` header (exposed by CORS) for `429` hints.
- Axios timeout (`ECONNABORTED`) and network errors get explicit messages.

Components never inspect `error.response`; they only use the normalised object.

### 4.3 Client validation mirrors the server, server wins

`RegisterPage` repeats the `RegisterRequest` rules (username 3-50 `[a-zA-Z0-9_]`, email
format, password 8-72, confirm match) so obvious mistakes avoid a round trip. When the server
still rejects (`400` with `fieldErrors`, or `409` "Username is already taken" / "Email is
already registered"), the response fields are merged into the same inline error state.

## 5. The chat workspace

### 5.1 URL is the source of truth for the active chat

`/chats/:chatId` drives the selection, so reloads, deep links and browser back/forward all
work. `parseChatId` accepts only positive integers; anything else redirects to `/`. The
`activeChatId` is derived from `useParams`, and an effect resets per-chat state (active chat,
pending send, draft, errors) and loads `GET /api/chats/{id}` whenever it changes.

### 5.2 Stale-response guards

Every async list/detail loader keeps a monotonically increasing request id in a ref:

```js
const requestId = ++chatRequestId.current;
const data = await chatsApi.getChat(chatId);
if (requestId !== chatRequestId.current) return; // a newer request superseded this one
```

Switching chats quickly (A -> B) cannot let A's slower response overwrite B. The send
completion has a different guard: it only appends to `activeChat` if `current.id === chatId`,
so navigating away while a reply is in flight does not corrupt the chat now on screen.

### 5.3 Derived render state instead of boolean soup

`ChatPage` derives what to show instead of juggling `isLoading`, `hasError`, `isReady` flags:

- `displayedChat = activeChat?.id === activeChatId ? activeChat : null` (no flash of the
  previous chat during the render before the load effect runs)
- `chatFailure = chatError?.chatId === activeChatId ? chatError.message : null`
- `pending = pendingSend?.chatId === activeChatId ? pendingSend : null`

Render branches: no chat selected -> welcome; selected but neither data nor failure -> loading;
failure -> error panel; data -> `MessageList` + `MessageInput`.

### 5.4 Sidebar pagination and ordering

- First page is `GET /api/chats?page=1&size=20`; "Load older chats" requests the next page
  and appends, deduplicating by id.
- After a successful send the chat is moved to the top of the local list and its `updatedAt`
  is set from the returned message - the backend sorts by `updatedAt DESC`, so this matches
  what a refetch would show (and matches the Redis cache eviction on the server).
- Delete removes the row and, when the active chat is deleted, navigates to `/`. A `404` on
  delete also removes the row locally (already gone server-side) instead of showing an error.
- Deleting the chat that currently has an in-flight send is disabled to avoid a send landing
  on a deleted chat.

## 6. Optimistic send + idempotent retry

### 6.1 Why optimistic UI?

An AI reply can take seconds. Waiting for the round trip before showing anything feels broken.
The user's bubble and a typing indicator render immediately; the server response later swaps
the pending exchange for the persisted messages.

### 6.2 Sequence

```mermaid
sequenceDiagram
    participant U as User
    participant C as ChatPage
    participant A as Axios client
    participant B as Backend
    U->>C: Enter ("Hello")
    C->>C: generate key, clear draft, pending={sending}
    C->>A: POST /api/chats/{id}/messages + Idempotency-Key + Bearer
    A->>B: ...
    alt 201
        B-->>A: { chatId, userMessage, assistantMessage }
        A-->>C: data
        C->>C: clear pending, append both (dedupe by id), move chat to top
    else 502/503/504/429/network
        A-->>C: error
        C->>C: pending={failed, error}
        U->>C: Retry
        C->>A: POST same content + SAME Idempotency-Key
    end
```

### 6.3 What the same key buys us

- The key is generated per **user action**, not per HTTP attempt: `crypto.randomUUID()` with a
  fallback for non-secure contexts.
- If the first attempt failed cleanly (provider `502`), the backend stored nothing - neither
  messages nor an idempotency row - so the retry performs a fresh provider call.
- If the first attempt actually committed and only the response was lost (timeout, dropped
  connection), the backend finds the stored row for `(user_id, idempotency_key)`, verifies the
  `SHA-256(chatId + "\n" + content)` hash and replays the original `201` body. The UI receives
  the same message ids, deduplicates by id and shows exactly one exchange - no duplicates.
- Reusing a key with different content would be a `409`; that cannot happen here because
  retries always resend the stored `content` together with the stored key.

This is the client half of the Phase 6 idempotency design; together they give at-least-once
delivery without duplicate side effects.

### 6.4 Edge cases

| Case | Handling |
|------|----------|
| User switches chat while a send is in flight | Pending state is reset by the route effect; the late response is not appended to the other chat (`current.id === chatId` check) or clears a newer pending only when keys match |
| Failed send + Dismiss | Pending removed; text restored into the composer if it is empty |
| Composer while sending | Textarea and send button disabled; placeholder says "Waiting for the assistant..." |
| Empty / whitespace message | Trimmed; send disabled; backend also rejects blank content |
| Very long message | `maxLength=4000` on the textarea + counter near the limit; backend validates max 4000 |
| `429` with `Retry-After` | Failed card shows "The server asked to wait Ns before retrying" |
| Double-click send | Guard `pendingSend?.status === 'sending'` plus disabled button |

## 7. Loading and error states

| Situation | Source | UI |
|-----------|--------|----|
| Session bootstrap | `AuthContext` | Full-screen spinner "Checking your session..." |
| Backend down at bootstrap | `/me` 503/network | "Can't reach the server" + Try again (token kept) |
| Chat list loading | `GET /api/chats` | Sidebar skeleton rows |
| Chat list failed | `GET /api/chats` | Sidebar inline error + Try again |
| Opening a chat | `GET /api/chats/{id}` | "Loading chat..." spinner |
| Chat open failed | `404` / `503` / network | "Couldn't open this chat" + Try again + Back to start |
| Create chat failed | `POST /api/chats` | Banner in the area that triggered it (`source: 'sidebar' \| 'main'`) |
| Delete failed | `DELETE /api/chats/{id}` | Sidebar alert with dismiss; `404` removes locally |
| Send failed | `POST .../messages` | "Not sent" bubble + alert card (Retry / Dismiss) |
| Auth form invalid | client + server `fieldErrors` | Inline messages under fields and/or banner |
| Wrong credentials | `401` login | Banner with backend message; stays on `/login` |
| Expired token | `401` anywhere | Storage cleared, redirect to `/login` with notice |

`aria-live`/`role="status"` is used for loading and typing indicators; errors use
`role="alert"` so screen readers announce them.

## 8. CSS architecture, responsiveness, accessibility

### 8.1 Design tokens and plain CSS

`styles/global.css` defines CSS custom properties (colors, radii, shadows, fonts), a reset,
and shared primitives (`.primary-button`, `.secondary-button`, `.icon-button`, `.spinner`,
`.banner`, `.status-screen`, `.sr-only`). `auth.css` and `chat.css` add layout-specific
rules. Everything renders without a build-time CSS tool - Vite only bundles.

### 8.2 A real bug caught in browser verification: CSS import order

The first browser run showed the header hamburger and the sidebar close "X" on **desktop**,
even though `chat.css` says `.menu-button { display: none }` above 820px.

Cause: `main.jsx` imported `App.jsx` (which pulls in `chat.css` through `ChatPage`) **before**
`./styles/global.css`. Vite emits CSS in module-evaluation order, so the bundle order was
`chat.css`, `auth.css`, `global.css`. `global.css`'s `.icon-button { display: inline-flex }`
has the same specificity as `.menu-button { display: none }` and came later, so it won.

Fix: import `./styles/global.css` first in `main.jsx`. Lesson: with plain CSS, *bundle order is
cascade order*; base/shared sheets must be imported before page sheets. It was re-verified by
checking `getComputedStyle(.menu-button).display === 'none'` at 1280px and `flex` (blockified
`inline-flex`) at 390px.

### 8.3 Responsive off-canvas sidebar

- >= 821px: `.chat-shell` is a `300px minmax(0, 1fr)` grid; sidebar is a normal column.
- <= 820px: single column; sidebar becomes `position: fixed`, `translateX(-105%)` and slides in
  with `.sidebar-open`; a translucent backdrop appears (`pointer-events` only when visible);
  the header hamburger is shown; closing happens via backdrop click, the X button, Escape, or
  selecting/creating a chat.
- `100dvh` avoids the mobile browser URL-bar jump; message column and composer share a
  `max-width: 820px` centred column.

### 8.4 Accessibility details

- Semantic `<aside>`, `<main>`, `<header>`, `<h1>`/`<h2>`, lists with `role="listitem"` items.
- Icon-only buttons have `aria-label` + `title`; decorative SVGs are `aria-hidden`.
- Focus moves to the sidebar when the mobile drawer opens; `:focus-visible` outlines everywhere.
- `:focus-within` highlights the composer box; `role="alert"` for errors, `role="status"` for
  loading/typing; `.sr-only` labels for textarea and sending state.
- `prefers-reduced-motion` disables typing-dot and skeleton animation and smooth scrolling.
- `useId()` for the logo gradient so repeated logo instances do not share duplicate SVG ids.
- Local time formatting via `Intl.DateTimeFormat`; the API sends offset-less `LocalDateTime`
  values, which `new Date(...)` interprets as local time.

## 9. Security review

- **No secrets in the frontend:** only `VITE_API_BASE_URL`. The OpenAI key and JWT secret live
  on the backend; the browser never calls OpenAI.
- **XSS:** message content is rendered as text - React escapes it; `white-space: pre-wrap`
  preserves newlines without `dangerouslySetInnerHTML`. Tokens are never rendered.
- **Token handling:** short-lived JWT (15m), `401` clears storage, logout clears storage and
  navigates to `/login`; logout is client-side only (stateless JWT) - a production note is to
  add a server-side denylist or short-lived refresh-token rotation if instant revocation is
  needed.
- **Open redirect:** login only follows internal `state.from` paths.
- **CORS:** backend allows only `http://localhost:5173` and the headers used by the client.
- **Error leakage:** UI shows the backend's curated `ErrorResponse.message`; upstream provider
  bodies never reach the client.

## 10. Verification and gaps

- `npm run build`: Vite 7.3.8, 120 modules, JS 361 kB (117 kB gzip), CSS 21 kB (4.9 kB gzip).
- Browser end-to-end run (real backend + local Responses API stub, no real OpenAI key):
  logged-out redirect, register validation (empty, mismatch), auto-login, welcome dashboard,
  new chat, send + reply with token count, simulated provider `500` -> "Not sent" + error card
  -> Retry succeeds with no duplicate, reload persistence (session + 4 messages), second chat
  and sidebar switching, inline-confirm delete returning to the welcome panel, 390x844 mobile
  drawer with hamburger/backdrop, logout, wrong-password banner, re-login with chats restored.
  Console showed no React warnings or uncaught errors (only the expected `401` from the wrong
  password test).
- Not covered yet: automated frontend tests (Vitest + React Testing Library for components and
  Playwright for E2E), message markdown rendering, chat renaming (the backend default title is
  always "New chat"), token refresh, i18n. Docker image / S3 deployment arrive in Phase 9-10.
- Environment note: the verification machine had no Node on PATH; the Playwright-bundled Node
  v24.11.1 + npm 10.9.2 was used. Vite 7 requires Node 20.19+ or 22.12+.

## 11. Q&A

**Q1. Why React + Vite instead of Next.js?**
The backend is a separate Spring Boot API; there is no server-side rendering or SEO need for a
logged-in chat app. Vite is simple, fast, and the production build is a static bundle that fits
S3 + CloudFront in Phase 10. Next.js would add an unnecessary Node server layer to operate.

**Q2. Why store the JWT in localStorage? What would you change in production?**
Simplicity and reload persistence. The trade-off is XSS exposure. Hardening: HttpOnly +
`SameSite` cookie with CSRF protection, or short-lived access token in memory plus a refresh
token cookie, plus a strict Content-Security-Policy.

**Q3. How does the app avoid logging the user out when the backend is briefly down?**
The session machine separates `401` (credentials invalid -> clear session) from `503`/network
(-> `unreachable`, keep the token, show Try again). The Axios interceptor only emits the
unauthorized event on `401`.

**Q4. Why does the 401 interceptor skip `/api/auth/login`?**
A wrong password is a `401`; treating it as "session expired" would hide the real error message
and show a misleading notice.

**Q5. How is the active chat chosen and why in the URL?**
`/chats/:chatId`. Putting it in the URL makes reloads, deep links and back/forward work for
free, and lets a single `ChatPage` handle `/` (no selection) and `/chats/:chatId` without
duplicating layout.

**Q6. How do you prevent a slow response from overwriting newer state?**
Monotonic request ids in refs (`chatsRequestId`, `chatRequestId`, `bootstrapRun`): a response is
applied only if its id is still the latest. Send completions check the chat id before appending.
The `[key,status]`-driven scroll effect and dedupe-by-id append keep the list consistent.

**Q7. Walk through an optimistic send.**
Generate an idempotency key, clear the composer, show the user bubble + typing dots as
"pending"; POST with `Idempotency-Key`; on `201` swap in `userMessage`/`assistantMessage`
(dedupe by id) and move the chat to the top; on error mark the bubble "Not sent" and show an
alert card with Retry/Dismiss.

**Q8. What exactly does Retry send?**
The same `content` with the same `Idempotency-Key`. If the previous attempt never reached
persistence (provider error), the server retries the provider call; if it had committed and the
response was lost, the backend replays the stored `201` (same ids) - the UI dedupes, so no
duplicate messages appear. This is why the key is per user action, not per HTTP attempt.

**Q9. Why display "AI provider is temporarily unavailable (HTTP 500)" on a 502 response?**
The UI shows the backend's `ErrorResponse.message` verbatim. The backend maps an upstream 500
to HTTP `502 Bad Gateway`, and its message mentions the upstream status - useful for debugging,
and clients should branch on the HTTP status, not parse the message.

**Q10. How does the sidebar stay in sync with the server's ordering?**
The server sorts by `updatedAt DESC, id DESC`. The client mirrors that on send by moving the
chat to the top with the new timestamp, removes deleted rows, and appends paginated pages. A
fresh reload re-reads from the API (and the Redis cache was evicted server-side on write).

**Q11. You found a real UI bug during verification - what was it and what did you learn?**
`global.css` was bundled after `chat.css`, so `.icon-button { display: inline-flex }` beat
`.menu-button { display: none }` (same specificity, later in cascade) and showed the mobile
hamburger on desktop. Fix: import `global.css` first in `main.jsx`. Lesson: with plain CSS,
bundle order is cascade order; verify computed styles in a real browser, not just the source.

**Q12. How is the layout made responsive without a UI library?**
One breakpoint (820px). Desktop uses a CSS grid (`300px + 1fr`). Mobile switches to one column
and turns the sidebar into a fixed off-canvas panel toggled by a class, with a backdrop, Escape
handling and focus management.

**Q13. How do you keep forms accessible and informative?**
Labels bound with `htmlFor`, `aria-invalid` and `aria-describedby` pointing at field errors,
`role="alert"` banners for form-level errors, `aria-live` status messages for loading/typing,
focus-visible rings and colour contrast checked against the dark sidebar.

**Q14. What does `VITE_API_BASE_URL` compile to, and can it hold a secret?**
Vite replaces `import.meta.env.VITE_API_BASE_URL` with a string literal at build time. All
`VITE_*` values are embedded in the public JS bundle - so they are configuration, never secrets.

**Q15. Why no Redux / React Query?**
One screen owns the mutable chat state and the API surface is five endpoints. Local state +
context is less code and fewer concepts. If the app grew (caching, background refetch, optimistic
mutations across screens), React Query for server state plus a small store for UI state would be
the next step - the API layer and presentational components are already structured for that.

**Q16. What happens on page reload?**
`AuthProvider` finds a token in localStorage, enters `checking`, calls `GET /api/auth/me`. On
`200` the route renders; `ChatPage` re-fetches the chat list and, if the URL has `:chatId`, the
chat detail. On `401` the user goes to `/login` with the expiry notice. On `503`/network the
token is preserved and the retry screen is shown.

**Q17. How would you test this frontend in CI?**
Vitest + React Testing Library for units (toApiError, storage fallback, form validation,
ChatPage send/retry flows with a mocked API module or MSW), Playwright for the E2E flows
verified manually here (register -> chat -> failure -> retry -> delete -> logout), and a
`vite build` step to catch bundle errors. Backend behaviour is already covered by the 104
JUnit/Testcontainers tests from Phase 7.
