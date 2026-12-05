import json
import sqlite3
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path

from seed import seed
from server import Handler, read_resource


class TestLargeMock(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.database = Path(cls.directory.name) / "test.sqlite"
        seed(cls.database, 21, batch_size=4, progress=lambda *args, **kwargs: None)

    @classmethod
    def tearDownClass(cls):
        cls.directory.cleanup()

    def test_seed_counts_and_no_overwrite(self):
        with sqlite3.connect(self.database) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM posts").fetchone()[0], 21)
            self.assertEqual(db.execute("SELECT count(*) FROM comments").fetchone()[0], 21)
        with self.assertRaises(FileExistsError):
            seed(self.database, 21)

    def test_all_pages_have_no_gaps_or_duplicates(self):
        for table in ("posts", "comments"):
            ids = []
            for page in range(1, 7):
                status, body = read_resource(self.database, "/" + table,
                                             {"_page": [str(page)], "_per_page": ["4"]})
                self.assertEqual(status, 200)
                self.assertEqual((body["items"], body["pages"]), (21, 6))
                ids.extend(row["id"] for row in body["data"])
            self.assertEqual(ids, [str(i) for i in range(1, 22)])
            self.assertIsNone(body["next"])
        _, body = read_resource(self.database, "/posts", {"_page": ["7"], "_per_page": ["4"]})
        self.assertEqual(body["data"], [])

    def test_filters_preserve_string_ids_and_relationships(self):
        _, body = read_resource(self.database, "/posts", {"id": ["2"]})
        self.assertEqual(body["data"], [{"id": "2", "title": "Post 2", "views": 2}])
        _, body = read_resource(self.database, "/posts", {"id": ["02"]})
        self.assertEqual(body["data"], [])
        _, body = read_resource(self.database, "/posts", {"views": ["20"]})
        self.assertEqual(body["items"], 1)
        _, body = read_resource(self.database, "/comments", {"postId": ["2"]})
        self.assertEqual([row["id"] for row in body["data"]], ["3", "4"])

    def test_invalid_parameters_and_missing_items(self):
        for params in ({"_page": ["0"]}, {"_per_page": ["10001"]},
                       {"unknown": ["x"]}, {"id": ["1", "2"]}):
            with self.assertRaises(ValueError):
                read_resource(self.database, "/posts", params)
        self.assertEqual(read_resource(self.database, "/posts/22", {})[0], 404)
        self.assertEqual(read_resource(self.database, "/unknown", {})[0], 404)

    def test_http_and_read_only(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), partial(Handler, database=self.database))
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        url = f"http://127.0.0.1:{server.server_port}"
        try:
            with urllib.request.urlopen(url + "/metadata") as response:
                self.assertEqual(json.load(response)["rows"], {"posts": 21, "comments": 21})
            for method in ("POST", "PUT", "PATCH", "DELETE"):
                with self.assertRaises(urllib.error.HTTPError) as error:
                    urllib.request.urlopen(urllib.request.Request(url + "/posts", method=method, data=b"{}"))
                self.assertEqual(error.exception.code, 405)
        finally:
            server.shutdown()
            server.server_close()
            worker.join()


if __name__ == "__main__":
    unittest.main()
