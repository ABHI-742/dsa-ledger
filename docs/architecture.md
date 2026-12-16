# dsa-ledger architecture

Each section covers one area: a diagram, then the rules the code follows. Diagrams are Mermaid, which GitHub renders. Class and file names point at the code.

1. [System overview](#1-system-overview)
2. [How a request moves through the code](#2-how-a-request-moves-through-the-code)
3. [Security](#3-security)
4. [Login and sessions](#4-login-and-sessions)
5. [Background jobs](#5-background-jobs)
6. [Leaderboard](#6-leaderboard)
7. [Lecture Q&A and the assistant](#7-lecture-qa-and-the-assistant)
8. [Observability](#8-observability)
9. [Data model and migrations](#9-data-model-and-migrations)
10. [Deployment](#10-deployment)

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
    A1 & A2 --> R[("Redis<br/>leaderboard index, rate-limit and<br/>login state, session cache, question caches")]
    W1 & W2 -->|"circuit breaker + rate limit"| LC["leetcode.com GraphQL"]
    A1 & A2 -.->|"OTLP traces"| J["Jaeger / collector"]
    A1 & A2 -.->|"only if configured,<br/>circuit breaker"| LLM["LLM / embedding API"]
```

- Every replica is identical and stateless. Any replica serves any request, and every replica runs a job worker.
- **PostgreSQL is the only source of truth.** Redis holds data that can be rebuilt from PostgreSQL (the leaderboard, cached session versions) or that is short-lived (rate-limit and login-backoff counters, question embeddings and answers). Losing Redis makes things slower or looser, never wrong.
- External calls (LeetCode, an LLM, an embedding API) never happen inside a database transaction.
- The code is one Spring Boot service in 18 packages: `auth`, `user`, `audit`, `mail` (accounts); `problem`, `progress`, `cohort`, `leaderboard`, `insights`, `sync` (practice); `rag`, `agent`, `ai` (lectures and AI); `jobs`, `ratelimit`, `idempotency`, `web`, `config` (infrastructure).

---

## 2. How a request moves through the code

### One request, start to finish

```mermaid
flowchart TB
    In["HTTP request"] --> RID["RequestIdFilter<br/>accept or create X-Request-Id, put it in the log MDC"]
    RID --> OBS["Observation filter<br/>trace span, HTTP metrics"]
    OBS --> SIZE["RequestSizeFilter<br/>413 over 1 MB (8 MB under /api/admin)"]
    SIZE --> SEC["Spring Security chain<br/>CORS, bearer token, rate limit,<br/>forced password change, authorization"]
    SEC --> IDEM["IdempotencyFilter<br/>POST with Idempotency-Key"]
    IDEM --> DS["DispatcherServlet"]
    DS --> CTRL["Controller<br/>validates the body, reads the user from the JWT"]
    CTRL --> SVC["Service<br/>business rules, transaction boundary"]
    SVC --> REPO["Repository<br/>JPA or JdbcClient"]
    REPO --> PG[("PostgreSQL")]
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
        insights["insights API"]
        lectures["rag API"]
        jobsapi["jobs API"]
    end
    subgraph core["Domain services"]
        score["ScoreService"]
        lbs["LeaderboardService"]
        sync["LeetCodeSyncService"]
        lsvc["LectureService"]
        agent["LectureAgent + tools"]
        reports["ProgressReports"]
        notify["Notifications<br/>+ SecurityAlerts"]
    end
    subgraph infra["Infrastructure"]
        queue["JobQueue + JobWorker"]
        gw["LeetCodeGateway"]
        ai["EmbeddingClient / LlmClient<br/>(ObservedLlmClient)"]
        cache["RagCache"]
        idx["LeaderboardIndex"]
    end

    progress --> score
    progress --> sync
    problem --> score
    cohort --> lbs
    lbc --> lbs
    insights --> reports
    insights --> ai
    lectures --> agent
    lectures --> lsvc
    agent --> lsvc
    agent --> reports
    agent --> ai
    sync --> score
    sync --> queue
    sync --> gw
    lsvc --> queue
    lsvc --> ai
    lsvc --> cache
    score --> idx
    lbs --> idx
    queue --> sync
    queue --> lsvc
    auth --> notify
    sync --> notify
    lsvc --> notify
    notify --> queue
    queue --> notify
```

`queue → sync`, `queue → lsvc` and `queue → notify` are job handlers (`LeetCodeSyncJob`, `LectureIndexJob`, `NotificationJob`). The queue knows none of these services; it only calls the `JobHandler` interface they implement.

### Rules for internal calls

- **Short transactions.** A transaction covers database work only. Slow work runs outside it: the LeetCode call in a sync, embedding in lecture indexing, every LLM call. The result is then swapped in by one short transaction.
- **Derived data follows commits.** `ScoreService.recompute` must run inside the caller's transaction (`propagation = MANDATORY`), so a solve and its score commit together. Redis updates are after-commit callbacks, so Redis never shows a write that was rolled back. The RAG index version is raised in the same transaction as the chunk swap.
- **Slow or failure-prone work goes through the queue.** A controller enqueues a job in the same transaction as its data and returns 202; the worker runs it with retries.
- **External systems sit behind interfaces** (`LeetCodeClient`, `EmbeddingClient`, `LlmClient`, `AgentTool`), so tests replace them and configuration picks the provider.
- **Errors have one exit.** Code throws `ApiException` with a status. `ApiExceptionHandler` turns it, Spring MVC's own errors, validation failures and anything unexpected into RFC 9457 problem JSON with the request ID. 401 and 403 raised before a controller are written the same way by `ProblemSecurityHandlers`.
- **Validation is declarative.** Request records carry Bean Validation constraints, and query parameters carry `@Min`, `@Max`, `@Size` or `@Pattern`; no controller checks ranges by hand. A bad body field, list entry (`[2].url`) or parameter gets 400 "Validation failed" with an `errors` list of `{field, message}`. Records trim titles and emails in their constructors, before validation runs.

---

## 3. Security

### Layers

```mermaid
flowchart TB
    subgraph Edge["Network edge"]
        TLS["TLS terminated at the ingress / load balancer"]
        XFF["Client IP from X-Forwarded-For,<br/>only from TRUSTED_PROXIES (default: loopback)"]
    end
    subgraph Chain["Spring Security filter chain, per request"]
        direction TB
        F0["Bad-token gate<br/>an IP over its bad-token allowance<br/>gets 429 before any token check"] --> F1["Bearer token check<br/>RS256 signature by kid, type, issuer,<br/>audience, payload, session and version;<br/>a rejected token is charged to the IP"]
        F1 --> F2["Rate limit<br/>GCRA in Redis"]
        F2 --> F3["Authorization<br/>path rules, then a permission<br/>check on every staff method"]
    end
    subgraph App["Inside the app"]
        V["Body size limit, then Bean Validation<br/>on every request body; http(s) links only;<br/>password policy on sign-up"]
        O["Ownership checks:<br/>404 for cohorts and jobs you do not own"]
        T["Assistant tools: read-only,<br/>run as the asker, arguments validated"]
        SQL["Parameterised SQL and JPA only"]
    end
    subgraph Data["Data at rest"]
        P["Passwords: DelegatingPasswordEncoder,<br/>{bcrypt} cost 12 by default"]
        RT["Refresh and account tokens: SHA-256 hash only"]
        S["Secrets from env / k8s Secret, never in the image"]
    end
    Edge --> Chain --> App --> Data
```

### Who can call what (`SecurityConfig`)

| Rule | Paths |
|---|---|
| Public | `/`, static files, `/actuator/health/**`, `/actuator/info`, `/actuator/prometheus`, OpenAPI docs, `/api/auth/**`, `GET /.well-known/jwks.json`, `GET /api/problems/**`, `GET /api/topics`, `GET /api/leaderboard`, `GET /api/lectures` |
| Staff roles (`MODERATOR`, `ADMIN`) | `/api/admin/**`, as a first gate; each method then checks its permission |
| Any signed-in user | everything else, including `POST /api/lectures/ask` |

Ownership is checked in code on top of these rules: a cohort's board is visible to members only, and a job to its owner or staff with `jobs:read`. Both answer 404 rather than 403, so IDs cannot be probed.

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

- A role grants `ROLE_<name>` plus one authority per permission. Every `/api/admin` method carries `@PreAuthorize("hasAuthority('<permission>')")`, behind the path gate.
- **Deny by default.** `RoleBasedAccessIntegrationTest` lists every `/api/admin` endpoint from Spring's handler mappings and fails if one has no permission check, or checks one that does not exist.
- The database refuses any role but `USER`, `MODERATOR` and `ADMIN` (check constraint, V11).

### Threats and the control for each

| Threat | Control | Where |
|---|---|---|
| Flooding with forged or expired tokens | Rejected tokens limited per IP; past the limit, bearer requests from that IP get 429 before any signature check | `BadTokenLimit` |
| Password guessing, account spam | 10 requests/min per IP on login, register and password endpoints; same 401 for unknown user and wrong password | `RateLimitFilter`, `PasswordAuthenticator` |
| Guessing one account from many IPs | Per-account backoff: 5 failures free, then 30 s doubling to 15 min; password not checked while locked; unknown names lock the same way | `LoginThrottle` |
| Weak or common passwords | At least 10 characters, at most 72 bytes, not on the blocklist (also after stripping digits and symbols around it and undoing swaps like `@`→`a`), not containing the username, not one repeated character | `PasswordPolicy`, `@ValidPassword` |
| Passwords known from other breaches | Checked against Have I Been Pwned with k-anonymity (5 hex characters of the SHA-1 leave the server); fails open | `BreachedPasswords` |
| Weak or leaked bootstrap admin password | Startup fails if it breaks the policy; the admin's first token can only change the password | `AdminBootstrap`, `PasswordChangeRequiredFilter` |
| Lost password | Reset link to a verified email only; same 202 for any address; 3 requests per address per hour; single-use token, SHA-256 at rest, 30 min; resetting ends every session and mails a notice | `AccountRecoveryService`, `AccountTokens`, `AccountEmailJob` |
| Database leak exposing sessions or passwords | Only SHA-256 hashes of refresh and account tokens are stored; passwords are salted bcrypt (cost 12) with an `{id}` prefix | V6, V7, V9, `PasswordConfig` |
| Token forgery | RS256 keys picked by `kid`; only RS256 accepted (no `none`, no HMAC); header type `at+jwt`; issuer and audience required; payload shape checked | `JwtKeys`, `SecurityConfig.jwtDecoder`, `AccessTokenClaimsValidator` |
| Stolen access token | Expires in 15 minutes; ending its session or changing the password stops it at once | `TokenService`, `TokenVersionValidator` |
| Stolen refresh token | Single use; replaying a used one revokes the whole login family | `RefreshTokenService` |
| Session that never ends | Absolute limit of 30 days from login, copied onto every rotated token | `RefreshTokenService`, V10 |
| Lost or stolen device | Session list with IP and user agent; end one session, all others, or all | `SessionController`, `TokenVersionValidator` |
| Stolen session after a password leak | Changing the password needs the current one, revokes every refresh token and raises the token version | `PasswordChangeService` |
| Demoted admin keeps rights until token expiry | Authorization uses the role in the database (cached 60 s, bumped on change); a role change also ends the user's access tokens | `TokenVersionValidator`, `UserAdminController` |
| A new admin endpoint shipped without a check | Method-level permission check on every staff endpoint; a test fails if any lacks one | `@PreAuthorize`, `RoleBasedAccessIntegrationTest` |
| Another service needing to verify tokens | Public keys at `/.well-known/jwks.json`; private keys never leave this service | `JwksController` |
| CSRF on the refresh cookie | The cookie is `SameSite=Strict`, scoped to `/api/auth`, and used only with the `X-Token-Transport: cookie` header (which needs a CORS preflight this server never grants), a matching `Origin` and no `Sec-Fetch-Site: cross-site`. Every other endpoint takes a bearer header, which browsers never send by themselves, so Spring's CSRF tokens are off | `RefreshCookie`, `SecurityConfig` |
| XSS in the web page | Server text goes in with `textContent`, never `innerHTML`; a strict Content-Security-Policy runs only this origin's script file; the refresh token is an httpOnly cookie; the access token lives in memory only | `static/app.js`, `SecurityHeaders`, `RefreshCookie` |
| Script links (`javascript:`, `data:`) planted in a problem or lecture URL | Only absolute `http(s)` URLs with a host and no user info are accepted; the database refuses other schemes (V12); links read back are filtered again; the page drops any non-http(s) `href` | `@WebUrl`, `WebUrls`, V12, `safeUrl` in `app.js` |
| Clickjacking, leaking the page URL, other sites holding our window | `frame-ancestors 'none'` and `X-Frame-Options: DENY`; `Referrer-Policy: no-referrer`; `Cross-Origin-Opener-Policy` and `-Resource-Policy: same-origin` | `SecurityHeaders` |
| A downgrade to plain HTTP | HSTS for one year on every HTTPS response (HTTPS as reported by a trusted proxy) | `SecurityHeaders` |
| Other sites calling the API from a user's browser | CORS only for listed origins (none by default), without credentials; `X-Token-Transport` never allowed cross-origin | `CorsConfig` |
| Huge request bodies exhausting memory | Over 1 MB (8 MB under `/api/admin`) gets 413: at once when `Content-Length` says so, else as soon as the count passes the limit | `RequestSizeFilter` |
| Flooding writes or costly endpoints | Every write under `/api` limited per user (120/min); problem import, lecture ingest and reindex, and LeetCode sync have tighter route limits | `RateLimitFilter`, `dsaledger.rate-limit.routes` |
| Faking the client IP to dodge per-IP limits | `X-Forwarded-For` honored only from `TRUSTED_PROXIES`; anyone else's header is ignored | Tomcat `RemoteIpValve` |
| Duplicate writes from client retries | `Idempotency-Key` replays the first response | `IdempotencyFilter` |
| Leaking internals in errors | Every failure is problem JSON with a fixed message and a `requestId`; stack traces only in logs | `ApiExceptionHandler`, `ProblemSecurityHandlers` |
| Instructions planted in a transcript (prompt injection) | Assistant tools are read-only and run as the asking user; arguments validated; the system prompt marks tool results as data; loop capped at 5 turns, 8 calls and 30 s | `LectureAgent`, `ToolArgs` |
| Cost abuse of the LLM | Questions limited to 30/min per user; each question bounded in turns, tool calls and time; a circuit breaker stops calls to a failing provider | `RateLimitFilter`, `LectureAgent`, `ObservedLlmClient` |
| Holding another site's credentials | LeetCode is read by public username only, no session cookie | `LeetCodeGraphQlClient` |
| Unnoticed account attacks, disputes | Append-only audit table of logins, failures, lockouts, password, email and session changes, token reuse and staff actions, with IP, user agent and request ID | `SecurityAudit` |
| Container breakout | Non-root user 10001, read-only root filesystem, all capabilities dropped, restricted Pod Security | `Dockerfile`, `deploy/k8s` |

Known gaps are in the README's Limitations: an XSS bug that got past the CSP could still use the in-memory access token while the page is open, and the metrics and Swagger endpoints are public, so they must sit behind a private network.

### Access tokens

Access tokens follow the JWT access-token profile (RFC 9068).

**Header:** `alg: RS256`, `kid` of the signing key, `typ: at+jwt`.

| Claim | Meaning |
|---|---|
| `iss`, `aud` | Issuer and the API it is for (`JWT_ISSUER`, `JWT_AUDIENCE`) |
| `sub`, `username`, `role` | The user. `role` is informational only (see step 5) |
| `sid` | Session (refresh-token family) |
| `tv` | Token version |
| `pcr` | Present only when the password must be changed |
| `jti`, `iat`, `exp` | Unique id and a 15-minute lifetime |

The payload is encoded, not encrypted, so it carries nothing private: no email and no password data. Every request runs these checks in order:

1. **Signature** (`SecurityConfig.jwtProcessor`, Nimbus): the key is chosen by `kid`; the algorithm must be one those keys use, so `alg: none` or an HS256 token keyed with the public key is refused; the header type must be `at+jwt`.
2. **Time and issuer:** `exp` and `nbf` with 60 s clock skew; `iss` must match.
3. **Audience:** `aud` must contain this API.
4. **Payload shape** (`AccessTokenClaimsValidator`): `sub` is a numeric id, `role` a known role, `sid` a UUID, `tv` a number, `jti` and `username` present; the lifetime is no longer than this service issues and `iat` is not in the future.
5. **Session and version** (`TokenVersionValidator`): the session must not have been ended and `tv` must be current. One Redis `MGET` reads both (PostgreSQL if Redis is down). The same lookup returns the user's role from the database, and that role decides authorization: a token claiming `ADMIN` gets nothing extra, and a demoted admin loses rights on the next request.

### Signing keys

- `JWT_SIGNING_KEYS` (or `JWT_SIGNING_KEYS_FILE`) is a JWK Set of private RSA keys. Each needs a `kid`. `java -jar app.jar generate-signing-key` prints a new 3072-bit key; keys of 2048 bits or more are accepted. Startup refuses EC and symmetric keys, public-only keys, keys without a `kid`, RSA keys under 2048 bits and duplicate ids.
- `JWT_ACTIVE_KEY_ID` picks the signing key (default: the first). Every key in the set verifies.
- **Rotation:** add the new key and deploy; make it `JWT_ACTIVE_KEY_ID` and deploy; after 20 minutes (15-minute tokens plus the 5-minute JWKS cache) remove the old key. Nobody is logged out at any step.
- `GET /.well-known/jwks.json` serves the public halves, cached for 5 minutes.
- **Without keys the app refuses to start,** unless `JWT_ALLOW_GENERATED_KEY=true`. Only Compose and the tests set it; it generates a temporary key that changes on restart, and clients simply refresh.

### Password storage

The bean is a `DelegatingPasswordEncoder`, so each stored hash starts with the id of the algorithm that made it, for example `{bcrypt}$2a$12$...`.

- `PASSWORD_ENCODER` picks the algorithm for new hashes: `bcrypt` (default), `argon2`, `pbkdf2` or `scrypt`. Old hashes keep verifying with their own prefix, so switching needs no migration.
- On each successful login, a hash made with an older algorithm or cost is redone and saved (`dsaledger.auth.password_rehash`). The update only replaces the hash it verified (`WHERE password_hash = old`), so it cannot undo a concurrent password change.
- For an unknown username, login still runs one hash check, so timing does not reveal which usernames exist.
- Work factors follow the OWASP Password Storage Cheat Sheet: bcrypt cost 12 (startup fails below 10), Argon2id 19 MiB / 2 iterations / 1 lane, PBKDF2-SHA256 600,000 iterations, scrypt N=2^16 r=8 p=2.

### Rate limits

`RateLimitFilter` runs after the token check, so it can count per user, and applies at most one rule per request, first match wins. Each rule is GCRA in a Redis Lua script: one timestamp per client and rule, an exact `Retry-After`, Redis's clock for every replica. If Redis is unreachable, each replica runs the same algorithm in memory.

| Order | Rule | Applies to | Counted per | Default |
|---|---|---|---|---|
| 1 | Routes (`dsaledger.rate-limit.routes`) | a method and path pattern each | user or IP | `problem-import` 5/min, `lecture-ingest` 10/min, `lecture-reindex` 2/min, `leetcode-sync` 4/min |
| 2 | `auth` | login, register, password reset and change, email change and verification | IP | 10/min |
| 3 | `refresh` | `POST /api/auth/refresh` | IP | 60/min, burst 20 |
| 4 | `ask` | `POST /api/lectures/ask` | user | 30/min, burst 10 |
| 5 | `write` | any other POST, PUT, PATCH or DELETE under `/api` | user (IP when signed out) | 120/min, burst 60 |

**Bad tokens** have their own rule, `bad-token`, applied around the token check by `BadTokenLimit`, because a request with a rejected token never reaches `RateLimitFilter`. Each token the server rejects (bad signature, expired, wrong claims, ended session) takes one cell from the client IP's allowance (30/min, burst 20). Once it is used up, a gate in front of the token check answers 429 to any request from that IP that carries a bearer token, without checking it. Requests without a token (login, refresh, public reads) still pass, so a locked-out client can sign in again; valid tokens from that IP are refused until the allowance refills, which is the price of not checking them. A server-side failure during the check (database down) is not charged.

- Reads are not limited unless a route says so.
- **Client IP.** Tomcat uses the `X-Forwarded-For` address only when the connection comes from a proxy matching `TRUSTED_PROXIES` (default loopback, which suits Compose). Behind an ingress, set it to the ingress controller's addresses and let only the ingress reach the pods.

### Browser security headers

`SecurityHeaders` adds these to every response, on top of Spring Security's `nosniff`, `X-Frame-Options: DENY` and no-cache:

| Header | Value | Why |
|---|---|---|
| `Content-Security-Policy` | `default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; font-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'` | Only this origin's script and stylesheet run, and the page can only call this API |
| `Content-Security-Policy` on Swagger UI and `/v3/api-docs/**` | the same, plus `'unsafe-inline'` for styles only | Swagger UI styles elements inline; its scripts are still files from this origin |
| `Strict-Transport-Security` | `max-age=31536000` | HTTPS only for a year. Sent on HTTPS requests only (as marked by a trusted proxy). No `includeSubDomains`, since the app may not own its domain's other hosts |
| `Referrer-Policy` | `no-referrer` | Opening a problem or lecture link tells that site nothing |
| `Permissions-Policy` | camera, microphone, geolocation, payment, USB and others set to `()` | Injected code cannot ask for features the page never uses |
| `Cross-Origin-Opener-Policy`, `Cross-Origin-Resource-Policy` | `same-origin` | Other sites cannot hold our window or embed our responses |

The web page has no inline script, style or event handler, and a test fails if one is added.

### CORS

`CorsConfig` lets a frontend on another origin call the API. It is off until `CORS_ALLOWED_ORIGINS` lists origins.

- Exact origins only, for `/api/**` and the JWKS endpoint; any other origin gets 403. Startup fails on a wildcard, a path or a non-http(s) origin.
- Methods `GET`, `POST`, `PUT`, `PATCH`, `DELETE`; request headers `Authorization`, `Content-Type`, `Idempotency-Key`, `X-Request-Id`; exposed `Retry-After`, `X-Request-Id`, `Idempotent-Replayed`, `Location`; preflights cached for an hour.
- **No credentials,** and **`X-Token-Transport` is never allowed,** so the refresh cookie stays same-origin. `CorsIntegrationTest` checks that preflight fails even for an allowed origin.

### Login backoff

The per-IP rate limit stops one client guessing quickly; `LoginThrottle` stops many clients sharing the work against one account.

- Wrong passwords are counted per account name (lower-cased, hashed, in Redis). The first 5 in a row are free; each further one locks the name for 30 s, then 1, 2, 4, 8 min, capped at 15 min. The count is forgotten after 15 quiet minutes, and a successful login clears it.
- While a name is locked, login returns 429 with `Retry-After` and the password is not checked.
- Names that do not exist are counted the same way, so a lockout reveals nothing.
- It slows an attacker down but cannot disable an account, and no admin unlock is needed. Without Redis, counts are kept per instance.

### Password change and sessions

`POST /api/me/password` takes the current and the new password:

1. The current password is checked through the login path, so wrong guesses count towards the backoff. A stolen access token alone cannot change the password.
2. The new password must pass the policy and differ from the current one.
3. One transaction stores the new hash, raises `app_user.token_version`, revokes every refresh token of the user and starts one new session, which is returned.

A session is one login on one device: a refresh-token family, recording the IP and user agent of its latest refresh. Access tokens carry it as `sid`.

- **Two limits.** A refresh token unused for 14 days (`JWT_REFRESH_TTL`) expires; the session ends 30 days after login (`SESSION_MAX_AGE`) however often it refreshes.
- `GET /api/me/sessions` lists active sessions. `DELETE /api/me/sessions/{id}` ends one; `DELETE /api/me/sessions` ends all but the current one; `?all=true` ends all by raising the token version.
- Ending a session revokes its refresh tokens and writes a Redis key for its `sid` that lives as long as an access token, so its access token stops working on the next request. The token version is cached in Redis for 60 s, and the cache only moves up (a Lua compare-and-set).

### Tokens in the browser

- The web page sends `X-Token-Transport: cookie`. Login, register, refresh and password change then set the refresh token as a cookie (`HttpOnly; Secure; SameSite=Strict; Path=/api/auth`) and leave it out of the JSON. Other clients get it in the JSON.
- The access token stays in a JavaScript variable, never in `localStorage`. A reload refreshes with the cookie.
- Tabs share the cookie, so they take turns refreshing through a Web Lock (`navigator.locks`); otherwise two tabs could send the same token and the second would look like a stolen copy.

### Forgotten password and email

```mermaid
sequenceDiagram
    participant U as User
    participant API as AccountRecoveryController
    participant Q as Job queue
    participant J as NotificationJob
    participant M as Mail server
    U->>API: POST /api/auth/password-reset {email}
    API->>API: per-address limit (3/h), find verified address
    opt verified address found
        API->>Q: notification PASSWORD_RESET + its job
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

- Mail is never sent inside a request (see [Notifications](#notifications)). The email is rendered at send time, which creates the token, so neither the job nor the notification table ever holds a usable token, and the response takes the same time whether or not the address has an account.
- The token goes in the URL fragment (`#reset-password=...`), which browsers send neither to servers nor in `Referer`.
- Only verified addresses get reset links, and only verified addresses must be unique. Changing the email needs the current password and cancels links sent to the old address.
- `MAIL_PROVIDER=log` writes messages to the log for development. Compose uses Mailpit (UI on port 8025).

### Breached passwords, bootstrap admin, audit log

- **Breached passwords.** On sign-up, password change and reset, a password that passes the local rules is checked against Have I Been Pwned's range API: only 5 hex characters of its SHA-1 are sent, the padded answer is matched locally, the call has a 2 s timeout and a circuit breaker, and a failure falls back to the local rules (`dsaledger.password.breach_check{outcome="error"}`).
- **Bootstrap admin.** `ADMIN_PASSWORD` must pass the policy or the app does not start; Compose has no default. The admin's tokens carry `pcr`, and `PasswordChangeRequiredFilter` allows only `GET /api/me` and `POST /api/me/password` until it is changed.
- **Audit log.** `security_event` records each account-security event and staff action with user, IP, user agent, request ID and JSON details. Each row is written in its own transaction (a failed login is recorded although its request rolls back); a failed write is counted but never fails the request. A trigger refuses `UPDATE`; rows older than `AUDIT_RETENTION` (365 days) are deleted nightly. Users read their own events at `GET /api/me/security-events`; admins query all at `GET /api/admin/security-events`.

---

## 4. Login and sessions

### Register or log in

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant RL as RateLimitFilter
    participant A as AuthController
    participant LT as LoginThrottle
    participant DB as PostgreSQL
    participant RT as RefreshTokenService

    C->>RL: POST /api/auth/login {username, password}
    RL->>RL: GCRA check for this IP (Redis)
    alt over the limit
        RL-->>C: 429 + Retry-After
    else allowed
        RL->>A: forward
        A->>LT: is this name locked?
        alt locked
            A-->>C: 429 + Retry-After (password not checked)
        else not locked
            A->>DB: find user (case-insensitive)
            A->>A: PasswordEncoder.matches (dummy check for unknown users)
            alt wrong user or password
                A->>LT: count the failure
                A-->>C: 401 "invalid username or password"
            else ok
                A->>A: issue JWT (RS256, kid, sub, sid, tv, exp = 15 min)
                A->>RT: new family, random 256-bit token
                RT->>DB: INSERT hash(token), family, session_expires_at
                A-->>C: {token, refreshToken, expiresIn: 900, username, role}
            end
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
    participant DB as PostgreSQL

    C->>S: GET /api/me, Authorization: Bearer JWT
    S->>S: verify signature, claims, then session and version (one Redis MGET)
    S-->>C: 200 ... or 401 once the JWT expired or its session ended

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

- The web page refreshes on its own: on a 401 it refreshes once and retries. Concurrent calls share one refresh.
- **Logout** revokes the family of the presented token: that login ends, other devices stay signed in.
- The row lock in `rotate` means two simultaneous refreshes with one token cannot both succeed.

### Token family states

```mermaid
stateDiagram-v2
    [*] --> Active: login or register
    Active --> Used: refresh (next token issued)
    Used --> Revoked: used token presented again
    Active --> Revoked: logout, session ended, password change, or reuse in the family
    Active --> Expired: 14 idle days, or 30 days since login
    Revoked --> [*]
    Expired --> [*]: purged daily
```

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
    participant DB as PostgreSQL job table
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

| Job type | Enqueued by | Does |
|---|---|---|
| `leetcode-sync` | `POST /api/me/sync`; every 6 h for linked users when `LEETCODE_SYNC_ENABLED` | Reads recent accepted submissions, records matches, recomputes the score |
| `lecture-index` | `POST /api/admin/lectures`, reindex | Parses, chunks, embeds (reusing known vectors) and swaps a lecture's chunks |
| `notification` | every email: account links, security alerts, sync and lecture results, reminders and digests | Renders and sends one notification, records the outcome |
| `account-email` | older versions only (kept for jobs queued before an upgrade) | Turns itself into a notification |

- Retry delay: `base × 2^(attempt − 1)` (base 5 s), capped at 10 minutes, then a random point in its upper half (equal jitter). 5 attempts by default.
- Only the lease holder can finish a job (`AND locked_by = ?`), so a worker presumed dead cannot overwrite a newer result.
- A partial unique index on `dedupe_key` allows one pending job per key: repeated "sync now" clicks return the same job.
- Scheduled tasks (queue all syncs, leaderboard reconcile, purges of jobs, tokens, idempotency keys and old audit rows) run under ShedLock: one replica per tick. The poll loop is not locked, so every replica takes jobs.
- On shutdown the worker stops claiming and waits up to 20 s for running jobs; anything still running is taken over when its lease expires.

### Notifications

Every email goes through one path (`notify` package): something happens, a `notification` row is written, and a `notification` job delivers it.

```mermaid
flowchart LR
    subgraph sources["What happens"]
        A["Account: verify email,<br/>reset, password changed"]
        S["Security: new browser,<br/>lockout, stolen session,<br/>email changed"]
        Y["LeetCode sync failed<br/>or found new solves"]
        L["Lecture ready or failed<br/>(told to who added it)"]
        H["Hourly check (ShedLock):<br/>streak reminder, weekly digest"]
    end
    N["Notifications.queue<br/>skip if turned off,<br/>dedupe or collapse"]
    T[("notification row<br/>PENDING")]
    J["NotificationJob<br/>still applies? render, send"]
    M["Mail server<br/>(Mailpit locally)"]
    R[("SENT, SKIPPED<br/>with reason, or FAILED")]
    A --> N
    S --> N
    Y --> N
    L --> N
    H --> N
    N --> T
    T -->|"job, same transaction"| J
    J --> M
    J --> R
```

| Kind | Who gets it | Default | When |
|---|---|---|---|
| `VERIFY_EMAIL`, `PASSWORD_RESET`, `PASSWORD_CHANGED` | the user | always | as before: on sign-up or email change, on request, after a change or reset |
| `EMAIL_CHANGED` | the previous address, if it was verified | always | the address was changed |
| `ACCOUNT_LOCKED` | the account owner | always | wrong passwords started a lock; at most one an hour |
| `SESSION_REUSED` | the user | always | a refresh token was reused and its session ended |
| `NEW_SIGN_IN` | the user | on | a login from a User-Agent the account has not logged in with before (not the first login) |
| `SYNC_FAILED` / `SYNC_COMPLETED` | the user | on / off | a sync gave up (once a day at most) / a sync recorded new solves |
| `LECTURE_READY` / `LECTURE_FAILED` | the staff member who added or re-indexed it | on | a new lecture is indexed / any indexing gave up |
| `STREAK_REMINDER` | the user | off | at 20:00 local time, if they have a streak and nothing solved today |
| `WEEKLY_DIGEST` | the user | off | Monday 08:00 local time: week's solves, totals, streak, rank, weakest topics, three suggestions |

- **Transactions.** `Notifications.queue` joins the caller's transaction: a sync's "new solves" email exists exactly when its solves were committed. Security alerts use their own transaction instead, because the request that triggers them often fails on purpose (a refused login), and a failure to queue one is logged but never fails sign-in.
- **Repeats.** A `dedupe_key` allows one notification ever (`streak:<user>:<local date>`, `digest:<user>:<ISO week>`, `session-reused:<session>`); a `collapse_key` allows one pending (repeated reset requests). Both are unique indexes, so concurrent writers cannot slip past them.
- **Decided at send time.** The job checks the user's preference again, that the address is verified (only the verification email goes to an unverified one) and that the message still applies (a streak reminder for someone who has solved since is skipped with "already solved today"). Skips are recorded with their reason.
- **Delivery** is at least once: retried with backoff for 5 attempts, then `FAILED` with the error. A crash after the mail server accepted a message but before it was marked sent sends it again.
- **Preferences and unsubscribe.** `GET/PUT /api/me/notification-settings` lists every kind and sets the time zone. Kinds that are not required carry an unsubscribe link and `List-Unsubscribe` / `List-Unsubscribe-Post` headers (RFC 8058). The link holds the user id, the kind and the user's random `unsubscribe_secret`, compared in constant time; it can only turn that kind off. It works only by POST, so a mail scanner that opens links unsubscribes no one: the link opens the web page, which asks first.
- **Time zones.** Each user has an IANA time zone (default UTC). Reminders, digests and streaks follow it, so a streak day is the learner's day.
- **History.** Users see their recent notifications at `GET /api/me/notifications`; admins (`audit:read`) query all at `GET /api/admin/notifications?status=FAILED`. Rows are deleted after `NOTIFICATION_RETENTION` (90 days).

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
        T -- no --> SQLR["Same query on user_score in PostgreSQL<br/>(counts a fallback metric)"]
    end

    REC["Reconciler: at startup and every 10 min (ShedLock)"] --> TMP["Build temp key from user_score"] --> REN["RENAME over the live key (atomic)"]
```

Easy 1, Medium 3, Hard 5 points per solve. Ties share a rank (1, 2, 2, 4); among equal points, whoever reached the score first is listed first. Cohort boards come straight from SQL, since they are small and filtered by membership.

---

## 7. Lecture Q&A and the assistant

### Indexing a lecture

```mermaid
flowchart LR
    T["POST /api/admin/lectures<br/>VTT, SRT or plain text"]
    TX1["One transaction:<br/>lecture PROCESSING, transcript, job"]
    J["lecture-index job"]
    P["Parse timed cues"]
    C["Chunk: about 600 chars, cut at sentence ends,<br/>120 chars carried over"]
    R{"Text already embedded<br/>by this model?<br/>SHA-256 lookup"}
    RV["Reuse stored vector"]
    EMB["Embed in batches of 32<br/>MiniLM on ONNX by default"]
    TX2["One transaction: delete old chunks,<br/>insert new, mark READY,<br/>raise rag_index_version"]
    T --> TX1
    TX1 --> J
    J --> P
    P --> C
    C --> R
    R -->|yes| RV
    R -->|no| EMB
    RV --> TX2
    EMB --> TX2
```

- The transcript is validated before anything is stored (bad input is a 400, not a failed job) and kept in `lecture_transcript`, so a lecture can be re-indexed after the embedding model changes.
- Embedding runs outside a transaction. Questions never see a half-indexed lecture: the old chunks keep answering until the swap. If indexing fails for good, a lecture that already had chunks stays READY with the error shown; a new one is FAILED.
- `lecture.embedding_model` records which model made a lecture's vectors. Vector search only compares chunks from the current model; `POST /api/admin/lectures/reindex` queues every lecture made with another.
- **Embedders** (all 384 dimensions, checked at startup): `onnx` runs all-MiniLM-L6-v2 in the JVM (WordPiece tokenizer in Java, mean pooling over real tokens, L2-normalised); `hashing` hashes words and word pairs, no model needed; `openai` calls any OpenAI-compatible `/embeddings`.

### Answering a question

```mermaid
flowchart TB
    Q["POST /api/lectures/ask"]
    AC{"Answer cached for<br/>this index version?"}
    M{"LLM with tools<br/>and agent enabled?"}
    AG["Agent loop, see below"]
    S1["Search"]
    C{"Reranker confidence below<br/>RAG_MIN_CONFIDENCE?<br/>off by default"}
    NC["Not covered:<br/>passages listed, no LLM call"]
    L{"LLM configured?"}
    G["One LLM call:<br/>answer citing S1, S2"]
    X["Quote the 3 sentences<br/>closest to the question"]
    CHK["Checks: confidence,<br/>citations, groundedness"]
    OUT["Answer: mode, sources with timestamp,<br/>deep link, rank in each search and<br/>rerank score, the checks, toolCalls,<br/>cached, fallback, truncated"]
    Q --> AC
    AC -->|yes| OUT
    AC -->|no| M
    M -->|yes| AG
    M -->|no| S1
    S1 --> C
    C -->|yes| NC
    C -->|no| L
    L -->|yes| G
    L -->|"no, or it fails"| X
    AG --> CHK
    G --> CHK
    X --> CHK
    NC --> CHK
    CHK --> OUT

    subgraph Search["Search: hybrid, the default"]
        direction LR
        QE["Question embedding<br/>cached in Redis"]
        V["Vector top 20 or more<br/>pgvector HNSW, cosine"]
        FT["Full-text top 20 or more<br/>OR-ed lexemes, ts_rank by length"]
        F["Reciprocal Rank Fusion<br/>sum of 1/(60 + rank)"]
        R["Cross-encoder rerank<br/>best 20, question and<br/>passage read together"]
        K["top k, default 4"]
        QE --> V
        V --> F
        FT --> F
        F --> R
        R --> K
    end
```

- **Why both searches.** Vectors find paraphrases ("a function that calls itself" for recursion); full text finds exact identifiers ("LRU", "heapify") a small embedding model can blur. RRF merges them by rank, so their unrelated score scales never meet, and a passage both searches found beats one that topped only one list. `RAG_RETRIEVAL` can switch to `vector` or `text`.
- **Full text** turns the question into lexemes and ORs them (`plainto_tsquery` would require every word in one chunk), then ranks with `ts_rank` normalised by length, so long chunks do not win for being long.
- **Deep links** add `t=<seconds>s` for YouTube and `#t=<seconds>` otherwise, and pass `WebUrls.isSafe` first.
- **Reranking** is a second stage: the two searches compare precomputed vectors and index entries, which is cheap but reads the question and passage apart. The cross-encoder (`OnnxCrossEncoder`, ms-marco-MiniLM-L6-v2) reads each pair together, so it can tell which of 20 similar passages actually answers. Its scores are reported per source, and `RAG_RERANKER=none` turns the stage off.
- **Confidence** (`Confidence`): with the reranker, the sigmoid of its best logit, the model's own relevance probability, with a level (high at 0.5 or more, low below 0.05); without it, the best cosine similarity, reported without a level because its scale depends on the embedder. Only the reranker's probability can trigger the not-covered answer, and only when `RAG_MIN_CONFIDENCE` is above 0.
- **Citations** (`Citations`) lists the `[S#]` an answer cites and flags any number that was never given to the model.
- **Groundedness** (`Groundedness`) splits an answer a model wrote into sentences and checks each against the passages' sentences and neighbouring pairs: supported when at least 60% of its content words appear in the passages and its embedding similarity reaches 0.35. It catches invented facts; a sentence that reuses the passage's words to say the opposite passes, since telling that apart needs an entailment model. A failing check never fails the answer.
- **Evaluated** by `RetrievalEvalIntegrationTest` (Hit@k, MRR, P@3, R@3, nDCG@5, confidence AUROC, refusal trade-off) and `AnswerFaithfulnessEvalTest` (groundedness on faithful, invented and contradicting answers); results are in the README.

### The assistant (`agent` package)

```mermaid
sequenceDiagram
    participant U as User
    participant A as LectureAgent
    participant M as LLM (ObservedLlmClient)
    participant T as Tool

    U->>A: question
    loop up to 5 turns, 8 tool calls, 30 s
        A->>M: system prompt, conversation, tool definitions
        alt stop = max_tokens
            M-->>A: cut-off reply: tool calls not run
        else tool calls
            M-->>A: tool_use: search_lectures {query}
            A->>T: run as the asking user, arguments validated
            T-->>A: result (≤ 6000 chars) or error the model can fix
            A->>M: tool results
        else answer
            M-->>A: text with [S#] citations
        end
    end
    A-->>U: answer, sources, toolCalls
```

| Tool | Returns | Personal? |
|---|---|---|
| `search_lectures` | Hybrid search; passages numbered across every search in the question ([S1], [S2], ...) | no |
| `list_lectures` | READY lectures with ids and topics | no |
| `find_problems` | Catalog problems by topic, difficulty or title words, each with whether the asker solved it | yes |
| `get_my_progress` | The asker's progress report, the same one `/api/me/insights` shows | yes |

- **Limits.** 5 model turns, 8 tool calls and a 30 s budget per question. The budget is checked before each further model call, so the worst case is the budget plus one call's timeout (30 s). On the last allowed turn the request sets `tool_choice: none`, so the model must answer from what it found.
- **Untrusted arguments.** Each tool checks types, ranges and unknown fields. A bad call, an unknown tool, a lecture outside the question's scope or a failure goes back to the model as an error result; internals are never sent.
- **Cut-off replies.** A reply that stopped at the output limit is never acted on: its tool calls may be cut off mid-argument, so none is run. Its text is returned with `truncated: true` and not cached; with no text, the answer is quoted instead (`fallback: "truncated"`). The one-shot path marks cut-off answers the same way.
- **Failure.** If the model fails (error, timeout, open circuit) or the budget runs out, the answer is quoted from the passages found so far, or from a fresh search, with `fallback` set to `llm_error` or `time_budget`. An LLM problem never fails the request.
- **Prompt injection.** Tools are read-only and scoped to the asker, so text planted in a transcript can change wording, not take actions or reach other users' data. The system prompt also says tool results are data.
- **Providers.** `Chat` holds provider-neutral messages, tools, calls, results, stop reasons and token usage. `AnthropicClient` maps them to `tool_use` / `tool_result` blocks and marks the system prompt cacheable; `OpenAiChatClient` maps them to `tool_calls` and `role: tool` messages. `LLM_TOOLS=false` turns tools off for an OpenAI-compatible server that lacks them, and then the one-shot path is used.

### Caches

| Cache | Key | Lifetime | Invalidated by |
|---|---|---|---|
| Chunk vectors (PostgreSQL) | model + SHA-256 of the chunk text | as long as the chunk | the chunk being replaced |
| Question embedding (Redis) | model + normalised question | 1 day | a model change (new key) |
| Answer (Redis) | index version + question + lecture filter + k + retrieval mode + models + prompt version + tool set | 1 hour | any re-index or lecture deletion: `rag_index_version` is raised in the same transaction, so a Redis outage cannot skip it |
| Prompt (Anthropic) | system prompt + tools | the provider's window | a prompt change; only above the provider's minimum prompt size |

Answers built with a personal tool, fallback answers and cut-off answers are never stored. Keys hold hashes, never question text. If Redis is down, the Redis caches are skipped and the work is done.

---

## 8. Observability

- **Traces:** every request is a span (OTLP export when `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` is set; 10% sampled by default). LLM calls, tool calls and retrievals are child spans, and each LLM call is the parent of its HTTP client span.
- **Logs:** every line carries the request ID; errors return the same ID in their problem JSON.
- **Metrics** at `/actuator/prometheus`, besides the HTTP, JVM, database pool and circuit-breaker metrics:

| Area | Metrics |
|---|---|
| Jobs | `dsaledger.jobs.run{type, outcome}` |
| Notifications | `dsaledger.notifications.queued{type, outcome}` (queued, duplicate, turned_off); `dsaledger.notifications{type, outcome}` (sent, skipped, send_error, failed); `dsaledger.notifications.delay{type}` (queued to sent); `dsaledger.notifications.alert_failures` |
| LeetCode | `dsaledger.sync.runs{outcome}`, `dsaledger.sync.new_solves`, `resilience4j_*{name="leetcode"}` |
| Auth | `dsaledger.auth.login_failures`, `.lockouts`, `.refresh_reuse`, `.password_changes`, `.password_rehash`, Redis fallbacks; `dsaledger.password.breach_check{outcome}`; `dsaledger.audit.events{type}` |
| Rate limits, idempotency | `dsaledger.ratelimit.decisions{rule, outcome}`, `.redis_fallbacks`; `dsaledger.idempotency{outcome}` |
| Leaderboard | `dsaledger.leaderboard.redis_fallbacks{op}`, `.rebuilds`, `.index_errors{op}` |
| LLM | `dsaledger.llm.chat{provider, tools, stop_reason, error}` timer; `dsaledger.llm.tokens{provider, type}` (input, output, cache_read); `resilience4j_*{name="llm"}` (opens at 50% failures over 20 calls, for 60 s) |
| Assistant | `dsaledger.agent.tool{tool, outcome}` (ok, invalid, unknown, error, limit); `dsaledger.agent.steps`, `.tool_calls`, `.limit_reached`, `.budget_exhausted` |
| Retrieval | `dsaledger.rag.retrieve{mode}`; `dsaledger.rag.retrievals{mode, outcome}`; `dsaledger.rag.top_similarity{mode}`; `dsaledger.rag.agreement` (share of hits both searches found) |
| Answers | `dsaledger.rag.ask{mode, cached}`; `dsaledger.rag.llm_fallbacks{reason}`; `dsaledger.rag.truncated_answers`; `dsaledger.rag.cache{cache, result}`; `dsaledger.rag.confidence{basis}`; `dsaledger.rag.refusals`; `dsaledger.rag.citations{outcome}` (ok, unknown_source, none); `dsaledger.rag.groundedness`; `dsaledger.rag.ungrounded_answers` (below 0.5) |
| Indexing | `dsaledger.rag.index.stage{stage}` (parse, chunk, embed, store); `dsaledger.rag.chunks_ingested`, `.chunks_reused`, `.chunks_per_lecture` |

Prompts, questions and answers are never put in metrics, spans or logs. There are no alert rules yet (see the README's Limitations).

---

## 9. Data model and migrations

Flyway owns the schema; JPA validates against it.

**Connections.** One HikariCP pool per replica (`DB_POOL_SIZE`, default 10) serves both JPA repositories and the `JdbcClient` code (scores, the job queue, tokens, audit, chunks), inside the same transactions. Requests run on virtual threads, so the pool is the real concurrency limit: a request waits at most `DB_CONNECTION_TIMEOUT_MS` (5 s) for a connection, and every pooled connection has a Postgres `statement_timeout` (`DB_STATEMENT_TIMEOUT`, 30 s). Either limit is answered 503 with `Retry-After`. Flyway uses its own connection without the timeout, so a long index build can finish. `open-in-view` is off, so no connection is held while a response is written.

| Migration | Adds |
|---|---|
| V1 | Users, problems and topics, solves, cohorts, lectures and chunks (`vector(384)`, HNSW index) |
| V2 | The 50-problem seed catalog |
| V3 | Hybrid search: generated `tsvector` column with a GIN index; lecture status and embedding model; stored transcripts |
| V4 | `user_score`, the table the leaderboard is rebuilt from |
| V5 | The job queue, with a partial unique index on pending `dedupe_key`s |
| V6 | Refresh tokens (hashes only) and idempotency keys |
| V7 | `{id}` prefixes on password hashes |
| V8 | Token version |
| V9 | Account recovery tokens, email verification, session details, the append-only audit log |
| V10 | Absolute session lifetime |
| V11 | Roles, with a check constraint |
| V12 | `http(s)`-only problem and lecture links (`NOT VALID`, so only new and changed rows are checked) |
| V13 | SHA-256 of each chunk's text, for vector reuse |
| V14 | `rag_index_version`, the answer-cache version raised with every index change |
| V15 | Notifications (the delivery log, with unique dedupe and pending-collapse keys), preferences, each user's time zone and unsubscribe secret |
| V16 | Account hardening: the previous email and how long it can undo a change, `REVERT_EMAIL` tokens, one link token per notification (so a re-sent email reuses its link), LeetCode link codes and verification (existing links count as verified), an index on `cohort_member(user_id)` |
| V17 | Idempotency keys remember the response headers a replay must repeat (`Location`, `Retry-After`, `ETag`) |
| V18 | The in-app channel: `notification.channel` may be `IN_APP`, with `body`, `read_at` and partial indexes for the inbox and unread count; `llm_usage` per user, day, model and purpose; per-user daily token budgets |
| V19 | Spaced repetition (`attempt`, `problem_note`, `review_card`, and a trigger that gives every new solve a card due the next day in the learner's zone) and cohort assignments |

Every migration from V16 on starts with `SET lock_timeout = '5s'`: a migration that cannot get its table lock fails and is retried with the next deploy, instead of queueing every request on that table behind it. In Kubernetes, migrations run once per release in `migrate-job.yaml` (`java ... migrate`, with `MIGRATION_LOCK_TIMEOUT`), before the new pods start; the pods run with `SPRING_FLYWAY_ENABLED=false`.

---

## 9b. Practice features added in this release

- **Spaced repetition** (`review` package). A database trigger on `solved_problem` gives each first solve a `review_card` due the next day, so solves from the page, a LeetCode sync or an import are all covered. `POST /api/me/attempts` records an attempt; on a problem with a card it is a review and `ReviewSchedule` (SM-2: ratings 1 to 4, ease from 1.3, intervals 1, 3, then times the ease, capped at a year) moves the due date. Due dates are days in the learner's time zone. Notes are stored per user and problem and are never given to the assistant; its `get_my_reviews` tool reads only the queue and retention.
- **Cohort assignments** (`AssignmentController`). The owner sets problems and a deadline; completion is a join against `solved_problem`, so nothing has to be updated when someone solves. The hourly notification run sends `ASSIGNMENT_DUE_SOON` once per member with work left, a day ahead, then marks the assignment.
- **In-app inbox.** `Notifications.queue` writes an `IN_APP` row next to the email row for security, activity and lecture notices (already `SENT`, with its text, no job). Account links stay email only. Dedupe keys get an `inapp:` prefix so the two channels never block each other. The email delivery log lists email rows only.
- **Model usage and budgets** (`usage` package). A request that may call the model opens an `LlmCallScope` (a thread-local) for its user and purpose; `ObservedLlmClient` adds each call's tokens to it; closing it upserts `llm_usage`. Before the call, `LlmUsage.allows` compares today's tokens (UTC) with the user's budget (own, else the role's); when spent, `POST /api/lectures/ask` answers from passages with `fallback: daily_ai_budget_reached` (a cached model answer still counts, as it costs nothing) and the user gets one inbox notice a day.

---

## 10. Deployment

```mermaid
flowchart TB
    subgraph K8s["Kubernetes namespace dsa-ledger, restricted Pod Security"]
        SVC["Service :80"]
        HPA["HPA: 2 to 6 replicas at 70% CPU"]
        PDB["PDB: at least 1 available"]
        CM["ConfigMap: endpoints, providers"]
        SEC["Secret: DB password, JWT signing keys, API keys"]
        subgraph DEP["Deployment, rolling update, maxUnavailable 0"]
            P1["Pod: app, non-root, read-only rootfs,<br/>/tmp emptyDir, probes on /actuator/health"]
            P2["Pod"]
        end
        SVC --> P1
        SVC --> P2
        HPA -.-> DEP
        PDB -.-> DEP
        CM -.-> DEP
        SEC -.-> DEP
    end
    MPG[("Managed PostgreSQL + pgvector")]
    MR[("Managed Redis")]
    OT["OTel collector"]
    P1 --> MPG
    P2 --> MPG
    P1 --> MR
    P2 --> MR
    P1 -.-> OT
    P2 -.-> OT
```

- The image is built in three stages (build, model download with SHA-256 check, JRE runtime) and runs as user 10001.
- **Shutdown on a rollout:** the pod leaves the Service; `preStop` waits 5 s for that to spread; Spring stops accepting requests and drains in-flight ones (up to 30 s). The job worker is a `SmartLifecycle` stopped first: it stops claiming, waits up to 15 s for running jobs, and hands back any still running (their lease ends at once, so another replica picks them up without waiting out the 5-minute lease). The grace period is 60 s. While a job runs, a heartbeat extends its lease every third of the lease, so a long job is never taken over by mistake.
- **Probes and metrics** are on the management port 8081, which the Service does not expose; `monitoring/` holds a ServiceMonitor and the alert rules. A NetworkPolicy limits traffic in and out (see the README).
- **Image:** BuildKit cache mounts for Maven, Spring Boot's layered jar (dependencies change less often than code), `-XX:MaxRAMPercentage=55` and `-XX:+ExitOnOutOfMemoryError`. CI builds it once, scans it with Trivy (failing on high or critical findings), records an SBOM and provenance, pushes it to GHCR on pushes, and prints its digest; the manifests deploy by digest.
- PostgreSQL with pgvector and Redis are expected as managed services. The manifests have been rendered with `kubectl kustomize` but not applied to a cluster.
