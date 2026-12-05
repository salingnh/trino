# Báo cáo hỗ trợ pushdown từ Trino xuống Elasticsearch

**Nhánh remote:** `internal/production`

**Ngày đối chiếu:** 30/11/2026

Native: Query được pushdown trực tiếp, sử dụng được Elasicsearch index, cho hiệu năng cao nhất

Painless: Trino chuyển sang sử dụng painless của Elasticsearch, cost tính toán chỉ chuyển qua Elasticsearch tỉ lệ xấp xỉ 1 - 1 do không dùng được index. Đây là hạn chế của việc sử dụng Painless trong Elasticsearch

Hybrid: Kết hợp cả Trino local, Elasticsearch native, Elasticsearch Painless để xử lí xong ghép kết quả lại. Chi tiết từng trường hợp trong bảng liệt kệ

## So sánh và logic

| Toán tử / biểu thức | Phương án được chọn |
| --- | --- |
| `v = c` | Native |
| `v <> c`, `v != c` | Native |
| `v < c` | Native |
| `v <= c` | Native |
| `v > c` | Native |
| `v >= c` | Native |
| `v BETWEEN lo AND hi` | Native |
| `v NOT BETWEEN lo AND hi` | Native |
| `v IN (c1, c2, ...)` | Native |
| `v NOT IN (c1, c2, ...)` | Native |
| `v IS NULL` | Native |
| `v IS NOT NULL` | Native |
| `v IS NOT DISTINCT FROM c` | Native |
| `v IS DISTINCT FROM c` | Native |
| `AND` giữa các điều kiện scalar dịch được hoàn toàn bằng native | Native |
| `OR` giữa các điều kiện dịch được hoàn toàn bằng native | Native |
| `NOT` trên điều kiện so sánh/domain dịch được bằng native | Native |
| `AND`, `OR`, `NOT` trong cây biểu thức chỉ dùng Painless | Painless |
| So sánh kết quả của một phép tính Painless với hằng | Painless |
| Điều kiện integral mâu thuẫn, ví dụ `x > 10 AND x < 5` | Native |

## Array và object

| Toán tử / biểu thức | Phương án được chọn |
| --- | --- |
| `contains(a, c)` | Native |
| `arrays_overlap(a, ARRAY[c1, c2, ...])` | Native |
| `any_match(a, x -> x = c)` | Native |
| `any_match(a, x -> x IN (c1, c2, ...))` | Native |
| `any_match(a, x -> x > c)`, `>=`, `<`, `<=` | Native |
| `any_match(a, x -> x BETWEEN lo AND hi)` trên integral | Native |
| `any_match(a, x -> x <> c)` trên integral | Native |
| `any_match(a, x -> NOT p(x))` với predicate integral dịch được native | Native |
| `any_match(a, x -> p(x) AND q(x))` với predicate integral dịch được native | Native |
| `any_match(a, x -> p(x) OR q(x))` với mọi nhánh dịch được native | Native |
| `any_match(a, x -> x IS NOT NULL)` trên integral/keyword | Native |
| `any_match(a, x -> x IS NOT DISTINCT FROM c)` trên integral, `c` khác NULL | Native |
| `any_match(a, x -> x IS DISTINCT FROM NULL)` trên integral | Native |
| `any_match(a, x -> starts_with(x, 'abc'))` trên keyword | Native |
| `any_match(a, x -> x LIKE constant_pattern)` trên keyword | Native |
| `any_match(a, x -> regexp_like(x, constant_pattern))` thuộc tập regex exact được nhận trên keyword | Native |
| `any_match(a, x -> mod(x, 2) = 0)` | Painless |
| `any_match(a, x -> abs(x) > c)` | Painless |
| `any_match(a, x -> length(x) > c)` | Painless |
| `any_match(a, x -> ends_with(x, 'suffix'))` | Painless |
| `any_match(a, x -> coalesce(x, 0) > 10)` | Painless |
| `any_match(text_array, x -> x IS NULL)` đọc từ nguồn | Painless |
| `any_match(objects, r -> r.keyword_field = 'literal')` | Native |
| `any_match(objects, r -> r.keyword_field IS NOT NULL)` | Native |
| `any_match(objects, r -> r.a = 'A' AND r.b = 'B')` trên nested object | Native |
| `any_match(objects, r -> r.a = 'A' AND r.b = 'B')` trên flat object | Native |
| `any_match(objects, r -> r.a = 'A' OR r.b = 'B')` trên các field keyword được nhận | Native |
| `any_match(objects, r -> r.keyword_field IS NULL)` qua script đọc nguồn | Painless |

