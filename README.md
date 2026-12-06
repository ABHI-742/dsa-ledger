# dsa-ledger

A practice tracker for data structures and algorithms. It keeps a catalog of problems tagged by difficulty and topic, records what each learner has solved (marked by hand or synced from LeetCode), ranks learners on global and per-cohort leaderboards, works out which topics are weakest and what to practise next, and answers questions about lecture videos from their transcripts, with a timestamped link to the moment that covers the answer.

It is one Spring Boot service built to run as several replicas. PostgreSQL (with pgvector) is the source of truth and also hosts the job queue. Redis holds data that can be rebuilt or may be lost: the leaderboard index, rate-limit and login-backoff state, cached session versions and the question caches. A local ONNX model does semantic search. Every AI feature works offline by default; a real LLM or embedding API can be plugged in through configuration, with no code changes, and then the lecture assistant can call tools.

The idea comes from [Aryan1591/AlgoVerse](https://github.com/Aryan1591/AlgoVerse), a DSA learning platform split across Java, Node and Python services. This is an independent implementation of the same concept, written from scratch, with a different architecture.

## Features

- **Problem catalog.** 50 well-known problems are seeded by a Flyway migration. Filter by difficulty, topic and title, with pagination. Admins bulk-import more as JSON; imports upsert by slug.
- **Progress.** Mark a problem solved or unsolved. Marking is idempotent: 201 the first time, 200 after that.
- **LeetCode sync as a background job.** Link a public LeetCode username; `POST /api/me/sync` queues a job and returns 202 with its id. Accepted submissions are matched to the catalog by slug and recorded once, keeping the earliest acceptance. Network and server errors are retried with exponential backoff; "user does not exist" fails at once. Calls go through a circuit breaker and a client-side rate limit.
- **Leaderboards.** Easy 1, Medium 3, Hard 5 points per solve. Ties share a rank (1, 2, 2, 4) and are ordered by who got there first. The global board and "my rank" come from a Redis sorted set. Cohort boards (joined with an 8-character code, visible to members only) come from SQL.
- **Insights.** Per learner: solved counts, coverage per topic, the three weakest topics, streaks, five suggested next problems from the weak topics, and lectures tagged with them. With an LLM configured, `?narrative=true` adds a short coaching paragraph.
- **Lecture Q&A (hybrid RAG).** Moderators and admins add a lecture from a WebVTT, SRT or plain-text transcript; the call returns 202 and a job indexes it. Transcripts are parsed into timed cues, chunked with overlap, embedded with all-MiniLM-L6-v2 running in-process on ONNX Runtime, and stored in pgvector and a Postgres full-text index. A question runs both searches and fuses the rankings with Reciprocal Rank Fusion. With an LLM the answer cites sources as `[S1]`; without one, the closest sentences are quoted. Every source carries its timestamp, a deep link (`&t=75s` for YouTube) and its rank in each search. Re-indexing embeds only chunks whose text is new.
- **Assistant with tools.** With an LLM that supports tool calling (Anthropic, or OpenAI-compatible), a question goes to an agent loop: the model can search the transcripts (several times, with its own wording), list lectures, find practice problems and read the asker's progress. Each tool is read-only and runs as the asking user. The loop is capped at 5 model turns, 8 tool calls and a 30 s time budget. If the model fails, runs out of time, or is cut off before answering, the answer is quoted from the passages found, with `fallback` saying why. An answer cut off at the output limit is marked `truncated` and never cached, and tool calls in a cut-off turn are not run. Each answer lists the tools it ran.
- **Caches (Redis).** Question embeddings (per model, 1 day) and whole answers (1 hour), keyed by an index version that PostgreSQL raises in the same transaction as any lecture change, so a Redis outage cannot leave stale answers behind. Answers that used the asker's own data, fallback answers and cut-off answers are never cached. Anthropic prompt caching marks the system prompt and tools; it only takes effect once they pass the provider's minimum prompt size, which the current prompt and four tools may not reach.
- **Auth.** 15-minute RS256 JWT access tokens (key rotation by `kid`, public keys at `/.well-known/jwks.json`, issuer, audience and payload checked) and rotating refresh tokens with reuse detection. Sessions end after 14 idle days or 30 days from login, whichever comes first; logout ends a session. The web page keeps the refresh token in an httpOnly cookie and the access token in memory only. Login, register and refresh are rate limited per IP (refresh in its own, larger bucket), lecture questions per user, every other write per user, and costly endpoints (problem import, lecture ingest, LeetCode sync) by their own route limits (429 with `Retry-After`). `X-Forwarded-For` is honored only from trusted proxies, so a client cannot pick its own IP.
- **Roles.** USER, MODERATOR (manages problems, lectures and their jobs) and ADMIN (also roles and the audit log). Each staff endpoint checks a permission such as `problems:write`, read from the user's current role in the database; a test fails if an admin endpoint ships without one. Staff actions land in the audit log.
- **Input safety.** Problem and lecture links must be `http(s)` URLs (checked on input, in the database and again in the page), so a `javascript:` link cannot be planted. Request bodies are capped at 1 MB, 8 MB for admin uploads (413 above it).
- **Browser security headers.** A strict Content-Security-Policy (scripts, styles and API calls from this origin only; no inline script), HSTS on HTTPS, `Referrer-Policy: no-referrer`, a Permissions-Policy that turns off unused browser features, and same-origin opener and resource policies. CORS is off unless `CORS_ALLOWED_ORIGINS` lists a frontend's origin; even then no credentials, and the refresh-cookie flow stays same-origin.
- **Idempotency keys.** Any authenticated POST accepts `Idempotency-Key`. A retried request gets the first response back instead of creating a second cohort or lecture.
- **Ops.** Liveness and readiness probes; Prometheus metrics (HTTP plus `dsaledger_*` counters, timers and gauges for jobs, sync, RAG, leaderboard fallbacks, rate limiting and the circuit breakers; for AI: LLM call latency by stop reason, tokens in, out and cache-read, every tool call by outcome, ranking quality, cache hits and indexing time per stage); OpenTelemetry traces over OTLP (Jaeger in Compose); request IDs in headers, logs and error bodies; RFC 9457 problem-detail errors; Kubernetes manifests; k6 load-test scripts.
- **Web page.** A dependency-free HTML/JS page at `/` covers the features above. OpenAPI docs are at `/swagger-ui.html`.

## Architecture

The overview is below. Diagrams for each area (security, login and sessions, internal calls, background jobs, leaderboard, RAG, deployment) are in [docs/architecture.md](docs/architecture.md).

```mermaid
flowchart LR
    Client["Web page / API client"] -->|"HTTPS, JWT bearer"| LB["Load balancer / k8s Service"]
    LB --> A1 & A2

    subgraph A1["replica 1"]
        direction TB
        API1["REST API<br/>rate limit, idempotency"] --> W1["Job worker<br/>virtual threads"]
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

1. **Progress writes** (`POST /api/me/solved/{slug}`, sync) insert with `ON CONFLICT DO NOTHING` and recompute that user's row in `user_score` in the same transaction, so the score table never disagrees with the solves. After commit, the user's entry in the Redis sorted set is updated.
2. **Leaderboard reads** come from Redis: the top N is `ZREVRANGE`, "my rank" is one `ZCOUNT`. If Redis is down, the same queries run on `user_score` in Postgres and a fallback counter goes up. A reconciler rebuilds the Redis set from Postgres at startup and every 10 minutes.
3. **Background work** (LeetCode sync, lecture indexing) is a row in the `job` table, enqueued in the same transaction as the data it belongs to. Every replica polls with `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n) RETURNING *`, so replicas never take the same job and never wait on each other. A claimed job has a 5-minute lease; if its worker dies, another replica takes the job over.
4. **Scheduled tasks** (queue all syncs, leaderboard reconcile, purges) run under ShedLock: one replica per tick, whatever the replica count.

## Design decisions

- **One deployable, many replicas.** The original splits the API, the sync and the AI into three services. Here they are packages in one service: one schema, one transaction manager. The job queue, ShedLock, Redis and stateless JWTs let it scale horizontally. The seams (`LeetCodeClient`, `EmbeddingClient`, `LlmClient`, `JobHandler`) would let a part move out later.
- **The job queue lives in Postgres, not a broker.** `SKIP LOCKED` gives a correct multi-consumer queue on the database the app already has, and a job is enqueued atomically with its data: a lecture and its indexing job are committed together or not at all, which a separate broker cannot promise without an outbox table. Retries use exponential backoff with equal jitter (base 5 s, cap 10 min), so jobs that failed together do not retry in lockstep. After 5 attempts a job is DEAD; admins can list and requeue dead jobs. A partial unique index on `dedupe_key` (pending jobs only) means repeated "sync now" clicks queue one job. Only the current lease holder can finish a job, so a worker presumed dead cannot overwrite the result of the worker that took over. The cost: each replica runs one indexed query every 0.5 s, and throughput is bounded by Postgres, far above what this workload needs.
- **Redis is an index, Postgres is the truth.** The sorted-set score packs points and recency into one number, `points × 10^10 + (10^10 − 1 − lastSolvedEpochSeconds)`: more points rank first and, among equals, whoever reached the score earlier. My rank is the count of users with strictly more points, plus one. If Redis loses data or a post-commit write fails, nothing is lost: the reconciler rebuilds the set atomically (build a temp key, then `RENAME`).
- **Hybrid retrieval, measured.** The labelled evaluation below shows what each part contributes on this corpus, including where it does not help.
- **Local embedding model.** all-MiniLM-L6-v2 (Apache-2.0, 22 M parameters, 384 dimensions) runs in the JVM on ONNX Runtime, with a WordPiece tokenizer written in Java and checked against reference token ids. No Python sidecar and no per-query API cost. The model files are pinned by SHA-256 and baked into the Docker image. `EMBEDDING_PROVIDER=hashing` swaps in a model-free lexical embedder, `openai` any OpenAI-compatible API.
- **Refresh token rotation with reuse detection.** Access tokens live 15 minutes and are never stored. Refresh tokens are 256 random bits, stored only as a SHA-256 hash, single use, grouped in one family per login. A token that was already used means a copy exists, so the whole family is revoked. Rotation locks the token row, so two concurrent refreshes with one token cannot both succeed. A session also has an absolute limit (30 days from login) that refreshing never extends.
- **Rate limiting with GCRA in a Lua script.** The Generic Cell Rate Algorithm stores one timestamp per client and rule, with no background refill and an exact `Retry-After`. The script runs atomically in Redis on Redis's clock, so replicas with skewed clocks agree. If Redis is unreachable, each replica falls back to an in-memory copy of the same algorithm: limits loosen by the replica count but never switch off.
- **Assistant tools are read-only and run as the asker.** The model chooses what to look up, but every tool is a query scoped to the asking user, so a transcript that tries to instruct the model (prompt injection) can change wording, not take actions or reach another user's data. Arguments are validated like any untrusted input, and the loop is bounded in turns, tool calls and time. An LLM failure never fails the request: the answer is quoted from the passages instead.
- **Circuit breakers on LeetCode and the LLM.** If half of the last 20 calls failed, calls fail fast for 60 s instead of tying up threads on timeouts. LeetCode jobs go back to the queue with backoff, and "user does not exist" is an answer, not an outage, so it never opens that breaker. Questions answer from quoted passages while the LLM breaker is open.
- **LeetCode by public username, no cookie.** The original syncs with the user's LeetCode session cookie. This version uses only the public "recent accepted submissions" query, so it never holds a credential for another site. LeetCode caps that list at 20.
- **Insights as a pure function** of (catalog, solves, today), unit tested directly. The LLM narrative is written from the report and never replaces it.
- **404 for cohorts and jobs you do not own,** so IDs cannot be probed.

## Retrieval evaluation

`RetrievalEvalIntegrationTest` indexes six lecture transcripts from `samples/` and asks 33 labelled questions: 17 lexical (they share words with the passage) and 16 paraphrased (they do not, for example "a function that calls itself on smaller inputs" for recursion). A hit is a chunk from the right lecture covering the labelled time. The test writes `target/rag-eval.md` and fails if quality drops below set floors.

Measured on 2026-12-04 on the machine described under [End-to-end run](#end-to-end-run):

| Embedder / mode | Hit@1 | Hit@3 | MRR@5 | Hit@3 lexical | Hit@3 paraphrase |
|---|---|---|---|---|---|
| full text only | 0.82 | 0.94 | 0.88 | 1.00 | 0.88 |
| hashing, vector | 0.58 | 0.82 | 0.70 | 0.94 | 0.69 |
| hashing, hybrid | 0.76 | 0.88 | 0.84 | 1.00 | 0.75 |
| MiniLM, vector | 0.73 | 0.91 | 0.82 | 1.00 | 0.81 |
| **MiniLM, hybrid (default)** | **0.82** | **0.94** | **0.88** | **1.00** | **0.88** |

MiniLM clearly beats the lexical embedder, most of all on paraphrased questions (0.81 against 0.69 Hit@3), and hybrid lifts both embedders. But on this small, keyword-rich corpus, Postgres full-text search alone already scores as well as the hybrid. The hybrid is the default because it is never worse here and its vector side covers paraphrases full text can miss, but 33 questions over 6 lectures cannot separate the two at the top. That would take a larger, more varied corpus.

## Tests

`./mvnw verify` runs 223 tests in 43 classes, in 77 s on the machine below, including starting the PostgreSQL and Redis containers.

- **Unit:** transcript parsing and chunking; the WordPiece tokenizer (token ids match the reference tokenizer); MiniLM embeddings (related sentences score higher than unrelated); Reciprocal Rank Fusion; the hashing embedder; insights rules; extractive answers and deep links; backoff timing and its cap; GCRA (burst, sustained rate, no banking of idle time); the circuit breaker (opens on outages, not on unknown users, fails fast when open); which links count as safe (`javascript:`, `data:`, user info, hidden whitespace refused). LeetCode, OpenAI-compatible and Anthropic clients run against canned HTTP responses, including tool calls, tool results, stop reasons and token usage; the LLM wrapper's metrics and circuit breaker; the cache encodings. No real external API is called.
- **Integration (Testcontainers: `pgvector/pgvector:pg16`, `redis:7-alpine`),** with the real Flyway migrations and seed:
  - **Job queue:** 8 threads claiming 60 jobs concurrently never claim one twice; dedupe while pending but not after; an expired lease is taken over and the old worker's late "complete" is rejected; a lease expiring on the last attempt buries the job; retry then success; retries exhausted, then DEAD, then requeue; a permanent failure skips retries.
  - **Sync:** the job records matches once with the earliest acceptance; a second click while queued returns the same job; only the owner or staff can read the job; an unknown user fails in one attempt; a 502 is retried and then succeeds.
  - **Leaderboard:** the Redis and Postgres paths agree on order, ties and ranks; with Redis failing, reads fall back to Postgres.
  - **Auth:** refresh rotation; reuse revokes the family; logout ends one session but not another; the rate limit returns 429 with `Retry-After` per IP; refresh, writes and configured routes each use their own bucket; a forged `X-Forwarded-For` from an untrusted address does not change the counted IP (real Tomcat); the Lua script and the in-memory fallback.
  - **Idempotency:** a repeated key replays the response (same cohort id, `Idempotent-Replayed: true`); a different body with the same key is 422; keys are per user.
  - **RAG:** ingest returns 202 and the lecture becomes READY through its job; the right lecture, excerpt and timestamp come back; a job for a deleted lecture dies without retries; re-indexing rebuilds stale lectures, skips ones with no stored transcript, reuses vectors for unchanged text, and a failed re-index leaves a lecture READY on its old chunks; plus the retrieval evaluation above.
  - **Assistant (against a scripted model):** the model searches and cites what it found; lecture-only answers are cached until the index version changes, answers that used the asker's data never are; bad arguments, unknown tools and out-of-scope lectures go back to the model as errors; the last turn forces an answer; the time budget stops further calls; cut-off replies are flagged and their tool calls not run; a failing model falls back to quoted passages; the LLM, tool, ranking, cache and indexing metrics are exported without question text.
  - **Input safety:** script links refused on import and lecture ingest, by the database too; bodies over the limit get 413, including a chunked body cut off mid-stream (real Tomcat); admin endpoints take larger bodies.
  - **CORS:** a listed origin passes the preflight and reads exposed headers; other origins, other methods and `X-Token-Transport` are refused; no credentials; with no list, no CORS headers at all.
  - **Headers:** the page, API responses and errors carry the strict policy and the other headers; Swagger UI gets inline styles but never inline script; HSTS only over HTTPS; the page itself has no inline script, style or handler the policy would block.
  - Plus catalog, cohorts, admin import, insights, request IDs, health, Prometheus and OpenAPI.

CI runs the same suite with `DSALEDGER_REQUIRE_MODEL=true`, so a missing model fails the build instead of skipping the MiniLM tests, and adds the evaluation table to the run summary.

### End-to-end run

`scripts/e2e.sh` runs against the Compose stack (app, PostgreSQL, Redis, Jaeger). It passed on 2026-12-05, before the assistant and caches were added (not re-run since), on one Windows 11 laptop (Intel i9-13900H, 32 GB RAM, Docker 27.3.1). In that run:

- Both sample lectures were indexed by background jobs, each DONE on the first attempt with `onnx:all-MiniLM-L6-v2`.
- "Why does binary search run in logarithmic time?" returned the binary search lecture at 0:22, quoting the passage on halving the search space.
- The leaderboard and "my rank" were served from Redis.
- Refreshing rotated the token; replaying the used token returned 401, and so did the newer token after the replay (family revoked).
- The same `Idempotency-Key` sent twice returned 201 both times with the same cohort id, the second marked `Idempotent-Replayed`.
- Errors carried the caller's request id, and `/actuator/prometheus` showed the job, RAG and rate-limit metrics.

Two things the stack turned up while building:

- Lectures added before transcripts were stored could not be re-indexed, and the failure handler then marked them FAILED even though their old chunks still answered questions. Re-index now skips such lectures and reports them, and a failed re-index keeps a lecture READY with the error shown.
- Running the script several times in a minute got the fourth login a 429: the per-IP limit on credential endpoints working as intended.

### Load test

`load/k6-mixed.js` drives a mixed workload (catalog, leaderboard, my rank, insights, solve and unsolve writes, lecture questions) from 50 virtual users, and `load/k6-ratelimit.js` checks that the limiter returns 429 with `Retry-After`. Both run in a container on the Compose network, so Docker Desktop's port forwarding does not distort the numbers:

```bash
RATE_LIMIT_ENABLED=false docker compose up -d   # one IP sending everything would otherwise be throttled
docker run --rm -i --network dsa-ledger_default -e BASE=http://app:8080 grafana/k6 run - < load/k6-mixed.js
```

**These scripts have not been run yet, so this README reports no throughput figures.** Measurements will be added here with their date and machine.

## Run it

Needs Docker. With Java 21 you can also run the app outside a container.

```bash
echo "ADMIN_PASSWORD=pick-a-long-passphrase-here" > .env   # required: there is no default admin password
docker compose up -d --build        # PostgreSQL + pgvector, Redis, Jaeger, Mailpit and the app on :8080
ADMIN_PASSWORD=pick-a-long-passphrase-here bash scripts/e2e.sh   # optional: demo data, exercises every feature
```

- Web page: http://localhost:8080. API docs: http://localhost:8080/swagger-ui.html. Traces: http://localhost:16686. Emails the app sends (verification and reset links): http://localhost:8025.
- Compose creates an admin from `ADMIN_USERNAME` (default `admin`) and `ADMIN_PASSWORD`. The password must pass the password policy or the app will not start, and the admin has to choose a new one at first login. The e2e script does that change for you (to `ADMIN_PASSWORD` + `-rotated`, or `ADMIN_NEW_PASSWORD`).
- The image build downloads the MiniLM model (90 MB) and checks its SHA-256. To run outside Docker: `bash scripts/fetch-model.sh`, `docker compose up -d postgres redis`, then `./mvnw spring-boot:run`.

### Kubernetes

`deploy/k8s` is a kustomize base:

- A Deployment: 2 replicas, rolling updates that never drop capacity, startup/liveness/readiness probes on the Actuator health groups, non-root, read-only root filesystem with a `/tmp` emptyDir for ONNX Runtime's native library, all capabilities dropped, restricted Pod Security.
- A Service, a CPU-based HorizontalPodAutoscaler (2 to 6 replicas) and a PodDisruptionBudget.

PostgreSQL with pgvector and Redis are expected as managed services. Create the secret described in `secret.example.yaml`, set the image and endpoints, then run `kubectl apply -k deploy/k8s`.

### Adding a lecture

```bash
curl -X POST localhost:8080/api/admin/lectures -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
  -d '{"title":"Binary search","videoUrl":"https://www.youtube.com/watch?v=...","topics":["binary-search"],
       "transcript":"WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nToday: binary search..."}'
