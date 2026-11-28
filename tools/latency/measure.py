#!/usr/bin/env python3
"""Measure how long a write takes to become searchable on each node.

Each sample writes one document through the first node and then searches for
it on one node until a search returns it. The time from the write request to
the search that returns the document is the visibility latency. A search with
the freshness token of the write is one request that the node holds until it
has the change. A search without a token is sent again every 50 ms.

    ./measure.py http://localhost:8181 http://localhost:8182
    ./measure.py --samples 50 --cases reader-token http://localhost:8181 http://localhost:8182

The first URL is the node that receives the writes, the second URL is the node
that does not write the index. Use `run.sh` to start both nodes over a fresh
object storage.

The script uses only the standard library, so it needs no virtual environment.
"""

import argparse
import json
import random
import statistics
import sys
import time
import urllib.error
import urllib.request

CASES = {
    "writer-token": ("writer", True),
    "reader-token": ("reader", True),
    "writer-poll": ("writer", False),
    "reader-poll": ("reader", False),
}

POLL_INTERVAL = 0.05

# A sample that is not visible after this time is recorded as a timeout.
SAMPLE_TIMEOUT = 60.0


def request(method, url, body=None, key=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if key:
        req.add_header("Authorization", "Bearer " + key)

    try:
        with urllib.request.urlopen(req, timeout=SAMPLE_TIMEOUT) as response:
            payload = response.read()
            return response.status, json.loads(payload) if payload else None, response.headers
    except urllib.error.HTTPError as e:
        payload = e.read()
        try:
            parsed = json.loads(payload) if payload else None
        except ValueError:
            parsed = payload.decode(errors="replace")
        return e.code, parsed, e.headers


def define(node, index, key):
    status, body, _ = request(
        "PUT",
        f"{node}/v1alpha1/admin/indexes/{index}",
        {
            "fields": {
                "id": {"type": "string", "role": "id"},
                "marker": {"type": "string", "filter": {}},
            }
        },
        key,
    )
    if status >= 300:
        sys.exit(f"Could not define the index: {status} {body}")


def write(node, index, marker, key):
    status, body, _ = request(
        "POST",
        f"{node}/v1alpha1/indexes/{index}/documents",
        {"documents": [{"id": marker, "marker": marker}]},
        key,
    )
    if status >= 300:
        raise RuntimeError(f"Write failed: {status} {body}")
    return body["freshness"]


def search(node, index, marker, token, key):
    body = {
        "limit": 1,
        "filters": [{"field": "marker", "match": {"value": marker}}],
    }
    if token:
        body["freshness"] = {"atLeast": token}

    status, response, _ = request(
        "POST", f"{node}/v1alpha1/indexes/{index}/search", body, key
    )
    if status == 503:
        return False
    if status >= 300:
        raise RuntimeError(f"Search failed: {status} {response}")
    return len(response.get("hits", [])) > 0


def sample(nodes, index, case, key):
    target, with_token = CASES[case]
    node = nodes[target]
    marker = f"{case}-{time.time_ns()}-{random.randrange(1 << 30)}"

    started = time.monotonic()
    token = write(nodes["writer"], index, marker, key)

    while True:
        found = search(node, index, marker, token if with_token else None, key)
        if found:
            return time.monotonic() - started

        if time.monotonic() - started > SAMPLE_TIMEOUT:
            return None

        if not with_token:
            time.sleep(POLL_INTERVAL)


def percentile(values, fraction):
    ordered = sorted(values)
    position = min(len(ordered) - 1, max(0, round(fraction * (len(ordered) - 1))))
    return ordered[position]


def report(case, latencies, timeouts):
    if not latencies:
        print(f"{case:<14} no sample became visible ({timeouts} timeouts)")
        return

    def ms(value):
        return f"{value * 1000:7.0f}"

    print(
        f"{case:<14} n={len(latencies):<4}"
        f" p50={ms(statistics.median(latencies))}"
        f" p90={ms(percentile(latencies, 0.90))}"
        f" p99={ms(percentile(latencies, 0.99))}"
        f" max={ms(max(latencies))} ms"
        f" timeouts={timeouts}"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("writer", help="URL of the node that receives the writes")
    parser.add_argument("reader", help="URL of the node that does not write the index")
    parser.add_argument("--index", default=f"latency{int(time.time())}")
    parser.add_argument("--samples", type=int, default=20)
    parser.add_argument(
        "--cases",
        default=",".join(CASES),
        help="Comma-separated cases to run: " + ", ".join(CASES),
    )
    parser.add_argument(
        "--gap",
        type=float,
        default=1.0,
        help="Longest random pause between samples, in seconds, so that the"
        " samples do not line up with the commit timer",
    )
    parser.add_argument("--key", default=None, help="API key, if the nodes check keys")
    parser.add_argument("--json", action="store_true", help="Print the raw samples as JSON")
    args = parser.parse_args()

    nodes = {"writer": args.writer.rstrip("/"), "reader": args.reader.rstrip("/")}
    cases = [case.strip() for case in args.cases.split(",") if case.strip()]
    for case in cases:
        if case not in CASES:
            sys.exit(f"Unknown case {case}")

    define(nodes["writer"], args.index, args.key)

    # The first write claims and opens the index; it is not a sample
    token = write(nodes["writer"], args.index, "warmup", args.key)
    search(nodes["reader"], args.index, "warmup", token, args.key)

    results = {}
    for case in cases:
        latencies = []
        timeouts = 0
        for _ in range(args.samples):
            time.sleep(random.uniform(0, args.gap))
            latency = sample(nodes, args.index, case, args.key)
            if latency is None:
                timeouts += 1
            else:
                latencies.append(latency)

        results[case] = latencies
        report(case, latencies, timeouts)

    if args.json:
        print(json.dumps(results))


if __name__ == "__main__":
    main()
