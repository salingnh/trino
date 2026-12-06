#!/usr/bin/env python3
"""Verify the mandatory-input API and SQL template binding on the deployed VM."""
import argparse
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from verify import fetch_json, query

ENDPOINT = "/api/scrap-command/v1/Scrap/ExtractSource"
FIRST = "https://facebook.com/user0000001"
LAST = "https://facebook.com/user1000000"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trino", default="http://127.0.0.1:18096")
    parser.add_argument("--mock", default="http://127.0.0.1:13000")
    parser.add_argument("--output", default="results/verification-enrich.json")
    args = parser.parse_args()
    checks = {}

    def expect(name, actual, expected):
        if actual != expected:
            raise AssertionError(f"{name}: {actual!r} != {expected!r}")
        checks[name] = actual
        print("PASS", name, flush=True)

    def post(body, media="application/json"):
        request = Request(args.mock + ENDPOINT, data=json.dumps(body).encode(), headers={"Content-Type": media, "Accept": "text/plain"})
        with urlopen(request, timeout=30) as response:
            return json.load(response)

    expect("server_ready", fetch_json(args.trino + "/v1/info")["starting"], False)
    expect("one_million_stored_rows", fetch_json(args.mock + "/metadata")["rows"], 1_000_000)
    for media in ("application/json", "application/json-patch+json"):
        response = post({"parse_only": False, "parse_display_name": False, "sources": [FIRST]}, media)
        expect("api_status_" + media, response["statusCode"], 200)
        expect("api_message_" + media, response["message"], "POST Request successful.")
        expect("api_first_" + media, response["result"], [{"source_type": 1, "actor_id": "100000000000001",
            "actor_username": "user0000001", "url": FIRST, "domain": "facebook.com", "is_social": True,
            "type": "user", "platform": "facebook", "platform_alias": "facebook.com"}])
    expect("api_last", post({"sources": [LAST]})["result"][0]["actor_username"], "user1000000")
    urls = [f"https://facebook.com/user{i:07d}" for i in range(999001, 1000001)]
    expect("api_thousand_source_batch", len(post({"sources": urls})["result"]), 1000)
    expect("api_unknown", post({"sources": ["https://facebook.com/not-found"]})["result"], [])
    for body in ({}, {"sources": []}):
        try:
            post(body)
            raise AssertionError("Missing sources was accepted")
        except HTTPError as error:
            expect("missing_input_" + str(body), error.code, 400)
            error.close()
    try:
        fetch_json(args.mock + ENDPOINT)
        raise AssertionError("Enrich API unexpectedly has a GET/list mode")
    except HTTPError as error:
        expect("no_get_list", error.code, 405)
        error.close()

    spec = fetch_json(args.mock + "/openapi.json")
    local_spec = json.loads((Path(__file__).parent / "enrich-mock/openapi.json").read_text())
    digest = lambda data: hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()
    expect("openapi_sha256", digest(spec), digest(local_spec))
    expect("catalogs", sorted(query(args.trino, "SHOW CATALOGS")), [["rest"], ["system"]])
    expect("tables", query(args.trino, "SHOW TABLES FROM rest.default"), [["extract_source"]])
    description = query(args.trino, "DESCRIBE rest.default.extract_source")
    expect("inferred_schema", {row[0]: row[1] for row in description}, {
        "source_type": "bigint", "actor_id": "varchar", "actor_username": "varchar", "url": "varchar",
        "domain": "varchar", "is_social": "boolean", "type": "varchar", "platform": "varchar", "platform_alias": "varchar"})
    expect("sql_first", query(args.trino, f"SELECT actor_id, actor_username, is_social, source_type FROM rest.default.extract_source WHERE url = '{FIRST}'"),
           [["100000000000001", "user0000001", True, 1]])
    expect("sql_last", query(args.trino, f"SELECT actor_username FROM rest.default.extract_source WHERE url = '{LAST}'"), [["user1000000"]])
    before = fetch_json(args.mock + "/stats")["postRequests"]
    expect("sql_array", query(args.trino, f"SELECT url FROM rest.default.extract_source WHERE url IN ('{FIRST}', '{LAST}') ORDER BY url"), [[FIRST], [LAST]])
    expect("sql_array_one_request", fetch_json(args.mock + "/stats")["postRequests"] - before, 1)
    expect("sql_unknown", query(args.trino, "SELECT actor_id FROM rest.default.extract_source WHERE url = 'https://facebook.com/not-found'"), [])
    expect("sql_join", query(args.trino, f"SELECT e.actor_username, v.label FROM rest.default.extract_source e JOIN (VALUES ('{FIRST}', 'first'), ('{LAST}', 'last')) v(url,label) ON e.url=v.url WHERE e.url IN ('{FIRST}', '{LAST}') ORDER BY v.label"),
           [["user0000001", "first"], ["user1000000", "last"]])
    before = fetch_json(args.mock + "/stats")["postRequests"]
    error = query(args.trino, "SELECT * FROM rest.default.extract_source", allow_error=True)
    expect("sql_input_required", "Missing required REST body parameter: sources" in error["message"], True)
    expect("sql_missing_input_no_http", fetch_json(args.mock + "/stats")["postRequests"], before)
    for _ in range(2):
        expect("sql_repeated_read", query(args.trino, f"SELECT actor_username FROM rest.default.extract_source WHERE url = '{FIRST}'"), [["user0000001"]])
    expect("no_response_cache", fetch_json(args.mock + "/stats")["postRequests"] - before, 2)
    before = fetch_json(args.mock + "/stats")["postRequests"]
    error = query(args.trino, f"INSERT INTO rest.default.extract_source (url) VALUES ('{FIRST}')", allow_error=True)
    expect("sql_writes_rejected", error["errorName"], "NOT_SUPPORTED")
    expect("sql_write_no_http", fetch_json(args.mock + "/stats")["postRequests"], before)
    metrics = dict(query(args.trino, "SELECT metric, value FROM rest.system.runtime_metrics"))
    expect("no_active_requests", metrics["ActiveRequests"], 0)
    expect("no_retained_query_memory", metrics["TrackedMemoryBytes"], 0)
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({"verifiedAt": datetime.now(timezone.utc).isoformat(), "checks": checks,
                                  "metrics": metrics, "mockStats": fetch_json(args.mock + "/stats")}, indent=2) + "\n")
    print("Saved", output, flush=True)


if __name__ == "__main__":
    main()
