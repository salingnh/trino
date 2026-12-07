import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

ROOT = Path(__file__).parent
DATA = json.loads((ROOT / "data.json").read_text())


def resource(path, params):
    if path == "/info":
        return 200, {"name": "OpenAPI mock", "version": "1.0.0", "read_only": True}
    table = path.strip("/")
    if table not in DATA:
        return 404, {"error": "Not found"}
    supported = {"id", "page", "page_size"}
    if table == "orders":
        supported.add("customer_id")
    if set(params) - supported or any(len(v) != 1 for v in params.values()):
        raise ValueError("Unknown or repeated parameter")
    page = int(params.get("page", ["1"])[0])
    size = int(params.get("page_size", ["2"])[0])
    if page < 1 or not 1 <= size <= 100:
        raise ValueError("Invalid pagination")
    records = DATA[table]
    for field in ("id", "customer_id"):
        if field in params:
            value = int(params[field][0])
            records = [row for row in records if row[field] == value]
    first = (page - 1) * size
    return 200, {"data": records[first:first + size], "pages": max(1, (len(records) + size - 1) // size),
                 "items": len(records), "page": page, "page_size": size}


def search_customers(body):
    if not isinstance(body, dict):
        raise ValueError("Body must be an object")
    groups = body.get("filters", {}).get("groups", [{}])
    if not isinstance(groups, list) or len(groups) != 1 or not isinstance(groups[0], dict):
        raise ValueError("Expected one filter group")
    ids = groups[0].get("ids", [])
    active = groups[0].get("active")
    if not isinstance(ids, list) or any(value is not None and type(value) is not int for value in ids):
        raise ValueError("ids must be an integer array")
    ids = [value for value in ids if value is not None]
    if active is not None and type(active) is not bool:
        raise ValueError("active must be boolean or null")
    page, size = body.get("page", 1), body.get("page_size", 2)
    if type(page) is not int or type(size) is not int or page < 1 or not 1 <= size <= 100:
        raise ValueError("Invalid pagination")
    records = [row for row in DATA["customers"] if (not ids or row["id"] in ids) and (active is None or row["active"] == active)]
    first = (page - 1) * size
    return {"data": records[first:first + size], "pages": max(1, (len(records) + size - 1) // size),
            "items": len(records), "page": page, "page_size": size}


class Handler(BaseHTTPRequestHandler):
    def send(self, status, content, mime="application/json"):
        body = content if isinstance(content, bytes) else json.dumps(content, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", mime + "; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        url = urlsplit(self.path)
        assets = {
            "/openapi.json": (ROOT / "openapi.json", "application/json"),
            "/rest-tables-large.yaml": (Path("/config/rest-tables-large.yaml"), "text/yaml"),
            "/rest-openapi.yaml": (Path("/config/rest-openapi.yaml"), "text/yaml"),
        }
        if url.path in assets:
            file, mime = assets[url.path]
            try:
                self.send(200, file.read_bytes(), mime)
            except FileNotFoundError:
                self.send(404, {"error": "Document not found"})
            return
        try:
            status, body = resource(url.path, parse_qs(url.query, keep_blank_values=True))
            self.send(status, body)
        except ValueError:
            self.send(400, {"error": "Invalid query parameters"})

    def do_POST(self):
        if urlsplit(self.path).path != "/customers/search":
            self.send(405, {"error": "Read-only API"})
            return
        try:
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
            self.send(200, search_customers(body))
        except (ValueError, TypeError, AttributeError):
            self.send(400, {"error": "Invalid search body"})

    def reject_write(self):
        self.send(405, {"error": "Read-only API"})

    do_PUT = reject_write
    do_PATCH = reject_write
    do_DELETE = reject_write


if __name__ == "__main__":
    print("OpenAPI mock listening on :3000", flush=True)
    ThreadingHTTPServer(("0.0.0.0", 3000), Handler).serve_forever()
