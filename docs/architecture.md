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
    A1 & A2 --> R[("Redis<br/>leaderboard sorted set,<br/>rate-limit state")]
    W1 & W2 -->|"circuit breaker + rate limit"| LC["leetcode.com GraphQL"]
    A1 & A2 -.->|"OTLP traces"| J["Jaeger / collector"]
    A1 & A2 -.->|"only if configured"| LLM["LLM / embedding API"]
```

- Every replica is identical and stateless: any replica can serve any request, and every replica runs a job worker.
- **Postgres is the only source of truth.** Redis holds data that can be rebuilt from Postgres (the leaderboard) or that is short-lived (rate-limit counters). Losing Redis degrades speed, not correctness.
- External calls (LeetCode, an LLM) never happen inside a database transaction.

---

## 2. Security

### Layers

```mermaid
flowchart TB
    subgraph Edge["Network edge"]
        TLS["TLS terminated at the ingress / load balancer"]
        XFF["Client IP from X-Forwarded-For,<br/>trusted only from private-range proxies"]
    end
    subgraph Chain["Spring Security filter chain, per request"]
        direction TB
        F1["Bearer token check<br/>HS256 signature, expiry, issuer"] --> F2["Rate limit<br/>GCRA in Redis"]
        F2 --> F3["Authorization rules<br/>public / user / ADMIN"]
    end
    subgraph App["Inside the app"]
        V["Bean Validation on every request body"]
        O["Ownership checks:<br/>404 for cohorts and jobs you do not own"]
        SQL["Parameterised SQL and JPA only"]
    end
    subgraph Data["Data at rest"]
        P["Passwords: BCrypt"]
        RT["Refresh tokens: SHA-256 hash only"]
        S["Secrets from env / k8s Secret, never in the image"]
    end
    Edge --> Chain --> App --> Data
```

### Who can call what (`SecurityConfig`)

| Rule | Paths |
|---|---|
| Public | `/`, static files, `/actuator/health/**`, `/actuator/info`, `/actuator/prometheus`, OpenAPI docs, `/api/auth/**`, `GET /api/problems/**`, `GET /api/topics`, `GET /api/leaderboard`, `GET /api/lectures` |
| `ROLE_ADMIN` | `/api/admin/**` |
| Any signed-in user | everything else |

On top of the role rules, resource ownership is checked in code: a cohort's board is visible to members only, and a job only to its owner or an admin. Both answer 404 rather than 403, so IDs cannot be probed.

### Threats and the control for each

| Threat | Control | Where |
|---|---|---|
| Password guessing, account spam | 10 requests/min per IP on login, register, refresh; same 401 for unknown user and wrong password | `RateLimitFilter`, `AuthController` |
| Stolen access token | Expires in 15 minutes; never stored server-side | `TokenService` |
| Stolen refresh token | Single use; replaying a used one revokes the whole login family | `RefreshTokenService` |
| Database leak exposing sessions | Only SHA-256 hashes of refresh tokens are stored; BCrypt for passwords | V6 migration, `SecurityConfig` |
| Token forgery | HS256 with a key of at least 32 bytes, checked at startup | `SecurityConfig.jwtKey` |
| Cost abuse of the LLM | Questions limited to 30/min per user | `RateLimitFilter` |
| Duplicate writes from client retries | `Idempotency-Key` replays the first response | `IdempotencyFilter` |
| CSRF | Not applicable: no cookies, bearer tokens only, so CSRF protection is off | `SecurityConfig` |
| XSS in the web page | All server text is inserted with `textContent`, never `innerHTML` | `static/app.js` |
| Holding another site's credentials | LeetCode is read by public username only, no session cookie | `LeetCodeGraphQlClient` |
| Container breakout | Non-root user 10001, read-only root filesystem, all capabilities dropped, restricted Pod Security | `Dockerfile`, `deploy/k8s` |

Known gaps are listed in the README's Limitations: the JWT key is symmetric (one shared secret for all replicas), the web page keeps tokens in `localStorage`, and the metrics endpoint is unauthenticated, so it must sit on a private network.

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
        A->>A: BCrypt compare
        alt wrong user or password
            A-->>C: 401 "invalid username or password"
        else ok
            A->>T: issue JWT (sub=userId, role, exp=15 min)
            A->>RT: new family, random 256-bit token
            RT->>DB: INSERT hash(token), family, expires in 14 days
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

- The web page does this on its own: on a 401 it refreshes once and retries the request. Concurrent calls share one refresh, since each refresh token works only once.
- **Logout** (`POST /api/auth/logout`) revokes the family of the presented token: that login ends, while other devices (other families) stay signed in. An access token already issued stays valid until it expires, at most 15 minutes.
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
- **Errors have one exit.** Code throws `ApiException` with a status; `ApiExceptionHandler` turns it into problem JSON with the request ID, so clients and logs can be matched.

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
        C --> E["Embed with MiniLM<br/>(ONNX, in-process)"]
        E --> W["One transaction:<br/>swap chunks, mark READY"]
    end
    subgraph Ask["Ask (user)"]
        Q["Question"] --> QE["Embed question"]
        QE --> V["Vector top-k<br/>pgvector HNSW, cosine"]
        Q --> FT["Full-text top-k<br/>GIN on tsvector"]
        V & FT --> F["Reciprocal Rank Fusion, k = 60"]
        F --> AN{"LLM configured?"}
        AN -- no --> X["Quote best sentences"]
        AN -- yes --> G["LLM answer with [S#] citations"]
        X & G --> O["Sources with timestamp and deep link"]
    end
    W --> V
    W --> FT
```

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
        SEC["Secret: DB password, JWT key, API keys"] -.-> DEP
    end
    P1 & P2 --> MPG[("Managed PostgreSQL + pgvector")]
    P1 & P2 --> MR[("Managed Redis")]
    P1 & P2 -.-> OT["OTel collector"]
```

Shutdown order on a rollout: the pod is removed from the Service, `preStop` waits 5 s for that to propagate, Spring stops accepting requests and drains in-flight ones (up to 30 s), and the job worker waits up to 20 s for running jobs. Anything still running is picked up by another replica when its lease expires.