Các hàm Painless ở những bảng dưới cũng được dùng trong lambda `any_match` khi compiler nhận được toàn bộ biểu thức.

## Số học và hàm số

| Toán tử / hàm | Phương án được chọn |
| --- | --- |
| Cộng `+` | Painless |
| Trừ nhị phân `-` | Painless |
| Nhân `*` | Painless |
| Chia `/` | Painless |
| Modulo `%` | Painless |
| Dấu âm đơn ngôi `-x` | Painless |
| `mod(a, b)` | Painless |
| `abs(x)` | Painless |
| `ceil(x)`, `ceiling(x)` | Painless |
| `floor(x)` | Painless |
| `round(x)` | Painless |
| `round(x, n)` | Painless |
| `truncate(x)` | Painless |
| `sign(x)` | Painless |
| `sqrt(x)` | Painless |
| `pow(x, y)`, `power(x, y)` | Painless |

## Chuyển kiểu và biểu thức điều kiện

| Toán tử / biểu thức | Phương án được chọn |
| --- | --- |
| So sánh integral với hằng sau `CAST` mở rộng integral được native translator nhận | Native |
| `CAST` thu hẹp integral trong cây tính toán | Painless |
| `TRY_CAST` integral sang integral trong cây tính toán | Painless |
| `CAST` / `TRY_CAST` numeric sang REAL hoặc DOUBLE trong cây tính toán | Painless |
| `CAST` integral sang DECIMAL trong cây tính toán | Painless |
| `CAST` / `TRY_CAST` DECIMAL sang integral trong cây tính toán | Painless |
| `CAST` / `TRY_CAST` DECIMAL sang DECIMAL trong cây tính toán | Painless |
| `COALESCE(...)` | Painless |
| `NULLIF(a, b)` | Painless |
| `CASE WHEN ... THEN ... ELSE ... END` thuộc hình dạng được planner/compiler nhận | Painless |
| `IF(...)` được planner hạ về biểu thức điều kiện hỗ trợ | Painless |

## Chuỗi

| Toán tử / biểu thức | Phương án được chọn |
| --- | --- |
| `v LIKE 'abc%'` trên keyword | Native |
| `v LIKE constant_pattern [ESCAPE e]` trên keyword | Native |
| `starts_with(v, 'abc')` trên keyword | Native |
| `substr(v, 1, n) = 'literal'` khi `n` bằng độ dài literal | Native |
| `substring(v, 1, n) = 'literal'` khi `n` bằng độ dài literal | Native |
| `regexp_like(v, constant_pattern)` thuộc tập được translator nhận | Native |
| `lower(keyword) LIKE constant_pattern [ESCAPE e]` | Native |
| `upper(keyword) LIKE constant_pattern [ESCAPE e]` | Native |
| `NOT (v LIKE constant_pattern)` qua compiler keyword | Painless |
| `length(v)` | Painless |
| `ends_with(v, suffix)` | Painless |
| `strpos(v, s)` | Painless |
| `replace(v, s)` | Painless |
| `replace(v, s, replacement)` | Painless |
| `concat(a, b, ...)` | Painless |
| Nối chuỗi bằng toán tử `\|\|` được planner hạ về `concat` | Painless |
| `substr(v, start)`, `substring(v, start)` trong cây tính toán | Painless |
| `substr(v, start, len)`, `substring(v, start, len)` ngoài hình dạng native prefix | Painless |
| `trim(v)` | Painless |
| `ltrim(v)` | Painless |
| `rtrim(v)` | Painless |
| `lower(v)`, `upper(v)` trong cây tính toán ngoài hình dạng native case-LIKE | Painless |
| `starts_with` trên kết quả biểu thức chuỗi Painless | Painless |
| `LIKE` trên kết quả biểu thức chuỗi Painless ngoài hình dạng native case-LIKE | Painless |
| So sánh các kết quả biểu thức chuỗi Painless | Painless |

## Analyzed text

