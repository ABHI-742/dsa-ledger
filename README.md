# dsa-ledger

A practice tracker for data structures and algorithms. It keeps a catalog of problems tagged by difficulty and topic, records what each learner has solved (marked by hand or synced from LeetCode), ranks learners on global and per-cohort leaderboards, works out which topics are weakest and what to practise next, and answers questions about lecture videos from their transcripts, with a timestamped link to the moment that covers the answer.

It is one Spring Boot service built to run as several replicas. PostgreSQL (with pgvector) is the source of truth and also hosts the job queue. Redis holds data that can be rebuilt or may be lost: the leaderboard index, rate-limit and login-backoff state, cached session versions and the question caches. A local ONNX model does semantic search. Every AI feature works offline by default. A real LLM or embedding API can be plugged in through configuration, with no code changes, and with an LLM the lecture assistant can call tools.

The idea comes from [Aryan1591/AlgoVerse](https://github.com/Aryan1591/AlgoVerse), a DSA learning platform split across Java, Node and Python services. This is an independent implementation of the same concept, written from scratch, with a different architecture.

**Contents:** [Run it](#run-it) · [Features](#features) · [Lecture Q&A and the assistant](#lecture-qa-and-the-assistant) · [Architecture](#architecture) · [Design decisions](#design-decisions) · [Retrieval evaluation](#retrieval-evaluation) · [Tests](#tests) · [Configuration](#configuration) · [API overview](#api-overview) · [Limitations](#limitations)

## Run it

Needs Docker. With Java 21 you can also run the app outside a container.

```bash
echo "ADMIN_PASSWORD=pick-a-long-passphrase-here" > .env   # required: there is no default admin password
docker compose up -d --build        # PostgreSQL + pgvector, Redis, Jaeger, Mailpit and the app on :8080
ADMIN_PASSWORD=pick-a-long-passphrase-here bash scripts/e2e.sh   # optional: demo data, exercises every feature
```

- Web page: http://localhost:8080. API docs: http://localhost:8080/swagger-ui.html. Traces: http://localhost:16686. Every email the app sends: http://localhost:8025.
- Compose creates an admin from `ADMIN_USERNAME` (default `admin`) and `ADMIN_PASSWORD`. The password must pass the password policy or the app will not start, and the admin has to choose a new one at first login. The e2e script does that change for you (to `ADMIN_PASSWORD` + `-rotated`, or `ADMIN_NEW_PASSWORD`).
- The image build downloads the MiniLM embedder and the MiniLM cross-encoder reranker (90 MB each) and checks their SHA-256. To run outside Docker: `bash scripts/fetch-model.sh`, `docker compose up -d postgres redis`, then `./mvnw spring-boot:run`.
- To try the assistant with a real model: `LLM_PROVIDER=anthropic LLM_MODEL=claude-haiku-5-5 LLM_API_KEY=... docker compose up -d`. This sends questions and transcript passages to the provider; see [Limitations](#limitations).

### Adding a lecture

```bash
curl -X POST localhost:8080/api/admin/lectures -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
  -d '{"title":"Binary search","videoUrl":"https://www.youtube.com/watch?v=...","topics":["binary-search"],
       "transcript":"WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nToday: binary search..."}'
# 202 {"lectureId":7,"jobId":42,"status":"PROCESSING"}; poll GET /api/jobs/42 until DONE
```

Transcripts are supplied by whoever adds the lecture; the app does not download videos or captions. After changing the embedding provider, `POST /api/admin/lectures/reindex` queues re-embedding of every lecture indexed with another model. Lectures keep answering from their old chunks until each swap.

### Kubernetes

`deploy/k8s` is a kustomize base:

- A Deployment: replicas owned by the autoscaler, rolling updates that never drop capacity, spread across zones and nodes, startup/liveness/readiness probes on a separate management port (8081, with metrics), non-root (uid 10001), read-only root filesystem with a `/tmp` emptyDir for ONNX Runtime's native library, all capabilities dropped, restricted Pod Security, a 60 s graceful shutdown in which the job worker stops claiming and finishes or hands back its jobs. Memory request equals the limit, and the heap is 55% of it.
- A Service, a CPU-based HorizontalPodAutoscaler (2 to 6 replicas), a PodDisruptionBudget and a NetworkPolicy (ingress controller and Prometheus in; DNS, the database, Redis, SMTP, tracing and HTTPS out, never the cloud metadata address).
- `migrate-job.yaml`: Flyway runs once per release as a Job (`java ... migrate`) with a short lock timeout, before the new pods start; the pods themselves do not migrate.
- `monitoring/`: a ServiceMonitor and 15 PrometheusRule alerts (5xx rate, latency, pool starvation, job backlog and dead jobs, failing email, an open LLM circuit, sync outages, refresh-token reuse, forged Redis session entries, lockout spikes, ungrounded answers, heap, restarts), for clusters with the Prometheus Operator.

PostgreSQL with pgvector and Redis are expected as managed services. Create the two secrets described in `secret.example.yaml` (app settings, and the JWT signing keys mounted as a file), set the image digest that CI printed (`kustomize edit set image ...@sha256:...`), run the migration Job, then `kubectl apply -k deploy/k8s` (and `-k deploy/k8s/monitoring`).

## Features

- **Problem catalog.** 50 well-known problems are seeded by a Flyway migration. Filter by difficulty, topic and title, with pagination. Staff bulk-import more as JSON; imports upsert by slug.
- **Progress.** Mark a problem solved or unsolved. Marking is idempotent: 201 the first time, 200 after that.
- **LeetCode sync as a background job.** Link a public LeetCode username; `POST /api/me/sync` queues a job and returns 202 with its id. Accepted submissions are matched to the catalog by slug and recorded once, keeping the earliest acceptance. Network and gateway errors (502, 503, 504) are first retried twice within the call (Spring's `RetryTemplate`), then the job retries with exponential backoff; "user does not exist" fails at once. Calls go through a circuit breaker and a client-side rate limit.
- **Leaderboards.** Easy 1, Medium 3, Hard 5 points per solve. Ties share a rank (1, 2, 2, 4) and are ordered by who got there first. The global board and "my rank" come from a Redis sorted set; cohort boards (joined with an 8-character code, visible to members only) come from SQL.
- **Insights.** Per learner: solved counts, coverage per topic, the three weakest topics, streaks (in the learner's time zone), five suggested next problems from the weak topics, and lectures tagged with them. With an LLM configured, `?narrative=true` adds a short coaching paragraph.
- **Lecture Q&A (hybrid RAG)** and the **assistant with tools**: see the [next section](#lecture-qa-and-the-assistant).
- **Accounts.** 15-minute RS256 JWT access tokens (key rotation by `kid`, public keys at `/.well-known/jwks.json`) and rotating refresh tokens with reuse detection. Sessions end after 14 idle days or 30 days from login; users list their sessions and end any of them. Optional email for verification and password reset. Passwords: bcrypt by default (Argon2, PBKDF2, scrypt selectable, upgraded at the next login), a policy with a blocklist, and a breached-password check. Per-account login backoff. An append-only audit log of account and staff actions.
- **Spaced repetition.** Record attempts (outcome, minutes, how hard it felt from 1 to 4). Every first solve, by hand or sync, schedules a review for the next day in the learner's time zone; each review reschedules it SM-2 style. See what is due, retention per topic, and keep private notes per problem (never sent to a model). An opt-in evening email lists what is due; the assistant can read the queue (`get_my_reviews`).
- **Cohort assignments.** A cohort's owner sets problems with a deadline; members are told, see their own progress (solves count, synced ones too, including those from before the assignment), and are reminded a day before if work is left. The owner sees everyone's progress. Owners can delete a cohort; the last member out removes it.
- **In-app inbox.** Security, activity and lecture notices also land in an inbox with unread counts, read marks and paging; account links stay email only.
- **AI budgets.** Every model call is charged to the user who asked, per day, model and purpose, with configurable per-model prices. Each role has a daily token budget (admins can set one user's); past it, answers quote lecture passages until midnight UTC and the user gets one inbox notice. Users see their own usage; admins see everyone's (`usage:read`).
- **Notifications by email.** One service sends every email: account links; security alerts (a sign-in from a new browser, a lockout, a stolen session, an email change, sent to the old address); LeetCode sync failures and new solves; "lecture ready" or "indexing failed" to the staff member who added it; and opt-in evening streak reminders and a Monday digest, both in the learner's time zone. Each is queued in the transaction of the event that caused it and sent by a background job with retries; users choose which kinds they get, unsubscribe in one click (RFC 8058), and see what was sent and why anything was skipped. Account and security messages are always sent.
- **Roles.** USER, MODERATOR (manages problems, lectures and their jobs) and ADMIN (also roles and the audit log). Each staff endpoint checks a permission such as `problems:write`, read from the user's current role in the database; a test fails if an admin endpoint ships without one.
- **Abuse protection.** Rate limits per IP on credential endpoints, per user on questions and every other write, tighter route limits on costly endpoints such as import, ingest and sync, and a per-IP limit on rejected access tokens that cuts a client off before its tokens are even checked (429 with `Retry-After`). `X-Forwarded-For` is honored only from trusted proxies. Request bodies are capped at 1 MB (8 MB for admin uploads). Links must be `http(s)`, checked on input, in the database and in the page.
- **Browser security.** A strict Content-Security-Policy (no inline script), HSTS on HTTPS, `Referrer-Policy: no-referrer`, a Permissions-Policy, same-origin opener and resource policies. The web page keeps the refresh token in an httpOnly cookie and the access token in memory only. CORS is off unless `CORS_ALLOWED_ORIGINS` lists a frontend's origin, and never with credentials.
- **Idempotency keys.** Any authenticated POST accepts `Idempotency-Key`; a retried request gets the first response back (with its `Location` and `Retry-After`) instead of creating a second cohort or lecture. Responses that carry tokens are never stored.
- **HTTP details.** Accepted jobs return `Location: /api/jobs/{id}`; the public catalog, topics and leaderboards answer conditional GETs (ETag, 304) with `Vary: Authorization`; logs page with a `before` cursor; requests refused by the firewall also get a problem+json body; the OpenAPI document describes bearer auth and the error body.
- **Ops.** Liveness and readiness probes; Prometheus metrics for HTTP, jobs, sync, auth, rate limits, leaderboard fallbacks, circuit breakers, notifications, LLM calls and tokens, tool calls, retrieval quality, answer confidence, citations and groundedness, caches and indexing; OpenTelemetry traces over OTLP (Jaeger in Compose); request IDs in headers, logs and error bodies; RFC 9457 problem-detail errors; Kubernetes manifests; k6 load-test scripts.
- **Web page.** A dependency-free HTML/JS page at `/` covers the features above. OpenAPI docs are at `/swagger-ui.html`.

## Lecture Q&A and the assistant

**Indexing.** Moderators and admins add a lecture from a WebVTT, SRT or plain-text transcript; the call returns 202 and a background job indexes it. Transcripts are parsed into timed cues and cut into chunks of about 600 characters, preferably at sentence ends, each repeating the last 120 characters of the one before. Chunks are embedded with all-MiniLM-L6-v2 running in the JVM on ONNX Runtime and stored in pgvector (HNSW) and a Postgres full-text index. Re-indexing embeds only chunks whose text is new to the current model; the rest reuse their stored vectors.

**Searching.** A question runs a vector search and a full-text search and merges the rankings with Reciprocal Rank Fusion. Vectors find paraphrases, full text finds exact terms like "LRU" or "heapify", and a passage both searches found ranks highest. A cross-encoder (ms-marco-MiniLM-L6-v2, local) then reads the question together with each of the best 20 candidates and reorders them by its relevance score; this second stage lifts Hit@1 from 0.82 to 0.88 on the evaluation below, for about 140 ms per question on CPU. Every source carries its timestamp, a deep link to that moment (`&t=75s` for YouTube), its rank in each search and its reranker score.

**Checking the answer.** Every answer carries three checks, also exported as metrics:

- `confidence`: how likely the best passage is to answer the question. With the reranker this is its own relevance probability, with a level (high, medium, low); without it, the best cosine similarity. With `RAG_MIN_CONFIDENCE` set, a question below it is answered as not covered (`mode: not_covered`, with the passages found) instead of being sent to the LLM. This is off by default, because the reranker also gives near-zero scores to some vague questions that a lecture does answer (see the evaluation).
- `citations`: which `[S#]` the answer cites, and any it cites that it was never given.
- `groundedness` (answers a model wrote): the share of the answer's sentences that the passages support, and the ones they do not. A sentence counts as supported when most of its content words, names and numbers included, appear in the passages and it is close in meaning to a passage sentence. This catches invented facts; it does not catch a sentence that reuses the passage's words to say the opposite, which needs an entailment model.

**Answering.** Which path a question takes depends on configuration:

| Setup | Answer |
|---|---|
| No LLM (default) | The three sentences closest to the question, quoted from the passages with `[S#]` citations. Fully offline |
| LLM without tools | One call with the passages: a written answer citing `[S1]`, `[S2]` |
| LLM with tools (Anthropic, or OpenAI-compatible) | The **assistant**: the model decides what to look up and the app runs it |

The assistant's tools are `search_lectures` (as often as needed, in its own words), `list_lectures`, `find_problems` (with what the asker has solved) and `get_my_progress`. Every tool is read-only and runs as the asking user. A question is capped at 5 model turns, 8 tool calls and 30 seconds. Bad tool arguments go back to the model as errors it can correct. If the model fails, runs out of time, or is cut off before answering, the answer is quoted from the passages found, with `fallback` saying why; an LLM problem never fails the request. A reply cut off at the output limit is marked `truncated`, and any tool call in it is not run. Each answer lists the tools it ran.

**Caching.** Question embeddings are cached for a day and whole answers for an hour, in Redis. Answers are keyed by an index version that PostgreSQL raises in the same transaction as any lecture change, so a Redis outage cannot leave stale answers behind. Answers that used the asker's own data, fallback answers and cut-off answers are never cached. With Anthropic, the system prompt and tools are marked for prompt caching, which takes effect only above the provider's minimum prompt size; the current prompt and four tools may not reach it.

Diagrams and details: [docs/architecture.md § 7](docs/architecture.md#7-lecture-qa-and-the-assistant).

## Architecture

The overview is below. Diagrams for each area (request path, security, login and sessions, background jobs, leaderboard, lecture Q&A, observability, data model, deployment) are in [docs/architecture.md](docs/architecture.md).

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
    A1 & A2 --> R[("Redis<br/>leaderboard index, rate-limit and<br/>login state, session cache, question caches")]
    W1 & W2 -->|"circuit breaker + rate limit"| LC["leetcode.com GraphQL"]
    A1 & A2 -.->|"OTLP traces"| J["Jaeger / collector"]
    A1 & A2 -.->|"only if configured,<br/>circuit breaker"| LLM["LLM / embedding API"]
```

1. **Progress writes** (`POST /api/me/solved/{slug}`, sync) insert with `ON CONFLICT DO NOTHING` and recompute that user's row in `user_score` in the same transaction, so the score table never disagrees with the solves. After commit, the user's entry in the Redis sorted set is updated.
2. **Leaderboard reads** come from Redis: the top N is `ZREVRANGE`, "my rank" is one `ZCOUNT`. If Redis is down, the same queries run on `user_score` in Postgres and a fallback counter goes up. A reconciler rebuilds the Redis set from Postgres at startup and every 10 minutes.
3. **Background work** (LeetCode sync, lecture indexing, notifications) is a row in the `job` table, enqueued in the same transaction as the data it belongs to. Every replica polls with `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n) RETURNING *`, so replicas never take the same job and never wait on each other. A claimed job has a 5-minute lease; if its worker dies, another replica takes it over.
4. **Scheduled tasks** (queue all syncs, leaderboard reconcile, purges) run under ShedLock: one replica per tick, whatever the replica count.

## Design decisions

- **One deployable, many replicas.** The original splits the API, the sync and the AI into three services. Here they are packages in one service: one schema, one transaction manager. The job queue, ShedLock, Redis and stateless JWTs let it scale horizontally. The seams (`LeetCodeClient`, `EmbeddingClient`, `LlmClient`, `AgentTool`, `JobHandler`) would let a part move out later.
- **The job queue lives in Postgres, not a broker.** `SKIP LOCKED` gives a correct multi-consumer queue on the database the app already has, and a job is enqueued atomically with its data: a lecture and its indexing job are committed together or not at all, which a separate broker cannot promise without an outbox table. Retries use exponential backoff with equal jitter (base 5 s, cap 10 min), so jobs that failed together do not retry in lockstep. After 5 attempts a job is DEAD, and staff can list and requeue it. A partial unique index on `dedupe_key` (pending jobs only) means repeated "sync now" clicks queue one job. Only the current lease holder can finish a job, so a worker presumed dead cannot overwrite the result of the one that took over. The cost: each replica runs one indexed query every 0.5 s.
- **Redis is an index and a cache, Postgres is the truth.** The leaderboard score packs points and recency into one number, `points × 10^10 + (10^10 − 1 − lastSolvedEpochSeconds)`: more points rank first and, among equals, whoever got there earlier. If Redis loses data or a post-commit write fails, the reconciler rebuilds the set atomically (temp key, then `RENAME`). The answer cache is keyed by a version that lives in Postgres, for the same reason.
- **Hybrid retrieval and reranking, measured.** The labelled evaluation below shows what each part contributes on this corpus, including where it does not help, and what the confidence score can and cannot tell apart.
- **Local models.** all-MiniLM-L6-v2 (Apache-2.0, 22 M parameters, 384 dimensions) embeds, and ms-marco-MiniLM-L6-v2 (Apache-2.0) reranks, both in the JVM on ONNX Runtime with a WordPiece tokenizer written in Java: token ids match the reference tokenizer, and the reranker reproduces the scores its model card publishes. No Python sidecar and no per-query API cost. The model files are pinned by SHA-256 and baked into the Docker image.
- **Assistant tools are read-only and run as the asker.** The model chooses what to look up, but every tool is a query scoped to the asking user. A transcript that tries to instruct the model (prompt injection) can change wording, not take actions or reach another user's data. Tool arguments are validated like any untrusted input, and the loop is bounded in turns, tool calls and time.
- **An LLM is optional and never on the critical path.** Every LLM call goes through one wrapper with a timer, token counters and a circuit breaker. When the call fails, runs too long or is cut off, the answer falls back to quoting passages instead of failing.
- **Refresh token rotation with reuse detection.** Refresh tokens are 256 random bits, stored only as a SHA-256 hash, single use, grouped in one family per login. A token that was already used means a copy exists, so the whole family is revoked. Rotation locks the token row, so two concurrent refreshes with one token cannot both succeed. The absolute session limit is never extended by refreshing.
- **Rate limiting with GCRA in a Lua script.** The Generic Cell Rate Algorithm stores one timestamp per client and rule, with no background refill and an exact `Retry-After`. The script runs atomically on Redis's clock, so replicas with skewed clocks agree. If Redis is unreachable, each replica falls back to an in-memory copy: limits loosen by the replica count but never switch off.
- **Circuit breakers on LeetCode and the LLM.** If half of the last 20 calls failed, calls fail fast for 60 s instead of tying up threads on timeouts. LeetCode jobs go back to the queue with backoff, and "user does not exist" never opens that breaker. Questions are answered from quoted passages while the LLM breaker is open.
- **LeetCode by public username, no cookie.** The original syncs with the user's LeetCode session cookie. This version uses only the public "recent accepted submissions" query, so it never holds a credential for another site.
- **Insights as a pure function** of (catalog, solves, today), unit tested directly. The LLM narrative is written from the report and never replaces it.
- **404 for cohorts and jobs you do not own,** so IDs cannot be probed.

## Retrieval evaluation

`RetrievalEvalIntegrationTest` indexes six lecture transcripts from `samples/` and asks 33 labelled questions: 17 lexical (they share words with the passage) and 16 paraphrased (they do not, for example "a function that calls itself on smaller inputs" for recursion). A chunk is relevant if it comes from the right lecture and contains the labelled phrase. 16 more questions are about topics no lecture covers (segment trees, union-find, Dijkstra...), to test the confidence score. The test writes `target/rag-eval.md` and fails if quality drops below set floors.

Measured on 2026-12-11 on the machine described under [End-to-end run](#end-to-end-run), over the top 5:

| Embedder / mode | Hit@1 | Hit@3 | MRR@5 | P@3 | R@3 | nDCG@5 | Hit@3 paraphrase | Confidence AUROC |
|---|---|---|---|---|---|---|---|---|
| full text only | 0.82 | 0.94 | 0.88 | 0.33 | 0.94 | 0.90 | 0.88 | n/a |
| hashing, vector | 0.58 | 0.82 | 0.70 | 0.29 | 0.82 | 0.74 | 0.69 | 0.71 |
| hashing, hybrid | 0.76 | 0.88 | 0.84 | 0.31 | 0.88 | 0.87 | 0.75 | 0.70 |
| MiniLM, vector | 0.73 | 0.91 | 0.82 | 0.32 | 0.91 | 0.85 | 0.81 | 0.72 |
| MiniLM, hybrid | 0.82 | 0.94 | 0.88 | 0.33 | 0.94 | 0.90 | 0.88 | 0.72 |
| **MiniLM, hybrid + rerank (default)** | **0.88** | **0.94** | **0.91** | **0.33** | **0.94** | **0.93** | **0.88** | **0.85** |

- **Hit@k** and **MRR@5**: is a relevant chunk in the top k, and how high. **P@3**: the share of the top 3 that is relevant. **R@3**: the share of all relevant chunks found in the top 3. **nDCG@5**: rank-weighted gain against the best possible order.
- Each labelled phrase turned out to sit in exactly one chunk, so R@3 equals Hit@3 and P@3 can be at most 0.33 here. They would differ on a corpus where answers spread over several chunks.
- MiniLM beats the lexical embedder, most of all on paraphrases (0.81 against 0.69 Hit@3), and hybrid lifts both. On this small, keyword-rich corpus full-text search alone scores as well as the hybrid. 33 questions over 6 lectures cannot separate them at the top; that would take a larger, more varied corpus.
- **The reranker** puts the answer first more often (Hit@1 0.82 to 0.88, MRR 0.88 to 0.91, nDCG 0.90 to 0.93). It cannot raise Hit@3, which it only reorders. It costs about 140 ms per question on CPU.
- **Confidence** (AUROC: the chance an answerable question scores above an unanswerable one) is 0.85 from the reranker against 0.72 from similarity. Refusing below 0.005 would turn away 63% of the out-of-scope questions but also 9% of answerable ones, all vague paraphrases such as "how do I order courses that depend on other courses". So refusal is off by default (`RAG_MIN_CONFIDENCE`), and the score is reported instead.

`AnswerFaithfulnessEvalTest` checks the groundedness score on hand-written answers to 12 of those questions, each in three versions: faithful to the retrieved passages, adding facts they never state (names, dates, steps), and reusing their words to say the opposite. No LLM is called, so this measures the checker, not a model:

| Answer | Mean groundedness | Flagged as ungrounded |
|---|---|---|
| Faithful | 1.00 | 0 of 12 |
| Invented facts | 0.00 | 12 of 12 |
| Contradiction | 0.79 | 0 of 12 |

It separates faithful from invented answers completely, and misses contradictions, as designed. The thresholds were set on these same 12 answers, so treat the separation as a sanity check rather than a measured accuracy. The groundedness of a real model's answers has not been measured, because that needs real LLM calls.

## Tests

`./mvnw verify` runs 303 tests in 66 classes, including starting the PostgreSQL and Redis containers. No real external API is called.

The build also checks null safety: every main package is `@NullMarked` (JSpecify), and NullAway (through Error Prone) fails the compile when a value that may be null is used without a check. Values that may be null are marked `@Nullable`.

- **Unit:** transcript parsing and chunking; the WordPiece tokenizer (token ids match the reference tokenizer); MiniLM embeddings (related sentences score higher than unrelated); the cross-encoder (scores match the model card's reference within 0.05); Reciprocal Rank Fusion; reranking (the best candidates reordered, the top k kept); confidence levels; citation parsing; groundedness of single claims; the hashing embedder; insights rules (streak days in the learner's time zone); extractive answers and deep links; backoff timing and its cap; GCRA (burst, sustained rate, no banking of idle time); the LeetCode circuit breaker (opens on outages, not on unknown users); which links count as safe (`javascript:`, `data:`, user info, hidden whitespace refused). The LeetCode, OpenAI-compatible and Anthropic clients run against canned HTTP responses, including tool calls, tool results, stop reasons and token usage; the LLM wrapper's metrics and circuit breaker; the cache encodings.
- **Integration (Testcontainers: `pgvector/pgvector:pg16`, `redis:7-alpine`),** with the real Flyway migrations and seed:
  - **Job queue:** 8 threads claiming 60 jobs concurrently never claim one twice; dedupe while pending but not after; an expired lease is taken over and the old worker's late "complete" is rejected; a lease expiring on the last attempt buries the job; retries, DEAD and requeue; a permanent failure skips retries.
  - **Sync:** matches recorded once with the earliest acceptance; a second click while queued returns the same job; only the owner or staff can read the job; an unknown user fails in one attempt; a 502 is retried and then succeeds.
  - **Notifications:** settings refuse unknown kinds, bad time zones and turning off required kinds; a streak reminder goes out at 20:00 in the learner's zone, once a day, and is skipped if they solved since; the weekly digest counts the week's solves and its one-click unsubscribe works signed out, while a forged link or one for a required kind does nothing; a sign-in from a new browser alerts the owner, but not the first login or a repeat; lockout and stolen-session alerts are sent once and carry no unsubscribe link; an email change notifies the old address; a kind turned off before sending is skipped; an unverified address gets nothing; a failing mail server is retried 5 times, then the notification is FAILED and shows in the admin log; the staff member who added a lecture hears when it is ready.
  - **Leaderboard:** the Redis and Postgres paths agree on order, ties and ranks; with Redis failing, reads fall back to Postgres.
  - **Accounts and auth:** refresh rotation and reuse; sessions, logout and ending sessions; password change, reset and email verification; login backoff; the forced admin password change; roles and the deny-by-default permission check; forged and tampered tokens; the audit log.
  - **Abuse protection:** per-IP and per-user rate limits with `Retry-After`, separate buckets for refresh, writes and routes; rejected tokens cut off per IP before checking, while valid tokens are never charged and a locked-out IP can still sign in; a forged `X-Forwarded-For` from an untrusted address (real Tomcat); idempotent replays (same response, 422 for a different body, keys per user); script links refused on input and by the database; 413 for oversized bodies, including a chunked body cut off mid-stream (real Tomcat).
  - **Browser:** CORS for listed origins only, no credentials, `X-Token-Transport` refused; security headers on pages, API responses and errors; Swagger UI gets inline styles but never inline script; HSTS only over HTTPS; no inline script in the page.
  - **RAG:** ingest returns 202 and the lecture becomes READY through its job; the right lecture, excerpt and timestamp come back; a job for a deleted lecture dies without retries; re-indexing rebuilds stale lectures, skips ones with no stored transcript, reuses vectors for unchanged text, and a failed re-index keeps a lecture READY on its old chunks; plus the retrieval and faithfulness evaluations above.
  - **Assistant (against a scripted model):** the model searches and cites what it found; lecture-only answers are cached until the index version changes, answers that used the asker's data never are; bad arguments, unknown tools and out-of-scope lectures go back to the model as errors; the last turn forces an answer; the time budget stops further calls; cut-off replies are flagged and their tool calls not run; a failing model falls back to quoted passages; the index version rises in Postgres on every index change; the LLM, tool, ranking, cache and indexing metrics are exported without question text; each answer carries its confidence, citation check (a citation of a passage never given is flagged) and groundedness (an invented sentence is listed as unsupported); with `RAG_MIN_CONFIDENCE` set, a question the reranker finds no answer for is answered as not covered.
  - **Validation:** bad bodies, list entries (null ones included) and query parameters all get 400 with one error per field; titles and emails are trimmed first; pooled connections carry a statement timeout, and a busy database is answered 503 with `Retry-After`.
  - Plus catalog, cohorts, admin import, insights, request IDs, health, Prometheus and OpenAPI.

CI runs the same suite with `DSALEDGER_REQUIRE_MODEL=true`, so a missing model fails the build instead of skipping the model tests, and adds both evaluation tables to the run summary.

### End-to-end run

`scripts/e2e.sh` runs against the Compose stack (app, PostgreSQL, Redis, Jaeger). It last passed on 2026-12-05, before the assistant and caches were added (not re-run since), on one Windows 11 laptop (Intel i9-13900H, 32 GB RAM, Docker 27.3.1). In that run:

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

**These scripts have not been run yet, so there are no throughput figures.** Measurements will be added here with their date and machine.

## Configuration

All optional environment variables:

| Variable | Default | Effect |
|---|---|---|
| **Database** | | |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | local `dsaledger` database | PostgreSQL with pgvector; Flyway migrates it at startup (`SPRING_FLYWAY_ENABLED=false` when a migration Job does it). Startup fails if the development password is used against a non-local host |
| `MIGRATION_LOCK_TIMEOUT` | `10s` | For `java ... migrate`: how long a migration waits for a table lock before failing, instead of queueing every request behind it |
| `REDIS_PASSWORD`, `REDIS_SSL` | unset, `false` | Redis authentication and TLS |
| `DB_POOL_SIZE`, `DB_CONNECTION_TIMEOUT_MS` | `10`, `5000` | Connections per replica, and how long a request waits for one before it gets 503 |
| `DB_STATEMENT_TIMEOUT` | `30s` | Postgres cancels longer statements (the request gets 503); migrations run without it |
| **Lectures and AI** | | |
| `EMBEDDING_PROVIDER` | `onnx` | `onnx` = local MiniLM; `hashing` = model-free lexical embedder; `openai` = any OpenAI-compatible `/embeddings` that accepts `dimensions: 384` |
| `RAG_RETRIEVAL` | `hybrid` | `hybrid`, `vector` or `text` |
| `RAG_RERANKER`, `RERANKER_MODEL_DIR` | `onnx`, `~/.cache/dsa-ledger/models/ms-marco-MiniLM-L6-v2` | `onnx` = local cross-encoder over the best 20 candidates; `none` keeps the first-stage order |
| `RAG_MIN_CONFIDENCE` | `0` (off) | Reranker relevance probability below which a question is answered as not covered without calling the LLM |
| `RAG_GROUNDEDNESS` | `true` | Score how much of each generated answer the passages support |
| `LLM_PROVIDER` | `none` | `openai` = any OpenAI-compatible `/chat/completions` (OpenAI, Ollama, vLLM, ...); `anthropic` |
| `LLM_BASE_URL`, `LLM_MODEL`, `LLM_API_KEY` | | Model and key are required when a provider is set |
| `LLM_TOOLS` | `true` | Send tools to the provider; `false` for an OpenAI-compatible server without tool support |
| `LLM_PROMPT_CACHE` | `true` | Anthropic: mark the system prompt and tools cacheable |
| `LLM_MAX_CONCURRENT` | `16` | Model calls in flight at once per instance; further questions wait their turn |
| `AI_BUDGET_ENABLED` | `true` | Enforce daily model budgets (usage is recorded either way) |
| `AI_BUDGET_USER_TOKENS`, `AI_BUDGET_MODERATOR_TOKENS`, `AI_BUDGET_ADMIN_TOKENS` | `200000`, `1000000`, `1000000` | Daily input + output tokens per role; prices per model under `dsaledger.ai-budget.prices` |
| `AGENT_ENABLED` | `true` | Answer with the tool loop when the LLM supports tools; `false` keeps one retrieval and one call |
| `AGENT_TIME_BUDGET` | `PT30S` | No further model call starts after this; the worst case is this plus one LLM timeout (30 s) |
| `RAG_CACHE_ENABLED`, `RAG_ANSWER_CACHE_TTL` | `true`, `PT1H` | Redis caches for question embeddings and answers (`PT0S` turns answer caching off) |
| **Jobs and sync** | | |
| `JOBS_ENABLED`, `JOBS_CONCURRENCY` | `true`, `4` | Job worker on or off (for an API-only replica), and jobs per replica |
| `LEETCODE_SYNC_ENABLED` | `false` | Queue a sync for every verified linked user every 6 h |
| `LEETCODE_REQUIRE_OWNERSHIP` | `true` | Sync only LeetCode accounts whose "About me" carried the user's link code once |
| `SCHEDULING_ENABLED` | `true` | All scheduled tasks on this replica (reminders, purges, reconciles); off for a replica that only serves requests |
| **Tokens and sessions** | | |
| `JWT_SIGNING_KEYS` or `JWT_SIGNING_KEYS_FILE` | unset | JWK Set of private RSA signing keys (2048 bits or more, each with a `kid`); `java -jar app.jar generate-signing-key` prints one. Required unless `JWT_ALLOW_GENERATED_KEY` is set |
| `JWT_ACTIVE_KEY_ID` | first key | Key that signs new tokens; the others still verify (rotation) |
| `JWT_ALLOW_GENERATED_KEY` | `false` | Local runs only: without keys, generate a temporary one (Compose sets `true`) |
| `JWT_ISSUER`, `JWT_AUDIENCE` | `dsa-ledger`, `dsa-ledger-api` | Written into tokens and required on every request |
| `JWT_TTL`, `JWT_REFRESH_TTL` | `PT15M`, `P14D` | Access token lifetime; refresh token idle limit |
| `SESSION_MAX_AGE` | `P30D` | Absolute session limit from login; refreshing never extends it |
| `SESSION_COOKIE_SECURE` | `true` | Send the web page's refresh cookie over HTTPS only (browsers count `http://localhost` as secure) |
| **Passwords and accounts** | | |
| `ADMIN_USERNAME`, `ADMIN_PASSWORD` | unset (Compose: `admin`), none | Bootstrap admin, created only when a username is set; the password is then required and must pass the policy |
| `ADMIN_REQUIRE_PASSWORD_CHANGE` | `true` | The bootstrap admin must set its own password at first login |
| `PASSWORD_ENCODER`, `PASSWORD_BCRYPT_STRENGTH` | `bcrypt`, `12` | Algorithm for new hashes (`bcrypt`, `argon2`, `pbkdf2`, `scrypt`) and bcrypt cost; old hashes are upgraded at the next login |
| `PASSWORD_BLOCKLIST` | `classpath:common-passwords.txt` | Refused passwords, one per line; `file:/path` for a larger list |
| `PASSWORD_BREACH_CHECK` | `hibp` | `off` skips the Have I Been Pwned check (only 5 hex characters of the SHA-1 are sent; fails open) |
| `LOGIN_PROTECTION_ENABLED` | `true` | Per-account backoff: 5 wrong passwords in a row are free, then 30 s doubling to 15 min |
| `MAIL_PROVIDER`, `MAIL_FROM` | `log` | `log` writes emails, links included, to the log (development only); `smtp` sends them |
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_AUTH`, `SMTP_STARTTLS` | unset, `587`, ..., `true`, `true` | SMTP server for `MAIL_PROVIDER=smtp` |
| `APP_BASE_URL` | `http://localhost:8080` | Public URL that links in emails point to |
| `AUDIT_RETENTION` | `P365D` | How long security events are kept |
| `NOTIFICATION_SCHEDULES_ENABLED` | `true` | Hourly check for streak and review reminders (20:00 local), Monday digests (08:00 local), all opt-in, and assignment deadlines a day ahead; a run missed by up to 3 hours is caught up |
| `NOTIFICATION_RETENTION` | `P90D` | How long the notification log is kept |
| **HTTP and abuse protection** | | |
| `RATE_LIMIT_ENABLED` | `true` | Login, register and password endpoints 10/min per IP; refresh 60/min per IP; questions 30/min per user; other writes 120/min per user; rejected access tokens 30/min per IP; route limits in `dsaledger.rate-limit.routes` |
| `TRUSTED_PROXIES` | loopback only | Regex of proxy addresses allowed to set `X-Forwarded-For` / `-Proto`; behind an ingress, the ingress controller's addresses |
| `CORS_ALLOWED_ORIGINS` | empty | Comma-separated origins of other frontends allowed to call the API (no wildcard, no credentials) |
| `MAX_REQUEST_BODY`, `MAX_ADMIN_REQUEST_BODY` | `1MB`, `8MB` | Largest request body; the admin limit applies under `/api/admin` (transcripts, imports) |
| **Telemetry** | | |
| `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT`, `TRACING_SAMPLE_PROBABILITY` | unset, `0.1` | Trace export over OTLP/HTTP |

## API overview

Clients may send `API-Version: 1` (Spring Framework 7 API versioning); without the header a request gets version 1, and a version the server does not support is answered 400.

| Method and path | Who | Purpose |
|---|---|---|
| `POST /api/auth/register`, `/login`, `/refresh`, `/logout` | anyone | Tokens (register takes an optional email). With `X-Token-Transport: cookie` the refresh token travels in an httpOnly cookie instead of the JSON |
| `POST /api/auth/password-reset`, `/password-reset/confirm` | anyone | Forgotten password: mail a reset link (always 202), then set the new password with its token |
| `POST /api/auth/email/verify` | anyone with the link | Confirm an email address |
| `GET /.well-known/jwks.json` | anyone | Public keys for verifying access tokens |
| `GET /api/problems`, `/api/problems/{slug}`, `/api/topics` | anyone (solved flags with a token) | Catalog |
| `GET /api/leaderboard`, `/api/leaderboard/me` | anyone / user | Global ranking, my rank |
| `GET /api/me`, `/api/me/solved`, `/api/me/insights` | user | Profile, solves, report (`?narrative=true` with an LLM) |
| `POST/DELETE /api/me/solved/{slug}` | user | Mark or unmark |
| `PUT /api/me/leetcode`, `POST /api/me/sync` | user | Link LeetCode, queue a sync (202) |
| `POST /api/me/password` | user | Change password (needs the current one); ends every session and returns a new one |
| `PUT /api/me/email` | user | Set a new email (needs the current password); a confirmation link is mailed to it |
| `GET /api/me/sessions`, `DELETE /api/me/sessions/{id}`, `DELETE /api/me/sessions[?all=true]` | user | List sessions; end one; end all others, or all including this one |
| `GET /api/me/security-events` | user | My account activity (logins, password and session changes) |
| `GET/PUT /api/me/notification-settings`, `GET /api/me/notifications?before=` | user | Which emails I get and my time zone; what was sent to me and why anything was skipped |
| `GET /api/me/inbox?before=&unread=`, `GET /api/me/inbox/unread-count`, `POST /api/me/inbox/{id}/read`, `POST /api/me/inbox/read-all` | user | In-app inbox |
| `POST /api/me/attempts`, `GET /api/me/attempts?slug=&before=` | user | Record an attempt (`slug`, `outcome`, `minutes`, `rating` 1-4); a review reschedules its card |
| `GET /api/me/reviews`, `GET /api/me/reviews/summary` | user | Problems due for review; due counts and retention per topic |
| `GET/PUT/DELETE /api/me/notes/{slug}` | user | Private notes on a problem |
| `GET /api/me/llm-usage` | user | My model use by day and today's budget |
| `POST /api/me/leetcode/verify` | user | Prove the linked LeetCode account is mine (the code from my profile in its "About me") before syncs run |
| `POST /api/auth/email/revert` | anyone with the link | Undo an email change from the link sent to the old address (7 days); ends every session |
| `POST /api/notifications/unsubscribe?token=` | anyone with the link | Turn off the kind of email the link names (one-click unsubscribe) |
| `GET /api/jobs/{id}` | owner, or staff | Job status and result |
| `POST /api/cohorts`, `POST /api/cohorts/join`, `GET /api/cohorts`, `GET /api/cohorts/{id}/leaderboard`, `DELETE /api/cohorts/{id}/members/me`, `DELETE /api/cohorts/{id}` (owner) | user | Cohorts |
| `POST/GET /api/cohorts/{id}/assignments`, `GET .../assignments/{aid}/progress`, `DELETE .../assignments/{aid}` | owner sets and sees all; members see their own | Assignments with deadlines |
| `GET /api/lectures` | anyone | Lectures with status, embedding model and chunk count |
| `POST /api/lectures/ask` | user | Ask (`question`, optional `lectureId`, `topK`). Returns `answer`, `mode` (agent, generated, extractive, empty), `sources`, `toolCalls`, `cached`, `fallback`, `truncated` |
| `POST /api/admin/problems/import`, `DELETE /api/admin/problems/{slug}` | moderator, admin (`problems:write`) | Catalog admin |
| `POST /api/admin/lectures` (202), `POST /api/admin/lectures/reindex`, `DELETE /api/admin/lectures/{id}` | moderator, admin (`lectures:write`) | Lecture admin |
| `GET /api/admin/jobs?status=DEAD`, `GET /api/admin/jobs/stats`, `POST /api/admin/jobs/{id}/retry` | moderator, admin (`jobs:read`, retry `jobs:manage`) | Job admin |
| `PUT /api/admin/users/{id}/role` | admin (`users:manage`) | Set the role to USER, MODERATOR or ADMIN (takes effect on the next request; the last admin stays) |
| `GET /api/admin/security-events?userId=&type=` | admin (`audit:read`) | Security audit log, including staff actions |
| `GET /api/admin/notifications?userId=&status=` | admin (`audit:read`) | Notification delivery log |
| `GET /api/admin/llm-usage?days=` | admin (`usage:read`) | Model use and cost per user |
| `PUT /api/admin/users/{id}/llm-budget` | admin (`users:manage`) | Set a user's daily token budget (`null` for the role default); audited |

## Tech stack

Java 21 (virtual threads), Spring Boot 4.0 and Spring Framework 7 (Web MVC with API versioning, declarative @HttpExchange clients on RestClient, built-in retries and concurrency limits, Data JPA, JDBC, Security with the OAuth2 resource server, Validation, Actuator, Data Redis), PostgreSQL 16 with pgvector (HNSW) and full-text search, Flyway, Redis 7, ONNX Runtime with all-MiniLM-L6-v2, Resilience4j, ShedLock, JSpecify with NullAway, Micrometer with Prometheus and OpenTelemetry (OTLP), springdoc-openapi, JUnit 5, Testcontainers, k6, Docker Compose, Kubernetes (kustomize) and GitHub Actions.

## Limitations

- **Nothing has been measured under load.** The k6 scripts exist but have not been run, so there are no throughput or latency figures.
- **The Kubernetes manifests have only been rendered** with `kubectl kustomize`, not applied to a cluster. The `preStop` sleep action needs Kubernetes 1.30 or later.
- **The LeetCode client has only been run against canned responses,** not leetcode.com. LeetCode's GraphQL schema is unofficial and can change, its recent list is capped at 20 accepted submissions, and only problems in the catalog are counted.
- **The assistant has only been run against a scripted model** and canned provider replies, not a real LLM, so its answer quality is unmeasured. Retrieval is evaluated on a small corpus (6 lectures, 33 answerable and 16 unanswerable questions). The groundedness check is tested on hand-written answers, not a model's, and cannot catch contradictions. Extractive answers are quoted sentences, not explanations.
- **Data leaves the server when a provider is set.** With `LLM_PROVIDER` set, the question, retrieved passages and (through tools) the asker's progress report go to that provider; with `EMBEDDING_PROVIDER=openai`, questions and transcript chunks do. The defaults keep everything local.
- **Budgets are checked before an answer, not during it.** A user just under the budget can still start an answer that takes up to 5 model calls, so a day's use can end slightly over. Prices are whatever is configured; nothing fetches them from the provider.
- **Lectures added before transcripts were stored** (the first release) cannot be re-indexed with a new model; until uploaded again they are found through full-text search only, since vector search compares only chunks embedded with the current model.
- **Security gaps:**
  - Signing keys sit in an environment variable or file, not in a KMS or HSM, so anyone who can read the pod's secrets can mint tokens. Key rotation is manual (three deploys).
  - There is no multi-factor login. Password reset depends on email, so whoever controls the user's mailbox can reset the password; the user gets a notice and the audit log records it.
  - The breached-password check needs outbound HTTPS to api.pwnedpasswords.com; without it, sign-ups fall back to the local rules and a metric counts the misses.
  - An XSS bug that got past the Content-Security-Policy could still use the in-memory access token while the page is open (at most 15 minutes per token), though not the refresh token.
  - Outside Kubernetes, Prometheus and health share the main port unless `MANAGEMENT_SERVER_PORT` is set (the manifests set 8081). Swagger UI is public, and its policy allows inline styles, which its rendering needs.
- **Supply chain and operations:** the Dockerfile's base images are pinned by tag, not digest (Dependabot proposes updates); the alert rules and NetworkPolicy have been checked by `promtool` and rendering in CI, not run against a cluster; the NetworkPolicy's address ranges are placeholders for your managed services.
- **Rate limits fall back to per-replica memory when Redis is down,** so during an outage the effective limit is the configured limit times the replica count.
- **Insights load the whole catalog per request:** fine for hundreds of problems, not for tens of thousands.
- **Notifications are email only,** plain text, in English. There is no in-app inbox, push or SMS, bounces and complaints are not processed, and delivery is at least once (a crash right after sending can repeat an email). The new-browser alert compares User-Agent strings, so a browser update counts as a new browser.
- **The web page** is a thin client for trying the API. It shows answers, sources and their checks, but not yet the assistant's tool calls or whether an answer came from the cache.
