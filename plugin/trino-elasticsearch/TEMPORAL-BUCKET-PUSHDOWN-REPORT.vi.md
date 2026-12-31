# Báo cáo kiểm thử logic và hiệu năng pushdown bucket thời gian & `AT TIME ZONE`

**Thời gian UTC (logic):** `2026-12-31T03:57:17.741835+00:00` → `2026-12-31T03:58:45.288582+00:00`.
**Thời gian UTC (benchmark):** `2026-12-31T03:58:50.197531+00:00` → `2026-12-31T04:17:05.724150+00:00`.

Đánh giá đối chiếu trước và sau khi bổ sung pushdown cho các mẫu truy vấn time-series của Metabase (`starburst.clj`) trên **Elasticsearch 8.17.6** (Lucene 9.12.0) và **Elasticsearch 9.5.6** (Lucene 10.5.2). Bộ kiểm thử gồm **47 SQL logic biên** × 2 ES = **94 lượt kiểm tra** đối chiếu oracle cục bộ, và **22 SQL benchmark** trên index **1.000.000 document / 4 shard** (1 warm-up + 3 lượt đo luân phiên × 2 Trino × 2 ES = **352 lượt chạy**).

## Phiên bản được so sánh

| Vai trò | Image / Branch | Commit gốc | SHA-256 `trino-elasticsearch-485-SNAPSHOT.jar` | Endpoint VM |
| --- | --- | --- | --- | --- |
| Trước update (`trino-before`) | `registry.icomm.vn/fusioncenter/trino:485-internal-a3d38168777-amd64` | `a3d38168777` (`internal/production`) | `51a5c2adc18c676cf9f97eef6262f0ecf4830cb9a7f05ca7672b881fde83c738` | `http://172.16.11.138:18081` |
| Sau update (`trino-after`) | `trino-temporal-bench:after` (cùng base image production, thay JAR connector) | Branch `Feat/elasticsearch-temporal-bucket-pushdown` (base `a3d38168777`, working tree) | `c50734e14493bb0f5c35ce80524d5dabcdf703f3db85aed22b3f4f2ccd3106f4` | `http://172.16.11.138:18082` |

> **Lưu ý nhận diện build:** `trino-after` dùng cùng base image `registry.icomm.vn/fusioncenter/trino:485-internal-a3d38168777-amd64` và chỉ thay `/usr/lib/trino/plugin/elasticsearch/trino-elasticsearch-485-SNAPSHOT.jar`, nên `/v1/info` vẫn hiển thị version string `a3d3816`. Dùng checksum SHA-256 ở bảng trên để phân biệt build chính xác.

## Phương pháp và môi trường

- **Máy chủ VM (`172.16.11.138`):** Intel(R) Xeon(R) CPU E5-2678 v3 @ 2.50GHz; **48 CPU logic**. Kernel: `Linux proxmox 7.0.2-6-pve #1 SMP PREEMPT_DYNAMIC PMX 7.0.2-6 (2026-05-20T08:55Z) x86_64 GNU/Linux`.
- **Tài nguyên container đối xứng:**
  - `trino-before` & `trino-after`: 1 node, 4 CPU, RAM 6 GiB, JVM heap `-Xmx4G`, `query.max-memory=2GB`, `query.max-memory-per-node=2GB`.
  - `es8-temporal` (ES `8.17.6`, cổng `19208`) & `es9-temporal` (ES `9.5.6`, cổng `19209`): 1 node (`discovery.type=single-node`), 4 CPU, RAM 6 GiB, JVM heap `-Xms3g -Xmx3g`, `xpack.security.enabled=false`, replica = `0`.
- **Cấu hình catalog (`es8`, `es9`):** giống hệt giữa `trino-before` và `trino-after` — `elasticsearch.aggregation-pushdown.enabled=true`, `elasticsearch.scalar-script-pushdown.enabled=true`, `elasticsearch.array-script-pushdown.enabled=true`, `elasticsearch.statistics.enabled=false`, `elasticsearch.scroll-size=5000`, `elasticsearch.request-timeout=2m`, `elasticsearch.default-schema-name=default`.
- **Dữ liệu nguồn (nạp giống hệt vào cả ES 8 và ES 9):**
  - `temporal_edge` (1 shard, 0 replica, `index.requests.cache.enable=false`, **36 docs**): phủ các ca biên nửa đêm UTC vs `Asia/Ho_Chi_Minh` (`16:59:59.999Z` / `17:00:00.000Z`), năm nhuận `2024-02-29`, biên năm tuần ISO-8601 (`2020-12-31`, `2021-01-01`, `2024-12-30`), tuần bắt đầu Chủ nhật vs Thứ hai, DST `America/New_York` xuân `2024-03-10` (23h) và thu `2024-11-03` (25h), trước epoch `1969-12-31`, `ts` explicit `null` (2 docs) và omitted/missing `ts` (2 docs).
  - `temporal_bench` (4 shard, 0 replica, `index.requests.cache.enable=false`, **1.000.000 docs**, ES 8: **68.60 MiB**, ES 9: **68.21 MiB**): phân bố đều từ `2024-01-01T00:00:00.000Z` đến `2025-12-31T23:59:59.999Z`, 20 `category` (`cat_00..cat_19`), 10 `region` (`reg_0..reg_9`), `amount` (`double`), `qty` (`long`), 1% (10.000 docs: 5.000 `null` + 5.000 missing `ts`).
- **Quy trình đo:** chạy tuần tự (ES 8 xong mới sang ES 9; mỗi thời điểm chỉ 1 SQL và 1 Trino). Mỗi SQL có **1 lượt warm-up + 3 lượt đo**, luân phiên thứ tự `before`/`after` giữa các truy vấn và lượt lặp. Mọi lượt đo đều chuẩn hóa và kiểm tra khớp kết quả 100% (`before == after`, và đối với logic suite đối chiếu thêm oracle tắt pushdown `allow_pushdown_into_connectors=false`).
- **Cách đo metric:**
  - Thời gian chính là **wall time phía client** trên VM từ lúc gửi `/v1/statement` tới lúc nhận hết kết quả; bảng hiển thị **trung vị [min–max]** (ms). **Ba mẫu không đủ để suy ra p95/p99 hay ý nghĩa thống kê.**
  - Cả hai Trino đi qua cùng Python HTTP recorder proxy (`19381/19382/19391/19392`, control `19300`) nên latency có bao gồm chi phí proxy.
  - **CPU Trino** là `totalCpuTime` từ `/v1/query/<id>`. **CPU ES** là chênh lệch `usage_usec` trong cgroup v2 `cpu.stat` của container ES trong cửa sổ thực thi truy vấn (có thể gồm GC/tác vụ nền).
  - `returned_hits` là số document hit ES trả về (với `date_histogram` / `composite` / `COUNT` từ xa giá trị bằng `0`, nghĩa là ES tự tổng hợp nội bộ chứ không phải bỏ qua dữ liệu). `response_bytes` là tổng byte payload HTTP `/_search`/`/_count` (không tính header/TCP).
