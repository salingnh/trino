#!/usr/bin/env python3
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Bounded recorder for the isolated expression scaling lab; never stores hits."""
import gzip
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import time
from urllib.parse import parse_qs, urlsplit

LOCK = threading.Lock()
STATE = {}


def empty():
    return dict(search_requests=0, request_bytes=0, response_bytes=0,
                returned_hits=0, source_documents=0, es_took_sum_ms=0,
                errors=0, samples=[], script_hashes=[])


def scripts(value):
    if isinstance(value, dict):
        for key, child in value.items():
            if key == 'source' and isinstance(child, str):
                yield hashlib.sha256(child.encode()).hexdigest()
            else:
                yield from scripts(child)
    elif isinstance(value, list):
        for child in value:
            yield from scripts(child)


class Proxy(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args):
        pass

    def reply(self, status, data, headers=None):
        self.send_response(status)
        for name, value in (headers or {}).items():
            if name.lower() not in ('connection', 'transfer-encoding', 'content-length'):
                self.send_header(name, value)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        if self.command != 'HEAD':
            self.wfile.write(data)

    def handle_request(self):
        path = urlsplit(self.path)
        if self.server.variant == 'control':
            args = parse_qs(path.query)
            variant = args.get('variant', ['current'])[0]
            if variant not in ('master', 'internal', 'current'):
                self.reply(400, b'Unknown variant')
                return
            with LOCK:
                result = STATE.get(variant, empty())
                if args.get('reset') == ['1']:
                    STATE[variant] = empty()
                data = json.dumps(result).encode()
            self.reply(200, data, {'Content-Type': 'application/json'})
            return
        body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() not in ('host', 'connection', 'content-length', 'accept-encoding')}
        headers['Accept-Encoding'] = 'identity'
        connection = http.client.HTTPConnection('es-scale-backend', 9200, timeout=900)
        started = time.monotonic()
        try:
            connection.request(self.command, self.path, body or None, headers)
            response = connection.getresponse()
            data = response.read()
            response_headers = dict(response.getheaders())
            if '/_search' in path.path and not path.path.endswith('_search_shards') or path.path.endswith('/_count'):
                request = json.loads(gzip.decompress(body) if self.headers.get('Content-Encoding') == 'gzip' else body or b'{}')
                result = json.loads(gzip.decompress(data) if response_headers.get('Content-Encoding') == 'gzip' else data)
                hits = result.get('hits', {}).get('hits', [])
                with LOCK:
                    state = STATE.setdefault(self.server.variant, empty())
                    state['search_requests'] += 1
                    state['request_bytes'] += len(body)
                    state['response_bytes'] += len(data)
                    state['returned_hits'] += len(hits)
                    state['source_documents'] += sum('_source' in hit for hit in hits)
                    state['es_took_sum_ms'] += result.get('took') or 0
                    state['errors'] += int(response.status >= 400)
                    state['script_hashes'] = sorted(set(state['script_hashes']) | set(scripts(request)))
                    if len(state['samples']) < 3:
                        state['samples'].append(dict(path=self.path, status=response.status, request=request,
                                                     elapsed_ms=(time.monotonic() - started) * 1000))
            self.reply(response.status, data, response_headers)
        except (OSError, http.client.HTTPException, ValueError) as error:
            self.reply(502, json.dumps({'error': str(error)}).encode(), {'Content-Type': 'application/json'})
        finally:
            connection.close()

    do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = handle_request


if __name__ == '__main__':
    threads = []
    for variant, port in [('master', 9200), ('internal', 9201), ('current', 9202), ('control', 9300)]:
        server = ThreadingHTTPServer(('0.0.0.0', port), Proxy)
        server.daemon_threads = True
        server.variant = variant
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        threads.append(thread)
    print('Expression scaling recorder ready', flush=True)
    threads[0].join()
