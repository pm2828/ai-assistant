# Interview Notes - Phase 3: Spring Security, Registration, Login & JWT

Code: `backend/src/main/java/com/example/aichatbot/security/`
(`SecurityConfig`, `JwtService`, `JwtAuthenticationFilter`, `AppUserPrincipal`,
`AppUserDetailsService`, `RestAuthenticationEntryPoint`, `RestAccessDeniedHandler`)

Endpoints: `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me`,
`GET /api/admin/ping` (role check demo).

## 1. Authentication vs Authorization (authN vs authZ)

| | Authentication (authN) | Authorization (authZ) |
|---|---|---|
| Question | "Who are you?" | "What are you allowed to do?" |
| Happens | First | After identity is known |
| In this app | Login verifies credentials, returns a JWT; every request with a valid token is authenticated | URL rules (`anyRequest().authenticated()`) and role rules (`@PreAuthorize("hasRole('ADMIN')")`) |
| Failure status | **401 Unauthorized** (missing/invalid credentials/token) | **403 Forbidden** (authenticated but not allowed) |
| Components | `AuthenticationManager`, `DaoAuthenticationProvider`, `BCryptPasswordEncoder`, `JwtAuthenticationFilter` | `AuthorizationFilter`, `@PreAuthorize`, `AppUserPrincipal.getAuthorities()` |

Common interview trap: "401 is for authentication, 403 is for authorization" - and 403
should not leak whether the resource exists for another user (return 403/404 consistently).

## 2. BCrypt password hashing

- Passwords are **never stored or logged in plain text**; only `password_hash` (60-char BCrypt string `$2a$10$...`) is saved.
- BCrypt = adaptive, salted, deliberately slow hash. The salt is random per password and stored inside the hash, so two users with the same password get different hashes.
- `BCryptPasswordEncoder` (strength 10 by default) is exposed as a `PasswordEncoder` bean; `register` calls `encode`, Spring Security's `DaoAuthenticationProvider` calls `matches` during login.
- BCrypt only reads the first **72 bytes** of input - hence `@Size(max = 72)` on the password.
- Why not MD5/SHA-256? Too fast, unsalted -> rainbow tables and GPU brute force. Why not reversible encryption? A DB leak would expose all passwords.

## 3. Complete JWT flow in this app

```mermaid
sequenceDiagram
    participant C as Client (React/Postman)
    participant F as JwtAuthenticationFilter
    participant S as AuthController / AuthService
    participant AM as AuthenticationManager
    participant DB as MySQL (users)
    participant A as Protected endpoint

    C->>S: POST /api/auth/register {username,email,password}
    S->>DB: exists checks, INSERT user with BCrypt hash (role=USER)
    S-->>C: 201 {id, username, email, role, createdAt}

    C->>S: POST /api/auth/login {usernameOrEmail, password}
    S->>AM: authenticate(UsernamePasswordAuthenticationToken)
    AM->>DB: AppUserDetailsService.loadUserByUsername -> AppUserPrincipal
    AM->>AM: BCrypt matches(raw, hash)? no -> BadCredentialsException (401)
    S->>S: JwtService.generateToken(user) (HS256, sub=username, uid, role, exp)
    S-->>C: 200 {accessToken, tokenType:"Bearer", expiresIn:900, user}

    C->>F: GET /api/chats  Authorization: Bearer <jwt>
    F->>F: parse + verify signature, issuer, expiry
    F->>DB: load user by subject (deleted user / role change take effect immediately)
    F->>F: SecurityContextHolder.setAuthentication(principal, ROLE_*)
    F->>A: continue chain
    A-->>C: 200 or 401/403 JSON
```

Step by step:

1. **Register**: Bean Validation -> duplicate checks -> BCrypt hash -> save with role `USER`. `201 Created` with `UserResponse` (no hash, no password).
2. **Login**: `AuthenticationManager.authenticate(...)` -> `AppUserDetailsService` loads the user by username **or** email -> `DaoAuthenticationProvider` compares the BCrypt hash -> on failure `BadCredentialsException` mapped to 401 by `GlobalExceptionHandler`.
3. **Token issue**: `JwtService.generateToken` builds an HS256 JWT with claims `iss=ai-chatbot`, `sub=username`, `uid`, `role`, `iat`, `exp`. The secret comes from `JWT_SECRET` (Base64, >= 32 bytes). If unset in dev, an ephemeral random key is generated and a warning is logged (tokens die on restart).
4. **Token use**: the client sends `Authorization: Bearer <token>` on every request.
5. **Token validation**: `JwtAuthenticationFilter` (a `OncePerRequestFilter` placed **before** `UsernamePasswordAuthenticationFilter`) parses the token with `Jwts.parser().verifyWith(key).requireIssuer(...)`; jjwt verifies signature, issuer and `exp`. On success it loads `AppUserPrincipal` from the DB, creates `UsernamePasswordAuthenticationToken` with authorities `ROLE_<role>`, and stores it in `SecurityContextHolder`.
6. **Authorization**: `AuthorizationFilter` checks URL rules; method security (`@EnableMethodSecurity`) checks `@PreAuthorize` expressions such as `hasRole('ADMIN')`.
7. **Failures**: invalid/expired token -> filter leaves request anonymous -> `RestAuthenticationEntryPoint` returns 401 JSON; insufficient role -> `RestAccessDeniedHandler` or the advice returns 403 JSON.