- **Không ảnh hưởng dịch vụ khác:** container `metabase-isdev-test` (cổng `3002`) được giữ nguyên hoạt động; chỉ dọn dẹp 4 container lab Trino/ES cũ trong `/opt/trino-es-join-bench`.

## Tóm tắt phát hiện trước khi chốt phép đo

1. **Lỗi Painless thực tế trên ES 8.17.6 và ES 9.5.6 (`Math.floorDiv`):** ở lượt chạy logic đầu tiên với JAR chưa vá (SHA-256 `9586f92a...`), 16/45 SQL dùng script `sqlTimestampToDate` hoặc ISO week trên cả ES 8.17.6 và ES 9.5.6 đều gặp lỗi biên dịch Painless: `illegal_argument_exception: static method [java.lang.Math, floorDiv/2] not found`. Unit test cục bộ không bắt được vì không có sandbox Painless thật. Đã thay bằng helper nội bộ `sqlFloorDiv(long a, long b)` trong `ElasticsearchScriptFunctions.java`, bổ sung assertion trong `TestElasticsearchExpressionScriptTranslator.java`, build lại JAR (`c50734e1...`), deploy lại `trino-after` và chạy lại toàn bộ logic + benchmark từ đầu.
2. **Phân biệt `Asia/Ho_Chi_Minh` (IANA) vs `+07:00` (fixed offset) cho tuần bắt đầu Chủ nhật:** bộ `ZoneId.of("Asia/Ho_Chi_Minh").getRules().isFixedOffset()` trả về `false` vì dữ liệu IANA tzdata có các mốc đổi múi giờ lịch sử trước năm 1975. Do đó câu `date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'Asia/Ho_Chi_Minh')))` tự động đi **Tier 2 (`RUNTIME TERMS AGG`)** thay vì **Tier 1 (`COMPOSITE DATE_HISTOGRAM` với `offset: "-1d"`)**, trong khi bản dùng `AT TIME ZONE '+07:00'` hoặc `'UTC'` đi **Tier 1**. Hai ca đều được giữ riêng trong benchmark (`B08` vs `B08b`) để đo đúng chênh lệch.
3. **Quy tắc bảo toàn độ chính xác `BIGINT` (`sum(qty)`):** do Elasticsearch tính metric aggregation theo IEEE-754 `double` (chính xác tới `2^53`), connector hiện có chủ đích không pushdown `SUM` trên `BIGINT` (`qty`). Câu `L46`/`B20` giữ lại làm ca đối chứng fallback `LOCAL AGG (SCAN)`.
4. **`COUNT(DISTINCT category)` theo tháng (`L45`/`B19`):** Trino tự phân rã `COUNT(DISTINCT category)` thành hai pha với `GROUP BY month, category`, nhờ đó connector đẩy được pha đầu xuống `COMPOSITE DATE_HISTOGRAM` + `terms(category)` (0 hit về Trino).

## Cách đọc đường thực thi

- `COMPOSITE DATE_HISTOGRAM` (Tier 1): ES chạy `composite` aggregation với `date_histogram` (`calendar_interval` + `time_zone`, thêm `offset: "-1d"` cho tuần bắt đầu Chủ nhật cố định, `missing_bucket: true`). Trino nhận trực tiếp các bucket đã gom nhóm (`returned_hits = 0`).
- `RUNTIME TERMS AGG` (Tier 2): ES định nghĩa `runtime_mappings` (Painless) tính giá trị bucket/thành phần (`quarter`, `week`, `day_of_week`, `hour`, tuần Chủ nhật IANA/DST...) và gom nhóm qua `composite` `terms` (`returned_hits = 0`).
- `NATIVE RANGE`: predicate trên `date(...)`, `date_trunc(...)`, `year(...)` được dịch thành ES `range` (`format: "epoch_millis"`); với `count(*)`/`sum(double)`/`avg` Trino dùng luôn aggregation remote (`returned_hits = 0`).
- `SCRIPT FILTER`: truy vấn quét có projection thời gian (không `GROUP BY`) sử dụng `runtime_mappings` để tính trực tiếp trên ES.
- `LOCAL AGG (SCAN)` / `SCAN`: chưa pushdown aggregation; ES gửi toàn bộ document khớp về Trino để tính.

## Kết quả kiểm thử logic (`temporal_edge`, 36 docs)

**Tổng kết:** **94 / 94 PASS** (ES 8.17.6: `trino-after` **47/47**, `trino-before` **47/47**; ES 9.5.6: `trino-after` **47/47**, `trino-before` **47/47**). Tất cả kết quả trùng khớp hoàn toàn với oracle cục bộ (`allow_pushdown_into_connectors=false`).

