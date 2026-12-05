"""Read-only enrich mock. Only requested URLs are read from the SQLite index."""
import argparse
import json
import sqlite3
import threading
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

ENDPOINT = "/api/scrap-command/v1/Scrap/ExtractSource"
FIELDS = "source_type,actor_id,actor_username,url,domain,is_social,type,platform,platform_alias"
ROOT = Path(__file__).parent


def connect(database):
    db = sqlite3.connect(Path(database).resolve().as_uri() + "?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA query_only=ON")
    db.execute("PRAGMA cache_size=-2048")
    return db


def validate(body):
    if not isinstance(body, dict) or set(body) - {"parse_only", "parse_display_name", "sources"}:
        raise ValueError("Expected an object with parse_only, parse_display_name and sources")
    if any(type(body.get(flag, False)) is not bool for flag in ("parse_only", "parse_display_name")):
        raise ValueError("Parse flags must be booleans")
    sources = body.get("sources")
    if not isinstance(sources, list) or not sources or any(not isinstance(url, str) or not url.strip() for url in sources):
        raise ValueError("sources must be a nonempty array of URL strings")
    return sources


def lookup(db, sources):
    for url in sources:
        row = db.execute(f"SELECT {FIELDS} FROM sources WHERE url=?", (url,)).fetchone()
        if row is not None:
            result = dict(row)
            result["is_social"] = bool(result["is_social"])
            yield result


def handler(database):
    lock = threading.Lock()
    counters = {"postRequests": 0, "successfulRequests": 0, "invalidRequests": 0, "requestedSources": 0, "returnedSources": 0}

    def add(**values):
        with lock:
            for key, value in values.items():
                counters[key] += value

    class Handler(BaseHTTPRequestHandler):
        def send_json(self, status, content):
            body = json.dumps(content, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            path = urlsplit(self.path).path
            if path in ("/healthz", "/metadata"):
                with closing(connect(database)) as db:
                    count = db.execute("SELECT value FROM metadata WHERE name='rows'").fetchone()[0]
                self.send_json(200, {"mock": True, "rows": count, "storage": "sqlite", "inputRequired": True,
                                     "firstSource": "https://facebook.com/sangnv",
                                     "lastSource": "https://facebook.com/sangnv" if count == 1 else f"https://facebook.com/user{count:07d}"})
            elif path == "/stats":
                with lock:
                    snapshot = dict(counters)
                self.send_json(200, snapshot)
            elif path == "/openapi.json":
                self.send_json(200, json.loads((ROOT / "openapi.json").read_text()))
            else:
                self.send_json(405 if path == ENDPOINT else 404, {"error": "POST with sources is required; no list endpoint"})

        def do_POST(self):
            if urlsplit(self.path).path != ENDPOINT:
                self.send_json(404, {"error": "Not found"})
                return
            add(postRequests=1)
            media = self.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
            if media not in ("application/json", "application/json-patch+json"):
                add(invalidRequests=1)
                self.send_json(415, {"error": "Expected a JSON request"})
                return
            try:
                size = int(self.headers.get("Content-Length", "0"))
                if size <= 0:
                    raise ValueError("A request body is required")
                sources = validate(json.loads(self.rfile.read(size)))
            except (ValueError, UnicodeError) as error:
                add(invalidRequests=1)
                self.send_json(400, {"error": str(error)})
                return
            # HTTP/1.0 closes the response after the final byte. Write result items
            # incrementally, so response buffering does not grow with dataset size.
            with closing(connect(database)) as db:
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                count = 0
                try:
                    self.wfile.write(b'{"statusCode":200,"message":"POST Request successful.","result":[')
                    for row in lookup(db, sources):
                        if count:
                            self.wfile.write(b",")
                        self.wfile.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")).encode())
                        count += 1
                    self.wfile.write(b"]}")
                except (BrokenPipeError, ConnectionResetError):
                    return
            add(successfulRequests=1, requestedSources=len(sources), returnedSources=count)

        def reject_write(self):
            self.send_json(405, {"error": "Read-only enrich API"})

        do_PUT = reject_write
        do_PATCH = reject_write
        do_DELETE = reject_write

    return Handler


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--database", default="/data/enrich.sqlite")
    parser.add_argument("--port", type=int, default=3000)
    args = parser.parse_args()
    print(f"Enrich mock listening on :{args.port}; SQLite read-only", flush=True)
    ThreadingHTTPServer(("0.0.0.0", args.port), handler(args.database)).serve_forever()
