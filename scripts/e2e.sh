#!/usr/bin/env bash
# End-to-end smoke run against a running stack (docker compose up -d --build).
# Needs curl and python3. Uses the Compose default admin unless ADMIN_USERNAME / ADMIN_PASSWORD are set.
set -euo pipefail

BASE=${BASE:-http://localhost:8080}
ADMIN_USERNAME=${ADMIN_USERNAME:-admin}
ADMIN_PASSWORD=${ADMIN_PASSWORD:-change-me-admin}
HERE=$(cd "$(dirname "$0")/.." && pwd)
PY=$(command -v python3 || command -v python)

json() { "$PY" -c "import json,sys; d=json.load(sys.stdin); print($1)"; }
req() { # method path [token] [body]
  local args=(-sS -X "$1" "$BASE$2" -H 'Content-Type: application/json')
  [ -n "${3:-}" ] && args+=(-H "Authorization: Bearer $3")
  [ -n "${4:-}" ] && args+=(--data-binary "$4")
  curl "${args[@]}"
}
step() { printf '\n== %s\n' "$*"; }

step "Waiting for readiness"
for _ in $(seq 1 60); do
  curl -fs "$BASE/actuator/health/readiness" >/dev/null && break
  sleep 2
done
curl -fsS "$BASE/actuator/health/readiness"; echo

step "Register two users, log in the admin"
SUFFIX=$RANDOM
U1=$(req POST /api/auth/register "" "{\"username\":\"maya$SUFFIX\",\"password\":\"password123\"}" | json 'd["token"]')
U2=$(req POST /api/auth/register "" "{\"username\":\"liam$SUFFIX\",\"password\":\"password123\"}" | json 'd["token"]')
ADMIN=$(req POST /api/auth/login "" "{\"username\":\"$ADMIN_USERNAME\",\"password\":\"$ADMIN_PASSWORD\"}" | json 'd["token"]')
echo "users maya$SUFFIX and liam$SUFFIX registered; admin token ${#ADMIN} chars"

step "Catalog"
req GET "/api/problems?topic=binary-search&size=3" | json '"total=%d first=%s" % (d["total"], [p["slug"] for p in d["items"]])'

step "Mark solves"
for s in binary-search first-bad-version search-in-rotated-sorted-array median-of-two-sorted-arrays; do
  curl -sS -o /dev/null -w "maya $s -> %{http_code}\n" -X POST "$BASE/api/me/solved/$s" -H "Authorization: Bearer $U1"
done
curl -sS -o /dev/null -w "maya binary-search again -> %{http_code}\n" -X POST "$BASE/api/me/solved/binary-search" -H "Authorization: Bearer $U1"
for s in two-sum valid-parentheses; do
  curl -sS -o /dev/null -w "liam $s -> %{http_code}\n" -X POST "$BASE/api/me/solved/$s" -H "Authorization: Bearer $U2"
done

step "Cohort"
CODE=$(req POST /api/cohorts "$U1" '{"name":"Evening batch"}' | json 'd["joinCode"]')
CID=$(req POST /api/cohorts/join "$U2" "{\"code\":\"$CODE\"}" | json 'd["id"]')
req GET "/api/cohorts/$CID/leaderboard" "$U2" | json '[(e["rank"], e["username"], e["score"]) for e in d]'

step "Ingest the sample lectures (admin)"
mk_body() { "$PY" - "$1" "$2" "$3" "$4" <<'PYEOF'
import json, sys
title, url, topics, path = sys.argv[1:5]
print(json.dumps({"title": title, "videoUrl": url or None, "topics": topics.split(","),
                  "transcript": open(path, encoding="utf-8").read()}))
PYEOF
}
wait_job() { # polls a background job until it is DONE or DEAD, then prints it
  for _ in $(seq 1 120); do
    J=$(req GET "/api/jobs/$1" "$ADMIN")
    case "$(echo "$J" | json 'd["status"]')" in DONE|DEAD) echo "$J" | json '"job %s %s after %s attempt(s): %s" % (d["id"], d["status"], d["attempts"], d["result"] or d["lastError"])'; return;; esac
    sleep 0.5
  done
  echo "job $1 did not finish"; exit 1
}
J1=$(req POST /api/admin/lectures "$ADMIN" "$(mk_body 'Binary search in depth' 'https://www.youtube.com/watch?v=example' binary-search "$HERE/samples/binary-search.vtt")" | json 'd["jobId"]')
J2=$(req POST /api/admin/lectures "$ADMIN" "$(mk_body 'Graph traversal' '' graph,bfs,dfs "$HERE/samples/graph-traversal.srt")" | json 'd["jobId"]')
wait_job "$J1"; wait_job "$J2"

