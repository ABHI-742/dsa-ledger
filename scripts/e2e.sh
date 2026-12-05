#!/usr/bin/env bash
# End-to-end smoke run against a running stack (docker compose up -d --build).
# Needs curl and python3. ADMIN_PASSWORD must match the stack's (.env). If the admin still has to change the
# bootstrap password, this script changes it to ADMIN_NEW_PASSWORD (default: ADMIN_PASSWORD + "-rotated") and
# uses that from then on, so the script can be re-run against the same stack.
set -euo pipefail

BASE=${BASE:-http://localhost:8080}
ADMIN_USERNAME=${ADMIN_USERNAME:-admin}
ADMIN_PASSWORD=${ADMIN_PASSWORD:?set ADMIN_PASSWORD to the admin password of the stack}
ADMIN_NEW_PASSWORD=${ADMIN_NEW_PASSWORD:-$ADMIN_PASSWORD-rotated}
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
U1=$(req POST /api/auth/register "" "{\"username\":\"maya$SUFFIX\",\"password\":\"quiet-river-stone-42\"}" | json 'd["token"]')
U2=$(req POST /api/auth/register "" "{\"username\":\"liam$SUFFIX\",\"password\":\"quiet-river-stone-42\"}" | json 'd["token"]')
admin_login() { req POST /api/auth/login "" "{\"username\":\"$ADMIN_USERNAME\",\"password\":\"$1\"}"; }
LOGIN=$(admin_login "$ADMIN_PASSWORD")
if ! echo "$LOGIN" | json '"token" in d' | grep -q True; then LOGIN=$(admin_login "$ADMIN_NEW_PASSWORD"); fi
if echo "$LOGIN" | json 'd.get("passwordChangeRequired")' | grep -q True; then
  echo "admin must change the bootstrap password: changing it to ADMIN_NEW_PASSWORD"
  LOGIN=$(req POST /api/me/password "$(echo "$LOGIN" | json 'd["token"]')" "{\"currentPassword\":\"$ADMIN_PASSWORD\",\"newPassword\":\"$ADMIN_NEW_PASSWORD\"}")
fi
ADMIN=$(echo "$LOGIN" | json 'd["token"]')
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
R1=$(req POST /api/auth/login "" "{\"username\":\"maya$SUFFIX\",\"password\":\"quiet-river-stone-42\"}" | json 'd["refreshToken"]')
R2=$(req POST /api/auth/refresh "" "{\"refreshToken\":\"$R1\"}" | json 'd["refreshToken"]')
echo "first refresh rotated the token: $([ -n "$R2" ] && [ "$R2" != "$R1" ] && echo yes || echo NO)"
curl -sS -o /dev/null -w "replay of the used token -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" \
  -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$R1\"}"
curl -sS -o /dev/null -w "the newer token after the replay (family revoked) -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" \
  -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$R2\"}"

step "Browser session: refresh token in an httpOnly cookie"
JAR=$(mktemp)
curl -sS -c "$JAR" -o /dev/null -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' -H 'X-Token-Transport: cookie' \
  -d "{\"username\":\"maya$SUFFIX\",\"password\":\"quiet-river-stone-42\"}"
echo "cookie set: $(grep -c dsaledger_refresh "$JAR") (httpOnly: $(grep -c '^#HttpOnly_' "$JAR"))"
curl -sS -b "$JAR" -c "$JAR" -o /dev/null -w "refresh with the cookie -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" -H 'X-Token-Transport: cookie'
curl -sS -b "$JAR" -o /dev/null -w "same cookie without the header (cross-site form) -> %{http_code}\n" -X POST "$BASE/api/auth/refresh"
curl -sS -b "$JAR" -o /dev/null -w "same cookie from another origin -> %{http_code}\n" -X POST "$BASE/api/auth/refresh" \
  -H 'X-Token-Transport: cookie' -H 'Origin: https://evil.example'
curl -sS -b "$JAR" -c "$JAR" -o /dev/null -w "logout with the cookie -> %{http_code}\n" -X POST "$BASE/api/auth/logout" -H 'X-Token-Transport: cookie'
rm -f "$JAR"

step "Idempotency-Key"
KEY="e2e-$SUFFIX"
for i in 1 2; do
  curl -sS -i -X POST "$BASE/api/cohorts" -H "Authorization: Bearer $U2" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $KEY" -d '{"name":"Weekend batch"}' \
    | "$PY" -c "import json,sys; h,b=sys.stdin.read().replace(chr(13),'').split(chr(10)*2,1); print(h.splitlines()[0], '| replayed:', 'idempotent-replayed: true' in h.lower(), '| cohort id', json.loads(b)['id'])"
done

step "Sessions and security events (maya)"
req GET /api/me/sessions "$U1" | json '"%d active session(s)" % len(d)'
req GET "/api/me/security-events?limit=5" "$U1" | json '[e["type"] for e in d]'

step "Password reset request (same answer for any address)"
req POST /api/auth/password-reset "" '{"email":"nobody@example.test"}' | json 'd["message"]'

step "Job queue stats (admin)"
req GET /api/admin/jobs/stats "$ADMIN"; echo

step "Errors carry the request id"
curl -sS -H 'X-Request-Id: e2e-check-1' "$BASE/api/problems/no-such-problem"; echo

step "Metrics"
curl -sS "$BASE/actuator/prometheus" | grep -E '^dsaledger_(rag_ask_seconds_count|rag_chunks_ingested_total|jobs\{|jobs_run_seconds_count|ratelimit_decisions_total)' || true

step "Frontend"
curl -sS -o /dev/null -w "GET / -> %{http_code}\n" "$BASE/"
echo; echo "E2E OK"
