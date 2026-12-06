#!/usr/bin/env python3
"""Read-only, disk-backed mock with the JSON Server pagination envelope."""
import argparse
import json
import math
import re
import sqlite3
from contextlib import closing
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


def canonical_id(value):
    if re.fullmatch(r"[1-9][0-9]{0,17}", value):
        return int(value)
    return -1


def read_resource(database, path, params):
    with closing(sqlite3.connect(Path(database).resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA cache_size=-4096")
        db.execute("PRAGMA mmap_size=0")
        if path == "/metadata":
            return 200, {"backend": "sqlite", "readOnly": True,
                         "rows": dict(db.execute("SELECT name, value FROM metadata"))}
        if path == "/profile":
            return 200, {"name": "typicode"}
        parts = path.strip("/").split("/")
        if len(parts) not in (1, 2) or parts[0] not in ("posts", "comments"):
            return 404, {"error": "Not found"}
        table = parts[0]
        columns = "id, title, views" if table == "posts" else "id, text, post_id"

        def serialize(row):
            if table == "posts":
                return {"id": str(row[0]), "title": row[1], "views": row[2]}
            return {"id": str(row[0]), "text": row[1], "postId": str(row[2])}

        if len(parts) == 2:
            row = db.execute(f"SELECT {columns} FROM {table} WHERE id = ?", (canonical_id(parts[1]),)).fetchone()
            return (200, serialize(row)) if row else (404, {"error": "Not found"})
        supported = {"_page", "_per_page", "id", "views"} if table == "posts" else {"_page", "_per_page", "id", "postId"}
        if set(params) - supported or any(len(values) != 1 for values in params.values()):
            raise ValueError("Unknown or repeated query parameter")
        page = int(params.get("_page", ["1"])[0])
        size = int(params.get("_per_page", ["10000"])[0])
        if page < 1 or not 1 <= size <= 10000:
            raise ValueError("_page must be positive; _per_page must be 1..10000")
        clauses, values = [], []
        for name, sql_column in (("id", "id"), ("views", "views"), ("postId", "post_id")):
            if name in params:
                value = params[name][0]
                clauses.append(sql_column + " = ?")
                values.append(canonical_id(value) if name != "views" else int(value))
        where = " WHERE " + " AND ".join(clauses) if clauses else ""
        if clauses:
            count = db.execute(f"SELECT count(*) FROM {table}{where}", values).fetchone()[0]
            rows = db.execute(f"SELECT {columns} FROM {table}{where} ORDER BY id LIMIT ? OFFSET ?",
                              [*values, size, (page - 1) * size]).fetchall()
        else:
            count = db.execute("SELECT value FROM metadata WHERE name = ?", (table,)).fetchone()[0]
            # IDs are contiguous and immutable: avoid a deep OFFSET scan on each page.
            first = (page - 1) * size + 1
            if first > count:
                rows = []
            else:
                rows = db.execute(f"SELECT {columns} FROM {table} WHERE id >= ? AND id < ? ORDER BY id",
                                  (first, min(first + size, count + 1))).fetchall()
        pages = max(1, math.ceil(count / size))
        return 200, {"first": 1, "prev": page - 1 if page > 1 else None,
                     "next": page + 1 if page < pages else None, "last": pages,
                     "pages": pages, "items": count, "data": [serialize(row) for row in rows]}


class Handler(BaseHTTPRequestHandler):
    def __init__(self, *args, database, **kwargs):
        self.database = database
        super().__init__(*args, **kwargs)

    def respond(self, status, body):
        payload = json.dumps(body, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        try:
            self.wfile.write(payload)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        try:
            url = urlsplit(self.path)
            status, body = read_resource(self.database, url.path, parse_qs(url.query, keep_blank_values=True))
            self.respond(status, body)
        except (ValueError, OverflowError):
            self.respond(400, {"error": "Invalid query parameters"})
        except sqlite3.Error:
            self.respond(500, {"error": "Database error"})

    def do_POST(self):
        self.respond(405, {"error": "Read-only mock"})

    do_PUT = do_POST
    do_PATCH = do_POST
    do_DELETE = do_POST


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--database", required=True)
    parser.add_argument("--port", type=int, default=3000)
    args = parser.parse_args()
    read_resource(args.database, "/metadata", {})
    server = ThreadingHTTPServer(("0.0.0.0", args.port), partial(Handler, database=args.database))
    print(f"SQLite read-only mock listening on {args.port}", flush=True)
    server.serve_forever()