# 202 {"lectureId":7,"jobId":42,"status":"PROCESSING"}; poll GET /api/jobs/42 until DONE
```

Transcripts are supplied by whoever adds the lecture; the app does not download videos or captions. After changing the embedding provider, `POST /api/admin/lectures/reindex` queues re-embedding of every lecture indexed with another model. Lectures keep answering from their old chunks until each swap.

### Configuration

All optional environment variables:

| Variable | Values | Effect |
|---|---|---|
| `EMBEDDING_PROVIDER` | `onnx` (default), `hashing`, `openai` | `onnx` = local MiniLM; `openai` = any OpenAI-compatible `/embeddings` that accepts `dimensions: 384` |
| `RAG_RETRIEVAL` | `hybrid` (default), `vector`, `text` | Retrieval mode |
| `LLM_PROVIDER` | `none` (default), `openai`, `anthropic` | `openai` = any OpenAI-compatible `/chat/completions` (OpenAI, Ollama, vLLM, ...) |
| `LLM_BASE_URL`, `LLM_MODEL`, `LLM_API_KEY` | | Model and key are required when a provider is set |
| `LLM_TOOLS` | `true` | Send tools to the provider; set `false` for an OpenAI-compatible server without tool support |
| `LLM_PROMPT_CACHE` | `true` | Anthropic: mark the system prompt and tools cacheable |
| `AGENT_ENABLED` | `true` | Answer questions with the tool loop when the LLM supports tools; `false` keeps one retrieval and one call |
| `AGENT_TIME_BUDGET` | `PT30S` | No further model call starts after this; the worst case is this plus one LLM timeout (30 s) |
| `RAG_CACHE_ENABLED`, `RAG_ANSWER_CACHE_TTL` | `true`, `PT1H` | Redis caches for question embeddings and answers (`PT0S` turns answer caching off) |
| `LEETCODE_SYNC_ENABLED` | `false` (default), `true` | Queues a sync for every linked user every 6 h |
| `JOBS_ENABLED`, `JOBS_CONCURRENCY` | `true`, `4` | Job worker on or off (for an API-only replica), and jobs per replica |
| `JWT_SIGNING_KEYS` or `JWT_SIGNING_KEYS_FILE` | unset | JWK Set of private RSA signing keys (RS256, 2048 bits or more, each with a `kid`); `java -jar app.jar generate-signing-key` prints one |
| `JWT_ACTIVE_KEY_ID` | first key | Key that signs new tokens; the others still verify (rotation) |
| `JWT_ALLOW_GENERATED_KEY` | `false` | Local runs only: without keys, generate a temporary one (Compose sets `true`) |
| `JWT_ISSUER`, `JWT_AUDIENCE` | `dsa-ledger`, `dsa-ledger-api` | Written into tokens and required on every request |
| `JWT_TTL`, `JWT_REFRESH_TTL` | `PT15M`, `P14D` | Access token lifetime; refresh token idle limit |
| `SESSION_MAX_AGE` | `P30D` | Absolute session limit from login; refreshing never extends it |
| `SESSION_COOKIE_SECURE` | `true` | Send the web page's refresh cookie over HTTPS only (browsers count `http://localhost` as secure) |
| `PASSWORD_ENCODER`, `PASSWORD_BCRYPT_STRENGTH` | `bcrypt`, `12` | Algorithm for new password hashes (`bcrypt`, `argon2`, `pbkdf2`, `scrypt`) and bcrypt cost; old hashes are upgraded at the next login |
| `PASSWORD_BLOCKLIST` | `classpath:common-passwords.txt` | Refused passwords, one per line; point it at a larger list with `file:/path` |
| `LOGIN_PROTECTION_ENABLED` | `true` | Per-account backoff: 5 wrong passwords in a row are free, then 30 s doubling to 15 min |
| `PASSWORD_BREACH_CHECK` | `hibp`, `off` | Refuse passwords found in data breaches (Have I Been Pwned; only 5 hex characters of the SHA-1 are sent; fails open) |
| `ADMIN_REQUIRE_PASSWORD_CHANGE` | `true` | The bootstrap admin must set its own password at first login |
| `MAIL_PROVIDER`, `MAIL_FROM` | `log` (default), `smtp` | `log` writes emails, reset links included, to the log: development only |
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_AUTH`, `SMTP_STARTTLS` | unset, `587`, ..., `true`, `true` | SMTP server for `MAIL_PROVIDER=smtp` |
| `APP_BASE_URL` | `http://localhost:8080` | Public URL that links in emails point to |
| `AUDIT_RETENTION` | `P365D` | How long security events are kept |
| `CORS_ALLOWED_ORIGINS` | empty | Comma-separated origins of other frontends allowed to call the API (no wildcard, no credentials) |
| `MAX_REQUEST_BODY`, `MAX_ADMIN_REQUEST_BODY` | `1MB`, `8MB` | Largest request body accepted; the admin limit applies under `/api/admin` (lecture transcripts, problem imports) |
| `RATE_LIMIT_ENABLED` | `true` | Login, register and password endpoints 10/min per IP; refresh 60/min per IP (its own bucket); questions 30/min per user; other writes 120/min per user; per-route limits in `dsaledger.rate-limit.routes` |
| `TRUSTED_PROXIES` | loopback only | Regex of proxy addresses allowed to set `X-Forwarded-For` / `-Proto`. Behind an ingress, set it to the ingress controller's addresses |
| `MANAGEMENT_OTLP_TRACING_ENDPOINT`, `TRACING_SAMPLE_PROBABILITY` | unset, `0.1` | Trace export over OTLP/HTTP |

