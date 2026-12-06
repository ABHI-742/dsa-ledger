# dsa-ledger architecture, area by area

Each section is one area of the system with its diagram and the rules it follows. The diagrams are Mermaid; GitHub renders them on the page. Class and file names point at the code that implements each part.

1. [System overview](#1-system-overview)
2. [Security](#2-security)
3. [Login and sessions](#3-login-and-sessions)
4. [Internal calls: how a request moves through the code](#4-internal-calls)
5. [Background jobs](#5-background-jobs)
6. [Leaderboard](#6-leaderboard)
7. [Lecture Q&A (RAG)](#7-lecture-qa-rag)
8. [Deployment](#8-deployment)

---

## 1. System overview

```mermaid
flowchart LR
    Client["Web page / API client"] -->|"HTTPS, JWT bearer"| LB["Load balancer / k8s Service"]
    LB --> A1 & A2

    subgraph A1["replica 1"]
        direction TB
        API1["REST API"] --> W1["Job worker"]
    end
    subgraph A2["replica N"]
        direction TB
        API2["REST API"] --> W2["Job worker"]
    end

    A1 & A2 --> PG[("PostgreSQL 16 + pgvector<br/>source of truth, job queue,<br/>vector + full-text index, ShedLock")]
    A1 & A2 --> R[("Redis<br/>leaderboard sorted set, rate-limit<br/>and login state, question caches")]
    W1 & W2 -->|"circuit breaker + rate limit"| LC["leetcode.com GraphQL"]
    A1 & A2 -.->|"OTLP traces"| J["Jaeger / collector"]
    A1 & A2 -.->|"only if configured"| LLM["LLM / embedding API"]
```

- Every replica is identical and stateless: any replica can serve any request, and every replica runs a job worker.
- **Postgres is the only source of truth.** Redis holds data that can be rebuilt from Postgres (the leaderboard, cached session versions) or that is short-lived (rate-limit and login-backoff counters, question embeddings and answers). Losing Redis degrades speed, not correctness.
- External calls (LeetCode, an LLM) never happen inside a database transaction.

---

## 2. Security

### Layers

```mermaid
flowchart TB
    subgraph Edge["Network edge"]
        TLS["TLS terminated at the ingress / load balancer"]
        XFF["Client IP from X-Forwarded-For,<br/>only from TRUSTED_PROXIES (default: loopback)"]
    end
    subgraph Chain["Spring Security filter chain, per request"]
        direction TB
        F1["Bearer token check<br/>RS256 signature by kid, type,<br/>issuer, audience, payload, session"] --> F2["Rate limit<br/>GCRA in Redis"]
        F2 --> F3["Authorization<br/>path rules, then a permission<br/>check on every staff method"]
    end
    subgraph App["Inside the app"]
        V["Body size limit, then Bean Validation<br/>on every request body; http(s) links only;<br/>password policy on sign-up"]
        O["Ownership checks:<br/>404 for cohorts and jobs you do not own"]
        SQL["Parameterised SQL and JPA only"]
    end
    subgraph Data["Data at rest"]
        P["Passwords: DelegatingPasswordEncoder<br/>{bcrypt} by default, swappable"]
        RT["Refresh tokens: SHA-256 hash only"]
        S["Secrets from env / k8s Secret, never in the image"]
    end
    Edge --> Chain --> App --> Data
```

### Who can call what (`SecurityConfig`)

| Rule | Paths |
|---|---|
| Public | `/`, static files, `/actuator/health/**`, `/actuator/info`, `/actuator/prometheus`, OpenAPI docs, `/api/auth/**`, `GET /api/problems/**`, `GET /api/topics`, `GET /api/leaderboard`, `GET /api/lectures` |
| Staff roles (`MODERATOR`, `ADMIN`) | `/api/admin/**`, as a first gate; each method then checks its permission |
| Any signed-in user | everything else |

On top of these rules, resource ownership is checked in code: a cohort's board is visible to members only, and a job only to its owner or staff with `jobs:read`. Both answer 404 rather than 403, so IDs cannot be probed.

### Roles and permissions

Endpoints check permissions, never role names. Which role has which permission is decided in one place, `AppUser.Role`.

| Permission | What it allows | USER | MODERATOR | ADMIN |
|---|---|---|---|---|
| `problems:write` | Import and delete catalog problems | | yes | yes |
| `lectures:write` | Add, reindex and delete lectures | | yes | yes |
| `jobs:read` | See any user's job, list jobs, queue stats | | yes | yes |
| `jobs:manage` | Retry dead jobs | | yes | yes |
| `users:manage` | Change roles | | | yes |
| `audit:read` | Read the security audit log across accounts | | | yes |

- A role grants `ROLE_<name>` plus one authority per permission. Every `/api/admin` method carries `@PreAuthorize("hasAuthority('<permission>')")` (method security), behind the path gate.
- **Deny by default:** `RoleBasedAccessIntegrationTest` lists every `/api/admin` endpoint from Spring's handler mappings and fails if one has no permission check, or checks a permission that does not exist.
- The database refuses any role but `USER`, `MODERATOR` and `ADMIN` (check constraint, V11).
- Adding a role is a new `Role` constant with its permissions, plus the check constraint.

### Threats and the control for each

| Threat | Control | Where |
|---|---|---|
| Password guessing, account spam | 10 requests/min per IP on login, register and password change (refresh has its own 60/min bucket, since page loads refresh); same 401 for unknown user and wrong password | `RateLimitFilter`, `PasswordAuthenticator` |
| Guessing one account from many IPs | Per-account backoff: 5 failures free, then 30 s doubling to 15 min; password not checked while locked; unknown names lock the same way | `LoginThrottle` |
| Lost password | Reset link to a verified email only; same 202 for any address; 3 requests per address per hour; single-use token, SHA-256 at rest, 30 min; resetting ends every session and mails a notice | `AccountRecoveryService`, `AccountTokens`, `AccountEmailJob` |
| Lost or stolen device | Session list with IP and user agent; end one session, all others, or all; the session's access token is refused at once | `SessionController`, `TokenVersionValidator` |
| Passwords known from other breaches | Checked against Have I Been Pwned with k-anonymity (5 hex characters of the SHA-1 leave the server); fails open | `BreachedPasswords` |
| Weak or leaked bootstrap admin password | Startup fails if it breaks the policy; the admin's first token can only change the password | `AdminBootstrap`, `PasswordChangeRequiredFilter` |
| Unnoticed account attacks, disputes | Append-only audit table of logins, failures, lockouts, password, email and session changes, token reuse, with IP, user agent and request ID | `SecurityAudit` |
| Instructions planted in a transcript (prompt injection) | Assistant tools are read-only and run as the asking user; tool arguments validated; the system prompt marks tool results as data; loop capped at 5 turns and 8 calls | `LectureAgent`, `ToolArgs` |
| Stolen session after a password leak | Changing the password needs the current one, revokes every refresh token and raises the token version, so all access tokens stop working at once | `PasswordChangeService`, `TokenVersionValidator` |
| Stolen access token | Expires in 15 minutes; never stored server-side | `TokenService` |
| Stolen refresh token | Single use; replaying a used one revokes the whole login family | `RefreshTokenService` |
| Database leak exposing sessions | Only SHA-256 hashes of refresh tokens are stored; passwords are salted bcrypt (cost 12) with an `{id}` prefix | V6 and V7 migrations, `PasswordConfig` |
| Weak or common passwords | At least 10 characters, at most 72 bytes, not on the blocklist (also after removing digits and symbols around it and undoing swaps like `@`→`a`), not containing the username, not one repeated character | `PasswordPolicy`, `@ValidPassword` |
| Leaking internals in errors | Every failure, including 401/403 from the security chain, is problem JSON with a fixed message and a `requestId`; stack traces only in logs | `ApiExceptionHandler`, `ProblemSecurityHandlers` |
| Token forgery | RS256 asymmetric signing keys picked by `kid`; only RS256 accepted (no `none`, no HMAC); header type `at+jwt`; issuer and audience required; payload shape checked | `JwtKeys`, `SecurityConfig.jwtDecoder`, `AccessTokenClaimsValidator` |
| Another service needing to verify tokens | Public keys at `/.well-known/jwks.json`; the private key never leaves this service | `JwksController` |
| A new admin endpoint shipped without a check | Method-level permission check on every staff endpoint, behind the path gate; a test fails if any `/api/admin` method lacks one | `@PreAuthorize`, `RoleBasedAccessIntegrationTest` |
| Demoted admin keeps rights until token expiry | Authorization uses the role in the database (cached 60 s, bumped on change); a role change also ends the user's access tokens | `TokenVersionValidator`, `UserAdminController` |
| Cost abuse of the LLM | Questions limited to 30/min per user | `RateLimitFilter` |
| Flooding writes or costly endpoints | Every write under `/api` limited per user (120/min); problem import, lecture ingest and reindex, and LeetCode sync have tighter route limits | `RateLimitFilter`, `dsaledger.rate-limit.routes` |
| Faking the client IP to dodge per-IP limits | `X-Forwarded-For` honored only from `TRUSTED_PROXIES` (default loopback); anyone else's header is ignored | Tomcat `RemoteIpValve`, `server.tomcat.remoteip.internal-proxies` |
| Duplicate writes from client retries | `Idempotency-Key` replays the first response | `IdempotencyFilter` |
| CSRF | Not applicable: no cookies, bearer tokens only, so CSRF protection is off | `SecurityConfig` |
| XSS in the web page | All server text is inserted with `textContent`, never `innerHTML`. A strict Content-Security-Policy runs only this origin's script file, so injected or inline script does not run. The refresh token is an httpOnly cookie script cannot read, and the access token lives in memory only | `static/app.js`, `SecurityHeaders`, `RefreshCookie` |
| Clickjacking, leaking the page URL to linked sites, other sites holding our window | `frame-ancestors 'none'` and `X-Frame-Options: DENY`; `Referrer-Policy: no-referrer`; `Cross-Origin-Opener-Policy` and `-Resource-Policy: same-origin` | `SecurityHeaders` |
| Other sites calling the API from a user's browser | CORS only for listed origins (none by default), without credentials; the cookie header `X-Token-Transport` is never allowed cross-origin | `CorsConfig` |
| A downgrade to plain HTTP | HSTS for one year on every HTTPS response (HTTPS as reported by a trusted proxy) | `SecurityHeaders` |
| Script links (`javascript:`, `data:`) planted in a problem or lecture URL | Only absolute `http(s)` URLs with a host and no user info are accepted; the database refuses other schemes (V12); links read back are filtered again; the web page drops any non-http(s) `href` | `@WebUrl`, `WebUrls`, V12 migration, `safeUrl` in `app.js` |
| Huge request bodies exhausting memory | Bodies over 1 MB (8 MB under `/api/admin`) get 413: at once when `Content-Length` says so, else as soon as the count passes the limit | `RequestSizeFilter` |
| CSRF on the refresh cookie | The cookie is `SameSite=Strict`, scoped to `/api/auth`, and used only with the `X-Token-Transport: cookie` header (which needs a CORS preflight this server never grants), a matching `Origin` and no `Sec-Fetch-Site: cross-site` | `RefreshCookie` |
| Session that never ends | Absolute limit of 30 days from login, copied onto every rotated token; no token outlives it | `RefreshTokenService`, V10 migration |

### Access tokens

Access tokens follow the JWT access-token profile (RFC 9068).

**Header:** `alg: RS256`, `kid` of the signing key, `typ: at+jwt`.

**Payload:**

| Claim | Meaning |
|---|---|
| `iss`, `aud` | Issuer and the API it is for (`JWT_ISSUER`, `JWT_AUDIENCE`) |
| `sub`, `username`, `role` | The user. `role` is informational only (see below) |
| `sid` | Session (refresh-token family) |
| `tv` | Token version |
| `pcr` | Present only when the password must be changed |
| `jti`, `iat`, `exp` | Unique id and a 15-minute lifetime |

The payload is only encoded, not encrypted, so it carries nothing private: no email and no password data.

Every request runs these checks in order:

1. **Signature** (`SecurityConfig.jwtProcessor`, Nimbus):
   - The key is chosen by `kid` among the configured keys.
   - The algorithm must be one those keys use: an unsigned `alg: none` token, or an HS256 token keyed with the public key, is refused.
   - The header type must be `at+jwt`.
2. **Time and issuer:** `exp` and `nbf` with 60 s clock skew, and `iss` must match.
3. **Audience:** `aud` must contain this API.
4. **Payload shape** (`AccessTokenClaimsValidator`):
   - `sub` is a numeric id and `role` is a known role.
   - `sid` is a UUID, `tv` is a number, and `jti` and `username` are present.
   - The lifetime is no longer than this service issues, and `iat` is not in the future.
5. **Session and version** (`TokenVersionValidator`): the session must not have been ended, and `tv` must be current. The same lookup returns the user's role from the database, and that role decides authorization. A token that claims `ADMIN` gets nothing extra, and a demoted admin loses admin rights on the next request.

### Signing keys

- `JWT_SIGNING_KEYS` (or `JWT_SIGNING_KEYS_FILE`) is a JWK Set of private RSA keys for RS256. Each key needs a `kid`. `java -jar app.jar generate-signing-key` prints a new 3072-bit key; existing keys of 2048 bits or more are accepted. Startup refuses EC and symmetric keys, public-only keys, keys without a `kid`, RSA keys under 2048 bits and duplicate ids. RS256 was chosen because every JWT library and gateway can verify it.
- `JWT_ACTIVE_KEY_ID` picks the signing key (default: the first). Every key in the set verifies.
- **Rotation:**
  1. Add the new key and deploy.
  2. Set it as `JWT_ACTIVE_KEY_ID` and deploy.
  3. After 20 minutes (15-minute tokens plus the 5-minute JWKS cache), remove the old key.

  No user is logged out at any step.
- `GET /.well-known/jwks.json` serves the public halves, cached for 5 minutes.
- Without keys the app refuses to start, unless `JWT_ALLOW_GENERATED_KEY=true`. Compose and the tests set that flag; it generates a temporary key that changes on restart. Clients then simply refresh, since refresh tokens are opaque and stored in the database.

### Roles

`PUT /api/admin/users/{id}/role` sets a user's role to `USER`, `MODERATOR` or `ADMIN` (needs `users:manage`).

- The change raises the user's token version, so their current access tokens stop working. Their refresh token stays valid, and the next refresh carries the new role.
- The last admin cannot be demoted: the check locks the admin rows.
- Each change is recorded as `ROLE_CHANGED`, including who made it.
- Staff actions are recorded too, against the staff member who did them, with the target in the details: `PROBLEMS_IMPORTED`, `PROBLEM_DELETED`, `LECTURE_ADDED`, `LECTURES_REINDEXED`, `LECTURE_DELETED`, `JOB_RETRIED`.

### Password storage

Spring Security's `PasswordEncoder` interface hides the algorithm. The bean is a `DelegatingPasswordEncoder`, so each stored hash starts with the id of the algorithm that made it, for example `{bcrypt}$2a$12$...`.

- `PASSWORD_ENCODER` picks the algorithm for new hashes: `bcrypt` (default), `argon2`, `pbkdf2` or `scrypt`. Changing it needs no migration: old hashes keep verifying with their own prefix.
- On each successful login, `upgradeEncoding` checks whether the stored hash uses the current algorithm and cost. If not, the password, known for that moment, is re-hashed and saved (`dsaledger.auth.password_rehash` counts these). A failed login never changes the hash.
- Hashes stored before V7 had no prefix. V7 adds `{bcrypt}`, and unprefixed values still verify as bcrypt.
- Login goes through `DaoAuthenticationProvider`. For an unknown username it still runs one hash check, so response time does not reveal which usernames exist.
- Work factors follow the OWASP Password Storage Cheat Sheet: bcrypt cost 12 (startup fails below 10), Argon2id 19 MiB / 2 iterations / 1 lane, PBKDF2-SHA256 600,000 iterations, scrypt N=2^16 r=8 p=2. Raising one later is safe: weaker stored hashes are redone at the next login.
- A re-hash at login only replaces the hash it verified (`UPDATE ... WHERE password_hash = old`), so it can never undo a password change that happened at the same moment.

### Rate limits

`RateLimitFilter` picks at most one rule per request, first match wins:

| Order | Rule | Applies to | Counted per | Default |
|---|---|---|---|---|
| 1 | Routes (`dsaledger.rate-limit.routes`) | a method and path pattern each | user or IP | `problem-import` 5/min, `lecture-ingest` 10/min, `lecture-reindex` 2/min, `leetcode-sync` 4/min |
| 2 | `auth` | login, register, password reset and change, email change and verification | IP | 10/min |
| 3 | `refresh` | `POST /api/auth/refresh` | IP | 60/min, burst 20 |
| 4 | `ask` | `POST /api/lectures/ask` | user | 30/min |
| 5 | `write` | any other POST, PUT, PATCH or DELETE under `/api` | user (IP when signed out) | 120/min, burst 60 |

- Reads are not limited unless a route says so. A route can name any method, or `*`.
- A route looks like `{name, method, path, key: user|ip, per-minute, burst}`. Startup fails on a route without a name, a path or a positive limit.
- **Client IP.** Tomcat replaces the connection address with the `X-Forwarded-For` address only when the connection comes from a proxy matching `TRUSTED_PROXIES`. The default is loopback, which suits Compose, where clients connect directly. Behind an ingress, set it to the ingress controller's addresses and let only the ingress reach the pods; otherwise every client shares the ingress's IP in the per-IP limits.

### Browser security headers

`SecurityHeaders` adds these to every response, on top of Spring Security's `nosniff`, `X-Frame-Options: DENY` and no-cache:

| Header | Value | Why |
|---|---|---|
| `Content-Security-Policy` | `default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; font-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'` | Only this origin's script and stylesheet run, and the page can only call this API. An injected `<script>`, inline handler or `javascript:` link does nothing |
| `Content-Security-Policy` on `/swagger-ui/**`, `/v3/api-docs/**` | the same, plus `'unsafe-inline'` for styles only | Swagger UI styles elements inline; its scripts are still files from this origin |
| `Strict-Transport-Security` | `max-age=31536000` | Browsers use HTTPS only for a year. Sent on HTTPS requests only; behind the ingress that is a request a trusted proxy marked `X-Forwarded-Proto: https`. No `includeSubDomains`, since the app may not own its domain's other hosts |
| `Referrer-Policy` | `no-referrer` | Opening a problem or lecture link tells that site nothing |
| `Permissions-Policy` | camera, microphone, geolocation, payment, USB and others set to `()` | Injected code cannot ask for features the page never uses |
| `Cross-Origin-Opener-Policy`, `Cross-Origin-Resource-Policy` | `same-origin` | Other sites cannot keep a handle on our window or embed our responses |

- The web page keeps no inline script, style or event handler, and a test fails if one is added.

### CORS

`CorsConfig` lets a frontend on another origin (a separate SPA, a dev server) call the API. It is off until `CORS_ALLOWED_ORIGINS` lists origins.

- Only the exact origins listed, for `/api/**` and the JWKS endpoint. A preflight or request from any other origin gets 403. Startup fails on a wildcard, a path or a non-http(s) origin.
- Methods `GET`, `POST`, `PUT`, `PATCH`, `DELETE`; request headers `Authorization`, `Content-Type`, `Idempotency-Key`, `X-Request-Id`; exposed `Retry-After`, `X-Request-Id`, `Idempotent-Replayed`, `Location`. Preflights are cached for an hour.
- **No credentials.** A cross-origin frontend sends the bearer token and keeps its refresh token in the body flow. Browsers never pair the refresh cookie with a cross-origin response.
- **`X-Token-Transport` is never allowed,** so the cookie flow stays same-origin: its CSRF defence relies on that preflight failing, and `CorsIntegrationTest` checks it does, even for an allowed origin.

### Login backoff

The per-IP rate limit stops one client from guessing quickly. `LoginThrottle` stops many clients from sharing the work against one account.

- Wrong passwords are counted per account name (lower-cased, then hashed, in Redis). The first 5 in a row cost nothing. Each further one locks the name for 30 s, then 1, 2, 4, 8 min, capped at 15 min. The count is forgotten after 15 minutes of quiet, and a successful login clears it.
- While a name is locked, login returns 429 with `Retry-After` and the password is not checked, so guesses during a lock teach the attacker nothing.
- Names that do not exist are counted the same way, so a lockout does not reveal that an account exists.
- It is a backoff, not a permanent lock: an attacker can slow a victim's login down but cannot disable the account, and no admin unlock is needed.
- If Redis is down, the counts are kept in memory per instance (weaker by the replica count, but still on).

### Password change and ending sessions

`POST /api/me/password` takes the current and the new password.

1. The current password is checked through the same path as login, so wrong guesses count towards the backoff. A stolen access token alone cannot change the password.
2. The new password must pass the policy and differ from the current one.
3. One short transaction stores the new hash, raises `app_user.token_version`, revokes every refresh token of the user and starts one new session, which is returned.

Access tokens carry the version they were issued under (the `tv` claim). `TokenVersionValidator` runs inside JWT decoding on every request and refuses a token whose version is lower than the user's current one. The current version is cached in Redis for 60 s, and the cache only ever moves up (a Lua compare-and-set), so a slow reader cannot put an old version back. Every token must carry the claim.
| Holding another site's credentials | LeetCode is read by public username only, no session cookie | `LeetCodeGraphQlClient` |
| Container breakout | Non-root user 10001, read-only root filesystem, all capabilities dropped, restricted Pod Security | `Dockerfile`, `deploy/k8s` |

Known gaps are listed in the README's Limitations: an XSS bug that got past the CSP could still use the in-memory access token while the page is open, and the metrics endpoint is unauthenticated, so it must sit on a private network.


### Sessions

A session is one login on one device: a refresh-token family. Each family records the IP and user agent of its latest refresh. Access tokens carry the family as the `sid` claim.

- **Two limits.** A refresh token unused for 14 days (`JWT_REFRESH_TTL`) expires. The whole session ends 30 days after login (`SESSION_MAX_AGE`), however often it refreshes: every token row carries `session_expires_at`, set at login and copied unchanged on rotation, and a token's own expiry never passes it.
- `GET /api/me/sessions` lists active sessions, marks the current one and shows when each ends at the latest.
- `DELETE /api/me/sessions/{id}` ends one session. `DELETE /api/me/sessions` ends all but the current one. `?all=true` ends all of them by raising the token version, which also stops tokens issued before sessions were tracked.
- Ending a session revokes its refresh tokens and writes a Redis key for its `sid` that lives as long as an access token. `TokenVersionValidator` reads that key and the user's token version in one `MGET` per request, so the access token stops working at once. If Redis is down, both are read from PostgreSQL.

### Tokens in the browser

- The web page sends `X-Token-Transport: cookie`. Login, register, refresh and password change then set the refresh token as a cookie (`HttpOnly; Secure; SameSite=Strict; Path=/api/auth`) and leave it out of the JSON. Other clients get it in the JSON as before.
- The access token stays in a JavaScript variable, never in `localStorage`. A reload calls `/api/auth/refresh` with the cookie to get a new one.
- Refresh and logout read the token from the body if one is given, else from the cookie. Using the cookie needs the `X-Token-Transport` header, an `Origin` of this server (or `APP_BASE_URL`) when one is sent, and no `Sec-Fetch-Site: cross-site`; otherwise 403. A failed cookie refresh and every logout clear the cookie.
- Tabs share the cookie, so they take turns refreshing through a Web Lock (`navigator.locks`). Without it, two tabs could send the same token at once, and the second would look like a stolen copy and end the session.
- Tokens a previous version left in `localStorage` are exchanged once for the cookie and then deleted.

### Forgotten password and email

```mermaid
sequenceDiagram
    participant U as User
    participant API as AccountRecoveryController
    participant Q as Job queue
    participant J as AccountEmailJob
    participant M as Mail server
    U->>API: POST /api/auth/password-reset {email}
    API->>API: per-address limit (3/h), find verified address
    opt verified address found
        API->>Q: enqueue account-email {userId, PASSWORD_RESET}
    end
    API-->>U: 202, same body either way
    Q->>J: run job
    J->>J: new token (cancels older links), SHA-256 stored, 30 min
    J->>M: email with the link (token in the URL fragment)
    U->>API: POST /password-reset/confirm {token, newPassword}
    API->>API: token valid, address still verified, policy passes
    API->>API: one transaction: use token, store hash, raise token version, revoke all refresh tokens
    API-->>U: 204, then a "password changed" notice by email
```

- Mail is never sent inside a request. The job creates the token at send time, so the job table never holds a usable token, and the response takes the same time whether or not the address has an account.
- The token goes in the URL fragment (`#reset-password=...`), which browsers do not send to servers or in `Referer` headers.
- An address starts unverified, and only a verified one gets reset links. Only verified addresses must be unique, so claiming someone else's address blocks nobody.
- Changing the email needs the current password and cancels links sent to the old address.
- `MAIL_PROVIDER=log` writes messages to the log for development. Compose uses Mailpit (UI on port 8025).

### Breached passwords

On sign-up, password change and reset, a password that passes the local rules is checked against Have I Been Pwned's range API. Only the first 5 hex characters of its SHA-1 are sent. The service returns every suffix with that prefix, padded so all answers are about the same size, and the match is done locally. The call has a 2 s timeout and a circuit breaker. If it fails, the password is judged by the local rules only and `dsaledger.password.breach_check{outcome="error"}` counts it.

### Bootstrap admin

- `ADMIN_PASSWORD` must pass the password policy, or the application refuses to start. Compose has no default for it.
- The admin is created with `password_change_required`. Its tokens carry the `pcr` claim. `PasswordChangeRequiredFilter` lets such a token read `GET /api/me` and call `POST /api/me/password`, and refuses everything else with 403. The change issues a normal token. `ADMIN_REQUIRE_PASSWORD_CHANGE=false` turns this off for automation.

### Audit log

`security_event` records each account-security event: type, user ID and the username as typed, IP, user agent, request ID, and JSON details.

- Events: registration, login success, failure, lockout and lock rejection, logout, ending sessions, refresh token reuse, password change, reset request, completion and rejection, email change and verification, admin creation, role changes, and staff actions on content and jobs.
- Each row is written in its own transaction, so a failed login is recorded although its request rolls back. A failed write is logged and counted but never fails the request.
- A database trigger refuses `UPDATE`. A scheduled job deletes rows older than `AUDIT_RETENTION` (365 days by default).
- Users read their own events at `GET /api/me/security-events`. Admins (`audit:read`) query all of them at `GET /api/admin/security-events`.

---

## 3. Login and sessions

### Register or log in

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant RL as RateLimitFilter
    participant A as AuthController
    participant DB as Postgres
    participant T as TokenService
    participant RT as RefreshTokenService

    C->>RL: POST /api/auth/login {username, password}
    RL->>RL: GCRA check for this IP (Redis)
    alt over the limit
        RL-->>C: 429 + Retry-After
    else allowed
        RL->>A: forward
        A->>DB: find user (case-insensitive)
        A->>A: PasswordEncoder.matches (dummy check for unknown users, same timing)
        alt wrong user or password
            A-->>C: 401 "invalid username or password"
        else ok
            A->>T: issue JWT (RS256, kid, sub, sid, tv, exp=15 min)
            A->>RT: new family, random 256-bit token
            RT->>DB: INSERT hash(token), family, expires in 14 days
            opt hash uses an old algorithm or cost
                A->>DB: store re-hashed password
            end
            A-->>C: {token, refreshToken, expiresIn: 900}
        end
    end
```

### Calling the API and renewing the token

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant S as Security chain
    participant A as AuthController
    participant RT as RefreshTokenService
    participant DB as Postgres

    C->>S: GET /api/me, Authorization: Bearer JWT
    S->>S: verify signature and expiry (no DB lookup)
    S-->>C: 200 ... or 401 once the JWT has expired

    C->>A: POST /api/auth/refresh {refreshToken: R1}
    A->>RT: rotate(R1)
    RT->>DB: SELECT ... WHERE hash = h(R1) FOR UPDATE
    alt unknown, expired or revoked
        RT-->>C: 401
    else already used (someone has a copy)
        RT->>DB: revoke every token in the family
        RT-->>C: 401, both thief and user must log in again
    else valid
        RT->>DB: mark R1 used, INSERT R2 in the same family
        A-->>C: {token: new JWT, refreshToken: R2}
    end
```

- The web page does this on its own, with the token in its cookie: on a 401 it refreshes once and retries the request. Concurrent calls share one refresh, since each refresh token works only once.
- **Logout** (`POST /api/auth/logout`) revokes the family of the presented token: that login ends, and its access token stops working at once, while other devices (other families) stay signed in.
- The row lock in `rotate` means two simultaneous refreshes with the same token cannot both succeed: the second one sees it used and revokes the family.

### Token family states

```mermaid
stateDiagram-v2
    [*] --> Active: login or register
    Active --> Used: refresh (next token issued)
    Used --> Revoked: used token presented again
    Active --> Revoked: logout, or reuse elsewhere in the family
    Active --> Expired: 14 days pass
    Revoked --> [*]
    Expired --> [*]: purged daily
```

---

## 4. Internal calls

### One request, start to finish

```mermaid
flowchart TB
    In["HTTP request"] --> RID["RequestIdFilter<br/>accept or create X-Request-Id, put it in the log MDC"]
    RID --> OBS["Observation filter<br/>starts the trace span, HTTP metrics"]
    OBS --> SEC["Spring Security chain<br/>bearer token, rate limit, authorization"]
    SEC --> IDEM["IdempotencyFilter<br/>only POST with Idempotency-Key"]
    IDEM --> DS["DispatcherServlet"]
    DS --> CTRL["Controller<br/>validates the body, reads the user from the JWT"]
    CTRL --> SVC["Service<br/>business rules, transaction boundary"]
    SVC --> REPO["Repository<br/>JPA or JdbcTemplate"]
    REPO --> PG[("Postgres")]
    SVC -. "after commit" .-> RED[("Redis")]
    CTRL -- "exception" --> EH["ApiExceptionHandler<br/>RFC 9457 problem JSON with requestId"]
```

### Which package calls which

```mermaid
flowchart LR
    subgraph web["HTTP layer"]
        auth["auth"]
        progress["progress"]
        problem["problem"]
        cohort["cohort"]
        lbc["leaderboard API"]
        insights["insights"]
        lectures["rag API"]
        jobsapi["jobs API"]
    end
    subgraph core["Domain services"]
        score["ScoreService"]
        lbs["LeaderboardService"]
        sync["LeetCodeSyncService"]
        lsvc["LectureService"]
    end
    subgraph infra["Infrastructure"]
        queue["JobQueue + JobWorker"]
        gw["LeetCodeGateway"]
        ai["EmbeddingClient / LlmClient"]
        idx["LeaderboardIndex"]
    end

    progress --> score
    progress --> sync
    problem --> score
    cohort --> lbs
    lbc --> lbs
    insights --> ai
    lectures --> lsvc
    sync --> score
    sync --> queue
    sync --> gw
    lsvc --> queue
    lsvc --> ai
    score --> idx
    lbs --> idx
    queue --> sync
    queue --> lsvc
```

`queue → sync` and `queue → lsvc` are the job handlers (`LeetCodeSyncJob`, `LectureIndexJob`): the queue does not know about either service, it only calls the `JobHandler` interface they implement.

### Rules for internal calls

- **Short transactions.** A transaction covers only database work. Slow calls run outside it: the LeetCode HTTP call in a sync, and embedding in lecture indexing (work happens first, then one short transaction swaps the result in).
- **Derived data follows commits.** `ScoreService.recompute` must run inside the caller's transaction (`propagation = MANDATORY`), so a solve and its score change commit together. The Redis update is registered as an after-commit callback, so Redis never shows a write that was rolled back.
- **Work goes through the queue when it is slow or can fail.** A controller enqueues a job in the same transaction as its data and returns 202. The job worker runs it with retries.
- **External systems sit behind interfaces** (`LeetCodeClient`, `EmbeddingClient`, `LlmClient`), so tests replace them and the provider is chosen by configuration.
- **Errors have one exit.** Code throws `ApiException` with a status; `ApiExceptionHandler` (a `ResponseEntityExceptionHandler`) turns it, Spring MVC's own errors, validation failures and anything unexpected into RFC 9457 problem JSON with the request ID, so clients and logs can be matched. 401 and 403 raised before a controller is reached are written in the same format by `ProblemSecurityHandlers`.

---

## 5. Background jobs

### Life of a job

```mermaid
stateDiagram-v2
    [*] --> QUEUED: enqueue (same transaction as its data)
    QUEUED --> RUNNING: claimed with SKIP LOCKED, lease 5 min, attempts + 1
    RUNNING --> DONE: handler returned
    RUNNING --> QUEUED: retryable error, run_at = now + backoff
    RUNNING --> QUEUED: lease expired (worker died), attempts left
    RUNNING --> DEAD: PermanentFailure, or last attempt failed
    RUNNING --> DEAD: lease expired on the last attempt
    DEAD --> QUEUED: admin retry (attempts reset)
    DONE --> [*]: purged after 7 days
    DEAD --> [*]: purged after 30 days
```

### Two replicas polling at once

```mermaid
sequenceDiagram
    participant W1 as Worker, replica 1
    participant DB as Postgres job table
    participant W2 as Worker, replica 2
    participant H as Handler

    par every 0.5 s
        W1->>DB: UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 4) RETURNING *
    and
        W2->>DB: the same query
    end
    DB-->>W1: jobs 1, 2 (locked rows are skipped, not waited on)
    DB-->>W2: jobs 3, 4
    W1->>H: run job 1 on a virtual thread
    H-->>W1: result
    W1->>DB: UPDATE status = DONE WHERE id = 1 AND locked_by = W1
```

- Retry delay: `base × 2^(attempt − 1)`, capped at 10 minutes, then a random point in its upper half (equal jitter).
- Only the lease holder can finish a job (`AND locked_by = ?`), so a worker that was presumed dead cannot overwrite a newer result.
- A partial unique index on `dedupe_key` allows one pending job per key: repeated "sync now" clicks return the same job.
- Scheduled tasks (queue all syncs, leaderboard reconcile, purges) run under ShedLock: one replica per tick. The poll loop is not locked, so every replica takes jobs.

---

## 6. Leaderboard

```mermaid
flowchart TB
    subgraph Write["Write path (one transaction)"]
        S["Mark solved / sync / admin import"] --> I["INSERT solve ON CONFLICT DO NOTHING"]
        I --> U["Recompute user_score row from solved_problem"]
    end
    U -- "after commit" --> Z["Redis ZADD dsaledger:lb:global<br/>score = points × 10^10 + (10^10 − 1 − lastSolvedEpochSec)"]

    subgraph Read["Read path"]
        Q["GET /api/leaderboard, /me"] --> T{"Redis up?"}
        T -- yes --> ZR["ZREVRANGE top N,<br/>my rank = ZCOUNT(more points) + 1"]
        T -- no --> SQLR["Same query on user_score in Postgres<br/>(counts a fallback metric)"]
    end

    REC["Reconciler: at startup and every 10 min (ShedLock)"] --> TMP["Build temp key from user_score"] --> REN["RENAME over the live key (atomic)"]
```

Ties share a rank (1, 2, 2, 4); among equal points, whoever reached the score first is listed first. Cohort boards come straight from SQL, since they are small and filtered by membership.

---

## 7. Lecture Q&A (RAG)

```mermaid
flowchart LR
    subgraph Ingest["Ingest (admin, 202 + job)"]
        T["VTT / SRT / text"] --> P["Parse timed cues"] --> C["Chunk ~600 chars, 120 overlap"]
        C --> R{"Same text already embedded<br/>by this model? (SHA-256)"}
        R -- yes --> RV["Reuse vector"]
        R -- no --> E["Embed with MiniLM<br/>(ONNX, in-process)"]
        RV & E --> W["One transaction:<br/>swap chunks, mark READY"]
        W --> IV["Bump index version<br/>(drops cached answers)"]
    end
    subgraph Ask["Ask (user)"]
        Q["Question"] --> AC{"Answer cached for<br/>this index version?"}
        AC -- yes --> O
        AC -- no --> M{"LLM with tools?"}
        M -- yes --> AG["Agent loop: model calls tools,<br/>app runs them as the user"]
        M -- no --> S["Search"]
        AG --> S
        S --> QE["Question embedding<br/>(Redis cache)"]
        QE --> V["Vector top-k<br/>pgvector HNSW, cosine"]
        S --> FT["Full-text top-k<br/>GIN on tsvector"]
        V & FT --> F["Reciprocal Rank Fusion, k = 60"]
        F --> AN{"LLM configured?"}
        AN -- no / fails --> X["Quote best sentences"]
        AN -- yes --> G["LLM answer with [S#] citations"]
        X & G --> O["Sources with timestamp, deep link,<br/>rank in each search"]
    end
    W --> V
    W --> FT
```

### Assistant with tools (`agent` package)

With a provider that supports tool calling, `POST /api/lectures/ask` runs `LectureAgent` instead of the one-shot answer.

| Tool | What it returns | Personal? |
|---|---|---|
| `search_lectures` | Hybrid search; passages numbered across all searches in the question ([S1], [S2], ...) | no |
| `list_lectures` | READY lectures with ids and topics | no |
| `find_problems` | Catalog problems by topic, difficulty or title, each with whether the asker solved it | yes |
| `get_my_progress` | The asker's progress report (the same one `/api/me/insights` shows) | yes |

- **The loop.** Up to 5 model turns, 8 tool calls and a 30 s time budget per question. The budget is checked before each further model call, so the worst case is the budget plus one call's timeout. On the last turn the request sets `tool_choice: none`, so the model has to answer.
- **Cut-off replies.** A reply that stopped at the output limit (`max_tokens`) is never acted on: tool calls in it may be cut off mid-argument, so none is run. Its text is returned with `truncated: true` and not cached; if it has no text, the answer is quoted instead (`fallback: "truncated"`). The one-shot path marks cut-off answers the same way. Calls the model asks for in one turn run in order, and their results go back together.
- **Untrusted arguments.** The model writes the arguments, so each tool checks them (types, ranges, unknown fields refused). A bad call, an unknown tool or a failure goes back to the model as an error result it can correct; internals are never sent back. Results are capped at 6000 characters.
- **Prompt injection.** Every tool is read-only and runs as the asking user, so text planted in a transcript can at most change an answer's wording, not take an action or reach another user's data. The system prompt also says tool results are data.
- **Failure.** If the model fails (error, timeout, open circuit breaker) or the time budget runs out, the answer is quoted from the passages found so far, or from a fresh search, and marked `fallback: "llm_error"` or `"time_budget"`.
- **Provider mapping.** `Chat` holds provider-neutral messages, tools, calls and results. `AnthropicClient` maps them to `tool_use` / `tool_result` blocks; `OpenAiChatClient` maps them to `tool_calls` and `role: tool` messages.

### Caches

| Cache | Key | Lifetime | Invalidated by |
|---|---|---|---|
| Chunk vectors (Postgres) | model + SHA-256 of the chunk text | as long as the chunk | the chunk being replaced |
| Question embedding (Redis) | model + normalised question | 1 day | model change (new key) |
| Answer (Redis) | index version + question + lecture filter + k + retrieval mode + models + prompt version + tool set | 1 hour | any re-index or lecture deletion: `rag_index_version` in PostgreSQL is raised in the same transaction, so a Redis outage cannot skip it |
| Prompt (Anthropic) | system prompt + tools | provider's 5-minute window | prompt change |

Answers built with a personal tool, fallback answers and cut-off answers are never stored. Keys hold hashes, never question text. If Redis is down, every cache is skipped and the work is done.

### Observability

| Signal | What it shows |
|---|---|
| `dsaledger.llm.chat{provider, tools, stop_reason, error}` | Timer and trace span per model call (parent of the HTTP client span). A `max_tokens` stop means a cut-off answer |
| `dsaledger.llm.tokens{provider, type}` | Input, output and cache-read tokens |
| `resilience4j_circuitbreaker_*{name="llm"}` | Breaker state; opens at 50% failures over 20 calls, for 60 s |
| `dsaledger.agent.tool{tool, outcome}` | Timer and span per tool call; outcome is ok, invalid, unknown, error or limit |
| `dsaledger.agent.steps`, `.tool_calls`, `.limit_reached` | Turns and tool calls per question, and how often the limit cut a loop short |
| `dsaledger.rag.retrieve{mode}`, `.retrievals{mode, outcome}` | Retrieval span and timer; share of questions with no passage |
| `dsaledger.rag.top_similarity{mode}`, `.agreement` | Best cosine similarity per question; share of hits both searches found |
| `dsaledger.rag.cache{cache, result}` | Hits, misses and Redis errors per cache |
| `dsaledger.rag.ask{mode, cached}` | End-to-end answer time by mode (agent, generated, extractive, empty) |
| `dsaledger.rag.llm_fallbacks{reason}` | Answers quoted instead of generated: llm_error, time_budget or truncated |
| `dsaledger.rag.truncated_answers`, `dsaledger.agent.budget_exhausted` | Replies cut off at the output limit; questions that ran out of time |
| `dsaledger.rag.index.stage{stage}`, `.chunks_reused`, `.chunks_per_lecture` | Indexing time per stage (parse, chunk, embed, store) and how much re-embedding was saved |

Prompts, questions and answers are never put in metrics, spans or logs.

---

## 8. Deployment

```mermaid
flowchart TB
    subgraph K8s["Kubernetes namespace dsa-ledger (restricted Pod Security)"]
        SVC["Service :80"] --> P1 & P2
        HPA["HPA: 2 to 6 replicas at 70% CPU"] -.-> DEP
        PDB["PDB: at least 1 available"] -.-> DEP
        subgraph DEP["Deployment, rolling update, maxUnavailable 0"]
            P1["Pod: app, non-root, read-only rootfs,<br/>/tmp emptyDir, probes on /actuator/health"]
            P2["Pod"]
        end
        CM["ConfigMap: endpoints, providers"] -.-> DEP
        SEC["Secret: DB password, JWT signing keys, API keys"] -.-> DEP
    end
    P1 & P2 --> MPG[("Managed PostgreSQL + pgvector")]
    P1 & P2 --> MR[("Managed Redis")]
    P1 & P2 -.-> OT["OTel collector"]
```

Shutdown order on a rollout: the pod is removed from the Service, `preStop` waits 5 s for that to propagate, Spring stops accepting requests and drains in-flight ones (up to 30 s), and the job worker waits up to 20 s for running jobs. Anything still running is picked up by another replica when its lease expires.
