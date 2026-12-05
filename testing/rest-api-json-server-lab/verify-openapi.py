import argparse
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path
from urllib.request import urlopen
from urllib.error import HTTPError

from verify import fetch_json, query


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trino", default="http://172.16.11.138:18096")
    parser.add_argument("--mock", default="http://172.16.11.138:13001")
    parser.add_argument("--output", default="results/verification-openapi.json")
    args = parser.parse_args()
    checks = {}

    def expect(name, actual, expected):
        if actual != expected:
            raise AssertionError(f"{name}: {actual!r} != {expected!r}")
        checks[name] = actual
        print("PASS", name, flush=True)

    with urlopen(args.mock + "/openapi.json", timeout=30) as response:
        remote_spec = response.read()
    local_spec = Path(__file__).parent / "openapi-mock/openapi.json"
    expect("spec_sha256", hashlib.sha256(remote_spec).hexdigest(), hashlib.sha256(local_spec.read_bytes()).hexdigest())
    expect("tables", sorted(query(args.trino, "SHOW TABLES FROM openapi.default")),
           [["customers"], ["customers_template"], ["orders"], ["service_info"]])
    schemas = {
        "customers": {"id": "bigint", "name": "varchar", "active": "boolean", "birth_date": "date",
                      "address": 'row("city" varchar, "country" varchar)', "tags": "array(varchar)"},
        "orders": {"id": "bigint", "customer_id": "bigint", "total": "double", "status": "varchar",
                   "ordered_at": "timestamp(3) with time zone"},
        "service_info": {"name": "varchar", "version": "varchar", "read_only": "boolean"},
    }
    schemas["customers_template"] = schemas["customers"]
    for table, expected in schemas.items():
        description = query(args.trino, "DESCRIBE openapi.default." + table)
        expect("schema_" + table, {row[0]: row[1] for row in description}, expected)
    expect("counts", query(args.trino,
           "SELECT (SELECT count(*) FROM openapi.default.customers), (SELECT count(*) FROM openapi.default.orders)"), [[3, 6]])
    expect("nested_and_date", query(args.trino,
           "SELECT id, address.city, tags[1], active, CAST(birth_date AS varchar) "
           "FROM openapi.default.customers WHERE id = 1"), [[1, "Ha Noi", "vip", True, "1990-01-15"]])
    expect("timestamp", query(args.trino,
           "SELECT year(ordered_at), month(ordered_at), day(ordered_at) FROM openapi.default.orders WHERE id = 101"), [[2026, 11, 1]])
    expect("join", query(args.trino,
           "SELECT c.name, count(o.id), sum(o.total) FROM openapi.default.customers c "
           "LEFT JOIN openapi.default.orders o ON c.id = o.customer_id GROUP BY c.name ORDER BY c.name"),
           [["An", 2, 300.5], ["Binh", 2, 125.5], ["Chi", 2, 700.0]])
    for table in ("customers_template",):
        expect(table + "_all_pages", query(args.trino,
               f"SELECT id, name FROM openapi.default.{table} ORDER BY id"), [[1, "An"], [2, "Binh"], [3, "Chi"]])
        expect(table + "_typed_array", query(args.trino,
               f"SELECT id, name FROM openapi.default.{table} WHERE id IN (1, 3) AND active = true ORDER BY id"),
               [[1, "An"], [3, "Chi"]])
        expect(table + "_join", query(args.trino,
               f"SELECT c.name, count(o.id), sum(o.total) FROM openapi.default.{table} c "
               "LEFT JOIN openapi.default.orders o ON c.id = o.customer_id GROUP BY c.name ORDER BY c.name"),
               [["An", 2, 300.5], ["Binh", 2, 125.5], ["Chi", 2, 700.0]])
    expect("object", query(args.trino, "SELECT * FROM openapi.default.service_info"), [["OpenAPI mock", "1.0.0", True]])
    expect("existing_large_catalog", query(args.trino,
           "SELECT id, title FROM rest.default.posts WHERE id = '10000000'"), [["10000000", "Post 10000000"]])
    expect("existing_profile", query(args.trino, "SELECT name FROM rest.default.profile"), [["typicode"]])
    for route in ("/rest-tables-large.yaml", "/rest-openapi.yaml"):
        with urlopen(args.mock + route, timeout=30) as response:
            expect("document_" + route, response.status, 200)
    try:
        with urlopen(args.mock + "/docs", timeout=30):
            raise AssertionError("HTML docs page should have been removed")
    except HTTPError as error:
        expect("html_docs_removed", error.code, 404)
    expect("api_filter", [row["id"] for row in fetch_json(args.mock + "/orders?customer_id=1")["data"]], [101, 102])
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({"verifiedAt": datetime.now(timezone.utc).isoformat(), "checks": checks}, indent=2) + "\n")
    print("Saved", output, flush=True)


if __name__ == "__main__":
    main()
