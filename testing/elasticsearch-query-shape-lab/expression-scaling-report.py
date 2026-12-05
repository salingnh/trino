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

"""Render English/Vietnamese reports from the same immutable scaling evidence."""
import argparse
from collections import defaultdict
import csv
import gzip
import hashlib
import json
from pathlib import Path
import re
import statistics

STEM = 'EXPRESSION-SCALING-20261126'
VERSIONS = ('master', 'internal', 'current', 'current_pit')
AXES = [[(1, 100000), (4, 100000), (8, 100000)],
        [(1, 100000), (1, 1000000), (1, 10000000)],
        [(1, 100000), (4, 1000000), (8, 10000000)]]


def load(directory):
    manifest = json.loads((directory / 'manifest.json').read_text())
    assert manifest.get('finished'), 'The measured run is not complete'
    assert manifest['elasticsearch_request_timeout'] == '2m'
    records = []
    for key in manifest['completed']:
        fixture = json.loads((directory / (key + '-fixture.json')).read_text())
        assert fixture['health']['active_primary_shards'] == fixture['shards']
        assert fixture['stats']['_all']['primaries']['docs']['count'] == fixture['documents']
        with gzip.open(directory / (key + '.jsonl.gz'), 'rt') as stream:
            records.extend(json.loads(line) for line in stream)
    assert len(records) == manifest['executions']
    assert all(r['correct'] and r['actual']['rows'] == r['expected'] for r in records)
    assert all(r['es_cpu_window_ms'] >= 0 and r['trace']['errors'] == 0 for r in records)
    assert all(r['trace']['returned_hits'] <= r['documents'] // 100
               for r in records if r['scenario'] == 'indexed_1pct')
    assert all(r['trace']['returned_hits'] == r['documents'] // (100 if r['scenario'] == 'indexed_1pct' else 1)
               for r in records if r['feature'] in ('PROJECTION', 'TRY_PROJECTION'))
    assert max(r['documents'] for r in records) == 10_000_000
    groups = defaultdict(list)
    for record in records:
        groups[(record['backend'], record['shards'], record['documents'], record['feature'], record['variant'], record['scenario'])].append(record)
    repeats = manifest['selection']['repeats']
    assert repeats == 3
    for key, items in groups.items():
        assert sorted(r['repetition'] for r in items) == list(range(repeats + 1)), key
        assert len({json.dumps(r['expected']) for r in items}) == 1, key
        # Warm-cache comparisons require stable script source across repetitions.
        assert len({tuple(r['trace']['script_hashes']) for r in items}) == 1, key
    configs = manifest['selection']['configurations']
    features = manifest['features']
    expected_groups = sum(3 + int(feature[4]) for feature in features) * len(configs) * 2
    full = manifest['scenarios']['fullscan_control']
    full_configs = set(map(tuple, full['configurations'])) & set(map(tuple, configs))
    expected_groups += sum(len(full['versions']) + int(f[0] == 'PROJECTION' and full['projection_pit'])
                           for f in features if f[0] in full['features']) * len(full_configs) * 2
    assert len(groups) == expected_groups, (len(groups), expected_groups)
    assert set(manifest['selection']['backends']) == {'es8', 'es9'}
    expected_keys = {(backend, shards, docs, f[0], variant, 'indexed_1pct')
                     for backend in ('es8', 'es9') for shards, docs in configs for f in features
                     for variant in VERSIONS[:3] + (('current_pit',) if f[4] else ())}
    expected_keys |= {(backend, shards, docs, f[0], variant, 'fullscan_control')
                      for backend in ('es8', 'es9') for shards, docs in full_configs
                      for f in features if f[0] in full['features']
                      for variant in tuple(full['versions']) + (('current_pit',) if f[0] == 'PROJECTION' and full['projection_pit'] else ())}
    assert set(groups) == expected_keys, 'The measured matrix has missing or extra groups'
    return manifest, records, groups


def duration(value):
    if value is None:
        return None
    match = re.fullmatch(r'([0-9.]+)\s*(ns|us|µs|ms|s|m|h|d)', str(value))
    assert match, value
    return float(match[1]) * {'ns': 1e-6, 'us': .001, 'µs': .001, 'ms': 1, 's': 1000,
                              'm': 60000, 'h': 3600000, 'd': 86400000}[match[2]]


def cpu(record):
    result = record['actual']
    value = result['query_stats'].get('totalCpuTime')
    return duration(value) if value is not None else result['statement_stats']['cpuTimeMillis']