For example: `LLM_PROVIDER=anthropic LLM_MODEL=claude-haiku-5-5 LLM_API_KEY=... docker compose up -d`.

## API overview

| Method and path | Who | Purpose |
|---|---|---|
| `POST /api/auth/register`, `/login`, `/refresh`, `/logout` | anyone | Tokens (register takes an optional email). With `X-Token-Transport: cookie` the refresh token travels in an httpOnly cookie instead of the JSON |
| `POST /api/auth/password-reset`, `/password-reset/confirm` | anyone | Forgotten password: mail a reset link (always 202), then set the new password with its token |
| `POST /api/auth/email/verify` | anyone with the link | Confirm an email address |
| `GET /api/problems`, `/api/problems/{slug}`, `/api/topics` | anyone (solved flags with a token) | Catalog |
| `GET /api/leaderboard`, `/api/leaderboard/me` | anyone / user | Global ranking, my rank |
| `GET /api/me`, `/api/me/solved`, `/api/me/insights` | user | Profile, solves, report |
| `POST /api/me/password` | user | Change password (needs the current one); ends every session and returns a new one |
| `PUT /api/me/email` | user | Set a new email (needs the current password); a confirmation link is mailed to it |
| `GET /api/me/sessions`, `DELETE /api/me/sessions/{id}`, `DELETE /api/me/sessions[?all=true]` | user | List sessions; end one; end all others, or all including this one |
| `GET /api/me/security-events` | user | My account activity (logins, password and session changes) |
| `GET /api/admin/security-events?userId=&type=` | admin (`audit:read`) | Security audit log, including staff actions |
| `PUT /api/admin/users/{id}/role` | admin (`users:manage`) | Set the role to USER, MODERATOR or ADMIN (takes effect on the next request; the last admin stays) |
| `GET /.well-known/jwks.json` | anyone | Public keys for verifying access tokens |
| `POST/DELETE /api/me/solved/{slug}` | user | Mark or unmark |
| `PUT /api/me/leetcode`, `POST /api/me/sync` | user | Link LeetCode, queue a sync (202) |
| `GET /api/jobs/{id}` | owner, or moderator/admin | Job status and result |
| `POST /api/cohorts`, `POST /api/cohorts/join`, `GET /api/cohorts`, `GET /api/cohorts/{id}/leaderboard`, `DELETE /api/cohorts/{id}/members/me` | user | Cohorts |
| `GET /api/lectures`, `POST /api/lectures/ask` | anyone / user | Lecture list; Q&A (`question`, optional `lectureId`, `topK`). The answer has `mode` (agent, generated, extractive, empty), `sources`, `toolCalls`, `cached`, `fallback` and `truncated` |
| `POST /api/admin/problems/import`, `DELETE /api/admin/problems/{slug}` | moderator, admin (`problems:write`) | Catalog admin |
| `POST /api/admin/lectures` (202), `POST /api/admin/lectures/reindex`, `DELETE /api/admin/lectures/{id}` | moderator, admin (`lectures:write`) | Lecture admin |
| `GET /api/admin/jobs?status=DEAD`, `GET /api/admin/jobs/stats`, `POST /api/admin/jobs/{id}/retry` | moderator, admin (`jobs:read`, retry `jobs:manage`) | Job admin |