step "Ask"
req POST /api/lectures/ask "$U1" '{"question":"Why does binary search run in logarithmic time?"}' \
  | json '"mode=%s provider=%s\nanswer=%s\ntop=%s @ %s (%s)" % (d["mode"], d["provider"], d["answer"], d["sources"][0]["title"], d["sources"][0]["timestamp"], d["sources"][0]["link"])'
req POST /api/lectures/ask "$U1" '{"question":"how does kahn topological sort detect a cycle"}' \
  | json '"top=%s @ %s score=%s" % (d["sources"][0]["title"], d["sources"][0]["timestamp"], d["sources"][0]["score"])'

step "Insights for maya"
req GET /api/me/insights "$U1" | json '"solved=%d score=%d streak=%d weakest=%s next=%s lectures=%s" % (d["report"]["solved"], d["report"]["score"], d["report"]["streaks"]["current"], d["report"]["weakestTopics"], [p["slug"] for p in d["report"]["nextProblems"]], [l["title"] for l in d["lectures"]])'

step "Global leaderboard (top 3)"
req GET "/api/leaderboard?limit=3" | json '(d["source"], [(e["rank"], e["username"], e["score"]) for e in d["entries"]])'

step "My rank (Redis sorted set)"
req GET /api/leaderboard/me "$U1" | json '"source=%s rank=%s score=%s" % (d["source"], d["rank"], d["score"])'

step "Refresh token rotation and reuse detection"
R1=$(req POST /api/auth/login "" "{\"username\":\"maya$SUFFIX\",\"password\":\"password123\"}" | json 'd["refreshToken"]')
R2=$(req POST /api/auth/refresh "" "{\"refreshToken\":\"$R1\"}" | json 'd["refreshToken"]')
echo "first refresh rotated the token: $([ -n "$R2" ] && [ "$R2" != "$R1" ] && echo yes || echo NO)"
curl -sS -o /dev/null -w "replay of the used token -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" \
  -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$R1\"}"
curl -sS -o /dev/null -w "the newer token after the replay (family revoked) -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" \
  -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$R2\"}"

step "Idempotency-Key"
KEY="e2e-$SUFFIX"
for i in 1 2; do
  curl -sS -i -X POST "$BASE/api/cohorts" -H "Authorization: Bearer $U2" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $KEY" -d '{"name":"Weekend batch"}' \
    | "$PY" -c "import json,sys; h,b=sys.stdin.read().replace(chr(13),'').split(chr(10)*2,1); print(h.splitlines()[0], '| replayed:', 'idempotent-replayed: true' in h.lower(), '| cohort id', json.loads(b)['id'])"
done

step "Job queue stats (admin)"
req GET /api/admin/jobs/stats "$ADMIN"; echo

step "Errors carry the request id"
curl -sS -H 'X-Request-Id: e2e-check-1' "$BASE/api/problems/no-such-problem"; echo

step "Metrics"
curl -sS "$BASE/actuator/prometheus" | grep -E '^dsaledger_(rag_ask_seconds_count|rag_chunks_ingested_total|jobs\{|jobs_run_seconds_count|ratelimit_decisions_total)' || true

step "Frontend"
curl -sS -o /dev/null -w "GET / -> %{http_code}\n" "$BASE/"
echo; echo "E2E OK"
