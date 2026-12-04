"""Single-client latency of a few endpoints against a running stack (run scripts/e2e.sh first so there is data).

    python scripts/measure.py [requests_per_endpoint]

Sequential requests over one keep-alive connection, after a warm-up of 50. Prints p50 / p95 / p99 in ms.
This measures one machine with one client; it is not a load test.
"""
import http.client
import json
import random
import socket
import statistics
import sys
import time

HOST, PORT = "localhost", 8080
N = int(sys.argv[1]) if len(sys.argv) > 1 else 500

conn = http.client.HTTPConnection(HOST, PORT, timeout=30)
conn.connect()
# Without this, a POST's headers and body can go out as two packets and sit behind Nagle + delayed ACK,
# which adds ~40 ms on Windows that has nothing to do with the server.
conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)


def call(method, path, token=None, body=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    conn.request(method, path, body=json.dumps(body) if body is not None else None, headers=headers)
    res = conn.getresponse()
    data = res.read()
    if res.status >= 400:
        raise RuntimeError(f"{method} {path} -> {res.status} {data[:200]!r}")
    return json.loads(data) if data else None


user = f"bench{random.randint(0, 10**6)}"
token = call("POST", "/api/auth/register", body={"username": user, "password": "password123"})["token"]
for slug in ("two-sum", "binary-search", "number-of-islands"):
    call("POST", f"/api/me/solved/{slug}", token)

questions = [
    "Why does binary search run in logarithmic time?",
    "How do I avoid overflow when computing mid?",
    "How does BFS find shortest paths?",
    "How do I detect a cycle in course prerequisites?",
]
endpoints = {
    "GET /api/problems?topic=array": lambda i: call("GET", "/api/problems?topic=array", token),
    "GET /api/leaderboard (cached)": lambda i: call("GET", "/api/leaderboard"),
    "GET /api/me/insights": lambda i: call("GET", "/api/me/insights", token),
    "POST /api/lectures/ask (no LLM)": lambda i: call("POST", "/api/lectures/ask", token,
                                                      {"question": questions[i % len(questions)]}),
}

print(f"{N} sequential requests per endpoint, 50 warm-up\n")
print(f"{'endpoint':34} {'p50':>7} {'p95':>7} {'p99':>7}")
for name, fn in endpoints.items():
    for i in range(50):
        fn(i)
    samples = []
    for i in range(N):
        t = time.perf_counter()
        fn(i)
        samples.append((time.perf_counter() - t) * 1000)
    q = statistics.quantiles(samples, n=100)
    print(f"{name:34} {q[49]:7.2f} {q[94]:7.2f} {q[98]:7.2f}")
