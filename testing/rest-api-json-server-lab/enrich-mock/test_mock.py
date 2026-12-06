import json
import sqlite3
import tempfile
import threading
import unittest
from contextlib import closing, contextmanager
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from build_spec import build
from seed import seed
from server import ENDPOINT, connect, handler, lookup, validate


@contextmanager
def running_api(database):
    with ThreadingHTTPServer(("127.0.0.1", 0), handler(database)) as api:
        worker = threading.Thread(target=api.serve_forever, daemon=True)
        worker.start()
        try:
            yield f"http://127.0.0.1:{api.server_port}"
        finally:
            api.shutdown()
            worker.join()


class TestEnrichMock(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.database = Path(self.temporary.name) / "enrich.sqlite"
        seed(self.database, rows=20, batch_size=7, progress=lambda *args, **kwargs: None)

    def test_seed_real_count_unique_index_and_no_overwrite(self):
        with closing(connect(self.database)) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM sources").fetchone()[0], 20)
            self.assertEqual(db.execute("SELECT count(DISTINCT url) FROM sources").fetchone()[0], 20)
            plan = db.execute("EXPLAIN QUERY PLAN SELECT actor_id FROM sources WHERE url=?", ("https://facebook.com/user0000001",)).fetchone()[3]
            self.assertIn("INDEX", plan)
            with self.assertRaises(sqlite3.OperationalError):
                db.execute("DELETE FROM sources")
        with self.assertRaises(FileExistsError):
            seed(self.database, rows=20)
        with self.assertRaises(ValueError):
            seed(self.database.parent / "bad.sqlite", rows=0)

    def test_lookup_first_last_order_missing_and_sql_escaping(self):
        urls = ["https://facebook.com/user0000020", "https://facebook.com/user0000001", "https://facebook.com/not-found", "' OR 1=1 --"]
        with closing(connect(self.database)) as db:
            rows = list(lookup(db, urls))
        self.assertEqual([row["actor_username"] for row in rows], ["user0000020", "user0000001"])
        self.assertEqual(rows[1], {"source_type": 1, "actor_id": "100000000000001", "actor_username": "user0000001",
            "url": "https://facebook.com/user0000001", "domain": "facebook.com", "is_social": True,
            "type": "user", "platform": "facebook", "platform_alias": "facebook.com"})

    def test_mandatory_input_and_typed_flags(self):
        for body in (None, [], {}, {"sources": []}, {"sources": "url"}, {"sources": [None]}, {"sources": [""]},
                     {"sources": ["url"], "parse_only": "false"}, {"sources": ["url"], "parse_display_name": 1},
                     {"sources": ["url"], "unknown": True}):
            with self.subTest(body=body), self.assertRaises(ValueError):
                validate(body)
        self.assertEqual(validate({"sources": ["url"], "parse_only": False}), ["url"])

    def test_http_both_json_media_types_and_response_shape(self):
        with running_api(self.database) as base:
            for media in ("application/json", "application/json-patch+json"):
                body = {"parse_only": False, "parse_display_name": False, "sources": ["https://facebook.com/user0000001"]}
                request = Request(base + ENDPOINT, data=json.dumps(body).encode(), headers={"Content-Type": media, "Accept": "text/plain"})
                with urlopen(request, timeout=5) as response:
                    result = json.load(response)
                    self.assertIn("application/json", response.headers["Content-Type"])
                self.assertEqual(result["statusCode"], 200)
                self.assertEqual(result["message"], "POST Request successful.")
                self.assertEqual(result["result"][0]["actor_id"], "100000000000001")
            with urlopen(base + "/stats", timeout=5) as response:
                self.assertEqual(json.load(response)["successfulRequests"], 2)

    def test_http_invalid_requests_and_no_list_or_writes(self):
        with running_api(self.database) as base:
            for payload, media, expected in ((b"{}", "application/json", 400), (b"{", "application/json", 400),
                                              (b"{}", "text/plain", 415), (b"", "application/json", 400)):
                with self.assertRaises(HTTPError) as error:
                    urlopen(Request(base + ENDPOINT, data=payload, headers={"Content-Type": media}), timeout=5)
                self.assertEqual(error.exception.code, expected)
                error.exception.close()
            for method in ("GET", "PUT", "PATCH", "DELETE"):
                with self.assertRaises(HTTPError) as error:
                    urlopen(Request(base + ENDPOINT, method=method), timeout=5)
                self.assertEqual(error.exception.code, 405)
                error.exception.close()
            with urlopen(base + "/metadata", timeout=5) as response:
                self.assertEqual(json.load(response)["rows"], 20)

    def test_openapi_is_current_and_matches_response(self):
        document = json.loads(Path(__file__).with_name("openapi.json").read_text())
        self.assertEqual(document, build())
        self.assertEqual(document["paths"][ENDPOINT]["post"]["operationId"], "extractSources")
        with closing(connect(self.database)) as db:
            row = next(lookup(db, ["https://facebook.com/user0000001"]))
        self.assertEqual(set(row), set(document["components"]["schemas"]["Source"]["properties"]))


if __name__ == "__main__":
    unittest.main()
