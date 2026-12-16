# Gap analysis and designs (2026-12-16)

Five read-only reviews ran in parallel: security, data and concurrency, operations and CI, API and tests, and product. This file lists what they found that the README's Limitations section does not already say, and how to fix each item. Findings marked **checked** were confirmed against the code at commit `7d84f3e`. The others come from a reviewer's reading and should be confirmed when the fix is made.

Each priority tier is ordered by risk, highest first. Every fix comes with the test that would prove it.

## Status (after the fix-everything pass)

**Done, with tests:** P0 items 1 to 6; P1 items 7, 8, 9, 10 (heartbeat), 11, 12 and 13; P1 item 14 except digest-pinned base images; every P2 item except the lecture list's per-row count; the flakiness fixes (`awaitJob` runs only its job, `SENT` and the clock reset after each test, a pinned clock for the streak and digest tests, schedules off in tests, the catalog test counts what is there); tests for cohort leave and delete, job retry, the legacy `account-email` job, paging, ETags, `Location` replays and firewall errors. Product designs C (inbox), D (LLM budgets), A (spaced repetition) and B (cohort assignments) are built and tested.

**Not done:**
- Base images pinned by digest (needs the registry digests looked up; Dependabot now proposes tag updates).
- `ctx.stillOwned()` checks between embedding batches (item 10's second half; the heartbeat alone keeps the lease).
- `/api/lectures` still runs one chunk-count query per lecture.
- Assigned problems are not yet ranked first in insights suggestions (design B's last line).
- Tests still to write: admin import edge cases, every purge task, `SyncScheduler`/`enqueueAll`, `MailConfig`'s SMTP branch, two admins demoting each other at once.
- The alert rules are checked by `promtool` in CI only; locally that check was not run.

---

## P0: bugs that can lose data, grant access or take a pod down

### 1. Redis entries can grant ADMIN (checked)
**Problem**
- `SessionVersions` caches each user's role in Redis as `dsaledger:user-state:<id> = "version:role"`. `TokenVersionValidator` and the JWT converter both trust that value (`SessionVersions.java:84-125`).
- Redis has no password and no TLS (`application.yml`, `spring.data.redis`: host and port only).

**Impact.** Anything that can reach Redis can run `SET dsaledger:user-state:42 "99:ADMIN"` and get every permission. The same access can also clear login lockouts and rate limits.

**Design**
- Store `version:role:mac`, where `mac` is an HMAC-SHA256 over `userId|version|role` keyed by a new `SESSION_CACHE_KEY` secret. A missing or bad MAC counts as a cache miss and reloads from Postgres.
- Add `REDIS_PASSWORD` / `REDIS_USERNAME` / `REDIS_SSL` (Spring's `spring.data.redis.*`), list them in `secret.example.yaml`, and allow only the app pods to reach Redis (NetworkPolicy, item 14).

**Tests**
- A forged `"99:ADMIN"` entry leaves a USER with 403 on `PUT /api/admin/users/{id}/role`.
- A valid entry still avoids the database lookup.
- The app connects to a Testcontainers Redis started with `--requirepass`.

### 2. Concurrent solves lose points (checked)
**Problem.** `ScoreService.recompute` runs one `INSERT ... SELECT aggregate ... ON CONFLICT DO UPDATE`. Under READ COMMITTED the aggregate reads the snapshot from when the statement started. If a manual mark and a LeetCode sync (or two tabs) commit at the same moment, the second writer waits on the row lock and then writes a total that is missing the first writer's solve. The score stays low until the next solve. `recomputeAll` has the same race for every user.

**Design**
- Before the aggregate, as separate statements, run `SELECT pg_advisory_xact_lock_shared(42, 0)` and then `SELECT pg_advisory_xact_lock(42, :userId)`. The aggregate then starts after any wait.
- `recomputeAll` takes `pg_advisory_xact_lock(42, 0)` exclusively.
- Add `WHERE (score, easy, medium, hard, last_solved_at) IS DISTINCT FROM (EXCLUDED...)` so unchanged rows are not rewritten.

**Test.** 50 rounds of two threads (released by a latch) each marking a different problem for the same user. After each round, `user_score.score` must equal the aggregate over `solved_problem`.

### 3. Pods get less memory headroom than intended (checked)
**Problem.** `Dockerfile:25` passes `-XX:MaxRAMPercentage=75` on the java command line. Command-line flags override `JAVA_TOOL_OPTIONS`, so the Deployment's 60% never applies. That leaves about 384 MiB outside the heap for both ONNX models and their buffers, metaspace and thread stacks, so the pod is OOM-killed under load.

**Design**
- Dockerfile: `ENTRYPOINT ["java","-jar","/app/app.jar"]` and `ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=55 -XX:+ExitOnOutOfMemoryError"`.
- Deployment: `-XX:MaxRAMPercentage=55 -XX:MaxMetaspaceSize=256m -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError`, with the memory request equal to the limit (1536Mi).

**Test.** A CI step runs `docker run --rm -m 1536m -e JAVA_TOOL_OPTIONS=... image java -XX:+PrintFlagsFinal -version | grep MaxRAMPercentage` and asserts 55.

### 4. Session tokens stored in plain text by idempotency (checked)
**Problem.** `IdempotencyFilter` stores the response body of any authenticated POST that carries `Idempotency-Key`, including `POST /api/me/password`, which returns new access and refresh tokens. They then sit in `idempotency_key.body` for 24 hours. Everywhere else, tokens are stored only as SHA-256 hashes. A replay also returns an already-used refresh token, and presenting it again revokes the whole session as token reuse.

A second problem: a request whose replica died leaves a row with `status NULL`, and every retry gets 409 for 24 hours.

**Design**
- `shouldNotFilter` skips `/api/auth/**` and `/api/me/password`. Never store a response that sets a cookie or whose body contains `refreshToken` / `accessToken`; release the key instead.
- A row with `status NULL` that is older than 2 minutes is taken over: `UPDATE ... WHERE status IS NULL AND created_at < now() - interval '2 minutes'`, then the request runs.

**Tests**
- A password change sent with the header leaves no stored body.
- Given a stale NULL row, the retry runs and returns its real status.

### 5. Unsubscribe links can silence security alerts (checked; introduced by the notification work)
**Problem.** The link is `userId.TYPE.secret`. The type is plain text, the secret is per user and never changes, and `NEW_SIGN_IN` is not a required kind. Anyone holding one forwarded digest email can change the type to `NEW_SIGN_IN` and turn the alert off, then sign in with a stolen password without the owner being told. The token also appears in proxy logs, because it travels in the query string.

**Design**
- Make `NEW_SIGN_IN` required.
- Tokens become `v2.userId.TYPE.expiry.HMAC(secret, userId|TYPE|expiry)`, valid for 60 days.
- Rotate `unsubscribe_secret` on password change or reset and on "log out everywhere".
- Accept the token in the POST body.

**Tests**
- Changing TYPE in a token gives 400; an expired token gives 400.
- A token stops working after a password reset.
- No kind in the SECURITY category can be turned off.

### 6. Email change cannot be undone (checked)
**Problem.** With the password, an attacker changes the email, verifies it, then changes the password. The "password changed" email goes to the new (attacker's) address. The old address got only a notice that says "reply to this email", sent from `no-reply@`, and the change ended no sessions.

**Design**
- The `EMAIL_CHANGED` notice carries a single-use `REVERT_EMAIL` token, valid for 7 days. Using it restores the old address, ends every session (token version + 1) and requires a password change, done through a reset to the old address.
- While the revert window is open, password-change notices and reset links go to both addresses: V16 adds `app_user.previous_email` and `previous_email_until`.
- An email change also ends other sessions.

**Test.** The whole attacker sequence ends with the owner back in control and the attacker's sessions gone. The revert link works once only.

---

## P1: reliability and abuse

| # | Finding | Design | Test |
|---|---|---|---|
| 7 | **Transaction inside a transaction exhausts the pool** (reviewer): `SecurityAudit.record` and `SecurityAlerts.safely` open a second connection (`REQUIRES_NEW`) while register, refresh rotation and the admin import already hold one. With 10 such callers at once, all wait for a connection and time out after 5 s. Register also hashes the password inside its transaction. | When a transaction is active, write the audit row and queue the alert in an `afterCompletion` hook (it runs on rollback too, so failed logins are still recorded). Hash the password before opening the transaction. | Pool of 2 and 20 concurrent registrations: all return 201 within 5 s. |
| 8 | **Shutdown overruns the 45 s grace period** (checked): preStop 5 s + web drain 30 s + job worker 20 s. The worker keeps claiming jobs during the drain, so in-flight jobs are SIGKILLed and wait out the 5-minute lease. | Make `JobWorker` a `SmartLifecycle` that stops before the web server, wait 15 s, and add `JobQueue.release(worker)` to return its RUNNING jobs to the queue. Set the grace period to 60 s. | Start a long job, stop the context, and the job is QUEUED again at once. |
| 9 | **The Deployment's `replicas: 2` overrides the HPA** (checked): every `kubectl apply` scales a scaled-out Deployment back to 2. | Remove `replicas` from the Deployment. Change the PDB to `maxUnavailable: 1`. | `kubectl kustomize` output has no `replicas`. |
| 10 | **Job leases are never extended** (reviewer): indexing a large transcript can run past 5 minutes, and a second worker then indexes it at the same time. | Add `JobQueue.extendLease` on a heartbeat every lease/3, and `ctx.stillOwned()` checks between embedding batches. | Lease 2 s and a handler that sleeps 5 s: the job completes once, with `attempts=1`. |
| 11 | **Notifications can be stranded or missed** (reviewer): `Notifications.queue` is not transactional, so an error between the row and its job leaves a PENDING row whose dedupe key blocks that notification forever. A reminder hour missed during a deploy is skipped for the day. | Mark `queue` `@Transactional`. The scheduler uses `hour >= reminderHour`; the daily and weekly dedupe keys still allow only one send. A sweeper marks FAILED any PENDING row older than a day that has no live job. | If the job enqueue throws, no row remains. A run at 21:00 sends a reminder missed at 20:00, once. |
| 12 | **Verification emails can be used to mail-bomb an address** (checked): every `PUT /api/me/email` mails a link, and the only limit is the general 120 writes per minute. | Add a route limit of 3 per hour per user. In `Notifications.queue`, allow at most 3 `VERIFY_EMAIL` per day per address hash; extra ones are recorded as SKIPPED. | The 4th change in an hour gets 429. The 4th mail to an address is SKIPPED. |
| 13 | **Anyone can link someone else's LeetCode account** (checked): linking a top player's handle takes over their solves on the leaderboard. | Ownership check: the user puts a short code we generate into their LeetCode profile "about" text, and linking reads it through the existing GraphQL client. Until then, synced solves don't count on boards. | Linking without the code leaves solves out of the board. With the code they count. |
| 14 | **Operations hardening** (documented gaps, now designed) | Pin base images by digest; add a CI `image` job (Buildx + GHA cache, push to GHCR on main, SBOM, provenance, Trivy failing on CRITICAL/HIGH, SARIF upload) and deploy by digest instead of `:latest`; add Dependabot for Maven, Docker and Actions; add `permissions` and `concurrency` blocks to CI; a `PrometheusRule` with 14 alerts on real metric names (5xx rate, p95, Hikari pending, job backlog and DEAD jobs, notifications failing, LLM breaker open, sync failing, refresh reuse, lockout spikes, ungrounded answers, heap, restarts); a NetworkPolicy; the management port 8081 for probes and metrics; the JWT key mounted as a file; migrations as a pre-deploy Job with an expand/contract rule; JSON logs; a fuller `.dockerignore` and a layered jar. | Each piece is checked in CI: Trivy, `kubectl kustomize`, `promtool check rules`. |

## P2: correctness and API polish

- **Leaving a cohort** (checked) always returns 204. The owner can leave and orphan the cohort, an empty cohort is never deleted, and there is no way to delete one. Fix: 404 for non-members, 409 for an owner leaving while others remain, delete the cohort when the last member leaves, and add `DELETE /api/cohorts/{id}` for the owner.
- **The weekly digest** (checked) counts today's solves, but its dates end yesterday. Fix: bound the count at the start of today.
- **Retrying a job id that does not exist** returns 409 instead of 404.
- **A legacy `account-email` job with a bad kind** is retried 5 times. It should fail permanently on the first attempt.
- **Login does not use the case-insensitive username index**: Spring compares with `upper()`, but the index is on `lower()`. Fix: write the queries with `lower(...)`.
- **Missing index and repeated queries**: `cohort_member(user_id)` has no index, and `GET /api/cohorts` and `/api/lectures` run one count query per row. Fix with V16 (`CREATE INDEX CONCURRENTLY`, `lock_timeout 3s`) and a joined count.
- **Job gauges** run a `count(*)` over the whole job table on every Prometheus scrape. Fix: count only the live statuses and cache the result for 30 s.
- **Empty leaderboard**: if Redis loses its key, the leaderboard is empty for up to 10 minutes. Fix: fall back to Postgres and rebuild.
- **Inconsistent paging**: lists use `page`/`size`, `limit` only, or nothing. Fix: use `limit` plus a `before=<id>` cursor on the log endpoints, and document it.
- **No ETag or `Cache-Control`** on the public catalog, topics, lectures and leaderboard.
- **Missing `Location` headers** on 201 and 202 responses.
- **The OpenAPI spec** has no bearer auth scheme and no error responses.
- **Errors that bypass the app's handler** (requests rejected by Spring's firewall, Tomcat-level 400s) don't use the problem-detail format.
- **Lesson from V15**: adding a column with a volatile default rewrites the whole table. Future migrations on large tables should add the column with no default, backfill it in batches, then add the constraint `NOT VALID` and validate it. Start every migration with `SET lock_timeout`.

## Tests to add

- **Flakiness** (reviewer):
  - `awaitJob` runs every due job in the shared database. It should claim only its own job.
  - `SENT` is never cleared between tests.
  - The streak and digest tests use the real clock and fail near midnight in Kolkata (18:30 UTC). Inject a `Clock` into `NotificationTemplates` and `ProgressReports`.
  - Scheduled purges run inside every cached test context. Turn them off in `IntegrationTestBase`.
  - The catalog test counts problems that other classes leave behind.
- **Untested behaviour**:
  - leaving and deleting cohorts;
  - retrying jobs as admin;
  - edge cases of the admin problem import;
  - every purge task;
  - `SyncScheduler` and `enqueueAll`;
  - the legacy `account-email` forwarding;
  - `MailConfig`'s SMTP branch;
  - the agent's tool error branches and `ToolArgs`;
  - two admins demoting each other at the same time.

---

## Product: what a serious practice tool would add

The reviewer ranked these by value for the effort, and each comes with a concrete design. Suggested order: C, D, A, B. C is small and D and B use it.

### C. In-app inbox (small)
- **Data**: V16 lets `notification.channel` be `EMAIL` or `IN_APP` and adds `read_at`, with partial indexes for the inbox and the unread count.
- **Fan-out**: each `NotificationType` lists its channels. Account emails stay email only; security, activity and assignment notices go to both. An in-app row is written as SENT with a title and needs no job. Dedupe keys get a channel prefix.
- **Endpoints**:
  - `GET /api/me/inbox?before=&limit=&unread=`
  - `GET /api/me/inbox/unread-count`
  - `POST /api/me/inbox/{id}/read` (404 for another user's id)
  - `POST /api/me/inbox/read-all`

### D. LLM cost and per-user budgets (small to medium; closes a README limitation)
- **Data**: an `llm_usage(user_id, day, model, purpose, calls, input, output, cache_read, cost_micros)` table, upserted after every model call. Prices are configured per model, in micro-dollars.
- **Budget**: a daily token budget per role, overridable per user (`app_user.llm_daily_token_budget`).
- **When the budget is spent**: answers fall back to the extractive mode with `notice: daily_ai_budget_reached`, and an in-app notice is sent once a day.
- **Endpoints**:
  - `GET /api/me/llm-usage`
  - `GET /api/admin/llm-usage` (a new `usage:read` permission)
  - `PUT /api/admin/users/{id}/llm-budget` (audited)

### A. Attempts, notes and spaced repetition (medium; the biggest learning gain)
- **Data**: an `attempt` table (outcome, minutes, self-rating 1 to 4, whether it was a review), `problem_note`, and a `review_card` table with an SM-2-style schedule (interval, ease, lapses, due date in the learner's time zone).
- **Cards**: each solve creates a card due the next day. Reviews reschedule it.
- **Insights**: gains "reviews due", average time per difficulty, and retention per topic. Weakest topics are then ranked by coverage × retention.
- **Notifications**: a `REVIEW_DUE` reminder.
- **Assistant**: a `get_my_reviews` tool. Notes are never sent to the model provider.

### B. Cohort assignments with deadlines (medium)
- **Data**: `cohort_assignment` and `cohort_assignment_problem` tables. Completion is computed from solves, so a LeetCode sync completes assignments too.
- **Access**: only the owner can create assignments and see progress; members see their own progress.
- **Notifications**: `ASSIGNMENT_CREATED`, and `ASSIGNMENT_DUE_SOON` from an hourly ShedLock check, 24 hours before the deadline.
- **Insights**: assigned problems come first in suggestions.

### Later, roughly in order
- GDPR data export and account deletion (cohort ownership needs a rule first).
- Study plans such as a curated 75-problem list.
- Pattern and company tags.
- A timed mock-interview mode.
- An admin dashboard API.
- A real-LLM evaluation harness that is optional in CI.
- An NLI model for contradictions in the groundedness check.
- Email bounce and complaint handling.
- TOTP multi-factor login.