## Tech stack

Java 21 (virtual threads), Spring Boot 3.4 (Web, Data JPA, JDBC, Security with the OAuth2 resource server, Validation, Actuator, Data Redis), PostgreSQL 16 with pgvector (HNSW) and full-text search, Flyway, Redis 7, ONNX Runtime with all-MiniLM-L6-v2, Resilience4j, ShedLock, Micrometer with Prometheus and OpenTelemetry (OTLP), springdoc-openapi, JUnit 5, Testcontainers, k6, Docker Compose, Kubernetes (kustomize) and GitHub Actions.

## Limitations

- **No load-test numbers yet.** The k6 scripts exist but have not been run, so there are no throughput or latency figures under concurrency. The earlier single-client latency table was removed, because it measured the previous architecture (an in-process cache instead of Redis).
- **The Kubernetes manifests have only been rendered** with `kubectl kustomize`, not applied to a cluster. The `preStop` sleep action needs Kubernetes 1.30 or later.
- **The LeetCode client has only been run against canned responses** in tests, not against leetcode.com. LeetCode's GraphQL schema is unofficial and can change, and its recent list is capped at 20 accepted submissions. Only problems in the catalog are counted.
- **Retrieval quality is measured on a small corpus** (6 lectures, 33 questions); see the evaluation for what it can and cannot show. Extractive answers are quoted sentences, not explanations. The remote LLM and embedding clients are covered only by tests against canned replies.
- **The tool loop has only been run against a scripted model** in tests (and canned provider replies), not a real LLM, so its answer quality is unmeasured. There is no evaluation of generated answers (faithfulness, citation accuracy), only of retrieval.
- **Questions and transcript passages leave the server when a provider is set:** with `LLM_PROVIDER` set, the question, retrieved passages and (through tools) the asker's progress report go to that provider; with `EMBEDDING_PROVIDER=openai`, questions and transcript chunks do. The defaults keep everything local.
- **No cost accounting or per-user token budget:** tokens are counted per provider, but not priced, and a user is limited only by the 30 questions/min rate limit (each question can make up to 5 model calls).
- **Lectures added before transcripts were stored** (the first release) cannot be re-indexed with a new model. Until they are uploaded again they are found through full-text search only, since vector search compares only chunks embedded with the current model.
- **Security gaps:**
  - Signing keys sit in an environment variable or file, not in a KMS or HSM, so anyone who can read the pod's secrets can mint tokens. Key rotation is manual (three deploys).
  - There is no multi-factor login. Password reset depends on email, so an attacker who controls the user's mailbox can reset the password; the user gets a notice at that address, and the audit log records it.
  - The breached-password check needs outbound HTTPS to api.pwnedpasswords.com. Without it, sign-ups fall back to the local rules and a metric counts the misses.
  - An XSS bug that got past the Content-Security-Policy could still use the in-memory access token while the page is open (at most 15 minutes per token), though it can no longer read the refresh token.
  - Swagger UI's policy allows inline styles (not scripts), which its rendering needs. Turning Swagger off outside dev is a later step.
  - Prometheus and health endpoints are unauthenticated and belong behind a private network.
- **Rate limits fall back to per-replica memory when Redis is down,** so during an outage the effective limit is the configured limit times the replica count.
- **Insights load the whole catalog per request:** fine for hundreds of problems, not for tens of thousands.
- **Streaks use UTC days,** not the learner's time zone.
- **The web page** is a thin client for trying the API, not a polished product UI. It shows answers and sources but not yet the assistant's tool calls, cache, fallback or truncation flags.
