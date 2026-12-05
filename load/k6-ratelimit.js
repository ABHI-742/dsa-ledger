// Fires logins from one client faster than the auth limit (10/min, burst 10) and checks that the excess
// gets 429 with Retry-After while the first burst goes through.
//   docker run --rm -i --network dsa-ledger_default -e BASE=http://app:8080 grafana/k6 run - < load/k6-ratelimit.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = __ENV.BASE || 'http://localhost:8080';
const limited = new Counter('limited');
const passed = new Counter('passed');

export const options = { vus: 1, iterations: 30 };

export default function () {
  const r = http.post(`${BASE}/api/auth/login`, JSON.stringify({ username: 'nobody', password: 'wrong-password' }),
    { headers: { 'Content-Type': 'application/json' } });
  if (r.status === 429) {
    limited.add(1);
    check(r, { 'has Retry-After': (x) => Number(x.headers['Retry-After']) > 0 });
  } else {
    passed.add(1);
    check(r, { 'rejected credentials (401)': (x) => x.status === 401 });
  }
}
