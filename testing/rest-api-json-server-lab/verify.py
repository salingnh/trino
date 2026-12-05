#!/usr/bin/env python3
"""Verify this deployment through the public HTTP endpoints, using only stdlib."""
import argparse
import hashlib
import json
import time
import urllib.request
from pathlib import Path


def fetch_json(url):
    with urllib.request.urlopen(url, timeout=90) as response:
        return json.load(response)


def query(server, sql, allow_error=False, timeout=180):
    request = urllib.request.Request(
        server + "/v1/statement", data=sql.encode(),
        headers={"X-Trino-User": "rest_api_test"}, method="POST")
    with urllib.request.urlopen(request, timeout=90) as response:
        page = json.load(response)
    rows = []
    deadline = time.monotonic() + timeout
    while True:
        rows.extend(page.get("data", []))
        if "error" in page:
            if allow_error:
                return page["error"]
            raise RuntimeError(json.dumps(page["error"]))
        if "nextUri" not in page:
            if allow_error:
                raise AssertionError("Statement unexpectedly succeeded: " + sql)
            return rows
        if time.monotonic() > deadline:
            with urllib.request.urlopen(urllib.request.Request(page["nextUri"], method="DELETE"), timeout=30):
                pass
            raise TimeoutError(sql)
        page = fetch_json(page["nextUri"])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trino", default="http://172.16.11.138:18096")
    parser.add_argument("--mock", default="http://172.16.11.138:13000")
    parser.add_argument("--output", default="results/verification.json")
    args = parser.parse_args()
    checks = {}

    def expect(name, actual, expected):
        if actual != expected:
            raise AssertionError(f"{name}: {actual!r} != {expected!r}")
        checks[name] = actual
        print("PASS", name, flush=True)

    def snapshot():
        return json.dumps({name: fetch_json(args.mock + "/" + name)
                           for name in ("posts", "comments", "profile")}, sort_keys=True)

    before = snapshot()
    info = fetch_json(args.trino + "/v1/info")
    expect("server_starting", info["starting"], False)
    checks["version"] = info["nodeVersion"]["version"]
    page = fetch_json(args.mock + "/posts?_page=1&_per_page=1")
    expect("mock_pages", page["pages"], 2)
    expect("mock_first_page", [row["id"] for row in page["data"]], ["1"])
    expect("tables", sorted(query(args.trino, "SHOW TABLES FROM rest.default")),
           [["comments"], ["posts"], ["profile"]])
    expect("posts", query(args.trino, "SELECT id, title, views FROM rest.default.posts ORDER BY id"),
           [["1", "a title", 100], ["2", "another title", 200]])
    expect("comments", query(args.trino, "SELECT id, comment_text, post_id FROM rest.default.comments ORDER BY id"),
           [["1", "a comment about post 1", "1"], ["2", "another comment about post 1", "1"]])
    expect("profile", query(args.trino, "SELECT name FROM rest.default.profile"), [["typicode"]])
    expect("filter", query(args.trino, "SELECT id, title FROM rest.default.posts WHERE id = '2'"),
           [["2", "another title"]])
    expect("numeric_pushdown", query(args.trino, "SELECT id, views FROM rest.default.posts WHERE views = 200"),
           [["2", 200]])
    expect("empty_filter", query(args.trino, "SELECT id FROM rest.default.posts WHERE id = 'missing'"), [])
    expect("join", query(args.trino,
           "SELECT p.id, p.title, count(c.id) FROM rest.default.posts p "
           "LEFT JOIN rest.default.comments c ON p.id = c.post_id GROUP BY p.id, p.title ORDER BY p.id"),
           [["1", "a title", 2], ["2", "another title", 0]])

    def requests():
        return sum(row[0] for row in query(args.trino,
                   "SELECT value FROM rest.system.runtime_metrics WHERE metric = 'Requests'"))

    initial_requests = requests()
    for index in range(2):
        expect(f"repeated_scan_{index + 1}", query(args.trino, "SELECT count(*) FROM rest.default.posts"), [[2]])
    expect("uncached_page_requests", requests() - initial_requests, 4)
    error = query(args.trino, "INSERT INTO rest.default.posts (id, title, views) VALUES ('999', 'forbidden', 0)", allow_error=True)
    expect("insert_rejected", error["errorName"], "NOT_SUPPORTED")
    after = snapshot()
    expect("mock_unchanged", hashlib.sha256(after.encode()).hexdigest(), hashlib.sha256(before.encode()).hexdigest())
    checks["runtime_metrics"] = query(args.trino,
        "SELECT node_id, metric, value FROM rest.system.runtime_metrics ORDER BY node_id, metric")
    path = Path(args.output)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"trino": args.trino, "mock": args.mock, "checks": checks}, indent=2) + "\n")
    print("Saved", path, flush=True)


if __name__ == "__main__":
    main()
