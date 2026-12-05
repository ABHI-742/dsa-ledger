// Mixed read/write load against a running dsa-ledger. Run it next to the app (same Docker network) so the
// numbers measure the service rather than Docker Desktop's port forwarding:
//   docker run --rm -i --network dsa-ledger_default -e BASE=http://app:8080 grafana/k6 run - < load/k6-mixed.js
// The rate limiter is meant to stop exactly this kind of single-IP traffic, so start the app with
// RATE_LIMIT_ENABLED=false for a throughput run (load/k6-ratelimit.js checks the limiter itself).
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE || 'http://localhost:8080';
const USERS = Number(__ENV.USERS || 50);
const SLUGS = ['two-sum', 'valid-parentheses', 'binary-search', 'climbing-stairs', 'merge-intervals',
  'number-of-islands', 'coin-change', 'longest-substring-without-repeating-characters', 'house-robber', '3sum'];
const QUESTIONS = ['Why does binary search run in logarithmic time?', 'how do I detect a cycle in a graph',
  'what is memoization', 'when should I use a heap', 'two pointers on a sorted array'];
const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const options = {
  scenarios: {
    mixed: { executor: 'constant-vus', vus: Number(__ENV.VUS || 50), duration: __ENV.DURATION || '60s' },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{kind:read}': ['p(95)<100'],
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const run = Date.now().toString(36);
  const tokens = [];
  for (let i = 0; i < USERS; i++) {
    const r = http.post(`${BASE}/api/auth/register`,
      JSON.stringify({ username: `k6-${run}-${i}`, password: 'load-test-password' }), { headers: JSON_HEADERS });
    check(r, { registered: (x) => x.status === 201 });
    tokens.push(r.json('token'));
  }
  return { tokens };
}

function pick(a) { return a[Math.floor(Math.random() * a.length)]; }

export default function (data) {
  const token = data.tokens[(__VU - 1) % data.tokens.length];
  const auth = { headers: { ...JSON_HEADERS, Authorization: `Bearer ${token}` } };
  const roll = Math.random();
  let r;
  if (roll < 0.30) {
    r = http.get(`${BASE}/api/problems?page=${Math.floor(Math.random() * 3)}&size=20`, { tags: { kind: 'read', name: 'problems' } });
  } else if (roll < 0.55) {
    r = http.get(`${BASE}/api/leaderboard?limit=20`, { tags: { kind: 'read', name: 'leaderboard' } });
  } else if (roll < 0.70) {
    r = http.get(`${BASE}/api/leaderboard/me`, { ...auth, tags: { kind: 'read', name: 'my-rank' } });
  } else if (roll < 0.80) {
    r = http.get(`${BASE}/api/me/insights`, { ...auth, tags: { kind: 'read', name: 'insights' } });
  } else if (roll < 0.95) {
    // Toggle a solve: each write recomputes the user's score in the same transaction and updates Redis after commit.
    const slug = pick(SLUGS);
    r = Math.random() < 0.7
      ? http.post(`${BASE}/api/me/solved/${slug}`, null, { ...auth, tags: { kind: 'write', name: 'solve' } })
      : http.del(`${BASE}/api/me/solved/${slug}`, null, { ...auth, tags: { kind: 'write', name: 'unsolve' } });
  } else {
    r = http.post(`${BASE}/api/lectures/ask`, JSON.stringify({ question: pick(QUESTIONS) }),
      { ...auth, tags: { kind: 'ask', name: 'ask' } });
  }
  check(r, { 'status 2xx': (x) => x.status >= 200 && x.status < 300 });
}