| Toán tử / biểu thức | Phương án được chọn |
| --- | --- |
| `text_column = 'literal'` | Native |
| `text_column IN ('a', 'b', ...)` | Native |
| `text_column LIKE 'literal'` | Native |
| `text_column LIKE '%literal%'` | Native |
| `text_column LIKE 'prefix%'` | Native |
| `starts_with(text_column, 'prefix')` | Native |
| `LIKE` / `regexp_like` trên text thuộc các hình dạng native được nhận | Native |
| `lower(text_column) LIKE constant_pattern` thuộc hình dạng native được nhận | Native |
| `upper(text_column) LIKE constant_pattern` thuộc hình dạng native được nhận | Native |
| `contains(text_array, 'literal')` | Native |
| `arrays_overlap(text_array, ARRAY['a', 'b'])` | Native |
| `any_match` trên text array với equality/membership/LIKE/prefix được native router nhận | Native |
| Các biểu thức length/trim/substr/replace/concat/strpos/ends_with trên text không có bản dịch native | Painless |
| Các biểu thức nullable/CASE trên text được compiler nguồn nhận | Painless |
| Range trên giá trị text nguồn được domain compiler nhận | Painless |

## Ngày giờ

| Toán tử / hàm | Phương án được chọn |
| --- | --- |
| So sánh TIMESTAMP(3) với hằng bằng `=`, `<`, `<=`, `>`, `>=` | Native |
| Membership TIMESTAMP(3) với danh sách hằng | Native |
| `year(ts)` | Painless |
| `month(ts)` | Painless |
| `day(ts)`, `day_of_month(ts)` | Painless |
| `hour(ts)` | Painless |
| `minute(ts)` | Painless |
| `second(ts)` | Painless |
| `day_of_week(ts)`, `dow(ts)` | Painless |
| `day_of_year(ts)`, `doy(ts)` | Painless |
| `date_trunc(unit, ts)` | Painless |
| `date_add(unit, n, ts)` | Painless |
| `date_diff(unit, a, b)` | Painless |

Các hàm thời gian áp dụng cho TIMESTAMP(3) không time zone. `date_trunc` và `date_add` nhận unit từ millisecond đến year; `date_diff` nhận millisecond, second, minute, hour, day và week.

## Biểu thức kết hợp

Trino dựng query kết hợp, Elasticsearch thực thi phép ghép các nhánh native và Painless bằng `bool.filter` (AND) hoặc `bool.should` (OR). Trino không lấy riêng kết quả từng nhánh về để ghép; Painless chỉ ghép những điều kiện nằm bên trong script của nó.

| Biểu thức | Phương án được chọn | Phần native, phần Painless và cách ghép |
| --- | --- | --- |
| `v > 10 OR mod(v, 2) = 0` trên integral | Hybrid | **Native:** `v > 10` bằng `range`. **Painless:** `mod(v, 2) = 0`. **Ghép:** Trino dựng `bool.should`, Elasticsearch thực thi OR giữa hai nhánh. |
| `v > 10 AND mod(v, 2) = 0` trên integral | Hybrid | **Native:** `v > 10` bằng `range`. **Painless:** toàn bộ `v > 10 AND mod(v, 2) = 0`, gồm AND bên trong script. **Ghép ngoài:** Trino dựng `bool.filter`, Elasticsearch thực thi AND giữa native guard và script. |
| `any_match(a, x -> x > 10 OR mod(x, 2) = 0)` trên integral | Hybrid | **Native:** có phần tử `x > 10` bằng `range` trên array. **Painless:** có phần tử thỏa `mod(x, 2) = 0`. **Ghép:** Trino dựng `bool.should`, Elasticsearch thực thi OR giữa hai nhánh existential. |
| `any_match(a, x -> x > 10 AND mod(x, 2) = 0)` trên integral | Hybrid | **Native:** có phần tử `x > 10` làm điều kiện lọc trước. **Painless:** toàn bộ lambda `x > 10 AND mod(x, 2) = 0`, kiểm tra AND trên cùng một phần tử trong script. **Ghép ngoài:** Trino dựng `bool.filter`, Elasticsearch thực thi AND giữa native guard và script. |
| AND/OR lồng nhau có nhánh native và nhánh Painless được bộ chọn hybrid nhận | Hybrid | **Native:** các nhánh được dịch thành query native. **Painless:** các nhánh cần script; tại nút AND của bộ chọn hybrid, script kiểm tra toàn bộ cây con AND. **Ghép ngoài:** Trino dựng cây `bool.filter`/`bool.should`, Elasticsearch thực thi; các điều kiện bên trong mỗi script do Painless ghép. |
| Predicate native kết hợp predicate Painless độc lập trong cùng bộ lọc remote | Hybrid | **Native:** predicate dịch được bằng Query DSL. **Painless:** predicate cần script. **Ghép:** Trino dựng AND/OR bằng `bool.filter`/`bool.should`, Elasticsearch thực thi phép ghép; Painless chỉ đánh giá predicate của nhánh script. |
| `v > 10 OR abs(v) > 5` trên BIGINT | Painless | Toàn bộ biểu thức do Painless đánh giá, gồm OR bên trong script. |
| `any_match(a, x -> x > 10 OR abs(x) > 5)` trên BIGINT | Painless | Painless đánh giá toàn bộ lambda trên từng phần tử, gồm OR bên trong script. |
| AND/OR chỉ gồm các nhánh Painless, không có nhánh native được chọn | Painless | AND/OR được tính bên trong script Painless của toàn biểu thức. |
| AND/OR các keyword case-LIKE và sibling dịch được hoàn toàn bằng native | Native | Trino dựng cây query native; Elasticsearch thực thi AND/OR, không có script Painless. |

