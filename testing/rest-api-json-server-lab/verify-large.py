#!/usr/bin/env python3
"""Verify actual full REST scans of both ten-million-row tables through Trino."""
import argparse
import json
import time
from datetime import datetime, timezone
from pathlib import Path

from verify import fetch_json, query


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trino", default="http://172.16.11.138:18096")
    parser.add_argument("--mock", default="http://172.16.11.138:13000")
    parser.add_argument("--output", default="results/verification-large.json")
    args = parser.parse_args()
    checks = {}

    def expect(name, actual, expected):
        if actual != expected:
            raise AssertionError(f"{name}: {actual!r} != {expected!r}")
        checks[name] = actual
        print("PASS", name, flush=True)

    expect("metadata", fetch_json(args.mock + "/metadata"),
           {"backend": "sqlite", "readOnly": True, "rows": {"posts": 10000000, "comments": 10000000}})
    for table in ("posts", "comments"):
        for page_number in (1, 500, 1000):
            page = fetch_json(f"{args.mock}/{table}?_page={page_number}&_per_page=10000")
            expect(f"{table}_page_{page_number}",
                   [page["items"], page["pages"], len(page["data"]), page["data"][0]["id"], page["data"][-1]["id"]],
                   [10000000, 1000, 10000, str((page_number - 1) * 10000 + 1), str(page_number * 10000)])
    expect("last_post", query(args.trino, "SELECT id, title, views FROM rest.default.posts WHERE id = '10000000'"),
           [["10000000", "Post 10000000", 0]])
    expect("last_comment", query(args.trino, "SELECT id, comment_text, post_id FROM rest.default.comments WHERE id = '10000000'"),
           [["10000000", "Comment 10000000", "5000000"]])
    expect("bounded_join", query(args.trino,
           "SELECT p.id, c.id FROM rest.default.posts p LEFT JOIN "
           "(SELECT id, post_id FROM rest.default.comments WHERE post_id = '2') c "
           "ON p.id = c.post_id WHERE p.id = '2' ORDER BY c.id"), [["2", "3"], ["2", "4"]])
    expect("leading_zero_id", query(args.trino, "SELECT id FROM rest.default.posts WHERE id = '02'"), [])

    def requests():
        return sum(row[0] for row in query(args.trino,
            "SELECT value FROM rest.system.runtime_metrics WHERE metric = 'Requests'"))

    before = requests()
    started = time.monotonic()
    print("Scanning all 20,000,000 rows through REST and Trino...", flush=True)
    expect("full_scans", query(args.trino,
           "SELECT 'posts', count(*), min(CAST(id AS bigint)), max(CAST(id AS bigint)), sum(views) FROM rest.default.posts "
           "UNION ALL SELECT 'comments', count(*), min(CAST(id AS bigint)), max(CAST(id AS bigint)), "
           "sum(CAST(post_id AS bigint)) FROM rest.default.comments ORDER BY 1", timeout=1800),
           [["comments", 10000000, 1, 10000000, 25000005000000], ["posts", 10000000, 1, 10000000, 4995000000]])
    checks["full_scan_seconds"] = round(time.monotonic() - started, 2)
    checks["full_scan_api_requests"] = requests() - before
    if checks["full_scan_api_requests"] < 2000:
        raise AssertionError("Full scan did not issue at least 1000 page requests per table")
    checks["runtime_metrics"] = query(args.trino,
        "SELECT node_id, metric, value FROM rest.system.runtime_metrics ORDER BY node_id, metric")
    result = {"verifiedAt": datetime.now(timezone.utc).isoformat(), "trino": args.trino, "mock": args.mock, "checks": checks}
    path = Path(args.output)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(result, indent=2) + "\n")
    print("Saved", path, "in", checks["full_scan_seconds"], "seconds", flush=True)


if __name__ == "__main__":
    main()
