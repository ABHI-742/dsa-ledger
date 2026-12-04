# dsa-ledger

A practice tracker for data structures and algorithms. It keeps a catalog of problems tagged by difficulty and topic, records what each learner has solved (marked by hand or synced from LeetCode), ranks learners on global and per-cohort leaderboards, works out which topics are weakest and what to practise next, and answers questions about lecture videos from their transcripts, with a timestamped link to the moment that covers the answer.

It is one Spring Boot service on PostgreSQL with pgvector, plus a small static web page. Every AI feature works offline by default. A real LLM or embedding API can be plugged in through configuration, and no code changes.

The idea comes from [Aryan1591/AlgoVerse](https://github.com/Aryan1591/AlgoVerse), a DSA learning platform split across Java, Node and Python services. This is an independent implementation of the same concept, written from scratch, with a different architecture: one service, PostgreSQL instead of MongoDB and Redis, and RAG in Java on pgvector instead of a Python/ChromaDB service.

## Features

- **Problem catalog.** 50 well-known problems are seeded by a Flyway migration. You can filter by difficulty, topic and title search, with pagination. Admins bulk-import more problems as JSON. Imports upsert by slug, so the same file can be re-imported after edits.
- **Progress.** Mark a problem solved or unsolved. Marking is idempotent: 201 the first time, 200 after that.
- **LeetCode sync.** Link a public LeetCode username to pull recent accepted submissions. They are matched to the catalog by slug and recorded once, keeping the earliest acceptance time. A sync can run on demand (`POST /api/me/sync`) or on a schedule (off by default). Each user's sync status and last error are stored on their profile.
- **Leaderboards.** Score = Easy 1, Medium 3, Hard 5 points per solve. Ties share a rank (1, 2, 2, 4). The global board is public. Cohorts (a class, a batch, a group of friends) are joined with an 8-character code, and only members can see a cohort's board.
- **Insights.** Per learner: solved counts by difficulty, coverage for each topic, the three weakest topics, current and longest streaks, recent solves, five suggested next problems from the weak topics (easiest first), and lectures tagged with those topics. If an LLM is configured, `?narrative=true` adds a short coaching paragraph written from the report.
- **Lecture Q&A (RAG).** Admins add a lecture from a WebVTT, SRT or plain-text transcript. It is parsed into timed cues, chunked with overlap, embedded and stored in pgvector. Questions retrieve the nearest chunks. With an LLM, the answer cites sources as `[S1]`. Without one, the closest sentences are quoted verbatim. Every source carries its timestamp and a deep link (`&t=75s` for YouTube).
- **Web page.** A dependency-free HTML/JS page at `/` covers all of the above. OpenAPI docs are at `/swagger-ui.html`.
- **Ops.** JWT auth with roles (USER/ADMIN), liveness and readiness probes, Prometheus metrics (HTTP plus custom `dsaledger_*` timers and counters), request IDs in headers, logs and error bodies, and RFC 9457 problem-detail errors.

## Architecture

```mermaid
flowchart LR
    Browser["Web page / API client"] -->|"JWT bearer"| API

    subgraph App["dsa-ledger (Spring Boot 3.4, Java 21)"]
        API["REST controllers"] --> Catalog["Catalog + progress"]
        API --> Board["Leaderboard<br/>(Caffeine, evicted after commit)"]
        API --> Insights["Insights calculator<br/>(pure function)"]
        API --> RAG["Lecture service<br/>parse → chunk → embed → search"]
        API --> Sync["LeetCode sync"]
        Sched["Scheduler (optional)"] --> Sync
        RAG --> Emb{{"EmbeddingClient<br/>hashing | openai"}}
        RAG --> LLM{{"LlmClient<br/>none | openai | anthropic"}}
        Insights -.->|"narrative=true"| LLM
    end

    Catalog --> PG[("PostgreSQL 16 + pgvector")]
    Board --> PG
    RAG --> PG
    Sync --> PG
    Sync -->|"GraphQL, public data only"| LC["leetcode.com"]
    Emb -.->|"if configured"| EmbAPI["Embedding API"]
    LLM -.->|"if configured"| LLMAPI["LLM API"]
```

1. Clients register or log in and get an HS256 JWT. Its `sub` is the user ID and its `role` claim becomes the Spring authority.
2. Solves are written with `INSERT ... ON CONFLICT DO NOTHING`, so a manual mark, a re-mark and any number of syncs never double count.
3. A write that changes scores evicts the leaderboard cache. Eviction is deferred until the transaction commits (`TransactionAwareCacheManagerProxy`), so a reader in between cannot cache the old board for the full 30 s TTL.
4. A sync makes the LeetCode HTTP call outside any transaction. Only the short write afterwards holds a database connection.
5. Lecture ingest does the same: it embeds first, possibly with a remote call, then writes the lecture and its chunks in one short transaction. Questions are embedded the same way and searched by cosine distance on an HNSW index.

## Design decisions

- **One service instead of three.** The original splits the core API, the LeetCode sync and the AI into Java, Node and Python services that share a database. Here they are packages in one deployable. They share one schema and one transaction manager, and there are no cross-service writes to the same tables. The seams are still there (`LeetCodeClient`, `EmbeddingClient` and `LlmClient` interfaces), so any part could be split out later.
- **PostgreSQL for everything.** Relational data (users, solves, cohorts) and vectors live in one database, using pgvector. That means one backup, one connection pool and real foreign keys. A deleted lecture cascades to its chunks, and a deleted problem cascades to its solves. The leaderboard is a single aggregate query, with an in-process Caffeine cache in front.
- **Offline-first AI.** By default the embedder is a feature-hashing vectoriser: word unigrams and bigrams, light stemming, signed hashing into 384 dimensions, L2-normalised. With no LLM, answers are extractive. The app, its tests and CI therefore cost nothing and need no keys. The trade-off is that hashing matches words, not meaning: "BFS" does not match "breadth-first". Setting `EMBEDDING_PROVIDER=openai` switches to any OpenAI-compatible embeddings endpoint, asked for exactly 384 dimensions so vectors fit the same column. `LLM_PROVIDER=openai|anthropic` turns on generated answers and narratives. A wrong provider setup fails at startup, not on the first request.
- **LeetCode by public username, no cookie.** The original syncs with the user's LeetCode session cookie. This version uses only LeetCode's public "recent accepted submissions" GraphQL query, so it never holds a credential for another site. The cost is that LeetCode caps that list at the last 20 accepted submissions, so the first sync for an established account sees only recent work. Problems can still be marked by hand.
- **Insights as a pure function.** `InsightsCalculator` takes (catalog, solves, today) and returns the report. No I/O, so the ranking and streak rules are unit tested directly. The LLM narrative is written from that report and never replaces it. If the LLM call fails, the deterministic report is still returned.
- **404 for cohorts you are not in.** Non-members get the same answer whether a cohort exists or not, so cohort IDs cannot be probed.

## Tests

`./mvnw verify` runs 49 tests in 10 classes: about 30 s on the machine below, including starting the database container.

- **Unit:** transcript parsing (VTT tags and headers, SRT, CRLF, repeated caption lines, plain text with `[m:ss]` stamps), chunk sizing and overlap, the hashing embedder (unit length, related text scores higher than unrelated, stop-word-only input), insights (scores, coverage, weak-topic rules, suggestion order, streaks across UTC days), the extractive answer and deep links. The LeetCode GraphQL client and the OpenAI-compatible and Anthropic clients run against canned HTTP responses (`MockRestServiceServer`). No real external API is called in tests.
- **Integration (Testcontainers, `pgvector/pgvector:pg16`):** these use the real Flyway migrations and seed. They cover auth (register, duplicate, wrong password, tampered token), catalog filters, idempotent solves and leaderboard eviction, cohorts (join code, member-only board, leaving), admin-only import and upsert, insights, request-ID handling, health, Prometheus and OpenAPI. Sync runs with a mocked `LeetCodeClient`: matching, earliest acceptance kept, a re-sync adds nothing, and a failure is recorded on the profile. RAG ingests the two sample transcripts in `samples/` and checks that the right lecture, excerpt and timestamp link come back. It also checks the lecture filter, the 400 for a question with no searchable words, and lecture suggestions for weak topics.

### End-to-end run

`scripts/e2e.sh` runs against the Compose stack. It registers two users, marks solves, builds a cohort, ingests both sample lectures as admin, asks questions, and reads insights, leaderboards, metrics and the web page. It passed on 2026-12-04 against a fresh volume. One of its questions, "Why does binary search run in logarithmic time?", retrieved the binary search lecture at 0:22, with the passage on halving the search space as the first quoted sentence. The page at `/` was also checked by hand in a browser: sign-up, then a lecture question with timestamped sources.

### Latency

Measured on 2026-12-04 on one Windows 11 laptop (Intel i9-13900H, 32 GB RAM, Docker 27.3.1), against the Compose stack after `scripts/e2e.sh` had loaded data. The client was `scripts/measure.py`, run in a `python:3.12-slim` container on the Compose network. It sent 1,000 sequential requests per endpoint over one keep-alive connection, after 50 warm-up requests. Offline embedder, no LLM.

| Endpoint | p50 (ms) | p95 (ms) | p99 (ms) |
|---|---|---|---|
| `GET /api/problems?topic=array` | 4.34 | 8.93 | 11.04 |
| `GET /api/leaderboard` (cached) | 0.81 | 1.24 | 1.77 |
| `GET /api/me/insights` | 4.10 | 5.61 | 8.57 |
| `POST /api/lectures/ask` (2 lectures, 7 chunks, no LLM) | 1.81 | 3.15 | 4.23 |

These are single-client numbers from one machine with a tiny dataset, not a capacity figure. With a remote LLM, ask latency would be dominated by the model call, which was not measured. Two things came out of measuring:

- Insights was at 8.5 ms p50 until Hibernate batch fetching replaced one topic query per problem; after that it was 4.1 ms.
- Run from Windows against the published port, the Python client showed POST p50 near 57 ms, while the server's own timer for the ask logic averaged 3.6 ms. The difference was in the host-to-container network hop, not the app (curl from the host took 8 to 17 ms), which is why the table above was measured from inside the Docker network.

## Run it

Needs Docker. With Java 21 you can also run it without the app container.

```bash
docker compose up -d --build        # PostgreSQL + pgvector and the app on :8080
bash scripts/e2e.sh                 # optional: load demo data and exercise every feature
```

Open http://localhost:8080 for the web page or http://localhost:8080/swagger-ui.html for the API. Compose creates an admin user from `ADMIN_USERNAME` / `ADMIN_PASSWORD` (local defaults are in `docker-compose.yml`; put real values in a `.env` file). Admins are the only users who can import problems or add lectures.

Without the app container: `docker compose up -d postgres`, then `./mvnw spring-boot:run`.

### Adding a lecture

```bash
curl -X POST localhost:8080/api/admin/lectures -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"title":"Binary search","videoUrl":"https://www.youtube.com/watch?v=...","topics":["binary-search"],
       "transcript":"WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nToday: binary search..."}'
```

Transcripts are supplied by whoever adds the lecture: the app does not download videos or captions.

### Plugging in an LLM or embedding API

All of these are optional environment variables:

| Variable | Values | Effect |
|---|---|---|
| `LLM_PROVIDER` | `none` (default), `openai`, `anthropic` | `openai` means any OpenAI-compatible `/chat/completions` endpoint (OpenAI, Ollama, vLLM, ...) |
| `LLM_BASE_URL`, `LLM_MODEL`, `LLM_API_KEY` | | Base URL defaults to the provider's public API. Model and key are required when a provider is set |
| `EMBEDDING_PROVIDER` | `hashing` (default), `openai` | `openai` means any OpenAI-compatible `/embeddings` endpoint that accepts `dimensions: 384` |
| `EMBEDDING_BASE_URL`, `EMBEDDING_MODEL`, `EMBEDDING_API_KEY` | | Model defaults to `text-embedding-3-small` |
| `LEETCODE_SYNC_ENABLED` | `false` (default), `true` | Syncs every linked user every 6 h |

For example, `LLM_PROVIDER=anthropic LLM_MODEL=claude-haiku-5-5 LLM_API_KEY=... docker compose up -d`. Lectures ingested with one embedding provider must be re-ingested after switching to another, because the vectors are not comparable.

## API overview

| Method and path | Who | Purpose |
|---|---|---|
| `POST /api/auth/register`, `/login` | anyone | Get a JWT |
| `GET /api/problems`, `/api/problems/{slug}`, `/api/topics` | anyone (solved flags with a token) | Catalog |
| `GET /api/leaderboard` | anyone | Global ranking |
| `GET /api/me`, `/api/me/solved`, `/api/me/insights` | user | Profile, solves, report |
| `POST/DELETE /api/me/solved/{slug}` | user | Mark or unmark |
| `PUT /api/me/leetcode`, `POST /api/me/sync` | user | Link and sync LeetCode |
| `POST /api/cohorts`, `POST /api/cohorts/join`, `GET /api/cohorts`, `GET /api/cohorts/{id}/leaderboard`, `DELETE /api/cohorts/{id}/members/me` | user | Cohorts |
| `GET /api/lectures`, `POST /api/lectures/ask` | anyone / user | Lecture list, Q&A |
| `POST /api/admin/problems/import`, `DELETE /api/admin/problems/{slug}` | admin | Catalog admin |
| `POST /api/admin/lectures`, `DELETE /api/admin/lectures/{id}` | admin | Lecture admin |

## Tech stack

Java 21, Spring Boot 3.4 (Web, Data JPA, Security with the OAuth2 resource server for JWT, Validation, Actuator, Cache), PostgreSQL 16 with pgvector (HNSW, cosine), Flyway, Caffeine, Micrometer with Prometheus, springdoc-openapi, JUnit 5, Testcontainers, Docker Compose and GitHub Actions.

## Limitations

- **The LeetCode client has only been run against canned responses** in tests. It was not run against leetcode.com while building this. LeetCode's GraphQL schema is unofficial and can change, and its recent list is capped at 20 accepted submissions. Only problems in the catalog are counted.
- **The offline embedder is lexical.** It finds passages that share words with the question, not ones that mean the same thing, and extractive answers are quoted sentences, not explanations. The remote LLM and embedding clients are covered only by request/response tests against canned replies, not by calls to a real API.
- **Scale:** insights load the whole catalog per request (fine for hundreds of problems, not for tens of thousands). The leaderboard is aggregated on demand behind a 30 s per-instance cache. With several app instances, each has its own cache and its own scheduler, so a scheduled sync would run once per instance; a lock such as ShedLock would be needed.
- **Auth is minimal:** no refresh tokens, no token revocation, no password reset, no rate limiting on login. Prometheus and health endpoints are unauthenticated, so they belong behind a private network.
- **Streaks use UTC days,** not the learner's time zone.
- **The web page** is a thin client for trying the API, not a polished product UI. The JWT is kept in `localStorage`.
- Latency figures are from one laptop and one sequential client with a tiny dataset (see above). No load test has been run.