## 4. Stateless sessions, CSRF & CORS

- `SessionCreationPolicy.STATELESS`: Spring Security creates no `HttpSession` and does not use `JSESSIONID`; every request proves identity with the JWT. This is what lets the app scale horizontally behind an ALB/ECS without sticky sessions or a session store.
- **CSRF disabled**: CSRF attacks rely on the browser automatically sending credentials (cookies). Because we store the token in `Authorization` headers and not cookies, a cross-site form post cannot attach it.
- **CORS**: `CorsProperties` (`app.cors.allowed-origins`, env `CORS_ALLOWED_ORIGINS`, default `http://localhost:5173`) is wired into the filter chain; preflight `OPTIONS` is permitAll.
- Security headers (`X-Content-Type-Options`, `X-Frame-Options`, cache headers) are added by Spring Security defaults.

## 5. Role-based authorization

- `Role` enum: `USER`, `ADMIN`. Stored as `VARCHAR` in `users.role`.
- `AppUserPrincipal.getAuthorities()` returns `ROLE_` + role name (`ROLE_USER`, `ROLE_ADMIN`).
- URL rules protect everything except `/api/auth/register`, `/api/auth/login`, `/actuator/health`, `/actuator/info` and preflight.
- Method rules: `@PreAuthorize("hasRole('ADMIN')")` on `AdminController` -> a `USER` token gets **403**; the same token gets **200** as soon as the DB role is changed to `ADMIN`, because the filter reloads the user from the database on each request (a stale `role` claim cannot grant access).
- Why reload from DB instead of trusting the `role` claim? Revocation and demotion take effect immediately; deleted users are rejected.

## 6. Token lifecycle & hardening

- **Lifetime**: `JWT_EXPIRATION` default `15m`; short-lived access tokens limit the damage of a stolen token.
- **Stateless logout**: the client discards the token. Because nothing is stored server-side, a token stays valid until it expires - that is the trade-off.
- **Production options**: refresh tokens (long-lived, stored hashed, rotated), token denylist in Redis until expiry, or short access + logout-everywhere via a `token_version` claim.
- **Secret management**: `JWT_SECRET` is read from an env var (later AWS Secrets Manager); never committed. HS256 requires >= 256 bits of key material.
- **Storage on the client**: in-memory (React state) or `sessionStorage` reduces XSS exposure vs `localStorage`; never in a non-HttpOnly cookie unless CSRF protection is re-enabled.
- **Algorithm pinning**: signing uses explicit `Jwts.SIG.HS256`; parsing verifies with the key only, so `alg: none` and RS/HS confusion attacks are rejected.
- **Transport**: tokens are bearer credentials - HTTPS only in any non-local environment.

## 7. Likely interview questions

1. **How does JWT authentication work end to end?** Login verifies credentials, server signs a token with claims + expiry; client sends it in `Authorization: Bearer`; a filter validates signature/expiry, sets the security context, authorization rules decide access.
2. **Difference between 401 and 403?** Not authenticated vs authenticated but not permitted.
3. **Where do you store the password and how is it verified?** BCrypt hash in `users.password_hash`; `BCryptPasswordEncoder.matches` compares a fresh hash of the submitted password.
4. **Why is JWT called stateless?** The server keeps no session; identity travels in the signed token. Any instance can validate it with the shared secret.
5. **What happens when a JWT expires?** `exp` claim is checked by the parser; `ExpiredJwtException` -> filter leaves request anonymous -> 401.
6. **How do you log a user out with JWT?** Delete the token client-side; for server-side invalidation use short expiry + refresh token or a denylist.
7. **Why disable CSRF and when is that safe?** Safe when no cookie-based auth is used; the token is sent explicitly by JS.
8. **What is the purpose of `JwtAuthenticationFilter` order?** Must run before `UsernamePasswordAuthenticationFilter`/`AuthorizationFilter` so the security context is populated before access checks.
9. **Why check issuer and signature but still load the user?** Signature/issuer/exp prove the token is ours and current; the DB lookup enforces deletion and role changes.
10. **How is CORS handled with Spring Security?** `.cors(...)` in the chain + `CorsConfigurationSource`; preflight requests are permitted and answered with `Access-Control-Allow-Origin`.
11. **How would you scale auth horizontally?** Shared signing secret (or asymmetric keys with public keys on every service), stateless validation, no session store.
12. **What is in the JWT and what must never be?** Claims: subject, uid, role, issuer, iat, exp. Never password, email secrets, or any sensitive data - JWT payload is only Base64, signed not encrypted.
