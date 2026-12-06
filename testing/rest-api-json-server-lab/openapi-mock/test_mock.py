import json
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

from build_spec import build
from server import DATA, ROOT, Handler, resource, search_customers


class TestOpenApiMock(unittest.TestCase):
    def test_specification_is_current_and_operations_unique(self):
        spec = json.loads((ROOT / "openapi.json").read_text())
        self.assertEqual(spec, build())
        ids = [operation["operationId"] for item in spec["paths"].values() for operation in item.values()]
        self.assertEqual(sorted(ids), ["getServiceInfo", "listCustomers", "listOrders", "searchCustomers"])

    def test_post_search_nested_array_and_paging(self):
        body = {"filters": {"groups": [{"ids": [1, 3], "active": True}]}, "page_size": 1}
        first = search_customers(body)
        self.assertEqual((first["items"], first["pages"], first["data"][0]["id"]), (2, 2, 1))
        body["page"] = 2
        self.assertEqual(search_customers(body)["data"][0]["id"], 3)
        self.assertEqual(len(DATA["customers"]), 3)
        for value in ([1], {"filters": {"groups": [{"ids": "wrong"}]}}, {"filters": {"groups": [{"active": "true"}]}}):
            with self.assertRaises(ValueError):
                search_customers(value)

    def test_all_pages_preserve_records(self):
        for table in DATA:
            actual = []
            for page in range(1, 4):
                status, body = resource("/" + table, {"page": [str(page)], "page_size": ["2"]})
                self.assertEqual(status, 200)
                self.assertEqual(body["items"], len(DATA[table]))
                actual.extend(body["data"])
            self.assertEqual(actual, DATA[table])

    def test_filters_and_empty_page(self):
        _, body = resource("/orders", {"customer_id": ["1"]})
        self.assertEqual([row["id"] for row in body["data"]], [101, 102])
        _, body = resource("/customers", {"id": ["999"]})
        self.assertEqual((body["data"], body["pages"]), ([], 1))
        _, body = resource("/orders", {"page": ["999"]})
        self.assertEqual(body["data"], [])

    def test_invalid_parameters(self):
        for params in ({"page": ["0"]}, {"page_size": ["101"]}, {"id": ["a"]},
                       {"unknown": ["x"]}, {"id": ["1", "2"]}):
            with self.assertRaises(ValueError):
                resource("/orders", params)
        self.assertEqual(resource("/missing", {})[0], 404)

    def test_http_spec_removed_docs_and_read_only(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        url = f"http://127.0.0.1:{server.server_port}"
        try:
            with urllib.request.urlopen(url + "/openapi.json") as response:
                self.assertEqual(response.headers.get_content_type(), "application/json")
                self.assertEqual(json.load(response), build())
            for route in ("/", "/docs"):
                with self.assertRaises(urllib.error.HTTPError) as error:
                    urllib.request.urlopen(url + route)
                self.assertEqual(error.exception.code, 404)
            for method in ("POST", "PUT", "PATCH", "DELETE"):
                with self.assertRaises(urllib.error.HTTPError) as error:
                    urllib.request.urlopen(urllib.request.Request(url + "/orders", method=method, data=b"{}"))
                self.assertEqual(error.exception.code, 405)
        finally:
            server.shutdown()
            server.server_close()
            worker.join()


if __name__ == "__main__":
    unittest.main()
