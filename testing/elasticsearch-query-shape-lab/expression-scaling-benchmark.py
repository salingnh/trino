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

"""Correctness-checked ES8/ES9 scaling lab. All mutations have explicit ownership."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import gzip
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
import zipfile

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'results'
OWNER = 'es-expression-scaling-20261126'
NETWORK = OWNER
PREFIX = 'expr_scale_20261126h_'
ES_PORT = 19535
CONTROL_PORT = 19536
REQUEST_TIMEOUT = '2m'
PORTS = {'master': 19591, 'internal': 19592, 'current': 19593}
IMAGES = {'master': 'trino-expression-compare:master-2162c006a71',
          'internal': 'trino-internal-b654ab6af21:485-SNAPSHOT-amd64',
          'es8': 'elasticsearch:8.11.3',
          'es9': 'docker.elastic.co/elasticsearch/elasticsearch:9.5.6'}
CONFIGURATIONS = [(1, 100_000), (4, 100_000), (8, 100_000),
                  (1, 1_000_000), (4, 1_000_000), (1, 10_000_000), (8, 10_000_000)]
PERIOD = 1000
COHORTS = 100
FULL_CONFIGURATIONS = {(1, 100_000), (1, 1_000_000), (1, 10_000_000), (8, 10_000_000)}
CPU_PATH = None
# id, English title, Vietnamese title, SQL, also measure candidate PIT
FEATURES = [
    ('NATIVE', 'Indexed range control', 'Đối chứng range dùng index', 'SELECT count(*) FROM {table} WHERE n > 990', True),
    ('TRIG', 'sin/cos', 'sin/cos', 'SELECT count(*) FROM {table} WHERE sin(d) > 0.99 OR cos(d) > 0.99', True),
    ('LOG', 'Logarithms', 'Logarithm', 'SELECT count(*) FROM {table} WHERE ln(d + 51) > 4.5 AND log2(d + 51) > 6.5 AND log10(d + 51) > 1.9 AND log(2.0, d + 51) > 6.5', False),
    ('BITWISE', 'Bitwise composition', 'Tổ hợp bitwise', 'SELECT count(*) FROM {table} WHERE bitwise_and(bitwise_xor(bitwise_or(n, 8), 7), 127) = 15', False),
    ('BITCOUNT', 'Shifts and bit_count', 'Dịch bit và bit_count', 'SELECT count(*) FROM {table} WHERE bit_count(bitwise_right_shift(bitwise_left_shift(n, 1), 4), 64) = 3', False),
    ('CAST', 'TRY_CAST from VARCHAR', 'TRY_CAST từ VARCHAR', 'SELECT count(*) FROM {table} WHERE TRY_CAST(number_text AS BIGINT) > 950', False),
    ('TRY', 'TRY around integer division', 'TRY với phép chia số nguyên', 'SELECT count(*) FROM {table} WHERE TRY(1000 / n) > 200', False),
    ('CASE', 'Simple CASE / Match fallback', 'CASE đơn / Match còn local', 'SELECT count(*) FROM {table} WHERE CASE bitwise_and(n, 3) WHEN 0 THEN coalesce(TRY(1000 / n), 0) ELSE 0 END > 50', False),
    ('SEARCHED_CASE', 'Lazy searched CASE and TRY', 'CASE có điều kiện và TRY đánh giá lười', 'SELECT count(*) FROM {table} WHERE CASE WHEN bitwise_and(n, 3) = 0 THEN coalesce(TRY(1000 / n), 0) > 50 ELSE false END', False),
    ('MULTI', 'Multiple scalar columns', 'Nhiều cột scalar', 'SELECT count(*) FROM {table} WHERE sin(d) + cos(CAST(m AS DOUBLE)) > 1.5', False),
    ('BINARY', 'Binary source field', 'Cột binary đọc từ source', 'SELECT count(*) FROM {table} WHERE length(blob) > 2', False),
    ('CODEC', 'UTF8 and base64', 'UTF8 và base64', "SELECT count(*) FROM {table} WHERE to_base64(to_utf8(word)) = 'YWxwaGE='", False),
    ('JSON', 'Flat JSON scalar extraction', 'Trích scalar từ JSON phẳng', "SELECT count(*) FROM {table} WHERE json_extract_scalar(json_text, '$.k') = 'hit'", True),
    ('PARSE', 'Fixed-format date_parse', 'date_parse với format cố định', "SELECT count(*) FROM {table} WHERE date_parse(date_text, '%Y-%m-%d') = TIMESTAMP '2024-02-29 00:00:00'", False),
    ('FORMAT', 'Mapped timestamp formatting', 'Định dạng timestamp có mapping', "SELECT count(*) FROM {table} WHERE date_format(ts, '%Y-%m-%d') = '2024-02-29'", False),
    ('ZONE', 'Offset parsing and formatting', 'Parse và format múi giờ offset', "SELECT count(*) FROM {table} WHERE format_datetime(parse_datetime(zoned_text, 'yyyy-MM-dd HH:mm:ss Z'), 'yyyy-MM-dd') = '2024-02-29'", False),
    ('REGEXP', 'Grouped regex and growing term dictionary', 'Regex có nhóm với từ điển term tăng dần', "SELECT count(*) FROM {table} WHERE regexp_like(token, '(?:alpha|beta)_[0-9]{8}42')", True),
    ('ARRAY_REGEX', 'Regex in array lambda', 'Regex trong lambda mảng', "SELECT count(*) FROM {table} WHERE any_match(words, x -> regexp_like(x, '(?:alpha|beta)_[0-9]{8}42'))", False),
    ('REGEX_EXTRACT', 'Literal regexp_extract', 'regexp_extract với mẫu literal', "SELECT count(*) FROM {table} WHERE regexp_extract(word, 'alpha') = 'alpha'", False),
    ('REGEX_SPLIT', 'Literal regexp_split/cardinality', 'regexp_split/cardinality với mẫu literal', "SELECT count(*) FROM {table} WHERE cardinality(regexp_split(word, 'p')) = 2", False),
    ('REGEX_REPLACE', 'Literal regexp_replace', 'regexp_replace với mẫu literal', "SELECT count(*) FROM {table} WHERE regexp_replace(word, 'alpha', 'beta') = 'beta'", False),
    ('PROJECTION', 'Computed math/bitwise projection', 'Projection tính math/bitwise', "SELECT sum(CASE WHEN sin(d) > 0 THEN bitwise_and(n, 7) ELSE BIGINT '0' END) FROM {table}", True),
    ('TRY_PROJECTION', 'Computed TRY projection', 'Projection tính TRY', "SELECT sum(coalesce(TRY(1000 / n), BIGINT '0')) FROM {table}", False),
]


def now():
    return datetime.now(timezone.utc).isoformat()


def log(*values):
    print(now(), *values, flush=True)


def save(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(path.suffix + '.tmp')
    temp.write_text(json.dumps(value, ensure_ascii=False, indent=2))
    temp.replace(path)


def command(*args):
    return subprocess.check_output(args, text=True).strip()


def http(port, path='/', payload=None, method=None, headers=None, timeout=120):
    if isinstance(payload, (dict, list)):
        payload = json.dumps(payload, separators=(',', ':')).encode()
        headers = {'Content-Type': 'application/json', **(headers or {})}
    try:
        with urlopen(Request(f'http://127.0.0.1:{port}{path}', payload, headers or {}, method=method), timeout=timeout) as response:
            data = response.read()
    except HTTPError as error:
        error.add_note(f'{method or "GET"} {path}: ' + error.read(1500).decode(errors='replace'))
        raise
    return json.loads(data) if data else {}


def owned(name):
    if not re.fullmatch(PREFIX + r'(es8|es9)_(oracle|s[148]_n[0-9]+)', name):
        raise ValueError('Refusing an unowned index: ' + name)
    return name


def delete_index(name):
    owned(name)
    try:
        http(ES_PORT, '/' + name, method='DELETE')
    except HTTPError as error:
        if error.code != 404:
            raise


def inspect_owned(name):
    value = json.loads(command('docker', 'inspect', name))[0]
    assert value['Config']['Labels'].get('codex.lab') == OWNER, 'Unowned container: ' + name
    return value


def stop(name):
    exists = subprocess.run(['docker', 'inspect', name], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0
    if exists:
        info = inspect_owned(name)
        command('docker', 'stop', name)
        if not info['HostConfig'].get('AutoRemove', False):
            command('docker', 'rm', name)


def create(name, image, *options, args=()):
    command('docker', 'run', '-d', '--rm', '--name', name, '--label', 'codex.lab=' + OWNER,
            '--network', NETWORK, *options, image, *args)


def deploy():
    assert ROOT == Path('/opt/' + OWNER), 'Deployment is only allowed in the dedicated lab directory'
    OUT.mkdir(exist_ok=True)
    command('docker', 'network', 'create', '--label', 'codex.lab=' + OWNER, NETWORK)
    artifact = ROOT / 'artifacts'
    plugin = artifact / 'plugin'
    plugin.mkdir(exist_ok=True)
    with zipfile.ZipFile(artifact / 'trino-elasticsearch-485-SNAPSHOT.zip') as archive:
        for item in archive.infolist():
            relative = Path(*Path(item.filename).parts[1:])
            if item.is_dir() or not str(relative) or str(relative) == '.':
                continue
            assert not relative.is_absolute() and '..' not in relative.parts
            target = plugin / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(item))
    dockerfile = '\n'.join([
        'FROM ' + IMAGES['internal'], 'USER root',
        'RUN rm -rf /usr/lib/trino/plugin/elasticsearch',
        'COPY --chown=trino:trino plugin/ /usr/lib/trino/plugin/elasticsearch/',
        'COPY --chown=trino:trino trino-main-485-SNAPSHOT.jar /usr/lib/trino/lib/io.trino_trino-main-485-SNAPSHOT.jar',
        'COPY --chown=trino:trino trino-spi-485-SNAPSHOT.jar /usr/lib/trino/lib/io.trino_trino-spi-485-SNAPSHOT.jar',
        'LABEL codex.lab="' + OWNER + '"', 'USER trino:trino', ''])
    (artifact / 'Dockerfile').write_text(dockerfile)
    IMAGES['current'] = OWNER + ':candidate'
    subprocess.check_call(['docker', 'build', '--pull=false', '-t', IMAGES['current'], str(artifact)])
    create(OWNER + '-proxy', 'python:3.13-slim', '--memory=512m', '--memory-swap=512m', '--cpus=2',
           '-p', f'127.0.0.1:{CONTROL_PORT}:9300', '-v', str(ROOT) + ':/lab:ro',
           '--entrypoint=python', args=('-u', '/lab/expression-scaling-proxy.py'))
    start_backend('es8')
    for variant, port in PORTS.items():
        etc = ROOT / ('etc-' + variant)
        catalog = etc / 'catalog'
        catalog.mkdir(parents=True, exist_ok=True)
        (etc / 'node.properties').write_text(f'node.environment=expression_scaling\nnode.id=scale-{variant}-20261126\nnode.data-dir=/data/trino\n')
        (etc / 'jvm.config').write_text('-server\n-Xmx2G\n-XX:+UseG1GC\n-XX:+ExitOnOutOfMemoryError\n-XX:+EnableDynamicAgentLoading\n-XX:ActiveProcessorCount=2\n')
        (etc / 'config.properties').write_text('coordinator=true\nnode-scheduler.include-coordinator=true\nhttp-server.http.port=8080\ndiscovery.uri=http://localhost:8080\nquery.max-memory=1GB\nquery.max-memory-per-node=1GB\nmemory.heap-headroom-per-node=512MB\nquery.max-history=50\nquery.min-expire-age=5m\nquery.max-run-time=30m\n')
        (etc / 'log.properties').write_text('io.trino=INFO\n')
        text = f'connector.name=elasticsearch\nelasticsearch.host={OWNER}-proxy\nelasticsearch.port={9200 + list(PORTS).index(variant)}\nelasticsearch.default-schema-name=default\nelasticsearch.ignore-publish-address=true\nelasticsearch.scroll-size=5000\nelasticsearch.request-timeout={REQUEST_TIMEOUT}\n'
        if variant != 'master':
            text += 'elasticsearch.statistics.enabled=false\nelasticsearch.search-strategy=SCROLL\nelasticsearch.array-script-pushdown.enabled=true\nelasticsearch.scalar-script-pushdown.enabled=true\nelasticsearch.full-text-pushdown=SAFE\n'
        (catalog / 'bench.properties').write_text(text)
        if variant == 'current':
            (catalog / 'bench_pit.properties').write_text(text.replace('search-strategy=SCROLL', 'search-strategy=PIT'))
        create(OWNER + '-' + variant, IMAGES[variant], '--memory=4g', '--memory-swap=4g', '--cpus=2',
               '-p', f'127.0.0.1:{port}:8080', '-v', str(etc) + ':/etc/trino:ro')
    ready = {}
    deadline = time.monotonic() + 240
    while len(ready) < 3 and time.monotonic() < deadline:
        for variant, port in PORTS.items():
            try:
                info = http(port, '/v1/info', timeout=5)
                if not info.get('starting', True):
                    ready[variant] = info
            except (OSError, ValueError):
                pass
        time.sleep(2)
    assert len(ready) == 3, ready
    proof = dict(time=now(), servers=ready, containers={})
    for variant in PORTS:
        info = inspect_owned(OWNER + '-' + variant)
        proof['containers'][variant] = dict(image=info['Image'], memory=info['HostConfig']['Memory'], cpus=info['HostConfig']['NanoCpus'])
    save(OUT / 'deployment.json', proof)
    log('DEPLOYED', proof)


def start_backend(backend):
    create(OWNER + '-' + backend, IMAGES[backend], '--network-alias=es-scale-backend',
           '--memory=6g', '--memory-swap=6g', '--cpus=4', '-p', f'127.0.0.1:{ES_PORT}:9200',
           '-e', 'discovery.type=single-node', '-e', 'xpack.security.enabled=false',
           '-e', 'ES_JAVA_OPTS=-Xms2g -Xmx2g -XX:ActiveProcessorCount=4')
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        try:
            value = http(ES_PORT, timeout=5)
            assert value['version']['number'] == {'es8': '8.11.3', 'es9': '9.5.6'}[backend]
            log('BACKEND', backend, value['cluster_uuid'])
            return value
        except (OSError, ValueError):
            time.sleep(2)
    raise TimeoutError('Backend did not start: ' + backend)


def document(identifier):
    slot = identifier % PERIOD
    hit = slot % 100 == 0
    prefix = ('alpha', 'beta', 'gamma')[slot % 3]
    token = f'{prefix}_{identifier:010d}'
    value = dict(cohort=identifier // PERIOD % COHORTS, n=slot, m=slot * 7 % 1000, d=slot / 10 - 50,
                 word='alpha' if hit else 'other', token=token, words=[token, 'z'],
                 json_text=json.dumps(dict(k='hit' if hit else 'miss', v=slot), separators=(',', ':')),
                 blob='YWJj' if hit else '', number_text=str(slot) if slot % 10 else 'bad',
                 date_text='2024-02-29' if hit else '2000-01-01',
                 zoned_text='2024-02-29 12:34:56 +0700' if hit else '2000-01-01 00:00:00 +0000',
                 ts='2024-02-29T12:34:56Z' if hit else '2000-01-01T00:00:00Z')
    if slot and slot % 97 == 0:
        del value['n']
    if slot % 101 == 0:
        value['word'] = None
    if slot % 127 == 0:
        del value['blob']
    if slot % 89 == 0:
        value['words'].append(None)
    if slot == 1:
        value['json_text'] = '{"k":{"nested":"hit"}}'
    if slot == 2:
        value['json_text'] = '{"k":"hit","k":"miss"}'
    return value


def seed(name, shards, count):
    owned(name)
    if shutil.disk_usage('/var/lib/docker').free < 20 * 1024**3:
        raise RuntimeError('Insufficient disk for the next owned fixture')
    delete_index(name)
    types = dict(cohort='long', n='long', m='long', d='double', word='keyword', token='keyword', words='keyword',
                 json_text='keyword', blob='binary', number_text='keyword', date_text='keyword', zoned_text='keyword', ts='date')
    mapping = dict(_meta={'trino': {'words': {'isArray': True}}}, properties={k: {'type': v} for k, v in types.items()})
    settings = dict(number_of_shards=shards, number_of_replicas=0, refresh_interval='-1',
                    **{'requests.cache.enable': False})
    http(ES_PORT, '/' + name, dict(settings=settings, mappings=mapping), 'PUT')
    started = time.monotonic()
    templates = [json.dumps(document(i), separators=(',', ':')).encode() for i in range(PERIOD)]

    def upload(start):
        lines = []
        for i in range(start, min(start + 5000, count)):
            slot = i % PERIOD
            prefix = ('alpha', 'beta', 'gamma')[slot % 3]
            original = f'{prefix}_{slot:010d}'.encode()
            token = f'{prefix}_{i:010d}'.encode()
            cohort = 7 if name.endswith('_oracle') else i // PERIOD % COHORTS
            source = templates[slot].replace(original, token).replace(b'"cohort":0,', b'"cohort":' + str(cohort).encode() + b',', 1)
            lines.extend((b'{"index":{"_id":"' + str(i).encode() + b'"}}', source))
        body = b'\n'.join(lines) + b'\n'
        response = http(ES_PORT, '/' + name + '/_bulk', body, 'POST', {'Content-Type': 'application/x-ndjson'}, timeout=180)
        assert not response.get('errors'), str(response)[:1000]

    with ThreadPoolExecutor(max_workers=3) as pool:
        for batch, _ in enumerate(pool.map(upload, range(0, count, 5000)), 1):
            if batch % 100 == 0:
                log('LOAD', name, min(batch * 5000, count), '/', count)
    http(ES_PORT, '/' + name + '/_refresh', method='POST', timeout=180)
    http(ES_PORT, '/' + name + '/_flush', method='POST', timeout=180)
    health = http(ES_PORT, '/_cluster/health/' + name + '?wait_for_status=green&timeout=120s')
    assert not health.get('timed_out') and health['status'] == 'green', health
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        stats = http(ES_PORT, '/' + name + '/_stats')
        if stats['_all']['total']['merges']['current'] == 0:
            break
        time.sleep(2)
    assert stats['_all']['primaries']['docs']['count'] == count, stats
    assert stats['_all']['total']['merges']['current'] == 0, 'Merge still active'
    actual = http(ES_PORT, '/' + name + '/_count')['count']
    assert actual == count, (actual, count)
    return dict(name=name, shards=shards, documents=count, load_ms=(time.monotonic() - started) * 1000,
                health=health, stats=stats, mapping=mapping, settings=settings)


def query(variant, sql, catalog='bench', off=False):
    headers = {'X-Trino-User': 'expression-scaling', 'X-Trino-Source': OWNER,
               'X-Trino-Catalog': catalog, 'X-Trino-Schema': 'default',
               'X-Trino-Time-Zone': 'UTC', 'Content-Type': 'text/plain; charset=utf-8'}
    if off:
        headers['X-Trino-Session'] = 'allow_pushdown_into_connectors=false'
    started = time.monotonic()
    result = http(PORTS[variant], '/v1/statement', sql.encode(), 'POST', headers)
    rows = []
    try:
        while True:
            rows.extend(result.get('data', []))
            if result.get('error'):
                raise RuntimeError(json.dumps(result['error'])[:2500])
            if not result.get('nextUri'):
                break
            if time.monotonic() - started > 1800:
                raise TimeoutError(sql)
            path = urlsplit(result['nextUri'])
            result = http(PORTS[variant], path.path + ('?' + path.query if path.query else ''), headers=headers)
    except BaseException:
        try:
            http(PORTS[variant], '/v1/query/' + result['id'], method='DELETE', headers=headers, timeout=10)
        except Exception:
            pass
        raise
    elapsed = (time.monotonic() - started) * 1000
    info = http(PORTS[variant], '/v1/query/' + result['id'], headers=headers)
    stats = info.get('queryStats', {})
    keys = ['elapsedTime', 'executionTime', 'planningTime', 'totalCpuTime', 'physicalInputPositions',
            'physicalInputDataSize', 'processedInputPositions', 'processedInputDataSize',
            'peakUserMemoryReservation', 'peakTotalMemoryReservation', 'outputPositions', 'outputDataSize']
    return dict(query_id=result['id'], rows=rows, wall_ms=elapsed, statement_stats=result.get('stats', {}),
                query_stats={k: stats.get(k) for k in keys})


def cpu():
    values = dict(line.split() for line in CPU_PATH.read_text().splitlines())
    return int(values['usage_usec']) / 1000


def snapshot(backend):
    return dict(time=now(), backend=backend, memory=Path('/proc/meminfo').read_text(),
                load=Path('/proc/loadavg').read_text(),
                es=http(ES_PORT, '/_nodes/stats/jvm,process,fs,indices'),
                health=http(ES_PORT, '/_cluster/health'))


def selective_sql(sql):
    if ' WHERE ' in sql:
        prefix, condition = sql.split(' WHERE ', 1)
        return prefix + ' WHERE cohort = 7 AND (' + condition + ')'
    return sql + ' WHERE cohort = 7'


def run(args):
    global CPU_PATH
    for variant in PORTS:
        catalogs = ['bench', 'bench_pit'] if variant == 'current' else ['bench']
        for catalog in catalogs:
            config = ROOT / ('etc-' + variant) / 'catalog' / (catalog + '.properties')
            assert f'elasticsearch.request-timeout={REQUEST_TIMEOUT}\n' in config.read_text(), config
    OUT.mkdir(exist_ok=True)
    harness_hash = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    manifest_path = OUT / 'manifest.json'
    manifest = json.loads(manifest_path.read_text()) if manifest_path.exists() else dict(
        started=now(), harness_sha256=harness_hash, configurations=CONFIGURATIONS, features=FEATURES,
        elasticsearch_request_timeout=REQUEST_TIMEOUT,
        sample_documents=[document(i) for i in range(PERIOD)], completed=[], executions=0,
        scenarios={'indexed_1pct': {'field': 'cohort', 'value': 7, 'cohorts': COHORTS,
                                  'oracle_documents': PERIOD, 'oracle_cohort_override': 7},
                   'fullscan_control': {'features': ['TRIG', 'PROJECTION'],
                                        'configurations': sorted(FULL_CONFIGURATIONS),
                                        'versions': ['internal', 'current'], 'projection_pit': True}})
    assert manifest['harness_sha256'] == harness_hash, 'Resume requires the exact executed harness'
    save(manifest_path, manifest)
    configs = [(int(a), int(b)) for a, b in (x.split(':') for x in args.config)] if args.config else CONFIGURATIONS
    selected = [f for f in FEATURES if not args.only or re.search(args.only, f[0])]
    selection = dict(configurations=configs, feature_ids=[f[0] for f in selected], repeats=args.repeats,
                     backends=args.backends.split(','))
    if 'selection' in manifest:
        assert manifest['selection'] == json.loads(json.dumps(selection)), 'Resume selection differs'
    manifest['selection'] = selection
    save(manifest_path, manifest)
    try:
        for backend in args.backends.split(','):
            assert backend in ('es8', 'es9')
            current = command('docker', 'ps', '--filter', 'label=codex.lab=' + OWNER, '--format', '{{.Names}}').splitlines()
            for other in ('es8', 'es9'):
                if OWNER + '-' + other in current and other != backend:
                    stop(OWNER + '-' + other)
            if OWNER + '-' + backend not in current:
                start_backend(backend)
            container = inspect_owned(OWNER + '-' + backend)
            memberships = Path(f"/proc/{container['State']['Pid']}/cgroup").read_text().splitlines()
            group = next(line.split(':', 2)[2] for line in memberships if line.startswith('0::'))
            assert container['Id'] in group, 'Unexpected cgroup ownership'
            CPU_PATH = Path('/sys/fs/cgroup') / group.lstrip('/') / 'cpu.stat'
            assert CPU_PATH.is_file(), CPU_PATH
            manifest.setdefault('cpu_cgroups', {})[backend] = str(CPU_PATH)
            manifest['cpu_metric'] = 'owned Elasticsearch cgroup usage_usec delta; milliseconds'
            save(manifest_path, manifest)
            before = snapshot(backend)
            save(OUT / (backend + '-before.json'), before)
            oracle_name = PREFIX + backend + '_oracle'
            oracle = {}
            try:
                seed(oracle_name, 1, PERIOD)
                for feature in selected:
                    answers = {v: query(v, selective_sql(feature[3]).replace('{table}', oracle_name), off=True)['rows'] for v in PORTS}
                    assert answers['master'] == answers['internal'] == answers['current'], (feature[0], answers)
                    assert len(answers['current']) == 1 and len(answers['current'][0]) == 1
                    oracle[feature[0]] = answers
            finally:
                delete_index(oracle_name)
            save(OUT / (backend + '-oracle.json'), oracle)
            for shards, documents in configs:
                key = f'{backend}-s{shards}-n{documents}'
                if key in manifest['completed']:
                    log('SKIP COMPLETE', key)
                    continue
                assert documents % (PERIOD * COHORTS) == 0 and documents <= 10_000_000 and shards in (1, 4, 8)
                name = PREFIX + f'{backend}_s{shards}_n{documents}'
                record_path = OUT / (key + '.jsonl.gz')
                if record_path.exists():
                    record_path.rename(record_path.with_name(record_path.name + '.' + str(time.time_ns()) + '.interrupted'))
                try:
                    fixture = seed(name, shards, documents)
                    save(OUT / (key + '-fixture.json'), fixture)
                    save(OUT / (key + '-before.json'), snapshot(backend))
                    with gzip.open(record_path, 'wt') as stream:
                        cases = [(feature, 'indexed_1pct', ['master', 'internal', 'current'] + (['current_pit'] if feature[4] else [])) for feature in selected]
                        if (shards, documents) in FULL_CONFIGURATIONS:
                            cases += [(feature, 'fullscan_control', ['internal', 'current'] + (['current_pit'] if feature[0] == 'PROJECTION' else []))
                                      for feature in selected if feature[0] in ('TRIG', 'PROJECTION')]
                        for number, (feature, scenario, variants) in enumerate(cases):
                            identifier, title, title_vi, template, pit = feature
                            sql = (selective_sql(template) if scenario == 'indexed_1pct' else template).replace('{table}', name)
                            factor = documents // (PERIOD * COHORTS if scenario == 'indexed_1pct' else PERIOD)
                            expected = [[oracle[identifier]['current'][0][0] * factor]]
                            plans = {}
                            for v in variants:
                                engine = 'current' if v == 'current_pit' else v
                                catalog = 'bench_pit' if v == 'current_pit' else 'bench'
                                plans[v] = query(engine, 'EXPLAIN ' + sql, catalog)['rows']
                            for repetition in range(args.repeats + 1):
                                # Three SCROLL revisions occupy all three positions over measured rounds.
                                scroll = [v for v in variants if v != 'current_pit']
                                rotation = (number + repetition) % len(scroll)
                                order = scroll[rotation:] + scroll[:rotation]
                                if 'current_pit' in variants:
                                    order = (['current_pit'] + order) if repetition % 2 else (order + ['current_pit'])
                                for variant in order:
                                    engine = 'current' if variant == 'current_pit' else variant
                                    catalog = 'bench_pit' if variant == 'current_pit' else 'bench'
                                    http(CONTROL_PORT, '/?variant=' + engine + '&reset=1')
                                    cpu_before = cpu()
                                    actual = query(engine, sql, catalog)
                                    cpu_after = cpu()
                                    assert actual['rows'] == expected, (key, identifier, variant, actual['rows'], expected)
                                    trace = http(CONTROL_PORT, '/?variant=' + engine)
                                    assert trace['errors'] == 0, trace
                                    if scenario == 'indexed_1pct':
                                        assert trace['returned_hits'] <= documents // COHORTS, (key, identifier, trace['returned_hits'])
                                    record = dict(time=now(), backend=backend, shards=shards, documents=documents,
                                                  feature=identifier, title=title, title_vi=title_vi, variant=variant,
                                                  scenario=scenario,
                                                  repetition=repetition, warmup=repetition == 0, sql=sql, correct=True,
                                                  expected=expected, actual=actual, es_cpu_window_ms=cpu_after - cpu_before,
                                                  es_cpu_before_ms=cpu_before, es_cpu_after_ms=cpu_after,
                                                  trace=trace)
                                    if repetition == 0:
                                        record['plan'] = plans[variant]
                                    stream.write(json.dumps(record, separators=(',', ':'), ensure_ascii=False) + '\n')
                                    stream.flush()
                                    manifest['executions'] += 1
                                    save(manifest_path, manifest)
                                    save(OUT / 'progress.json', {k: record[k] for k in ('time', 'backend', 'shards', 'documents', 'scenario', 'feature', 'variant', 'repetition')})
                                    log('SQL', key, scenario, identifier, variant, repetition, round(actual['wall_ms'], 1), 'ms')
                    save(OUT / (key + '-after.json'), snapshot(backend))
                    manifest['completed'].append(key)
                    save(manifest_path, manifest)
                    log('CONFIG COMPLETE', key)
                finally:
                    delete_index(name)
            save(OUT / (backend + '-after.json'), snapshot(backend))
        manifest['finished'] = now()
        save(manifest_path, manifest)
        log('COMPLETE', manifest['executions'])
    finally:
        save(OUT / 'cleanup.json', dict(time=now(), completed=manifest['completed']))


def cleanup():
    for suffix in ('master', 'internal', 'current', 'proxy', 'es8', 'es9'):
        stop(OWNER + '-' + suffix)
    value = json.loads(command('docker', 'network', 'inspect', NETWORK))[0]
    assert value['Labels'].get('codex.lab') == OWNER
    assert not value['Containers']
    command('docker', 'network', 'rm', NETWORK)
    log('OWNED CONTAINERS AND NETWORK REMOVED')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['deploy', 'run', 'cleanup'])
    parser.add_argument('--backends', default='es8,es9')
    parser.add_argument('--config', action='append')
    parser.add_argument('--only')
    parser.add_argument('--repeats', type=int, default=3)
    parser.add_argument('--out', default='results')
    args = parser.parse_args()
    OUT = (ROOT / args.out).resolve()
    assert OUT.parent == ROOT, 'Output must be a direct subdirectory of the isolated lab'
    {'deploy': deploy, 'run': lambda: run(args), 'cleanup': cleanup}[args.action]()