| ID | Mô tả | Session TZ | Rows | ES 8 (trước → sau) | ES 9 (trước → sau) | Kết quả |
| --- | --- | --- | ---: | --- | --- | --- |
| `L01` | date(ts) UTC + sum(amount) | `UTC` | 20 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L02` | CAST(ts AS DATE) UTC + sum(amount) | `UTC` | 20 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L03` | date(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 19 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L04` | date(ts AT TIME ZONE America/New_York) (DST) | `UTC` | 17 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L05` | date_trunc('second', ts) | `UTC` | 33 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L06` | date_trunc('minute', ts) | `UTC` | 33 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L07` | date_trunc('hour', ts) | `UTC` | 33 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L08` | date_trunc('day', ts) | `UTC` | 20 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L09` | date_trunc('week', ts) | `UTC` | 14 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L10` | date_trunc('month', ts) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L11` | date_trunc('quarter', ts) | `UTC` | 8 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L12` | date_trunc('year', ts) | `UTC` | 6 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L13` | date_trunc('day', ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 19 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L14` | date_trunc('week', ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 14 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L15` | date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L16` | date_trunc('day', ts AT TIME ZONE America/New_York) (DST) | `UTC` | 17 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L17` | date_trunc('hour', ts AT TIME ZONE America/New_York) (DST) | `UTC` | 33 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L18` | Sunday-start week (UTC, Tier 1 offset -1d) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L18b` | Sunday-start week (+07:00 fixed offset, Tier 1 offset -1d) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L19` | Sunday-start week (Asia/Ho_Chi_Minh IANA, Tier 2) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L20` | Sunday-start week (America/New_York DST, Tier 2) | `UTC` | 13 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L21` | date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) + category + metrics | `UTC` | 24 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L22` | quarter(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 4 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L23` | week(ts) ISO-8601 | `UTC` | 11 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L24` | week_of_year(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L25` | day_of_week(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 8 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L26` | mod(day_of_week(...), 7) + 1 (Metabase Sunday=1) | `UTC` | 8 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L27` | year(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 6 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L28` | month(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 7 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L29` | day(ts AT TIME ZONE Asia/Ho_Chi_Minh) | `UTC` | 13 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L30` | hour(ts AT TIME ZONE America/New_York) (DST) | `UTC` | 11 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L31` | minute(ts) + second(ts) | `UTC` | 5 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L32` | quarter(ts AT TIME ZONE America/New_York) (DST) | `UTC` | 4 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L33` | WHERE date(ts AT TIME ZONE Asia/Ho_Chi_Minh) = | `UTC` | 1 | `SCAN` → `NATIVE RANGE` | `SCAN` → `NATIVE RANGE` | PASS |
| `L34` | WHERE date(ts) BETWEEN leap day range | `UTC` | 1 | `NATIVE RANGE` → `NATIVE RANGE` | `NATIVE RANGE` → `NATIVE RANGE` | PASS |
| `L35` | WHERE date(ts AT TIME ZONE America/New_York) = DST 23h | `UTC` | 1 | `SCAN` → `NATIVE RANGE` | `SCAN` → `NATIVE RANGE` | PASS |
| `L36` | WHERE date(ts AT TIME ZONE America/New_York) = DST 25h | `UTC` | 1 | `SCAN` → `NATIVE RANGE` | `SCAN` → `NATIVE RANGE` | PASS |
| `L37` | WHERE date_trunc('month', ts) = (unaligned returns 0) | `UTC` | 1 | `SCAN` → `SCAN` | `SCAN` → `SCAN` | PASS |
| `L38` | WHERE date_trunc('month', ts) >= unaligned | `UTC` | 1 | `NATIVE RANGE` → `NATIVE RANGE` | `NATIVE RANGE` → `NATIVE RANGE` | PASS |
| `L39` | WHERE year(ts AT TIME ZONE Asia/Ho_Chi_Minh) = 2025 | `UTC` | 1 | `SCAN` → `NATIVE RANGE` | `SCAN` → `NATIVE RANGE` | PASS |
| `L40` | WHERE date(...) = ... OR category = ... (multi-var OR) | `UTC` | 1 | `SCAN` → `NATIVE RANGE` | `SCAN` → `NATIVE RANGE` | PASS |
| `L41` | WHERE date(ts) != DATE '2024-02-29' (NULL 3-valued) | `UTC` | 1 | `NATIVE RANGE` → `NATIVE RANGE` | `NATIVE RANGE` → `NATIVE RANGE` | PASS |
| `L42` | WHERE + GROUP BY + non-UTC session TZ | `Asia/Ho_Chi_Minh` | 3 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L43` | Session TZ Asia/Ho_Chi_Minh, AT TIME ZONE 'UTC' | `Asia/Ho_Chi_Minh` | 1 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` | PASS |
| `L44` | Scan projection date/date_trunc/quarter/week | `UTC` | 9 | `SCAN` → `SCRIPT FILTER` | `SCAN` → `SCRIPT FILTER` | PASS |
| `L45` | COUNT(DISTINCT category) decomposed to composite | `UTC` | 11 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` | PASS |
| `L46` | BIGINT sum(qty) local agg fallback control | `UTC` | 11 | `LOCAL AGG (SCAN)` → `LOCAL AGG (SCAN)` | `LOCAL AGG (SCAN)` → `LOCAL AGG (SCAN)` | PASS |

## ES 8.17.6 — Benchmark `temporal_bench` (1.000.000 docs / 4 shard)

| SQL | Trước ms `median [min–max]` | Sau ms `median [min–max]` | Tỷ lệ (trước / sau) | Hit về Trino (trước → sau) | Payload ES → Trino (trước → sau) | Reqs (trước → sau) | Trino CPU ms (trước → sau) | ES CPU ms (trước → sau) | Đường thực thi (trước → sau) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `B01` — date(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6108.1 [5916.9–6306.9] | 263.1 [252.6–341.3] | **23.21×** | 1,000,000 → 0 | 160.94 MiB → 74.1 KiB | 211 → 1 | 5,340.0 → 6.0 | 10,023.2 → 542.8 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B02` — CAST(ts AS DATE) UTC | 4533.1 [4431.4–4653.4] | 130.7 [108.7–145.2] | **34.69×** | 1,000,000 → 0 | 130.68 MiB → 33.1 KiB | 211 → 1 | 3,670.0 → 3.0 | 8,133.0 → 128.8 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B03` — date_trunc('year', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5919.8 [5902.0–6597.3] | 239.8 [237.0–274.4] | **24.68×** | 1,000,000 → 0 | 160.94 MiB → 658 B | 211 → 1 | 5,670.0 → 2.0 | 9,603.4 → 441.3 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B04` — date_trunc('quarter', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6318.7 [6306.7–6322.3] | 251.9 [250.8–282.9] | **25.09×** | 1,000,000 → 0 | 160.94 MiB → 1.3 KiB | 211 → 1 | 5,060.0 → 2.0 | 10,459.2 → 493.0 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B05` — date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6059.2 [5938.9–6110.2] | 240.4 [205.8–284.0] | **25.20×** | 1,000,000 → 0 | 160.94 MiB → 2.9 KiB | 211 → 1 | 4,570.0 → 2.0 | 9,560.2 → 569.3 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B06` — date_trunc('week', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6145.5 [5896.0–6162.3] | 224.1 [211.3–252.6] | **27.43×** | 1,000,000 → 0 | 160.94 MiB → 11.0 KiB | 211 → 1 | 4,560.0 → 2.0 | 9,873.7 → 496.2 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B07` — date_trunc('day', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5932.3 [5820.1–5998.1] | 211.5 [208.1–242.2] | **28.05×** | 1,000,000 → 0 | 160.94 MiB → 74.1 KiB | 211 → 1 | 4,710.0 → 4.0 | 9,538.3 → 475.3 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B08` — Sunday-start week (+07:00 fixed offset, Tier 1) | 4473.3 [4458.3–4606.2] | 108.4 [100.6–147.3] | **41.28×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 211 → 1 | 3,420.0 → 1.0 | 7,623.9 → 99.9 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B08b` — Sunday-start week (Asia/Ho_Chi_Minh IANA, Tier 2) | 4526.3 [4384.8–4645.1] | 551.1 [503.5–641.7] | **8.21×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 211 → 1 | 3,510.0 → 2.0 | 7,419.0 → 1,714.3 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B09` — Sunday-start week (America/New_York DST, Tier 2) | 4582.2 [4546.1–4584.0] | 671.5 [591.4–702.6] | **6.82×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 211 → 1 | 3,530.0 → 2.0 | 7,447.6 → 2,134.2 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B09b` — date_trunc('hour', ts AT TIME ZONE Asia/Ho_Chi_Minh) (~17.5k buckets) | 4517.7 [4454.0–4524.1] | 350.5 [341.8–408.5] | **12.89×** | 1,000,000 → 0 | 130.68 MiB → 754.4 KiB | 211 → 2 | 3,470.0 → 14.0 | 7,480.7 → 793.9 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B10` — date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) + category | 6014.4 [5934.9–6081.5] | 229.2 [227.1–265.6] | **26.24×** | 1,000,000 → 0 | 180.01 MiB → 57.7 KiB | 211 → 1 | 5,490.0 → 3.0 | 8,566.6 → 558.2 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B11` — quarter(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5991.8 [5924.2–6267.8] | 661.8 [633.2–671.4] | **9.05×** | 1,000,000 → 0 | 160.94 MiB → 727 B | 211 → 1 | 4,930.0 → 2.0 | 9,295.3 → 2,006.7 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B12` — week(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 4661.1 [4394.0–5083.9] | 346.9 [338.3–410.6] | **13.44×** | 1,000,000 → 0 | 130.68 MiB → 2.1 KiB | 211 → 1 | 3,590.0 → 2.0 | 7,918.2 → 1,015.5 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B13` — mod(day_of_week(ts AT TIME ZONE Asia/Ho_Chi_Minh), 7) + 1 | 4186.2 [4177.9–4278.9] | 462.2 [447.1–526.8] | **9.06×** | 1,000,000 → 0 | 130.68 MiB → 519 B | 211 → 1 | 3,230.0 → 2.0 | 7,220.1 → 1,406.2 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B14` — hour(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 4644.5 [4439.7–4980.8] | 391.4 [381.8–408.6] | **11.87×** | 1,000,000 → 0 | 130.68 MiB → 1.1 KiB | 211 → 1 | 3,490.0 → 2.0 | 7,749.9 → 1,009.8 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B15` — WHERE date(ts AT TIME ZONE Asia/Ho_Chi_Minh) = DATE '2024-06-15' | 5558.2 [5399.7–5657.8] | 138.4 [131.3–161.1] | **40.16×** | 1,000,000 → 0 | 160.94 MiB → 236 B | 211 → 1 | 4,760.0 → 2.0 | 8,523.4 → 34.0 | `SCAN` → `NATIVE RANGE` |
| `B16` — WHERE date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) range 3m | 5719.2 [5611.6–5755.3] | 185.7 [158.3–202.2] | **30.80×** | 1,000,000 → 0 | 160.94 MiB → 243 B | 211 → 1 | 4,870.0 → 2.0 | 8,676.4 → 223.4 | `SCAN` → `NATIVE RANGE` |
| `B17` — WHERE year(ts AT TIME ZONE Asia/Ho_Chi_Minh) = 2025 | 5746.5 [5628.6–5749.2] | 168.2 [136.7–170.4] | **34.17×** | 1,000,000 → 0 | 160.94 MiB → 245 B | 211 → 1 | 4,510.0 → 1.0 | 8,978.0 → 51.9 | `SCAN` → `NATIVE RANGE` |
| `B18` — Metabase card: WHERE date BETWEEN 90d GROUP BY date, category | 6018.9 [5906.6–6283.8] | 174.3 [153.7–177.1] | **34.53×** | 1,000,000 → 0 | 180.01 MiB → 203.3 KiB | 211 → 1 | 4,860.0 → 6.0 | 9,131.2 → 229.9 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B19` — COUNT(DISTINCT category) decomposed to composite | 5440.5 [5414.6–5559.7] | 149.3 [149.2–189.5] | **36.44×** | 1,000,000 → 0 | 149.75 MiB → 29.6 KiB | 211 → 1 | 4,450.0 → 7.0 | 8,574.5 → 252.1 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B20` — Control fallback: BIGINT sum(qty) local agg | 5749.7 [5601.5–5750.7] | 5958.2 [5738.0–6029.5] | 0.97× | 1,000,000 → 1,000,000 | 148.71 MiB → 148.71 MiB | 211 → 211 | 4,520.0 → 5,050.0 | 8,865.5 → 9,142.9 | `LOCAL AGG (SCAN)` → `LOCAL AGG (SCAN)` |

**Tổng hợp ES8:** `22/22` câu khớp tuyệt đối kết quả giữa `trino-before` và `trino-after`; bản mới nhanh hơn (>1.02×) ở **21/22** câu, chậm hơn (<0.98×) ở **1/22** câu. Lưu ý: `B20` là ca đối chứng fallback `BIGINT sum(qty)` nên giữ nguyên `LOCAL AGG (SCAN)`.

## ES 9.5.6 — Benchmark `temporal_bench` (1.000.000 docs / 4 shard)

| SQL | Trước ms `median [min–max]` | Sau ms `median [min–max]` | Tỷ lệ (trước / sau) | Hit về Trino (trước → sau) | Payload ES → Trino (trước → sau) | Reqs (trước → sau) | Trino CPU ms (trước → sau) | ES CPU ms (trước → sau) | Đường thực thi (trước → sau) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `B01` — date(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5897.9 [5887.8–5972.7] | 262.0 [249.1–280.0] | **22.51×** | 1,000,000 → 0 | 160.94 MiB → 74.0 KiB | 210 → 1 | 4,790.0 → 6.0 | 10,464.8 → 533.4 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B02` — CAST(ts AS DATE) UTC | 4715.6 [4689.0–4837.7] | 113.8 [112.9–149.0] | **41.42×** | 1,000,000 → 0 | 130.68 MiB → 33.1 KiB | 210 → 1 | 3,230.0 → 2.0 | 9,535.6 → 145.6 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B03` — date_trunc('year', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5591.5 [5326.1–5736.8] | 283.4 [246.4–320.4] | **19.73×** | 1,000,000 → 0 | 160.94 MiB → 658 B | 210 → 1 | 4,480.0 → 1.0 | 9,476.5 → 468.4 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B04` — date_trunc('quarter', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6401.2 [6322.6–6496.3] | 280.4 [251.3–289.8] | **22.83×** | 1,000,000 → 0 | 160.94 MiB → 1.3 KiB | 210 → 1 | 4,930.0 → 2.0 | 10,388.7 → 540.4 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B05` — date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6381.9 [6141.6–6426.4] | 242.6 [205.9–244.1] | **26.30×** | 1,000,000 → 0 | 160.94 MiB → 2.9 KiB | 210 → 1 | 5,000.0 → 2.0 | 10,121.5 → 485.8 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B06` — date_trunc('week', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6358.6 [6201.1–6359.7] | 218.0 [217.7–249.4] | **29.17×** | 1,000,000 → 0 | 160.94 MiB → 11.0 KiB | 210 → 1 | 4,810.0 → 2.0 | 10,459.9 → 539.0 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B07` — date_trunc('day', ts AT TIME ZONE Asia/Ho_Chi_Minh) | 6411.7 [6083.7–6503.9] | 243.5 [210.5–244.8] | **26.33×** | 1,000,000 → 0 | 160.94 MiB → 74.0 KiB | 210 → 1 | 5,450.0 → 2.0 | 10,441.7 → 465.9 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B08` — Sunday-start week (+07:00 fixed offset, Tier 1) | 5079.8 [4974.0–5164.4] | 131.4 [109.6–167.4] | **38.66×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 210 → 1 | 3,570.0 → 1.0 | 8,846.6 → 175.4 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B08b` — Sunday-start week (Asia/Ho_Chi_Minh IANA, Tier 2) | 5037.2 [5037.2–5186.7] | 589.0 [509.8–643.2] | **8.55×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 210 → 1 | 3,760.0 → 2.0 | 8,860.8 → 1,759.5 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B09` — Sunday-start week (America/New_York DST, Tier 2) | 5078.8 [4924.0–5120.7] | 638.2 [586.7–639.6] | **7.96×** | 1,000,000 → 0 | 130.68 MiB → 5.0 KiB | 210 → 1 | 3,670.0 → 1.0 | 8,750.1 → 2,069.4 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B09b` — date_trunc('hour', ts AT TIME ZONE Asia/Ho_Chi_Minh) (~17.5k buckets) | 4715.5 [4703.8–4956.0] | 344.2 [288.1–388.1] | **13.70×** | 1,000,000 → 0 | 130.68 MiB → 754.4 KiB | 210 → 2 | 3,430.0 → 13.0 | 8,544.2 → 849.1 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B10` — date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) + category | 6194.3 [6172.4–6310.9] | 277.7 [229.7–331.6] | **22.30×** | 1,000,000 → 0 | 180.01 MiB → 57.6 KiB | 210 → 1 | 5,350.0 → 2.0 | 9,745.1 → 597.4 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B11` — quarter(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5785.0 [5471.0–5852.4] | 618.6 [613.5–629.6] | **9.35×** | 1,000,000 → 0 | 160.94 MiB → 727 B | 210 → 1 | 4,480.0 → 2.0 | 9,549.2 → 1,846.4 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B12` — week(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 4851.4 [4731.9–4856.0] | 338.5 [315.4–347.9] | **14.33×** | 1,000,000 → 0 | 130.68 MiB → 2.1 KiB | 210 → 1 | 3,290.0 → 1.0 | 8,444.8 → 936.8 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B13` — mod(day_of_week(ts AT TIME ZONE Asia/Ho_Chi_Minh), 7) + 1 | 4958.9 [4841.9–5108.3] | 474.2 [456.0–476.7] | **10.46×** | 1,000,000 → 0 | 130.68 MiB → 519 B | 210 → 1 | 3,410.0 → 1.0 | 9,079.2 → 1,256.8 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B14` — hour(ts AT TIME ZONE Asia/Ho_Chi_Minh) | 5143.2 [4866.3–5200.0] | 367.6 [342.9–423.1] | **13.99×** | 1,000,000 → 0 | 130.68 MiB → 1.1 KiB | 210 → 1 | 3,600.0 → 1.0 | 8,966.1 → 936.2 | `LOCAL AGG (SCAN)` → `RUNTIME TERMS AGG` |
| `B15` — WHERE date(ts AT TIME ZONE Asia/Ho_Chi_Minh) = DATE '2024-06-15' | 6427.1 [6378.9–6563.8] | 139.7 [124.9–164.2] | **46.02×** | 1,000,000 → 0 | 160.94 MiB → 236 B | 210 → 1 | 5,220.0 → 1.0 | 10,598.4 → 79.8 | `SCAN` → `NATIVE RANGE` |
| `B16` — WHERE date_trunc('month', ts AT TIME ZONE Asia/Ho_Chi_Minh) range 3m | 6484.7 [6451.2–6489.1] | 148.0 [144.0–174.8] | **43.82×** | 1,000,000 → 0 | 160.94 MiB → 243 B | 210 → 1 | 5,210.0 → 1.0 | 10,444.5 → 114.3 | `SCAN` → `NATIVE RANGE` |
| `B17` — WHERE year(ts AT TIME ZONE Asia/Ho_Chi_Minh) = 2025 | 5520.8 [5487.2–5922.0] | 170.6 [166.9–206.7] | **32.36×** | 1,000,000 → 0 | 160.94 MiB → 246 B | 210 → 1 | 4,540.0 → 1.0 | 9,276.1 → 124.7 | `SCAN` → `NATIVE RANGE` |
| `B18` — Metabase card: WHERE date BETWEEN 90d GROUP BY date, category | 6446.0 [6243.0–6554.5] | 134.9 [127.4–173.3] | **47.77×** | 1,000,000 → 0 | 180.01 MiB → 203.4 KiB | 210 → 1 | 5,350.0 → 5.0 | 9,604.5 → 194.1 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B19` — COUNT(DISTINCT category) decomposed to composite | 5005.0 [4784.3–5079.8] | 192.0 [156.8–192.5] | **26.07×** | 1,000,000 → 0 | 149.75 MiB → 29.6 KiB | 210 → 1 | 3,950.0 → 5.0 | 8,350.4 → 292.5 | `LOCAL AGG (SCAN)` → `COMPOSITE DATE_HISTOGRAM` |
| `B20` — Control fallback: BIGINT sum(qty) local agg | 5959.3 [5537.2–6138.6] | 6077.2 [5929.7–6095.4] | 0.98× | 1,000,000 → 1,000,000 | 148.71 MiB → 148.71 MiB | 210 → 210 | 4,390.0 → 4,950.0 | 9,739.4 → 9,632.5 | `LOCAL AGG (SCAN)` → `LOCAL AGG (SCAN)` |

**Tổng hợp ES9:** `22/22` câu khớp tuyệt đối kết quả giữa `trino-before` và `trino-after`; bản mới nhanh hơn (>1.02×) ở **21/22** câu, chậm hơn (<0.98×) ở **0/22** câu. Lưu ý: `B20` là ca đối chứng fallback `BIGINT sum(qty)` nên giữ nguyên `LOCAL AGG (SCAN)`.

## Bằng chứng ES Query DSL thực tế (`trino-after` trên ES 8)

### `B05` — Tier 1 `COMPOSITE DATE_HISTOGRAM` (`month`, `Asia/Ho_Chi_Minh`)

```json
{
  "size": 0,
  "track_total_hits": true,
  "query": {
    "match_all": {}
  },
  "aggs": {
    "groups": {
      "composite": {
        "size": 10000,
        "sources": [
          {
            "g0": {
              "date_histogram": {
                "field": "ts",
                "calendar_interval": "month",
                "time_zone": "Asia/Ho_Chi_Minh",
                "missing_bucket": true
              }
            }
          }
        ]
      },
      "aggs": {
        "agg_1": {
          "sum": {
            "field": "amount"
          }
        },
        "agg_1_count": {
          "value_count": {
            "field": "amount"
          }
        }
      }
    }
  }
}
```

### `B08` — Tier 1 `COMPOSITE DATE_HISTOGRAM` tuần bắt đầu Chủ nhật (`+07:00`, `offset: "-1d"`)

```json
{
  "size": 0,
  "track_total_hits": true,
  "query": {
    "match_all": {}
  },
  "aggs": {
    "groups": {
      "composite": {
        "size": 10000,
        "sources": [
          {
            "g0": {
              "date_histogram": {
                "field": "ts",
                "calendar_interval": "week",
                "time_zone": "+07:00",
                "missing_bucket": true,
                "offset": "-1d"
              }
            }
          }
        ]
      }
    }
  }
}
```

### `B11` — Tier 2 `RUNTIME TERMS AGG` (`quarter`, Painless + `sqlFloorDiv`)

```json
{
  "size": 0,
  "track_total_hits": true,
  "query": {
    "match_all": {}
  },
  "aggs": {
    "groups": {
      "composite": {
        "size": 10000,
        "sources": [
          {
            "g0": {
              "terms": {
                "field": "__trino_expr_d75ce063dccf12e7a34888f42630c646c76e3fad0a82ae7f9b4a87e1172fbe79",
                "missing_bucket": true
              }
            }
          }
        ]
      },
      "aggs": {
        "agg_1": {
          "sum": {
            "field": "amount"
          }
        },
        "agg_1_count": {
          "value_count": {
            "field": "amount"
          }
        }
      }
    }
  },
  "runtime_mappings": {
    "__trino_expr_d75ce063dccf12e7a34888f42630c646c76e3fad0a82ae7f9b4a87e1172fbe79": {
      "type": "long",
      "script": {
        "lang": "painless",
        "source": "\nint sqlBinaryCompare(byte[] left, byte[] right) {\n    for (int i = 0; i < Math.min(left.length, right.length); i++) {\n        int a = left[i] & 255; int b = right[i] & 255;\n      \n  ... (truncated; full script in raw JSON) ...\n  t().toEpochMilli());\ndef result = sqlTemporal(sqlAtTimeZone(sqlToTimestampTz(x0, params.p0), params.p1), params.p2, 10, 0, 1); if (result != null) emit(result);",
        "params": {
          "p2": 0,
          "p1": "Asia/Ho_Chi_Minh",
          "p0": "UTC",
          "field_x0": "ts"
        }
      }
    }
  }
}
```

### `B15` — Native `RANGE` (`epoch_millis`) cho `date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = DATE '2024-06-15'`

```json
{
  "size": 0,
  "track_total_hits": true,
  "query": {
    "bool": {
      "filter": [
        {
          "range": {
            "ts": {
              "gte": "1718384400000",
              "lt": "1718470800000",
              "format": "epoch_millis"
            }
          }
        }
      ]
    }
  },
  "aggs": {
    "agg_1": {
      "sum": {
        "field": "amount"
      }
    },
    "agg_1_count": {
      "value_count": {
        "field": "amount"
      }
    }
  }
}
```

### `B18` — Metabase card kết hợp `WHERE date BETWEEN` + `GROUP BY date, category`

```json
{
  "size": 0,
  "track_total_hits": true,
  "query": {
    "bool": {
      "filter": [
        {
          "bool": {
            "filter": [
              {
                "range": {
                  "ts": {
                    "gte": "1719766800000",
                    "format": "epoch_millis"
                  }
                }
              },
              {
                "range": {
                  "ts": {
                    "lt": "1727715600000",
                    "format": "epoch_millis"
                  }
                }
              }
            ]
          }
        }
      ]
    }
  },
  "aggs": {
    "groups": {
      "composite": {
        "size": 10000,
        "sources": [
          {
            "g0": {
              "terms": {
                "field": "category",
                "missing_bucket": true
              }
            }
          },
          {
            "g1": {
              "date_histogram": {
                "field": "ts",
                "calendar_interval": "day",
                "time_zone": "Asia/Ho_Chi_Minh",
                "missing_bucket": true
              }
            }
          }
        ]
      },
      "aggs": {
        "agg_1": {
          "sum": {
            "field": "amount"
          }
        },
        "agg_1_count": {
          "value_count": {
            "field": "amount"
          }
        }
      }
    }
  }
}
```

## Hạn chế và lưu ý triển khai

1. **Tuần bắt đầu Chủ nhật với IANA zone (`Asia/Ho_Chi_Minh`) vs fixed offset (`+07:00`):** vì tzdata của `Asia/Ho_Chi_Minh` có các chuyển đổi múi giờ trước năm 1975 nên `isFixedOffset()` trả `false`, đẩy sang Tier 2 (`RUNTIME TERMS AGG`) thay vì Tier 1 (`date_histogram` với `offset: "-1d"`). Nếu Metabase gửi `'+07:00'` (hoặc sau này tối ưu thêm rule cho mốc sau 1975), truy vấn sẽ đi được Tier 1 nhanh hơn đáng kể.
2. **Tổng hợp `BIGINT` (`SUM`, `MIN`, `MAX`):** giữ nguyên guard của connector (ES tính theo IEEE-754 `double`), nên `sum(qty)` vẫn fallback `LOCAL AGG (SCAN)` (`B20`). `COUNT`, `SUM(double/real)`, `AVG(numeric)`, `MIN/MAX(int/double/real)` đều được đẩy xuống.
3. **Cờ cấu hình bắt buộc cho Tier 2:** Tier 1 chỉ cần `aggregation_pushdown_enabled=true` (mặc định). Tier 2 (`quarter`, `week`, `day_of_week`, `hour`, tuần Chủ nhật IANA/DST) cần thêm `scalar_script_pushdown_enabled=true`.
4. **Giới hạn môi trường lab:** đo trên ES single-node `replica = 0`, dữ liệu 1.000.000 docs (ES 8: 68.6 MiB, ES 9: 31.9 MiB) nằm gọn trong OS page cache, request cache bị tắt, đi qua HTTP proxy; 3 mẫu lặp không đại diện cho p95/p99 trong môi trường cluster nhiều node tải đồng thời.
5. **Trùng lặp biên khi phân trang `composite` (`B09b`):** với ~17.544 bucket giờ (`> 10.000`), Trino tự phân trang bằng `after_key` qua 2 request HTTP (`reqs = 2`) và vẫn giữ `returned_hits = 0`.

## Phụ lục — Toàn bộ lệnh SQL sử dụng

### A. Bộ kiểm thử logic (`temporal_edge`, `L01..L46`)

| ID | Nhóm | Session TZ | SQL |
| --- | --- | --- | --- |
| `L01` | `tier1_date` | `UTC` | `SELECT date(ts) AS d, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_edge GROUP BY 1` |
| `L02` | `tier1_date` | `UTC` | `SELECT CAST(ts AS DATE) AS d, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_edge GROUP BY 1` |
| `L03` | `tier1_date` | `UTC` | `SELECT date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS d, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L04` | `tier1_date` | `UTC` | `SELECT date(ts AT TIME ZONE 'America/New_York') AS d, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L05` | `tier1_trunc` | `UTC` | `SELECT date_trunc('second', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L06` | `tier1_trunc` | `UTC` | `SELECT date_trunc('minute', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L07` | `tier1_trunc` | `UTC` | `SELECT date_trunc('hour', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L08` | `tier1_trunc` | `UTC` | `SELECT date_trunc('day', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L09` | `tier1_trunc` | `UTC` | `SELECT date_trunc('week', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L10` | `tier1_trunc` | `UTC` | `SELECT date_trunc('month', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L11` | `tier1_trunc` | `UTC` | `SELECT date_trunc('quarter', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L12` | `tier1_trunc` | `UTC` | `SELECT date_trunc('year', ts) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L13` | `tier1_tz` | `UTC` | `SELECT date_trunc('day', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L14` | `tier1_tz` | `UTC` | `SELECT date_trunc('week', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L15` | `tier1_tz` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L16` | `tier1_tz` | `UTC` | `SELECT date_trunc('day', ts AT TIME ZONE 'America/New_York') AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L17` | `tier1_tz` | `UTC` | `SELECT date_trunc('hour', ts AT TIME ZONE 'America/New_York') AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L18` | `tier1_sunday` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'UTC'))) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L18b` | `tier1_sunday` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE '+07:00'))) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L19` | `tier2_sunday_iana` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'Asia/Ho_Chi_Minh'))) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L20` | `tier2_sunday_dst` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'America/New_York'))) AS b, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L21` | `tier1_multi` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, category, count(*) AS c, round(sum(amount), 2) AS sa, min(amount) AS min_a, max(amount) AS max_a, round(avg(amount), 4) AS aa FROM temporal_edge GROUP BY 1, 2` |
| `L22` | `tier2_comp` | `UTC` | `SELECT quarter(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS q, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L23` | `tier2_comp` | `UTC` | `SELECT week(ts) AS w, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L24` | `tier2_comp` | `UTC` | `SELECT week_of_year(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS w, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L25` | `tier2_comp` | `UTC` | `SELECT day_of_week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS dow, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L26` | `tier2_comp` | `UTC` | `SELECT mod(day_of_week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh'), 7) + 1 AS dow, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L27` | `tier2_comp` | `UTC` | `SELECT year(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS y, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L28` | `tier2_comp` | `UTC` | `SELECT month(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS m, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L29` | `tier2_comp` | `UTC` | `SELECT day(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS d, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L30` | `tier2_comp` | `UTC` | `SELECT hour(ts AT TIME ZONE 'America/New_York') AS h, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L31` | `tier2_comp` | `UTC` | `SELECT minute(ts) AS mi, second(ts) AS s, count(*) AS c FROM temporal_edge GROUP BY 1, 2` |
| `L32` | `tier2_comp` | `UTC` | `SELECT quarter(ts AT TIME ZONE 'America/New_York') AS q, count(*) AS c FROM temporal_edge GROUP BY 1` |
| `L33` | `filter_range` | `UTC` | `SELECT count(*), round(sum(amount), 2) FROM temporal_edge WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = DATE '2025-01-01'` |
| `L34` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date(ts) BETWEEN DATE '2024-02-28' AND DATE '2024-03-01'` |
| `L35` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date(ts AT TIME ZONE 'America/New_York') = DATE '2024-03-10'` |
| `L36` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date(ts AT TIME ZONE 'America/New_York') = DATE '2024-11-03'` |
| `L37` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date_trunc('month', ts) = TIMESTAMP '2024-03-02 00:00:00'` |
| `L38` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date_trunc('month', ts) >= TIMESTAMP '2024-03-02 00:00:00'` |
| `L39` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE year(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = 2025` |
| `L40` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = DATE '2025-01-01' OR category = 'cat_c'` |
| `L41` | `filter_range` | `UTC` | `SELECT count(*) FROM temporal_edge WHERE date(ts) != DATE '2024-02-29'` |
| `L42` | `combined_tz` | `Asia/Ho_Chi_Minh` | `SELECT date_trunc('day', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c FROM temporal_edge WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') >= DATE '2024-12-30' GROUP BY 1` |
| `L43` | `non_utc_session` | `Asia/Ho_Chi_Minh` | `SELECT date(ts AT TIME ZONE 'UTC') AS d, count(*) AS c FROM temporal_edge WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = DATE '2025-01-01' GROUP BY 1` |
| `L44` | `scan_expr` | `UTC` | `SELECT id, date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS d, date_trunc('month', ts) AS m, quarter(ts) AS q, week(ts) AS w FROM temporal_edge WHERE id IN (1, 2, 6, 9, 10, 12, 13, 33, 35)` |
| `L45` | `decomposed_distinct` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(DISTINCT category) AS dc FROM temporal_edge GROUP BY 1` |
| `L46` | `fallback` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, sum(qty) AS sq FROM temporal_edge GROUP BY 1` |

### B. Bộ benchmark hiệu năng (`temporal_bench`, `B01..B20`)

| ID | Nhóm | Session TZ | SQL |
| --- | --- | --- | --- |
| `B01` | `tier1_date` | `UTC` | `SELECT date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS d, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B02` | `tier1_date` | `UTC` | `SELECT CAST(ts AS DATE) AS d, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B03` | `tier1_trunc` | `UTC` | `SELECT date_trunc('year', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B04` | `tier1_trunc` | `UTC` | `SELECT date_trunc('quarter', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B05` | `tier1_trunc` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B06` | `tier1_trunc` | `UTC` | `SELECT date_trunc('week', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B07` | `tier1_trunc` | `UTC` | `SELECT date_trunc('day', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B08` | `tier1_sunday` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE '+07:00'))) AS b, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B08b` | `tier2_sunday_iana` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'Asia/Ho_Chi_Minh'))) AS b, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B09` | `tier2_sunday_dst` | `UTC` | `SELECT date_add('day', -1, date_trunc('week', date_add('day', 1, ts AT TIME ZONE 'America/New_York'))) AS b, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B09b` | `tier1_trunc_paging` | `UTC` | `SELECT date_trunc('hour', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B10` | `tier1_multi` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, category, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1, 2` |
| `B11` | `tier2_comp` | `UTC` | `SELECT quarter(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS q, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench GROUP BY 1` |
| `B12` | `tier2_comp` | `UTC` | `SELECT week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS w, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B13` | `tier2_comp` | `UTC` | `SELECT mod(day_of_week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh'), 7) + 1 AS dow, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B14` | `tier2_comp` | `UTC` | `SELECT hour(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS h, count(*) AS c FROM temporal_bench GROUP BY 1` |
| `B15` | `filter_range` | `UTC` | `SELECT count(*), round(sum(amount), 2) FROM temporal_bench WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = DATE '2024-06-15'` |
| `B16` | `filter_range` | `UTC` | `SELECT count(*), round(sum(amount), 2) FROM temporal_bench WHERE date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') >= TIMESTAMP '2024-04-01 00:00:00 Asia/Ho_Chi_Minh' AND date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') < TIMESTAMP '2024-07-01 00:00:00 Asia/Ho_Chi_Minh'` |
| `B17` | `filter_range` | `UTC` | `SELECT count(*), round(sum(amount), 2) FROM temporal_bench WHERE year(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') = 2025` |
| `B18` | `combined` | `UTC` | `SELECT date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS d, category, count(*) AS c, round(sum(amount), 2) AS sa FROM temporal_bench WHERE date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh') BETWEEN DATE '2024-07-01' AND DATE '2024-09-30' GROUP BY 1, 2` |
| `B19` | `decomposed_distinct` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, count(DISTINCT category) AS dc FROM temporal_bench GROUP BY 1` |
| `B20` | `fallback` | `UTC` | `SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Ho_Chi_Minh') AS b, sum(qty) AS sq FROM temporal_bench GROUP BY 1` |

### C. Bằng chứng thô trên VM (`172.16.11.138`)

- `/opt/trino-temporal-bench/results/deployment.json` — thông tin máy chủ, container, image, ES version, SHA-256 JAR.
- `/opt/trino-temporal-bench/results/logic-results.json` — kết quả, oracle comparison, `EXPLAIN` snippet và DSL trace cho 94 lượt logic.
- `/opt/trino-temporal-bench/results/bench-es8.jsonl`, `bench-es9.jsonl` — toàn bộ 352 bản ghi thô từng lượt chạy.
- `/opt/trino-temporal-bench/results/bench-summary.json` — bảng tổng hợp median/min/max, CPU, payload, `EXPLAIN` và sample DSL.
- Script tái tạo: `/opt/trino-temporal-bench/recorder-proxy.py`, `/opt/trino-temporal-bench/seed-data.py`, `/opt/trino-temporal-bench/run-suite.py`.