## Aggregation và toán tử truy vấn

| Toán tử / hàm | Phương án được chọn |
| --- | --- |
| `count(*)` | Native |
| `count(column)` trên scalar phù hợp | Native |
| `avg(column)` trên TINYINT, SMALLINT, INTEGER, BIGINT, REAL, DOUBLE | Native |
| `sum(column)` trên REAL, DOUBLE | Native |
| `min(column)` trên TINYINT, SMALLINT, INTEGER, REAL, DOUBLE | Native |
| `max(column)` trên TINYINT, SMALLINT, INTEGER, REAL, DOUBLE | Native |
| `approx_distinct(column)` trên scalar phù hợp | Native |
| Global aggregation | Native |
| `GROUP BY` một grouping set với key BOOLEAN, integral, keyword hoặc TIMESTAMP(3) phù hợp | Native |
| `ORDER BY ... LIMIT n` với kiểu sort được hỗ trợ | Native |
| `LIMIT n` | Native |
| Projection cột | Native |
| Projection dereference field trong ROW | Native |
| Projection cast integer hẹp sang BIGINT | Native |
| Dynamic filter từ JOIN trên domain exact được hỗ trợ | Native |


## Bổ sung cho nhánh expression pushdown ngày 03/12/2026

Phần này áp dụng cho `Feat/elasticsearch-expression-pushdown`. Danh mục phía trên
được đối chiếu với `internal/production` ngày 30/11/2026.

- `TRY` giữ thứ tự đánh giá AND/OR. Khi `n = 0`, `TRY(10 / n > 1 OR n = 0)`
  trả NULL, còn `TRY(n = 0 OR 10 / n > 1)` trả TRUE.
- Hàm có quy tắc trả NULL khi gặp đối số NULL dừng trước khi tính các đối số
  tiếp theo. Với `a = NULL`, `n = 0`,
  `TRY(coalesce(bitwise_and(a, 10 / n), 7))` trả 7.
- Regex có khoảng ký tự mơ hồ như `[a-c-x]` và `[^a-c-x]` được Trino xử lý.
  Joni và Lucene cho kết quả khác nhau với dấu `-` trong các mẫu này.
- `date_format` và `format_datetime` làm tròn timestamp có phần microsecond
  tới millisecond trước khi định dạng. Quy tắc áp dụng cả sát nửa đêm và trước
  mốc thời gian Unix.
- Với độ lệch múi giờ ngoài khoảng ±14 giờ, bộ lọc sơ bộ gửi dòng về Trino
  để giữ lỗi SQL của `parse_datetime`.
- Keyword chịu `index.mapping.ignore_above` được đọc từ nguồn cho biểu thức
  lọc và projection, vì chuỗi dài có thể còn trong `_source` nhưng thiếu trong
  doc values. Ca hồi quy cấp index chạy trực tiếp trên ES9.

Kết quả kiểm thử mới được ghi trong
[Tài liệu kiểm thử tiếng Việt](../plugin/trino-elasticsearch/TESTING-PUSHDOWN.vi.md).