def summarize(items):
    measured = [r for r in items if not r['warmup']]
    plan = '\n'.join(str(row[0]) for row in items[0].get('plan', []))
    residual = bool(re.search(r'ScanFilterProject|Filter\[|filterPredicate', plan))
    projection = bool(re.search(r'ScanProject|Project\[', plan))
    scripts = bool(items[0]['trace']['script_hashes'])
    requests = [sample['request'] for sample in items[0]['trace']['samples']]

    def has_key(value, key):
        if isinstance(value, dict):
            return key in value or any(has_key(v, key) for v in value.values())
        return isinstance(value, list) and any(has_key(v, key) for v in value)

    runtime_projection = any(str(field.get('field', '') if isinstance(field, dict) else field).startswith('__trino_expr_')
                             for request in requests for field in request.get('fields', []))
    indexed = any(has_key(request.get('query'), key) for request in requests for key in ('term', 'terms', 'range', 'regexp', 'prefix'))
    regexp = any(has_key(request.get('query'), 'regexp') for request in requests)
    if runtime_projection:
        path = 'RUNTIME PROJECT' + (' + RESIDUAL' if residual else '')
    elif scripts:
        path = 'SCRIPT + RESIDUAL' if residual else 'SCRIPT EXACT'
    elif regexp:
        path = 'NATIVE REGEXP' + (' + RESIDUAL' if residual else '')
    elif residual:
        path = 'INDEX + LOCAL FILTER' if indexed else 'LOCAL FILTER'
    elif projection:
        path = 'INDEX + LOCAL PROJECT' if indexed else 'LOCAL PROJECT'
    else:
        path = 'NATIVE / SCAN'
    result = dict(wall_ms=statistics.median(r['actual']['wall_ms'] for r in measured),
                  min_ms=min(r['actual']['wall_ms'] for r in measured),
                  max_ms=max(r['actual']['wall_ms'] for r in measured),
                  trino_cpu_ms=statistics.median(cpu(r) for r in measured), path=path,
                  es_cpu_window_ms=statistics.median(r['es_cpu_window_ms'] for r in measured),
                  expected=items[0]['expected'], sql=items[0]['sql'])
    for name in ('physicalInputPositions', 'processedInputPositions', 'outputPositions'):
        values = [r['actual']['query_stats'].get(name) for r in measured]
        result[name] = statistics.median(values) if all(v is not None for v in values) else None
    planning = [duration(r['actual']['query_stats'].get('planningTime')) for r in measured]
    result['planning_ms'] = statistics.median(planning) if all(v is not None for v in planning) else None
    representative = sorted(measured, key=lambda r: r['actual']['wall_ms'])[len(measured) // 2]['actual']['query_stats']
    for name in ('physicalInputDataSize', 'processedInputDataSize', 'peakUserMemoryReservation', 'peakTotalMemoryReservation'):
        result[name] = representative.get(name)
    for name in ('returned_hits', 'source_documents', 'response_bytes', 'request_bytes', 'search_requests', 'es_took_sum_ms'):
        result[name] = statistics.median(r['trace'][name] for r in measured)
    return result


def cell(result):
    return f"{result['wall_ms']:.1f} [{result['min_ms']:.1f}–{result['max_ms']:.1f}]"


def render(language, manifest, summaries, provenance, deployment, hardware, incident):
    vi = language == 'vi'
    features = manifest['features']
    title = 'Hiệu năng expression pushdown đến 10 triệu docs' if vi else 'Expression pushdown performance up to 10 million documents'
    lines = ['# ' + title, '']
    lines += [f"[{'Bản tiếng Anh' if vi else 'Vietnamese report'}]({STEM}.{'en' if vi else 'vi'}.md)", '']
    lines += ['**Cập nhật ngày 03/12/2026.** Sáu lỗi logic phát hiện khi review đã được sửa và kiểm thử lại trên ES8/ES9 với SCROLL/PIT. Số đo hiệu năng trong báo cáo thuộc artifact ngày 26/11/2026, trước các bản sửa này. Chưa đo lại ma trận hiệu năng 10 triệu docs sau sửa. Kết quả hồi quy mới nằm trong [tài liệu kiểm thử](../../plugin/trino-elasticsearch/TESTING-PUSHDOWN.vi.md#kiem-thu-lai-2026-12-03).' if vi else '**Update on 2026-12-03.** Six logic issues found during review have been corrected and revalidated on ES8/ES9 with SCROLL/PIT. The performance measurements in this report belong to the 2026-11-26 artifact, preceding these corrections. The 10-million-document performance matrix has yet to be rerun after the corrections. Current regression results are recorded in the [testing document](../../plugin/trino-elasticsearch/TESTING-PUSHDOWN.en.md#review-corrections-and-revalidation-2026-12-03).', '']
    lines += [f"**{'Thời gian UTC' if vi else 'UTC run'}:** `{manifest['started']}` → `{manifest['finished']}`.", '']
    lines += ([f"Đo {len(features)} SQL đại diện, bảy cấu hình shard/docs, ES8.11.3 và ES9.5.6. Không chạy ES7. "
               "Kết quả giữa các bản được kiểm tra trước khi tính tỷ lệ tốc độ; đây không phải benchmark mọi overload."
               if vi else
               f"Measures {len(features)} representative SQL cases, seven shard/document configurations, ES8.11.3 and ES9.5.6. "
               "ES7 is excluded. Results are checked before computing speed ratios; this does not benchmark every overload.", ''])
    lines += ['## ' + ('Phương pháp và môi trường' if vi else 'Method and environment'), '']
    cpu_info = {row['field'].rstrip(':'): row['data'] for row in hardware['lscpu']['lscpu']}
    lines += [f"- {'Máy chủ' if vi else 'Host'}: {cpu_info.get('Model name', 'see raw evidence')}; "
              f"{cpu_info.get('CPU(s)', '?')} {'CPU logic' if vi else 'logical CPUs'}. "
              f"Kernel: `{hardware['uname']}`."]
    if vi:
        lines += ['- Ba bản Trino chạy SCROLL: master `2162c00`, production `b654ab6`, và code mới trong working tree của branch. '
                  'Bản mới dùng cùng base image production, thay core/SPI/connector bằng artifact đã kiểm thử; '
                  'version string vẫn có thể là `b654ab6`, nên phải dùng checksum để xác định build.',
                  '- Mỗi Trino: một node, 2 CPU, giới hạn RAM 4 GiB, heap 2 GiB. ES: một node, 4 CPU, RAM 6 GiB, heap 2 GiB; replica = 0. '
                  'Tăng shard không có nghĩa tăng số node. Mỗi lúc chỉ chạy một backend và một SQL benchmark.',
                  '- Page size 5.000; decoder mặc định MATERIALIZED. Production và bản mới bật scalar/array script pushdown, '
                  'full-text SAFE và tắt statistics; master dùng các thuộc tính tương thích với bản đó. Cấu hình catalog chính xác nằm trong source harness.',
                  '- Request timeout ES của cả ba bản và catalog PIT được đặt bằng nhau ở 2 phút cho toàn bộ ma trận chính thức. '
                  'Đây là cấu hình lab; mặc định connector vẫn là 10 giây.',
                  '- Tăng shard: `(1;100k) → (4;100k) → (8;100k)`. Tăng docs: `(1;100k) → (1;1M) → (1;10M)`. '
                  'Tăng cả hai: `(1;100k) → (4;1M) → (8;10M)`. Điểm gốc dùng chung; có bảy cấu hình riêng biệt. Số docs là tổng trong index.',
                  '- Nhánh chính thêm điều kiện index `cohort = 7`, chọn đúng 1% docs ở mọi mức. Cohort độc lập với giá trị hàm theo chu kỳ 100.000 docs. '
                  'Oracle 1.000 docs được gán cohort 7; kết quả nhánh 1% nhân theo N/100.000, full-scan nhân theo N/1.000.',
                  '- Full-scan đối chứng gồm TRIG và PROJECTION ở `(1;100k)`, `(1;1M)`, `(1;10M)`, `(8;10M)`, so sánh production với code mới; '
                  'projection đo thêm PIT. Master chỉ nằm trong nhánh 1%. Hai nhánh có bảng riêng.',
                  '- Mỗi nhóm có một warm-up và ba lượt đo; ba bản SCROLL của nhánh 1% xoay thứ tự để mỗi bản xuất hiện ở cả ba vị trí; '
                  'hai bản full-scan luân phiên thứ tự. '
                  'Năm SQL đại diện được đo thêm bằng PIT trên code mới ở cả bảy cấu hình.',
                  '- Chỉ số chính là thời gian wall phía client trên máy chủ test, từ gửi SQL đến nhận hết kết quả. Bảng dùng trung vị [min–max], đơn vị ms. '
                  'Ba mẫu không đủ để suy ra p95/p99 hay ý nghĩa thống kê.',
                  '- Cả ba bản đi qua cùng recorder proxy; thời gian bao gồm chi phí proxy, không đại diện kết nối ES trực tiếp. '
                  'Request cache của index bị tắt; có warm-up cho query cache/JIT/OS cache, không xóa cache toàn cluster. '
                  'Warm-up không bảo đảm mọi trang dữ liệu tiếp tục nằm trong RAM ở mức 10 triệu docs.',
                  '- CPU Trino là execution CPU, không gồm planning CPU. CPU ES là chênh lệch bộ đếm cgroup `usage_usec` của container test trong cửa sổ truy vấn, có thể gồm GC/tác vụ nền. '
                  'Tổng `took` của các request không phải wall time hay CPU.',
                  '- `returned_hits` là số hit chuyển về, kể cả runtime fields khi không trả `_source`; `source_documents` chỉ đếm hit có `_source`. '
                  'Byte là payload HTTP search/count, không gồm toàn bộ TCP hay request metadata. COUNT remote trả 0 hit vẫn có thể xét dữ liệu.',
                  '- Fixture có chu kỳ 1.000 cho số/JSON/ngày/binary/NULL, cohort luân phiên từng block 1.000 docs, cùng token duy nhất cho mỗi doc. Từ điển token tăng theo số docs, '
                  'không chỉ lặp một tập term nhỏ. Mảng có 2–3 phần tử. Oracle tắt pushdown ở cả ba bản phải trùng nhau; '
                  'count/sum tại quy mô lớn được suy ra từ chu kỳ và đối chiếu ở mọi lượt.', '']
    else:
        lines += ['- Three SCROLL revisions: master `2162c00`, production `b654ab6`, and the new branch working-tree build. '
                  'The candidate uses the production base image with verified core/SPI/connector artifacts replaced. '
                  'Its version string can still be `b654ab6`; artifact checksums identify the build.',
                  '- Each Trino: one node, 2 CPUs, 4 GiB memory cap, 2 GiB heap. ES: one node, 4 CPUs, 6 GiB memory cap, 2 GiB heap; replicas = 0. '
                  'More shards do not mean more nodes. Only one backend and one benchmark SQL run at a time.',
                  '- Page size is 5,000 with the default MATERIALIZED decoder. Production and candidate enable scalar/array script pushdown, '
                  'use full-text SAFE and disable statistics; master uses settings compatible with that revision. Exact catalog settings are in the harness source.',
                  '- All three revisions and the PIT catalog use the same 2-minute ES request timeout throughout the measured matrix. '
                  'This is a lab setting; the connector default remains 10 seconds.',
                  '- Shards: `(1;100k) → (4;100k) → (8;100k)`. Documents: `(1;100k) → (1;1M) → (1;10M)`. '
                  'Both: `(1;100k) → (4;1M) → (8;10M)`. The origin is shared: seven distinct configurations. Document counts are index totals.',
                  '- The main scenario adds indexed `cohort = 7`, selecting exactly 1% at every scale. Cohort is independent of function values over a 100,000-document cycle. '
                  'The 1,000-document oracle is assigned cohort 7; expected results scale by N/100,000 for the indexed scenario and N/1,000 for full scans.',
                  '- Full-scan controls use TRIG and PROJECTION at `(1;100k)`, `(1;1M)`, `(1;10M)`, `(8;10M)`, comparing production with the candidate; '
                  'projection also measures PIT. Master is only in the indexed scenario. The scenarios have separate tables.',
                  '- One warm-up and three measured runs per group; indexed-scenario SCROLL revision order rotates through all three positions; '
                  'the two full-scan revisions alternate order. '
                  'Five representative cases also measure candidate PIT at all seven configurations.',
                  '- Primary latency is client wall time on the test host, from SQL submission to full result delivery. Cells show median [min–max] in milliseconds. '
                  'Three samples do not establish p95/p99 or statistical significance.',
                  '- All revisions use the same recorder proxy; its overhead is included. These are not direct-to-ES timings. '
                  'Index request cache is disabled; query/JIT/OS caches receive warm-up without cluster-wide cache clearing. '
                  'Warm-up does not guarantee that every data page remains resident at 10 million documents.',
                  '- Trino CPU is execution CPU, excluding planning. ES CPU is the owned test container cgroup `usage_usec` delta during the query window and may include GC/background work. '
                  'Summed request `took` is neither wall time nor CPU.',
                  '- `returned_hits` counts transferred hits, including runtime fields without `_source`; `source_documents` counts only hits with `_source`. '
                  'Bytes are search/count HTTP payloads, excluding TCP overhead and metadata requests. Remote COUNT can inspect data while returning zero hits.',
                  '- Numeric/JSON/date/binary/NULL data repeats every 1,000 documents, cohort rotates per 1,000-document block, and each document has a unique token. The token dictionary grows with data size. '
                  'Arrays have 2–3 elements. Pushdown-disabled oracles must agree across all revisions; periodic counts/sums are checked at every scale and repetition.', '']
    warmups = len(summaries)
    lines += [f"**{'Tính đúng' if vi else 'Correctness'}:** {manifest['executions']:,} / {manifest['executions']:,} "
              + ('lượt SQL đúng kết quả' if vi else 'SQL executions return the expected result')
              + f" ({warmups:,} warm-up; {manifest['executions'] - warmups:,} "
              + ('lượt đo' if vi else 'measured') + ').', '']
    lines += ['### ' + ('Các phát hiện trước khi chốt phép đo' if vi else 'Findings before freezing the measured build'), '']
    if vi:
        lines += ([f"- Lượt thử đầu với timeout mặc định dừng sau {incident['prior_successful_records']:,} SQL thành công. "
                  'Full-scan TRIG 10 triệu docs của bản mới gặp timeout 10 giây; recorder nhận HTTP 200 từ ES với `took=10444 ms` sau đó. '
                  'Toàn bộ lượt thử đầu được giữ trong raw evidence nhưng loại khỏi các bảng latency. Cả ba Trino được khởi động lại với timeout 2 phút '
                  'và chạy lại toàn bộ bảy cấu hình trên ES8/ES9. Số đo hoàn tất dưới đây không chứng minh cấu hình mặc định chịu được mọi spike latency.'] if incident else []) + [
                  '- Plan thực tế cho thấy builtin `date_parse` trả `timestamp(3)`. Nhánh dịch đã được sửa để giữ đúng đơn vị '
                  'millisecond/microsecond theo precision; artifact đo được đóng gói sau sửa. Lượt kiểm tra tập trung có 396 test: 391 pass, năm benchmark skip, không lỗi; CI cục bộ và Error Prone cũng đạt.',
                  '- `CASE` dạng IR `Match` vẫn xử lý local trong ca `CASE`; ca `SEARCHED_CASE` đo riêng dạng CASE có điều kiện. '
                  '`TRY_PROJECTION` cũng còn local do quy tắc projection của engine chặn TRY không xác định; TRY trong filter được đo riêng. '
                  'Bảng và CSV giữ cả các ca fallback, không coi mọi biểu thức đều đã pushdown.',
                  '- Trong pilot, EXPLAIN một biểu thức AND tổ hợp extract/split/replace làm master `2162c00` thoát với '
                  '`Java heap space` (exit 3); từng hàm riêng lập plan thành công. Bộ chính thức đo ba SQL độc lập. '
                  'Pilot lỗi được giữ riêng, không trộn vào latency hay tuyên bố baseline đã được sửa.', '']
    else:
        lines += ([f"- The first attempt using the default timeout stopped after {incident['prior_successful_records']:,} successful SQL executions. "
                  'Candidate full-scan TRIG at 10 million documents hit the 10-second timeout; the recorder subsequently received ES HTTP 200 with `took=10444 ms`. '
                  'The entire interrupted attempt is retained in raw evidence and excluded from latency tables. All three Trino containers were restarted '
                  'with a 2-minute timeout and the complete seven-configuration ES8/ES9 matrix was rerun. Completion under that setting does not establish '
                  'that the default tolerates every latency spike.'] if incident else []) + [
                  '- Actual plans show builtin `date_parse` returning `timestamp(3)`. Translation was corrected to preserve '
                  'millisecond/microsecond units by precision. The measured artifact was packaged after the fix. The focused suite reported 396 tests: '
                  '391 passed, five benchmark skips, no failures or errors. Local CI checks and Error Prone also passed.',
                  '- The IR `Match` form of simple CASE remains local in case `CASE`; `SEARCHED_CASE` separately measures searched CASE. '
                  '`TRY_PROJECTION` also remains local because the engine projection rule excludes non-deterministic TRY; filter TRY is measured separately. '
                  'Tables and CSV retain fallback cases rather than treating every expression as pushed down.',
                  '- During the pilot, EXPLAIN of a compound extract/split/replace AND predicate terminated master `2162c00` with '
                  '`Java heap space` (exit 3); each individual function planned successfully. The measured matrix uses three independent SQL cases. '
                  'Failed pilot evidence is separate from timings and does not imply the baseline bug was fixed.', '']
    lines += ['### ' + ('Cách đọc đường thực thi' if vi else 'Reading the execution paths'), '']
    if vi:
        lines += ['- **Trino kiểm tra lại**: ES lọc sơ bộ rồi gửi các dòng có thể khớp về Trino. Trino tiếp tục áp dụng điều kiện SQL còn cần kiểm tra để quyết định giữ hay loại từng dòng.',
                  '- `SCRIPT EXACT`: script ES thực thi trọn điều kiện; `ES lọc bằng script → Trino kiểm tra lại`: ES dùng script lọc sơ bộ, Trino kiểm tra điều kiện SQL trên các dòng được gửi về.',
                  '- Khi điều kiện được thực thi chính xác ở ES, SQL `count(*)` có thể dùng đường remote COUNT đã có. '
                  'Tỷ lệ wall time bao gồm việc giảm paging/materialization và công việc tại Trino; không chỉ đo chi phí tính một hàm.',
                  '- `NATIVE REGEXP`: truy vấn regexp của Lucene; `Lucene lọc bằng regex → Trino kiểm tra lại` nghĩa là Trino vẫn áp dụng regex SQL gốc để chốt kết quả.',
                  '- `RUNTIME PROJECT`: ES tính giá trị mỗi doc qua runtime field, Trino vẫn thực hiện SUM.',
                  '- `INDEX + LOCAL FILTER/PROJECT`: điều kiện cohort dùng index, phần biểu thức vẫn chạy tại Trino.',
                  '- `ES lọc bằng index → ES tính COUNT`: áp dụng cho ca đối chứng `NATIVE`. ES dùng bộ lọc `term`/`range` để tìm các dòng khớp và trả số đếm; Trino chỉ nhận số đếm.', '']
    else:
        lines += ['- `SCRIPT EXACT`: ES executes the complete predicate; `SCRIPT + RESIDUAL`: ES prefilters and Trino rechecks it.',
                  '- A fully enforced predicate can enable the existing remote COUNT path for `count(*)`. '
                  'Wall-time ratios include avoided paging/materialization and Trino work, rather than isolating function evaluation cost.',
                  '- `NATIVE REGEXP`: a Lucene regexp query; `+ RESIDUAL` retains the original Trino regex check.',
                  '- `RUNTIME PROJECT`: ES computes each document value through a runtime field; SUM remains in Trino.',
                  '- `INDEX + LOCAL FILTER/PROJECT`: cohort uses the index while expression evaluation stays in Trino. '
                  '`NATIVE / SCAN` has none of the expression steps above.', '']
    for backend in ('es8', 'es9'):
        lines += ['## ' + backend.upper() + (' — Nhánh index 1%, 8 shard / 10 triệu docs' if vi else ' — Indexed 1% scenario, 8 shards / 10 million documents'), '',
                  '| SQL | master ms | production ms | ' + ('Mới ms' if vi else 'Candidate ms') + ' | production / candidate | ' + ('Hit về Trino: production → mới' if vi else 'Returned hits: production → candidate') + ' | ' + ('Đường thực thi mới' if vi else 'Candidate path') + ' |',
                  '| --- | ---: | ---: | ---: | ---: | ---: | --- |']
        faster = slower = 0
        for identifier, en, vn, sql, pit in features:
            rows = [summaries[(backend, 8, 10000000, identifier, v, 'indexed_1pct')] for v in VERSIONS[:3]]
            ratio = rows[1]['wall_ms'] / rows[2]['wall_ms']
            faster += ratio > 1
            slower += ratio < 1
            path = rows[2]['path']
            if vi:
                path = {'SCRIPT + RESIDUAL': 'ES lọc bằng script → Trino kiểm tra lại',
                        'NATIVE REGEXP + RESIDUAL': 'Lucene lọc bằng regex → Trino kiểm tra lại',
                        'RUNTIME PROJECT + RESIDUAL': 'ES tính biểu thức → Trino kiểm tra lại',
                        'NATIVE / SCAN': 'ES lọc bằng index → ES tính COUNT' if identifier == 'NATIVE' else 'Truy vấn ES thông thường'}.get(path, path)
            lines.append(f"| `{identifier}` — {vn if vi else en} | {cell(rows[0])} | {cell(rows[1])} | {cell(rows[2])} | {ratio:.2f}× | {rows[1]['returned_hits']:,.0f} → {rows[2]['returned_hits']:,.0f} | {path} |")
        lines += ['', (f'Trung vị bản mới thấp hơn production ở {faster}/{len(features)} ca, cao hơn ở {slower}/{len(features)} ca. '
                       'Tỷ lệ > 1 nghĩa là bản mới nhanh hơn trong phép đo này; không khẳng định mọi workload đều nhanh hơn.' if vi else
                       f'Candidate median is lower than production in {faster}/{len(features)} cases and higher in {slower}/{len(features)}. '
                       'A ratio above 1 means a lower candidate median in this run, not a universal speedup claim.'), '']
        lines += ['### ' + ('Xu hướng code mới theo ba hướng tăng tải' if vi else 'Candidate trends along all three scaling axes'), '',
                  '| SQL | ' + ('Tăng shard ms' if vi else 'Shards ms') + ' | ' + ('Tăng docs ms' if vi else 'Documents ms') + ' | ' + ('Tăng cả hai ms' if vi else 'Both ms') + ' |',
                  '| --- | ---: | ---: | ---: |']
        for identifier, *_ in features:
            trends = []
            for axis in AXES:
                points = []
                for shards, docs in axis:
                    candidate = summaries[(backend, shards, docs, identifier, 'current', 'indexed_1pct')]['wall_ms']
                    previous = summaries[(backend, shards, docs, identifier, 'internal', 'indexed_1pct')]['wall_ms']
                    points.append(f'{candidate:.1f} ({previous / candidate:.2f}×)')
                trends.append(' → '.join(points))
            lines.append('| `' + identifier + '` | ' + ' | '.join(trends) + ' |')
        lines += ['', ('Mỗi điểm là trung vị code mới theo ms; trong ngoặc là tỷ lệ latency production/code mới tại cùng mức.' if vi else
                       'Each point is candidate median milliseconds; parentheses show production/candidate latency at that same scale.'), '',
                  '### ' + ('PIT của code mới ở mức cuối' if vi else 'Candidate PIT at the final scale'), '',
                  '| SQL | SCROLL ms | PIT ms | SCROLL / PIT |', '| --- | ---: | ---: | ---: |']
        for identifier, _, _, _, pit in features:
            if pit:
                scroll = summaries[(backend, 8, 10000000, identifier, 'current', 'indexed_1pct')]
                point = summaries[(backend, 8, 10000000, identifier, 'current_pit', 'indexed_1pct')]
                lines.append(f"| `{identifier}` | {cell(scroll)} | {cell(point)} | {scroll['wall_ms'] / point['wall_ms']:.2f}× |")
        lines += ['', ('COUNT được thực thi remote có thể đi đường size=0 ở cả hai catalog; chênh lệch các ca đó không chứng minh PIT paging nhanh hơn.' if vi else
                       'Remote COUNT can use a size=0 path in both catalogs; differences in those cases do not demonstrate faster PIT paging.'), '']
        lines += ['### ' + ('Full-scan đối chứng, không có điều kiện cohort' if vi else 'Full-scan controls, without the cohort condition'), '',
                  '| SQL | Shards / docs | production ms | ' + ('Mới SCROLL ms' if vi else 'Candidate SCROLL ms') + ' | ' + ('Mới PIT ms' if vi else 'Candidate PIT ms') + ' |',
                  '| --- | ---: | ---: | ---: | ---: |']
        for shards, docs in manifest['scenarios']['fullscan_control']['configurations']:
            for identifier in ('TRIG', 'PROJECTION'):
                values = [summaries[(backend, shards, docs, identifier, v, 'fullscan_control')] for v in ('internal', 'current')]
                pit = summaries.get((backend, shards, docs, identifier, 'current_pit', 'fullscan_control'))
                lines.append(f"| `{identifier}` | {shards} / {docs:,} | {cell(values[0])} | {cell(values[1])} | {cell(pit) if pit else '—'} |")
        lines += ['']
        lines += ['### ' + ('CPU và dữ liệu truyền ở full-scan mức cuối' if vi else 'CPU and transfer at the final full-scan scale'), '',
                  '| Shards | SQL / ' + ('bản' if vi else 'revision') + ' | Trino CPU ms | ES CPU ms | ' + ('Hit về Trino' if vi else 'Returned hits') + ' | ' + ('Phản hồi MiB' if vi else 'Response MiB') + ' |',
                  '| ---: | --- | ---: | ---: | ---: | ---: |']
        for shards in (1, 8):
            for identifier in ('TRIG', 'PROJECTION'):
                for variant in ('internal', 'current') + (('current_pit',) if identifier == 'PROJECTION' else ()):
                    value = summaries[(backend, shards, 10000000, identifier, variant, 'fullscan_control')]
                    lines.append(f"| {shards} | `{identifier}` / {variant} | {value['trino_cpu_ms']:,.1f} | {value['es_cpu_window_ms']:,.1f} | {value['returned_hits']:,.0f} | {value['response_bytes'] / 1024**2:,.2f} |")
        trig_old, trig_new = [summaries[(backend, 8, 10000000, 'TRIG', variant, 'fullscan_control')] for variant in ('internal', 'current')]
        project_old, project_new = [summaries[(backend, 8, 10000000, 'PROJECTION', variant, 'fullscan_control')] for variant in ('internal', 'current')]
        lines += ['', (f"Ở full-scan 8 shard / 10M docs, tỷ lệ latency production/candidate là {trig_old['wall_ms'] / trig_new['wall_ms']:.2f}× cho TRIG "
                       f"và {project_old['wall_ms'] / project_new['wall_ms']:.2f}× cho PROJECTION. "
                       "Projection vẫn chuyển một giá trị tính toán cho mỗi doc; pushdown biểu thức không đồng nghĩa pushdown SUM. "
                       "CPU ES phản ánh phần công việc chuyển sang ES và tác vụ nền trong cửa sổ đo." if vi else
                       f"At 8 shards / 10M full-scan documents, production/candidate latency ratios are {trig_old['wall_ms'] / trig_new['wall_ms']:.2f}× for TRIG "
                       f"and {project_old['wall_ms'] / project_new['wall_ms']:.2f}× for PROJECTION. "
                       "Projection still transfers one computed value per document; expression pushdown does not imply SUM pushdown. "
                       "ES CPU captures work shifted to ES plus background activity during the measurement window."), '']
        full_scroll = [summaries[(backend, 1, docs, 'PROJECTION', 'current', 'fullscan_control')]['wall_ms'] for docs in (1000000, 10000000)]
        full_pit = [summaries[(backend, 1, docs, 'PROJECTION', 'current_pit', 'fullscan_control')]['wall_ms'] for docs in (1000000, 10000000)]
        lines += [(f"Giữ 1 shard và tăng full-scan PROJECTION từ 1M lên 10M docs: PIT tăng từ {full_pit[0]:,.1f} lên {full_pit[1]:,.1f} ms "
                   f"({full_pit[1] / full_pit[0]:.2f}× latency); SCROLL từ {full_scroll[0]:,.1f} lên {full_scroll[1]:,.1f} ms "
                   f"({full_scroll[1] / full_scroll[0]:.2f}×). Đây là số đo trên một node; raw evidence giữ DSL paging và tổng số request để kiểm tra." if vi else
                   f"With 1 shard, growing full-scan PROJECTION from 1M to 10M documents changes PIT from {full_pit[0]:,.1f} to {full_pit[1]:,.1f} ms "
                   f"({full_pit[1] / full_pit[0]:.2f}× latency); SCROLL changes from {full_scroll[0]:,.1f} to {full_scroll[1]:,.1f} ms "
                   f"({full_scroll[1] / full_scroll[0]:.2f}×). These are single-node measurements; raw evidence retains paging DSL and request counts for inspection."), '']
    lines += ['## SQL', '']
    for identifier, en, vn, sql, pit in features:
        if ' WHERE ' in sql:
            prefix, condition = sql.split(' WHERE ', 1)
            sql = prefix + ' WHERE cohort = 7 AND (' + condition + ')'
        else:
            sql += ' WHERE cohort = 7'
        lines += [f"### {identifier} — {vn if vi else en}", '', '```sql', sql.replace('{table}', 'benchmark_index') + ';', '```', '']
    lines += [('Các ca full-scan bỏ toàn bộ điều kiện `cohort = 7` của TRIG và PROJECTION.' if vi else
               'Full-scan controls remove the `cohort = 7` condition entirely from TRIG and PROJECTION.'), '']
    lines += ['## ' + ('Bằng chứng và giới hạn' if vi else 'Evidence and limits'), '']
    lines += [f"- {'Source digest' if not vi else 'Digest source'}: `{provenance['source_digest']}`.",
              f"- {'Git base' if not vi else 'Git gốc'}: `{provenance['git_head']}`; {'uncommitted workspace' if not vi else 'working tree chưa commit'}."]
    for name, digest in provenance['artifacts'].items():
        lines.append(f'- `{name}` SHA-256: `{digest}`.')
    for variant, value in deployment['containers'].items():
        lines.append(f"- `{variant}` image: `{value['image']}`.")
    if vi:
        lines += ['', '- CSV lưu đầy đủ 7 cấu hình × 2 backend, gồm latency, CPU, input/memory, hit/byte, request và nhãn đường thực thi. '
                  'Raw gzip giữ mọi warm-up/lượt đo, SQL, plan, DSL mẫu, hash script, oracle, fixture, snapshot môi trường và source của harness.',
                  '- Các bản Trino và ES có quota tương ứng bằng nhau; máy chủ vẫn dùng chung với dịch vụ khác. '
                  'Số đo là workload tổng hợp với warm cache; không suy ra hiệu năng production, cold cache hay mở rộng đa node.',
                  '- Giảm hit/byte không bảo đảm giảm latency hoặc tổng CPU. Các ca chậm hơn được giữ nguyên trong bảng; '
                  'script và runtime projection vẫn cần được bật chủ động qua cấu hình.', '']
    else:
        lines += ['', '- CSV covers all seven configurations and both backends with latency, CPU, input/memory, hit/bytes, request and execution-path labels. '
                  'Raw gzip retains all runs, SQL, plans, sampled DSL, script hashes, oracles, fixtures, environment snapshots and executed harness sources.',
                  '- Corresponding Trino and ES quotas are equal, but other services share the host. This synthetic warm-cache workload does not establish '
                  'production, cold-cache or multi-node performance.',
                  '- Fewer transferred hits/bytes do not guarantee lower latency or total CPU. Slower cases remain in the tables. '
                  'Scripts and runtime projections remain opt-in.', '']
    return '\n'.join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    directory = args.directory.resolve()
    root = directory.parent
    manifest, records, groups = load(directory)
    assert hashlib.sha256((root / 'expression-scaling-benchmark.py').read_bytes()).hexdigest() == manifest['harness_sha256']
    summaries = {key: summarize(value) for key, value in groups.items()}
    provenance = json.loads((root / 'artifacts/provenance.json').read_text())
    deployment = json.loads((directory / 'deployment.json').read_text())
    hardware = json.loads((directory / 'hardware.json').read_text())
    incident_path = directory / 'request-timeout-incident.json'
    incident = json.loads(incident_path.read_text()) if incident_path.exists() else None
    for name, expected in provenance['artifacts'].items():
        assert hashlib.sha256((root / 'artifacts' / name).read_bytes()).hexdigest() == expected, name
    args.out.mkdir(parents=True, exist_ok=True)
    columns = ['backend', 'shards', 'documents', 'feature', 'variant', 'scenario']
    rows = [{**dict(zip(columns, key)), **value} for key, value in sorted(summaries.items())]
    with (args.out / 'expression-scaling-20261126.csv').open('w') as output:
        writer = csv.DictWriter(output, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    sources = {p.name: p.read_text() for p in root.glob('expression-scaling-*.py')}
    auxiliary = {p.name: json.loads(p.read_text()) for p in directory.glob('*.json')}
    evidence = dict(manifest=manifest, provenance=provenance, deployment=deployment,
                    records=records, auxiliary=auxiliary, sources=sources)
    if incident:
        discarded = root / 'results-default-timeout10s-interrupted'
        previous = []
        for path in sorted(discarded.glob('*.jsonl.gz')):
            with gzip.open(path, 'rt') as stream:
                previous.extend(json.loads(line) for line in stream)
        assert len(previous) == incident['prior_successful_records']
        evidence['discarded_attempt'] = dict(excluded_from_tables=True, records=previous,
                                            auxiliary={p.name: json.loads(p.read_text()) for p in discarded.glob('*.json')})
    with gzip.open(args.out / 'expression-scaling-20261126.json.gz', 'wt') as output:
        json.dump(evidence, output, ensure_ascii=False, separators=(',', ':'))
    for language in ('en', 'vi'):
        text = render(language, manifest, summaries, provenance, deployment, hardware, incident)
        text += f'\n[CSV](expression-scaling-20261126.csv) · [Raw evidence](expression-scaling-20261126.json.gz)\n'
        (args.out / (STEM + '.' + language + '.md')).write_text(text)
    print(json.dumps(dict(records=len(records), groups=len(groups), all_correct=True,
                          outputs=[str(p) for p in args.out.glob('*')]), indent=2))


if __name__ == '__main__':
    main()
