# Hiệu năng expression pushdown đến 10 triệu docs

[Bản tiếng Anh](EXPRESSION-SCALING-20261126.en.md)

**Cập nhật ngày 03/12/2026.** Sáu lỗi logic phát hiện khi review đã được sửa và kiểm thử lại trên ES8/ES9 với SCROLL/PIT. Số đo hiệu năng trong báo cáo thuộc artifact ngày 26/11/2026, trước các bản sửa này. Chưa đo lại ma trận hiệu năng 10 triệu docs sau sửa. Kết quả hồi quy mới nằm trong [tài liệu kiểm thử](../../plugin/trino-elasticsearch/TESTING-PUSHDOWN.vi.md#kiem-thu-lai-2026-12-03).

**Thời gian UTC:** `2026-11-26T10:13:07.296750+00:00` → `2026-11-26T14:25:24.423708+00:00`.

Đo 23 SQL đại diện, bảy cấu hình shard/docs, ES8.11.3 và ES9.5.6. Không chạy ES7. Kết quả giữa các bản được kiểm tra trước khi tính tỷ lệ tốc độ; đây không phải benchmark mọi overload.

## Phương pháp và môi trường

- Máy chủ: Intel(R) Xeon(R) CPU E5-2678 v3 @ 2.50GHz; 48 CPU logic. Kernel: `Linux proxmox 7.0.2-6-pve #1 SMP PREEMPT_DYNAMIC PMX 7.0.2-6 (2026-05-20T08:55Z) x86_64 GNU/Linux`.
- Ba bản Trino chạy SCROLL: master `2162c00`, production `b654ab6`, và code mới trong working tree của branch. Bản mới dùng cùng base image production, thay core/SPI/connector bằng artifact đã kiểm thử; version string vẫn có thể là `b654ab6`, nên phải dùng checksum để xác định build.
- Mỗi Trino: một node, 2 CPU, giới hạn RAM 4 GiB, heap 2 GiB. ES: một node, 4 CPU, RAM 6 GiB, heap 2 GiB; replica = 0. Tăng shard không có nghĩa tăng số node. Mỗi lúc chỉ chạy một backend và một SQL benchmark.
- Page size 5.000; decoder mặc định MATERIALIZED. Production và bản mới bật scalar/array script pushdown, full-text SAFE và tắt statistics; master dùng các thuộc tính tương thích với bản đó. Cấu hình catalog chính xác nằm trong source harness.
- Request timeout ES của cả ba bản và catalog PIT được đặt bằng nhau ở 2 phút cho toàn bộ ma trận chính thức. Đây là cấu hình lab; mặc định connector vẫn là 10 giây.
- Tăng shard: `(1;100k) → (4;100k) → (8;100k)`. Tăng docs: `(1;100k) → (1;1M) → (1;10M)`. Tăng cả hai: `(1;100k) → (4;1M) → (8;10M)`. Điểm gốc dùng chung; có bảy cấu hình riêng biệt. Số docs là tổng trong index.
- Nhánh chính thêm điều kiện index `cohort = 7`, chọn đúng 1% docs ở mọi mức. Cohort độc lập với giá trị hàm theo chu kỳ 100.000 docs. Oracle 1.000 docs được gán cohort 7; kết quả nhánh 1% nhân theo N/100.000, full-scan nhân theo N/1.000.
- Full-scan đối chứng gồm TRIG và PROJECTION ở `(1;100k)`, `(1;1M)`, `(1;10M)`, `(8;10M)`, so sánh production với code mới; projection đo thêm PIT. Master chỉ nằm trong nhánh 1%. Hai nhánh có bảng riêng.
- Mỗi nhóm có một warm-up và ba lượt đo; ba bản SCROLL của nhánh 1% xoay thứ tự để mỗi bản xuất hiện ở cả ba vị trí; hai bản full-scan luân phiên thứ tự. Năm SQL đại diện được đo thêm bằng PIT trên code mới ở cả bảy cấu hình.
- Chỉ số chính là thời gian wall phía client trên máy chủ test, từ gửi SQL đến nhận hết kết quả. Bảng dùng trung vị [min–max], đơn vị ms. Ba mẫu không đủ để suy ra p95/p99 hay ý nghĩa thống kê.
- Cả ba bản đi qua cùng recorder proxy; thời gian bao gồm chi phí proxy, không đại diện kết nối ES trực tiếp. Request cache của index bị tắt; có warm-up cho query cache/JIT/OS cache, không xóa cache toàn cluster. Warm-up không bảo đảm mọi trang dữ liệu tiếp tục nằm trong RAM ở mức 10 triệu docs.
- CPU Trino là execution CPU, không gồm planning CPU. CPU ES là chênh lệch bộ đếm cgroup `usage_usec` của container test trong cửa sổ truy vấn, có thể gồm GC/tác vụ nền. Tổng `took` của các request không phải wall time hay CPU.
- `returned_hits` là số hit chuyển về, kể cả runtime fields khi không trả `_source`; `source_documents` chỉ đếm hit có `_source`. Byte là payload HTTP search/count, không gồm toàn bộ TCP hay request metadata. COUNT remote trả 0 hit vẫn có thể xét dữ liệu.
- Fixture có chu kỳ 1.000 cho số/JSON/ngày/binary/NULL, cohort luân phiên từng block 1.000 docs, cùng token duy nhất cho mỗi doc. Từ điển token tăng theo số docs, không chỉ lặp một tập term nhỏ. Mảng có 2–3 phần tử. Oracle tắt pushdown ở cả ba bản phải trùng nhau; count/sum tại quy mô lớn được suy ra từ chu kỳ và đối chiếu ở mọi lượt.

**Tính đúng:** 4,304 / 4,304 lượt SQL đúng kết quả (1,076 warm-up; 3,228 lượt đo).

### Các phát hiện trước khi chốt phép đo

- Lượt thử đầu với timeout mặc định dừng sau 1,823 SQL thành công. Full-scan TRIG 10 triệu docs của bản mới gặp timeout 10 giây; recorder nhận HTTP 200 từ ES với `took=10444 ms` sau đó. Toàn bộ lượt thử đầu được giữ trong raw evidence nhưng loại khỏi các bảng latency. Cả ba Trino được khởi động lại với timeout 2 phút và chạy lại toàn bộ bảy cấu hình trên ES8/ES9. Số đo hoàn tất dưới đây không chứng minh cấu hình mặc định chịu được mọi spike latency.
- Plan thực tế cho thấy builtin `date_parse` trả `timestamp(3)`. Nhánh dịch đã được sửa để giữ đúng đơn vị millisecond/microsecond theo precision; artifact đo được đóng gói sau sửa. Lượt kiểm tra tập trung có 396 test: 391 pass, năm benchmark skip, không lỗi; CI cục bộ và Error Prone cũng đạt.
- `CASE` dạng IR `Match` vẫn xử lý local trong ca `CASE`; ca `SEARCHED_CASE` đo riêng dạng CASE có điều kiện. `TRY_PROJECTION` cũng còn local do quy tắc projection của engine chặn TRY không xác định; TRY trong filter được đo riêng. Bảng và CSV giữ cả các ca fallback, không coi mọi biểu thức đều đã pushdown.
- Trong pilot, EXPLAIN một biểu thức AND tổ hợp extract/split/replace làm master `2162c00` thoát với `Java heap space` (exit 3); từng hàm riêng lập plan thành công. Bộ chính thức đo ba SQL độc lập. Pilot lỗi được giữ riêng, không trộn vào latency hay tuyên bố baseline đã được sửa.

### Cách đọc đường thực thi

- **Trino kiểm tra lại**: ES lọc sơ bộ rồi gửi các dòng có thể khớp về Trino. Trino tiếp tục áp dụng điều kiện SQL còn cần kiểm tra để quyết định giữ hay loại từng dòng.
- `SCRIPT EXACT`: script ES thực thi trọn điều kiện; `ES lọc bằng script → Trino kiểm tra lại`: ES dùng script lọc sơ bộ, Trino kiểm tra điều kiện SQL trên các dòng được gửi về.
- Khi điều kiện được thực thi chính xác ở ES, SQL `count(*)` có thể dùng đường remote COUNT đã có. Tỷ lệ wall time bao gồm việc giảm paging/materialization và công việc tại Trino; không chỉ đo chi phí tính một hàm.
- `NATIVE REGEXP`: truy vấn regexp của Lucene; `Lucene lọc bằng regex → Trino kiểm tra lại` nghĩa là Trino vẫn áp dụng regex SQL gốc để chốt kết quả.
- `RUNTIME PROJECT`: ES tính giá trị mỗi doc qua runtime field, Trino vẫn thực hiện SUM.
- `INDEX + LOCAL FILTER/PROJECT`: điều kiện cohort dùng index, phần biểu thức vẫn chạy tại Trino.
- `ES lọc bằng index → ES tính COUNT`: áp dụng cho ca đối chứng `NATIVE`. ES dùng bộ lọc `term`/`range` để tìm các dòng khớp và trả số đếm; Trino chỉ nhận số đếm.

## ES8 — Nhánh index 1%, 8 shard / 10 triệu docs

| SQL | master ms | production ms | Mới ms | production / candidate | Hit về Trino: production → mới | Đường thực thi mới |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| `NATIVE` — Đối chứng range dùng index | 350.3 [346.8–354.2] | 122.2 [118.9–126.8] | 126.5 [120.6–128.3] | 0.97× | 0 → 0 | ES lọc bằng index → ES tính COUNT |
| `TRIG` — sin/cos | 1620.5 [1574.6–1676.9] | 1326.2 [1294.5–1327.0] | 139.0 [136.6–140.0] | 9.54× | 100,000 → 0 | SCRIPT EXACT |
| `LOG` — Logarithm | 1436.2 [1386.5–1449.7] | 1143.3 [1121.2–1205.6] | 140.9 [140.2–455.9] | 8.12× | 100,000 → 0 | SCRIPT EXACT |
| `BITWISE` — Tổ hợp bitwise | 1386.2 [1373.7–1409.3] | 1149.2 [1110.6–1161.7] | 135.6 [126.3–137.4] | 8.47× | 100,000 → 0 | SCRIPT EXACT |
| `BITCOUNT` — Dịch bit và bit_count | 1664.9 [1478.1–1994.6] | 1240.4 [1202.5–1362.6] | 585.5 [539.6–645.5] | 2.12× | 100,000 → 27,800 | ES lọc bằng script → Trino kiểm tra lại |
| `CAST` — TRY_CAST từ VARCHAR | 1737.0 [1486.2–1892.7] | 1160.0 [1127.5–1242.7] | 148.5 [139.9–991.0] | 7.81× | 100,000 → 0 | SCRIPT EXACT |
| `TRY` — TRY với phép chia số nguyên | 1487.9 [1373.0–1593.3] | 1194.1 [1076.5–1202.8] | 138.1 [136.6–144.1] | 8.64× | 100,000 → 0 | SCRIPT EXACT |
| `CASE` — CASE đơn / Match còn local | 1444.5 [1393.5–2444.8] | 1130.5 [1126.3–1144.3] | 1133.0 [1120.0–1145.1] | 1.00× | 100,000 → 100,000 | INDEX + LOCAL FILTER |
| `SEARCHED_CASE` — CASE có điều kiện và TRY đánh giá lười | 1540.5 [1333.8–1558.9] | 1220.1 [1141.3–1263.2] | 131.9 [130.9–132.2] | 9.25× | 100,000 → 0 | SCRIPT EXACT |
| `MULTI` — Nhiều cột scalar | 1628.2 [1613.0–1669.0] | 1384.8 [1301.0–1392.4] | 138.3 [136.0–146.6] | 10.01× | 100,000 → 0 | SCRIPT EXACT |
| `BINARY` — Cột binary đọc từ source | 1539.8 [1405.7–1927.1] | 1256.9 [1140.9–1382.4] | 808.8 [767.9–940.8] | 1.55× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `CODEC` — UTF8 và base64 | 1601.3 [1569.0–1620.6] | 1300.7 [1288.0–1324.8] | 338.6 [330.9–359.3] | 3.84× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `JSON` — Trích scalar từ JSON phẳng | 1607.4 [1421.0–1632.5] | 1267.7 [1267.2–1290.6] | 359.8 [346.4–361.7] | 3.52× | 100,000 → 1,200 | ES lọc bằng script → Trino kiểm tra lại |
| `PARSE` — date_parse với format cố định | 1498.3 [1435.9–1548.3] | 1121.4 [1097.5–1197.1] | 371.1 [364.3–379.3] | 3.02× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `FORMAT` — Định dạng timestamp có mapping | 1971.3 [1898.2–2024.4] | 1643.6 [1512.1–1707.9] | 355.7 [350.8–361.0] | 4.62× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `ZONE` — Parse và format múi giờ offset | 1669.7 [1625.8–2743.3] | 1372.2 [1275.7–1411.8] | 516.9 [450.6–1093.9] | 2.65× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `REGEXP` — Regex có nhóm với từ điển term tăng dần | 1430.4 [1379.6–1617.0] | 1185.3 [1082.0–1188.6] | 347.3 [318.8–352.7] | 3.41× | 100,000 → 700 | Lucene lọc bằng regex → Trino kiểm tra lại |
| `ARRAY_REGEX` — Regex trong lambda mảng | 1551.6 [1447.8–1620.1] | 1210.9 [1203.2–1212.6] | 243.7 [238.3–255.4] | 4.97× | 100,000 → 0 | NATIVE REGEXP |
| `REGEX_EXTRACT` — regexp_extract với mẫu literal | 1480.0 [1445.4–1585.3] | 1209.6 [1175.2–1326.3] | 134.4 [129.9–135.8] | 9.00× | 100,000 → 0 | SCRIPT EXACT |
| `REGEX_SPLIT` — regexp_split/cardinality với mẫu literal | 1550.4 [1515.5–1650.0] | 1334.7 [1232.4–1349.7] | 326.5 [316.8–327.9] | 4.09× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `REGEX_REPLACE` — regexp_replace với mẫu literal | 1605.3 [1569.8–1850.6] | 1265.8 [1201.1–1339.3] | 304.9 [304.5–321.1] | 4.15× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `PROJECTION` — Projection tính math/bitwise | 1641.3 [1619.2–1712.1] | 1395.6 [1342.0–1412.3] | 1068.8 [1038.3–1168.1] | 1.31× | 100,000 → 100,000 | RUNTIME PROJECT |
| `TRY_PROJECTION` — Projection tính TRY | 1636.1 [1401.3–1657.7] | 1250.7 [1178.2–1270.1] | 1227.9 [1198.2–1290.5] | 1.02× | 100,000 → 100,000 | INDEX + LOCAL PROJECT |

Trung vị bản mới thấp hơn production ở 21/23 ca, cao hơn ở 2/23 ca. Tỷ lệ > 1 nghĩa là bản mới nhanh hơn trong phép đo này; không khẳng định mọi workload đều nhanh hơn.

### Xu hướng code mới theo ba hướng tăng tải

| SQL | Tăng shard ms | Tăng docs ms | Tăng cả hai ms |
| --- | ---: | ---: | ---: |
| `NATIVE` | 134.5 (1.03×) → 125.7 (1.02×) → 124.8 (0.95×) | 134.5 (1.03×) → 117.9 (1.03×) → 119.7 (1.04×) | 134.5 (1.03×) → 115.4 (1.05×) → 126.5 (0.97×) |
| `TRIG` | 142.0 (2.01×) → 134.2 (1.57×) → 127.9 (2.34×) | 142.0 (2.01×) → 129.3 (4.47×) → 199.9 (16.22×) | 142.0 (2.01×) → 122.4 (2.37×) → 139.0 (9.54×) |
| `LOG` | 133.9 (2.16×) → 133.8 (1.57×) → 124.5 (2.50×) | 133.9 (2.16×) → 134.4 (3.73×) → 199.7 (16.36×) | 133.9 (2.16×) → 126.8 (2.13×) → 140.9 (8.12×) |
| `BITWISE` | 139.7 (2.15×) → 134.9 (1.46×) → 126.9 (2.28×) | 139.7 (2.15×) → 134.6 (3.84×) → 218.2 (14.08×) | 139.7 (2.15×) → 122.5 (2.35×) → 135.6 (8.47×) |
| `BITCOUNT` | 269.8 (1.11×) → 208.9 (0.95×) → 297.5 (0.97×) | 269.8 (1.11×) → 329.9 (1.54×) → 1211.8 (2.46×) | 269.8 (1.11×) → 234.6 (1.13×) → 585.5 (2.12×) |
| `CAST` | 132.1 (2.10×) → 125.5 (1.58×) → 124.1 (2.30×) | 132.1 (2.10×) → 131.7 (4.13×) → 204.9 (15.70×) | 132.1 (2.10×) → 120.9 (2.18×) → 148.5 (7.81×) |
| `TRY` | 139.7 (2.06×) → 138.3 (1.42×) → 130.7 (2.20×) | 139.7 (2.06×) → 125.3 (3.98×) → 183.8 (16.66×) | 139.7 (2.06×) → 125.4 (2.14×) → 138.1 (8.64×) |
| `CASE` | 286.3 (0.98×) → 211.8 (0.92×) → 306.2 (0.92×) | 286.3 (0.98×) → 518.9 (0.97×) → 3045.3 (1.06×) | 286.3 (0.98×) → 288.3 (0.98×) → 1133.0 (1.00×) |
| `SEARCHED_CASE` | 136.1 (1.92×) → 128.9 (1.52×) → 121.5 (2.32×) | 136.1 (1.92×) → 130.2 (3.91×) → 182.7 (16.57×) | 136.1 (1.92×) → 118.6 (2.17×) → 131.9 (9.25×) |
| `MULTI` | 135.2 (2.01×) → 131.9 (1.49×) → 122.5 (2.45×) | 135.2 (2.01×) → 128.9 (4.17×) → 188.0 (17.13×) | 135.2 (2.01×) → 119.8 (2.27×) → 138.3 (10.01×) |
| `BINARY` | 313.4 (0.86×) → 251.5 (0.77×) → 341.7 (0.85×) | 313.4 (0.86×) → 368.5 (1.38×) → 1546.5 (1.98×) | 313.4 (0.86×) → 253.1 (1.12×) → 808.8 (1.55×) |
| `CODEC` | 284.2 (0.97×) → 242.1 (0.90×) → 338.3 (0.85×) | 284.2 (0.97×) → 249.2 (2.04×) → 378.6 (8.41×) | 284.2 (0.97×) → 188.4 (1.48×) → 338.6 (3.84×) |
| `JSON` | 256.9 (1.06×) → 248.6 (0.78×) → 371.7 (0.78×) | 256.9 (1.06×) → 265.0 (2.05×) → 472.4 (6.90×) | 256.9 (1.06×) → 201.7 (1.44×) → 359.8 (3.52×) |
| `PARSE` | 268.8 (1.01×) → 235.2 (0.83×) → 327.2 (0.89×) | 268.8 (1.01×) → 270.8 (1.86×) → 563.0 (5.48×) | 268.8 (1.01×) → 196.5 (1.36×) → 371.1 (3.02×) |
| `FORMAT` | 265.6 (1.09×) → 238.7 (0.89×) → 339.0 (0.87×) | 265.6 (1.09×) → 265.0 (2.20×) → 474.8 (8.73×) | 265.6 (1.09×) → 192.7 (1.64×) → 355.7 (4.62×) |
| `ZONE` | 257.8 (1.06×) → 245.3 (0.79×) → 332.5 (0.87×) | 257.8 (1.06×) → 309.2 (1.78×) → 892.9 (3.88×) | 257.8 (1.06×) → 211.1 (1.34×) → 516.9 (2.65×) |
| `REGEXP` | 286.6 (0.95×) → 243.5 (0.82×) → 346.1 (0.83×) | 286.6 (0.95×) → 239.0 (2.22×) → 288.1 (11.02×) | 286.6 (0.95×) → 188.8 (1.51×) → 347.3 (3.41×) |
| `ARRAY_REGEX` | 140.0 (2.03×) → 128.6 (1.58×) → 123.8 (2.32×) | 140.0 (2.03×) → 155.7 (3.22×) → 468.5 (7.10×) | 140.0 (2.03×) → 135.0 (2.16×) → 243.7 (4.97×) |
| `REGEX_EXTRACT` | 137.9 (1.98×) → 127.0 (1.55×) → 125.3 (2.28×) | 137.9 (1.98×) → 128.5 (4.04×) → 167.6 (18.28×) | 137.9 (1.98×) → 126.1 (2.27×) → 134.4 (9.00×) |
| `REGEX_SPLIT` | 305.1 (0.92×) → 236.9 (0.82×) → 322.0 (0.91×) | 305.1 (0.92×) → 253.3 (2.17×) → 412.8 (8.00×) | 305.1 (0.92×) → 195.5 (1.42×) → 326.5 (4.09×) |
| `REGEX_REPLACE` | 287.4 (0.95×) → 193.4 (1.01×) → 328.5 (0.86×) | 287.4 (0.95×) → 251.6 (2.02×) → 357.8 (8.75×) | 287.4 (0.95×) → 193.6 (1.37×) → 304.9 (4.15×) |
| `PROJECTION` | 270.3 (0.98×) → 191.2 (1.00×) → 283.2 (1.01×) | 270.3 (0.98×) → 456.6 (1.19×) → 2573.1 (1.34×) | 270.3 (0.98×) → 256.3 (1.03×) → 1068.8 (1.31×) |
| `TRY_PROJECTION` | 260.2 (0.96×) → 189.6 (0.98×) → 272.2 (1.02×) | 260.2 (0.96×) → 495.0 (1.00×) → 3163.3 (0.97×) | 260.2 (0.96×) → 253.4 (1.11×) → 1227.9 (1.02×) |

Mỗi điểm là trung vị code mới theo ms; trong ngoặc là tỷ lệ latency production/code mới tại cùng mức.

### PIT của code mới ở mức cuối

| SQL | SCROLL ms | PIT ms | SCROLL / PIT |
| --- | ---: | ---: | ---: |
| `NATIVE` | 126.5 [120.6–128.3] | 121.6 [119.9–121.8] | 1.04× |
| `TRIG` | 139.0 [136.6–140.0] | 172.5 [138.6–180.6] | 0.81× |
| `JSON` | 359.8 [346.4–361.7] | 466.6 [444.9–484.9] | 0.77× |
| `REGEXP` | 347.3 [318.8–352.7] | 434.5 [382.3–442.7] | 0.80× |
| `PROJECTION` | 1068.8 [1038.3–1168.1] | 1179.9 [1095.3–1268.4] | 0.91× |

COUNT được thực thi remote có thể đi đường size=0 ở cả hai catalog; chênh lệch các ca đó không chứng minh PIT paging nhanh hơn.

### Full-scan đối chứng, không có điều kiện cohort

| SQL | Shards / docs | production ms | Mới SCROLL ms | Mới PIT ms |
| --- | ---: | ---: | ---: | ---: |
| `TRIG` | 1 / 100,000 | 2207.9 [2206.3–2219.7] | 172.3 [165.1–209.7] | — |
| `PROJECTION` | 1 / 100,000 | 2483.6 [2358.3–2494.3] | 1549.5 [1523.4–1796.6] | 1748.9 [1718.0–1758.0] |
| `TRIG` | 1 / 1,000,000 | 18870.2 [18861.6–19618.8] | 505.5 [478.6–522.4] | — |
| `PROJECTION` | 1 / 1,000,000 | 19362.1 [19031.5–20081.8] | 11510.8 [11382.3–11942.6] | 16895.3 [16404.1–17842.0] |
| `TRIG` | 1 / 10,000,000 | 182959.0 [181620.0–184573.7] | 4220.9 [4000.9–5646.0] | — |
| `PROJECTION` | 1 / 10,000,000 | 190426.1 [188426.4–190426.4] | 112685.3 [112074.7–117452.0] | 546553.5 [545916.8–547562.5] |
| `TRIG` | 8 / 10,000,000 | 76305.8 [73661.6–81718.7] | 1329.3 [1248.4–2820.6] | — |
| `PROJECTION` | 8 / 10,000,000 | 76472.9 [75293.9–78779.2] | 50315.4 [49712.2–52339.3] | 65654.1 [64554.8–66024.3] |

### CPU và dữ liệu truyền ở full-scan mức cuối

| Shards | SQL / bản | Trino CPU ms | ES CPU ms | Hit về Trino | Phản hồi MiB |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | `TRIG` / internal | 26,980.0 | 121,147.9 | 10,000,000 | 1,198.67 |
| 1 | `TRIG` / current | 1.0 | 4,072.9 | 0 | 0.00 |
| 1 | `PROJECTION` / internal | 30,390.0 | 122,099.4 | 10,000,000 | 1,273.16 |
| 1 | `PROJECTION` / current | 19,930.0 | 55,638.8 | 10,000,000 | 1,834.52 |
| 1 | `PROJECTION` / current_pit | 20,800.0 | 483,990.7 | 10,000,000 | 1,834.59 |
| 8 | `TRIG` / internal | 34,500.0 | 165,033.6 | 10,000,000 | 1,191.25 |
| 8 | `TRIG` / current | 1.0 | 4,320.0 | 0 | 0.00 |
| 8 | `PROJECTION` / internal | 39,260.0 | 162,376.0 | 10,000,000 | 1,265.74 |
| 8 | `PROJECTION` / current | 22,210.0 | 60,928.6 | 10,000,000 | 1,827.10 |
| 8 | `PROJECTION` / current_pit | 22,330.0 | 126,676.3 | 10,000,000 | 1,827.17 |

Ở full-scan 8 shard / 10M docs, tỷ lệ latency production/candidate là 57.40× cho TRIG và 1.52× cho PROJECTION. Projection vẫn chuyển một giá trị tính toán cho mỗi doc; pushdown biểu thức không đồng nghĩa pushdown SUM. CPU ES phản ánh phần công việc chuyển sang ES và tác vụ nền trong cửa sổ đo.

Giữ 1 shard và tăng full-scan PROJECTION từ 1M lên 10M docs: PIT tăng từ 16,895.3 lên 546,553.5 ms (32.35× latency); SCROLL từ 11,510.8 lên 112,685.3 ms (9.79×). Đây là số đo trên một node; raw evidence giữ DSL paging và tổng số request để kiểm tra.

## ES9 — Nhánh index 1%, 8 shard / 10 triệu docs

| SQL | master ms | production ms | Mới ms | production / candidate | Hit về Trino: production → mới | Đường thực thi mới |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| `NATIVE` — Đối chứng range dùng index | 336.5 [333.5–342.5] | 114.5 [113.4–116.9] | 114.5 [113.2–115.2] | 1.00× | 0 → 0 | ES lọc bằng index → ES tính COUNT |
| `TRIG` — sin/cos | 1815.6 [1440.5–2213.1] | 1322.4 [1152.9–1361.1] | 138.5 [127.9–3167.6] | 9.55× | 100,000 → 0 | SCRIPT EXACT |
| `LOG` — Logarithm | 1366.8 [1364.2–1382.4] | 1063.2 [1061.8–1123.5] | 138.5 [135.1–139.4] | 7.68× | 100,000 → 0 | SCRIPT EXACT |
| `BITWISE` — Tổ hợp bitwise | 1371.9 [1361.3–1441.9] | 1071.1 [1043.8–1085.3] | 122.9 [120.4–125.5] | 8.71× | 100,000 → 0 | SCRIPT EXACT |
| `BITCOUNT` — Dịch bit và bit_count | 1436.2 [1353.7–1447.2] | 1069.9 [1051.3–1132.8] | 550.3 [526.6–562.7] | 1.94× | 100,000 → 27,800 | ES lọc bằng script → Trino kiểm tra lại |
| `CAST` — TRY_CAST từ VARCHAR | 1348.9 [1338.8–1358.4] | 1107.4 [1040.6–1161.9] | 133.3 [133.1–134.5] | 8.31× | 100,000 → 0 | SCRIPT EXACT |
| `TRY` — TRY với phép chia số nguyên | 1360.5 [1331.8–1432.2] | 1025.3 [1019.1–1125.1] | 126.7 [126.6–131.1] | 8.09× | 100,000 → 0 | SCRIPT EXACT |
| `CASE` — CASE đơn / Match còn local | 1345.1 [1338.4–1439.1] | 1105.7 [1063.5–1128.4] | 1062.3 [1056.2–1123.4] | 1.04× | 100,000 → 100,000 | INDEX + LOCAL FILTER |
| `SEARCHED_CASE` — CASE có điều kiện và TRY đánh giá lười | 1426.0 [1367.9–1437.4] | 1111.6 [1098.5–1138.1] | 135.6 [123.6–137.3] | 8.20× | 100,000 → 0 | SCRIPT EXACT |
| `MULTI` — Nhiều cột scalar | 1440.1 [1426.4–1467.0] | 1159.3 [1080.5–1178.1] | 129.3 [125.7–134.8] | 8.97× | 100,000 → 0 | SCRIPT EXACT |
| `BINARY` — Cột binary đọc từ source | 1368.9 [1337.8–1409.9] | 1028.3 [1024.1–1101.6] | 607.4 [579.4–619.1] | 1.69× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `CODEC` — UTF8 và base64 | 1398.1 [1336.1–1440.3] | 1042.1 [1038.7–1121.3] | 313.3 [308.5–314.4] | 3.33× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `JSON` — Trích scalar từ JSON phẳng | 1514.8 [1442.4–1530.2] | 1205.5 [1144.6–1288.9] | 349.8 [344.9–367.9] | 3.45× | 100,000 → 1,200 | ES lọc bằng script → Trino kiểm tra lại |
| `PARSE` — date_parse với format cố định | 1375.6 [1367.0–1478.8] | 1071.6 [1043.6–1078.0] | 360.6 [349.1–374.9] | 2.97× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `FORMAT` — Định dạng timestamp có mapping | 1876.3 [1828.9–1936.4] | 1354.3 [1321.4–1440.3] | 342.4 [327.9–350.1] | 3.96× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `ZONE` — Parse và format múi giờ offset | 1496.3 [1421.1–1558.9] | 1196.5 [1155.7–1201.4] | 467.0 [439.3–585.5] | 2.56× | 100,000 → 1,000 | ES lọc bằng script → Trino kiểm tra lại |
| `REGEXP` — Regex có nhóm với từ điển term tăng dần | 1368.5 [1340.8–1402.8] | 1068.4 [1058.4–1219.2] | 309.1 [307.7–317.7] | 3.46× | 100,000 → 700 | Lucene lọc bằng regex → Trino kiểm tra lại |
| `ARRAY_REGEX` — Regex trong lambda mảng | 1503.8 [1458.6–1544.6] | 1270.6 [1173.0–1340.3] | 223.6 [212.1–226.2] | 5.68× | 100,000 → 0 | NATIVE REGEXP |
| `REGEX_EXTRACT` — regexp_extract với mẫu literal | 1454.5 [1364.2–1497.6] | 1098.2 [1088.3–1191.7] | 121.8 [121.1–128.4] | 9.02× | 100,000 → 0 | SCRIPT EXACT |
| `REGEX_SPLIT` — regexp_split/cardinality với mẫu literal | 1453.9 [1337.9–1478.5] | 1157.5 [1121.8–1211.0] | 322.5 [308.3–325.3] | 3.59× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `REGEX_REPLACE` — regexp_replace với mẫu literal | 1481.0 [1426.9–1483.2] | 1129.3 [1088.1–1236.4] | 310.5 [302.3–313.2] | 3.64× | 100,000 → 900 | ES lọc bằng script → Trino kiểm tra lại |
| `PROJECTION` — Projection tính math/bitwise | 1472.9 [1432.3–1487.3] | 1139.4 [1137.0–1186.5] | 1063.1 [1013.1–1131.7] | 1.07× | 100,000 → 100,000 | RUNTIME PROJECT |
| `TRY_PROJECTION` — Projection tính TRY | 1384.4 [1294.9–1471.6] | 1103.7 [1078.5–1109.9] | 1105.6 [1067.1–1153.2] | 1.00× | 100,000 → 100,000 | INDEX + LOCAL PROJECT |

Trung vị bản mới thấp hơn production ở 21/23 ca, cao hơn ở 2/23 ca. Tỷ lệ > 1 nghĩa là bản mới nhanh hơn trong phép đo này; không khẳng định mọi workload đều nhanh hơn.

### Xu hướng code mới theo ba hướng tăng tải

| SQL | Tăng shard ms | Tăng docs ms | Tăng cả hai ms |
| --- | ---: | ---: | ---: |
| `NATIVE` | 122.2 (1.01×) → 118.4 (0.99×) → 112.2 (1.08×) | 122.2 (1.01×) → 112.2 (1.03×) → 116.9 (1.00×) | 122.2 (1.01×) → 115.1 (0.97×) → 114.5 (1.00×) |
| `TRIG` | 127.8 (2.01×) → 118.8 (1.53×) → 116.6 (2.37×) | 127.8 (2.01×) → 116.7 (4.14×) → 134.5 (22.25×) | 127.8 (2.01×) → 120.8 (2.32×) → 138.5 (9.55×) |
| `LOG` | 132.1 (1.99×) → 124.7 (1.51×) → 119.7 (2.39×) | 132.1 (1.99×) → 117.4 (4.08×) → 164.4 (18.19×) | 132.1 (1.99×) → 117.5 (2.43×) → 138.5 (7.68×) |
| `BITWISE` | 124.5 (2.22×) → 123.7 (1.57×) → 118.6 (2.33×) | 124.5 (2.22×) → 117.9 (3.90×) → 139.2 (21.01×) | 124.5 (2.22×) → 116.6 (2.30×) → 122.9 (8.71×) |
| `BITCOUNT` | 246.2 (1.02×) → 200.0 (0.92×) → 290.8 (0.95×) | 246.2 (1.02×) → 303.5 (1.58×) → 1067.9 (2.64×) | 246.2 (1.02×) → 208.6 (1.23×) → 550.3 (1.94×) |
| `CAST` | 127.2 (2.09×) → 121.2 (1.61×) → 117.7 (2.38×) | 127.2 (2.09×) → 121.7 (4.32×) → 153.0 (20.02×) | 127.2 (2.09×) → 122.1 (2.23×) → 133.3 (8.31×) |
| `TRY` | 124.5 (2.03×) → 120.1 (1.58×) → 117.1 (2.36×) | 124.5 (2.03×) → 118.0 (3.94×) → 137.8 (21.35×) | 124.5 (2.03×) → 118.9 (2.23×) → 126.7 (8.09×) |
| `CASE` | 256.9 (0.99×) → 184.9 (1.03×) → 277.5 (1.00×) | 256.9 (0.99×) → 513.2 (0.90×) → 2858.0 (1.01×) | 256.9 (0.99×) → 272.6 (0.95×) → 1062.3 (1.04×) |
| `SEARCHED_CASE` | 126.7 (1.95×) → 118.7 (1.62×) → 118.5 (2.36×) | 126.7 (1.95×) → 121.9 (3.89×) → 132.9 (21.43×) | 126.7 (1.95×) → 124.1 (2.13×) → 135.6 (8.20×) |
| `MULTI` | 123.6 (2.03×) → 124.4 (1.55×) → 116.7 (2.35×) | 123.6 (2.03×) → 120.8 (4.03×) → 148.6 (20.91×) | 123.6 (2.03×) → 185.0 (1.51×) → 129.3 (8.97×) |
| `BINARY` | 304.7 (0.85×) → 233.5 (0.78×) → 342.3 (0.83×) | 304.7 (0.85×) → 344.5 (1.35×) → 1419.1 (2.02×) | 304.7 (0.85×) → 242.3 (1.22×) → 607.4 (1.69×) |
| `CODEC` | 280.6 (0.90×) → 224.3 (0.80×) → 353.6 (0.77×) | 280.6 (0.90×) → 238.3 (2.12×) → 364.4 (7.48×) | 280.6 (0.90×) → 194.2 (1.41×) → 313.3 (3.33×) |
| `JSON` | 238.8 (1.07×) → 229.8 (0.79×) → 354.5 (0.78×) | 238.8 (1.07×) → 258.1 (1.97×) → 489.1 (6.23×) | 238.8 (1.07×) → 188.0 (1.44×) → 349.8 (3.45×) |
| `PARSE` | 252.4 (1.01×) → 224.8 (0.81×) → 357.5 (0.77×) | 252.4 (1.01×) → 261.8 (1.82×) → 498.2 (5.86×) | 252.4 (1.01×) → 190.7 (1.40×) → 360.6 (2.97×) |
| `FORMAT` | 240.5 (1.08×) → 181.6 (1.02×) → 318.1 (0.89×) | 240.5 (1.08×) → 248.2 (2.18×) → 442.1 (8.82×) | 240.5 (1.08×) → 184.2 (1.53×) → 342.4 (3.96×) |
| `ZONE` | 248.9 (1.04×) → 227.7 (0.81×) → 360.5 (0.77×) | 248.9 (1.04×) → 288.0 (1.85×) → 808.4 (4.01×) | 248.9 (1.04×) → 202.5 (1.36×) → 467.0 (2.56×) |
| `REGEXP` | 274.5 (0.93×) → 235.0 (0.78×) → 370.1 (0.75×) | 274.5 (0.93×) → 227.7 (2.05×) → 320.7 (8.87×) | 274.5 (0.93×) → 184.2 (1.41×) → 309.1 (3.46×) |
| `ARRAY_REGEX` | 127.3 (1.99×) → 123.1 (1.50×) → 123.1 (2.28×) | 127.3 (1.99×) → 130.8 (4.03×) → 239.5 (12.96×) | 127.3 (1.99×) → 128.8 (2.11×) → 223.6 (5.68×) |
| `REGEX_EXTRACT` | 122.5 (2.08×) → 119.4 (1.54×) → 118.0 (2.40×) | 122.5 (2.08×) → 116.8 (4.04×) → 138.2 (21.22×) | 122.5 (2.08×) → 115.5 (2.29×) → 121.8 (9.02×) |
| `REGEX_SPLIT` | 281.3 (0.98×) → 222.9 (0.82×) → 358.5 (0.77×) | 281.3 (0.98×) → 233.0 (2.15×) → 348.4 (8.65×) | 281.3 (0.98×) → 182.4 (1.46×) → 322.5 (3.59×) |
| `REGEX_REPLACE` | 279.7 (0.89×) → 224.2 (0.79×) → 308.4 (0.88×) | 279.7 (0.89×) → 232.3 (1.97×) → 529.6 (6.00×) | 279.7 (0.89×) → 181.2 (1.45×) → 310.5 (3.64×) |
| `PROJECTION` | 239.3 (1.12×) → 178.8 (1.02×) → 286.6 (0.97×) | 239.3 (1.12×) → 435.4 (1.10×) → 2607.9 (1.16×) | 239.3 (1.12×) → 262.5 (0.99×) → 1063.1 (1.07×) |
| `TRY_PROJECTION` | 243.6 (0.98×) → 177.4 (1.03×) → 275.2 (1.04×) | 243.6 (0.98×) → 454.9 (1.04×) → 2877.4 (0.98×) | 243.6 (0.98×) → 262.0 (0.97×) → 1105.6 (1.00×) |

Mỗi điểm là trung vị code mới theo ms; trong ngoặc là tỷ lệ latency production/code mới tại cùng mức.

### PIT của code mới ở mức cuối

| SQL | SCROLL ms | PIT ms | SCROLL / PIT |
| --- | ---: | ---: | ---: |
| `NATIVE` | 114.5 [113.2–115.2] | 153.5 [112.0–164.6] | 0.75× |
| `TRIG` | 138.5 [127.9–3167.6] | 167.5 [125.1–433.6] | 0.83× |
| `JSON` | 349.8 [344.9–367.9] | 475.6 [438.1–483.9] | 0.74× |
| `REGEXP` | 309.1 [307.7–317.7] | 430.9 [392.7–442.1] | 0.72× |
| `PROJECTION` | 1063.1 [1013.1–1131.7] | 1154.5 [1143.4–1169.9] | 0.92× |

COUNT được thực thi remote có thể đi đường size=0 ở cả hai catalog; chênh lệch các ca đó không chứng minh PIT paging nhanh hơn.

### Full-scan đối chứng, không có điều kiện cohort

| SQL | Shards / docs | production ms | Mới SCROLL ms | Mới PIT ms |
| --- | ---: | ---: | ---: | ---: |
| `TRIG` | 1 / 100,000 | 1714.2 [1667.6–1826.8] | 165.8 [155.6–194.0] | — |
| `PROJECTION` | 1 / 100,000 | 1931.2 [1774.3–1964.8] | 1371.7 [1302.9–1373.5] | 1552.2 [1427.3–1573.4] |
| `TRIG` | 1 / 1,000,000 | 15270.9 [14767.6–15363.5] | 268.0 [211.2–288.2] | — |
| `PROJECTION` | 1 / 1,000,000 | 15781.8 [15081.5–15814.2] | 10994.0 [10976.8–11873.1] | 12200.2 [12095.4–13508.7] |
| `TRIG` | 1 / 10,000,000 | 145706.4 [145107.6–150490.7] | 1407.6 [1239.2–1633.2] | — |
| `PROJECTION` | 1 / 10,000,000 | 161976.2 [155893.2–170463.5] | 114450.3 [112494.7–118133.4] | 125417.1 [118978.5–132726.0] |
| `TRIG` | 8 / 10,000,000 | 56129.6 [55125.8–59187.5] | 1205.8 [1197.7–1235.0] | — |
| `PROJECTION` | 8 / 10,000,000 | 60662.1 [58719.5–67378.9] | 49516.5 [47917.8–50720.2] | 53614.2 [53362.4–54857.6] |

### CPU và dữ liệu truyền ở full-scan mức cuối

| Shards | SQL / bản | Trino CPU ms | ES CPU ms | Hit về Trino | Phản hồi MiB |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | `TRIG` / internal | 25,540.0 | 90,150.6 | 10,000,000 | 1,198.67 |
| 1 | `TRIG` / current | 1.0 | 4,302.0 | 0 | 0.00 |
| 1 | `PROJECTION` / internal | 30,170.0 | 93,231.8 | 10,000,000 | 1,273.16 |
| 1 | `PROJECTION` / current | 19,560.0 | 53,440.5 | 10,000,000 | 1,834.52 |
| 1 | `PROJECTION` / current_pit | 20,230.0 | 59,551.7 | 10,000,000 | 1,834.59 |
| 8 | `TRIG` / internal | 29,090.0 | 103,817.6 | 10,000,000 | 1,191.25 |
| 8 | `TRIG` / current | 1.0 | 3,996.5 | 0 | 0.00 |
| 8 | `PROJECTION` / internal | 34,640.0 | 106,881.1 | 10,000,000 | 1,265.74 |
| 8 | `PROJECTION` / current | 23,490.0 | 58,614.5 | 10,000,000 | 1,827.10 |
| 8 | `PROJECTION` / current_pit | 24,780.0 | 68,107.3 | 10,000,000 | 1,827.18 |

Ở full-scan 8 shard / 10M docs, tỷ lệ latency production/candidate là 46.55× cho TRIG và 1.23× cho PROJECTION. Projection vẫn chuyển một giá trị tính toán cho mỗi doc; pushdown biểu thức không đồng nghĩa pushdown SUM. CPU ES phản ánh phần công việc chuyển sang ES và tác vụ nền trong cửa sổ đo.

Giữ 1 shard và tăng full-scan PROJECTION từ 1M lên 10M docs: PIT tăng từ 12,200.2 lên 125,417.1 ms (10.28× latency); SCROLL từ 10,994.0 lên 114,450.3 ms (10.41×). Đây là số đo trên một node; raw evidence giữ DSL paging và tổng số request để kiểm tra.

## SQL

### NATIVE — Đối chứng range dùng index

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (n > 990);
```

### TRIG — sin/cos

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (sin(d) > 0.99 OR cos(d) > 0.99);
```

### LOG — Logarithm

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (ln(d + 51) > 4.5 AND log2(d + 51) > 6.5 AND log10(d + 51) > 1.9 AND log(2.0, d + 51) > 6.5);
```

### BITWISE — Tổ hợp bitwise

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (bitwise_and(bitwise_xor(bitwise_or(n, 8), 7), 127) = 15);
```

### BITCOUNT — Dịch bit và bit_count

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (bit_count(bitwise_right_shift(bitwise_left_shift(n, 1), 4), 64) = 3);
```

### CAST — TRY_CAST từ VARCHAR

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (TRY_CAST(number_text AS BIGINT) > 950);
```

### TRY — TRY với phép chia số nguyên

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (TRY(1000 / n) > 200);
```

### CASE — CASE đơn / Match còn local

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (CASE bitwise_and(n, 3) WHEN 0 THEN coalesce(TRY(1000 / n), 0) ELSE 0 END > 50);
```

### SEARCHED_CASE — CASE có điều kiện và TRY đánh giá lười

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (CASE WHEN bitwise_and(n, 3) = 0 THEN coalesce(TRY(1000 / n), 0) > 50 ELSE false END);
```

### MULTI — Nhiều cột scalar

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (sin(d) + cos(CAST(m AS DOUBLE)) > 1.5);
```

### BINARY — Cột binary đọc từ source

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (length(blob) > 2);
```

### CODEC — UTF8 và base64

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (to_base64(to_utf8(word)) = 'YWxwaGE=');
```

### JSON — Trích scalar từ JSON phẳng

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (json_extract_scalar(json_text, '$.k') = 'hit');
```

### PARSE — date_parse với format cố định

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (date_parse(date_text, '%Y-%m-%d') = TIMESTAMP '2024-02-29 00:00:00');
```

### FORMAT — Định dạng timestamp có mapping

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (date_format(ts, '%Y-%m-%d') = '2024-02-29');
```

### ZONE — Parse và format múi giờ offset

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (format_datetime(parse_datetime(zoned_text, 'yyyy-MM-dd HH:mm:ss Z'), 'yyyy-MM-dd') = '2024-02-29');
```

### REGEXP — Regex có nhóm với từ điển term tăng dần

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (regexp_like(token, '(?:alpha|beta)_[0-9]{8}42'));
```

### ARRAY_REGEX — Regex trong lambda mảng

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (any_match(words, x -> regexp_like(x, '(?:alpha|beta)_[0-9]{8}42')));
```

### REGEX_EXTRACT — regexp_extract với mẫu literal

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (regexp_extract(word, 'alpha') = 'alpha');
```

### REGEX_SPLIT — regexp_split/cardinality với mẫu literal

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (cardinality(regexp_split(word, 'p')) = 2);
```

### REGEX_REPLACE — regexp_replace với mẫu literal

```sql
SELECT count(*) FROM benchmark_index WHERE cohort = 7 AND (regexp_replace(word, 'alpha', 'beta') = 'beta');
```

### PROJECTION — Projection tính math/bitwise

```sql
SELECT sum(CASE WHEN sin(d) > 0 THEN bitwise_and(n, 7) ELSE BIGINT '0' END) FROM benchmark_index WHERE cohort = 7;
```

### TRY_PROJECTION — Projection tính TRY

```sql
SELECT sum(coalesce(TRY(1000 / n), BIGINT '0')) FROM benchmark_index WHERE cohort = 7;
```

Các ca full-scan bỏ toàn bộ điều kiện `cohort = 7` của TRIG và PROJECTION.

## Bằng chứng và giới hạn

- Digest source: `d6543e7d45f489a71b9c5d311890d71cab30c76c0fcbdc736dcc89cc11125c8b`.
- Git gốc: `b654ab6af2132fd3a8e4bba5cf7f8480d39478dd`; working tree chưa commit.
- `trino-main-485-SNAPSHOT.jar` SHA-256: `5cea62e020292e8aa6c04003ce1a2115687b462644ae5a1e75225a56f3e5ba8a`.
- `trino-spi-485-SNAPSHOT.jar` SHA-256: `04f38daa6a05799646252e5a9ba5c297ae5af550878aea64f28b02a6568f43fc`.
- `trino-elasticsearch-485-SNAPSHOT.zip` SHA-256: `fb0c591213e2faee77aac81c0eaad5419bbde71a61ae06cf6d421a0e241cefd2`.
- `master` image: `sha256:287d7386c9faff1413ad9297ff2a626c2072af36cf9e7f4ed912ee3bd2e1bc2b`.
- `internal` image: `sha256:7783a0f1163e2dd4dc7c4dac8e517cc59a4114fb1969ff8d89d89f1ef0b3aded`.
- `current` image: `sha256:c7ed0c247e1b09547e69b1bf6cbd0bee91b8dea08468fb9be407cddb93f6bc4a`.

- CSV lưu đầy đủ 7 cấu hình × 2 backend, gồm latency, CPU, input/memory, hit/byte, request và nhãn đường thực thi. Raw gzip giữ mọi warm-up/lượt đo, SQL, plan, DSL mẫu, hash script, oracle, fixture, snapshot môi trường và source của harness.
- Các bản Trino và ES có quota tương ứng bằng nhau; máy chủ vẫn dùng chung với dịch vụ khác. Số đo là workload tổng hợp với warm cache; không suy ra hiệu năng production, cold cache hay mở rộng đa node.
- Giảm hit/byte không bảo đảm giảm latency hoặc tổng CPU. Các ca chậm hơn được giữ nguyên trong bảng; script và runtime projection vẫn cần được bật chủ động qua cấu hình.

[CSV](expression-scaling-20261126.csv) · [Raw evidence](expression-scaling-20261126.json.gz)
