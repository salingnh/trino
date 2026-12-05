# Kiểm thử và kết quả pushdown Elasticsearch

[Đọc bản tiếng Anh](TESTING-PUSHDOWN.en.md)

**Cập nhật ngày 05/12/2026.**

Phạm vi chấp nhận hiện tại gồm Elasticsearch 8.11.3 và 9.5.6. Các kết quả ES7
trước đây được lưu để đối chiếu lịch sử. Đợt kiểm thử hiện tại chỉ chạy ES8/ES9.

Chạy bốn lớp kiểm thử biểu thức với cả SCROLL và PIT trên container mới.

```bash
./mvnw -pl :trino-elasticsearch \
  -Dtest=TestElasticsearch8ExpressionPushdown,TestElasticsearch9ExpressionPushdown,TestElasticsearch8PointInTimeExpressionPushdown,TestElasticsearch9PointInTimeExpressionPushdown test
```

Để dùng cluster thử nghiệm có sẵn, đặt
`-Dtesting.elasticsearch8.url=http://host:port` hoặc
`-Dtesting.elasticsearch9.url=http://host:port`. Mỗi lớp quản lý và dọn index
`expression_pushdown_*` có tên ngẫu nhiên của mình. Cluster ngoài phải dành cho
kiểm thử. Các bộ metadata cần cluster rỗng vẫn dùng container cô lập.

Để bật đo hiệu năng, thêm `-Dtesting.elasticsearch.expression.benchmark=true`
và `-Dtesting.elasticsearch.expression.benchmark-rows=10000`. Bộ đo tự tạo dữ
liệu, đối chiếu kết quả giữa ba chế độ xử lý tại Trino, truy vấn native và script,
làm nóng từng chế độ rồi đo ba lượt xen kẽ. Kết quả ghi thời gian nhỏ nhất,
trung vị và lớn nhất của truy vấn từ đầu tới cuối.

Lệnh hồi quy connector dùng phạm vi ES8/ES9.

```bash
./mvnw -pl :trino-elasticsearch '-Dtest=Test*,!TestElasticsearch7*' test
```

## Bổ sung kiểm thử hồi quy planner và projection ngày 05/12/2026

Workflow ES8/ES9 hiện chạy cả `TestConnectorExpressionTranslator`,
`TestPartialTranslator`, `TestPushPredicateIntoTableScan` và
`TestPushProjectionIntoTableScan`. **61 kiểm thử planner đã đạt trên máy cục bộ**.
Các ca kiểm tra bao gồm dịch trọn LET, giữ đúng phạm vi biến cục bộ và chỉ trích
xuất phần có thể dịch khi toàn bộ biểu thức chưa được hỗ trợ.

Kiểm thử kế hoạch projection Elasticsearch đối chiếu cả khi bật và tắt
scalar-script. Khi bật, script số học phải chỉ lọc sơ bộ và Trino vẫn giữ điều
kiện SQL để kiểm tra lại. Khi tắt, connector chỉ đẩy điều kiện so sánh bằng thành
truy vấn native. Toàn bộ test kế hoạch projection đã đạt trên ES8.11.3 và ES9.5.6
qua tùy chọn URL của cluster thử nghiệm ngoài, với cả hai thiết lập scalar-script
trên mỗi backend.

## Sửa tương thích prefix ES7 ngày 04/12/2026

Theo yêu cầu, lượt kiểm tra tương thích dùng container Elasticsearch 7.17.29 tạm,
cùng ES8.11.3 và ES9.5.6. Phạm vi chấp nhận thường xuyên vẫn là ES8/ES9.

Với keyword khai báo tường minh `index:false, doc_values:true`, ES7 từ chối cả
truy vấn prefix lẫn điều kiện khoảng Trino suy ra từ `starts_with`. Connector
đã lưu khả năng truy vấn pattern qua doc values của backend và giữ các điều
kiện native chưa được hỗ trợ tại Trino. ES8/ES9 tiếp tục dùng prefix native.
Khi chưa xác định được khả năng của backend, connector chọn xử lý tại Trino.
Keyword có index vẫn thực thi điều kiện bằng truy vấn native.

- **5/5 test tích hợp đạt**, gồm ES7 SCROLL và ES8/ES9 SCROLL/PIT. Mỗi test đối
  chiếu kết quả bật/tắt pushdown, bật/tắt script, keyword có index và chỉ có
  doc values, giá trị NULL/trường thiếu, prefix rỗng, ASCII và Unicode. Kiểm
  tra kế hoạch xác nhận bộ lọc tại Trino trên ES7 và pushdown trên ES8/ES9.
- **59/59 test đơn vị liên quan đạt**, gồm dịch scalar, an toàn mapping, gộp
  schema nhiều index và đọc/ghi metadata JSON tương thích dữ liệu cũ.
- Biên dịch và Airstyle đạt. Truy vấn prefix native trực tiếp đã tái hiện lỗi
  HTTP 400 trên ES7 trước khi đối chiếu hành vi của connector.

Lớp kiểm thử ES7 tạm được đặt ngoài repository. Container, volume ẩn danh và
image vừa tải đã được xóa sau kiểm thử. Index kiểm thử của cả ba backend đã
được dọn. Lượt này kiểm tra bản sửa tương thích prefix. Toàn bộ bộ kiểm thử
module và CI từ xa chưa được chạy trong lượt này.

<a id="kiem-thu-lai-2026-12-03"></a>

## Sửa lỗi review và kiểm thử lại ngày 03/12/2026

Lượt này kiểm tra nhánh `Feat/elasticsearch-expression-pushdown` sau sáu bản sửa.
ES8.11.3 và ES9.5.6 chạy với cả SCROLL và PIT. Mỗi lớp tạo index tên ngẫu nhiên,
đối chiếu kết quả với cùng SQL khi tắt pushdown rồi dọn index của mình.

- `TRY` giữ thứ tự đánh giá AND/OR, kể cả khi phép chia cho 0 nằm trước nhánh
  có thể quyết định kết quả.
- Các hàm trả NULL khi gặp đối số NULL dừng trước đối số gây lỗi tiếp theo.
  Kiểm thử bao phủ bitwise, số học, hàm toán/logarithm, cast, chuỗi và so sánh.
- Regex `[a-c-x]` và `[^a-c-x]` được giữ tại Trino. Dữ liệu có dấu `-` để phát
  hiện trường hợp ES loại nhầm dòng.
- `date_format` và `format_datetime` làm tròn microsecond tới millisecond,
  gồm các mốc sát nửa đêm và trước epoch.
- `parse_datetime` với `+1500` vẫn phát sinh lỗi SQL, kể cả khi điều kiện lọc
  ở ES có thể loại dòng đó.
- Keyword chịu `index.mapping.ignore_above` vẫn cho đúng kết quả projection
  và lọc theo giá trị nguồn. Ca cấp index được chạy trên ES9.

Nhóm hồi quy mở rộng đạt **152/152 test**. Lượt chấp nhận trước đó đạt **32 test**,
bỏ qua bốn benchmark tùy chọn. **4/4 test kế hoạch** xác nhận các điều kiện TRY
được thực thi qua pushdown trên cả hai backend và hai cách phân trang.

Lượt chấp nhận tiếp theo thêm 17 điều kiện kiểm tra NULL/thứ tự lỗi cho các nhóm
hàm trong bốn lớp biểu thức. Kết quả đạt **40/40 test**, bỏ qua bốn benchmark
tùy chọn, không có test lỗi hoặc bị hủy. Tổng 40 đã gồm bốn test kế hoạch TRY.
Các biểu thức bổ sung bao phủ `bitwise_and`, `bitwise_or`, `bitwise_xor`,
`bit_count`, `bitwise_left_shift`, số học nguyên/thực, `pow`, `log`, `sin`,
`TRY_CAST`, `concat`, `length`, `strpos`, `substr`, `starts_with` và so sánh
trong CASE. Các phép đối chiếu bao gồm biểu thức thực thi ở ES và biểu thức
được giữ tại Trino theo điều kiện hỗ trợ.

Biên dịch và Airstyle đạt. Index của cả hai lượt đã được dọn. Lượt này kiểm tra
phạm vi hồi quy liên quan. Bộ đầy đủ của module và GitHub CI chưa chạy trong
đợt này. Ma trận hiệu năng công bố ngày 26/11/2026 dùng artifact trước sáu bản sửa.

Lệnh chạy lại qua các cổng SSH tunnel của đợt kiểm thử này.

```bash
./mvnw -pl :trino-elasticsearch \
  -Dtesting.elasticsearch8.url=http://localhost:29221 \
  -Dtesting.elasticsearch9.url=http://localhost:29223 \
  -Dtest=TestElasticsearch8ExpressionPushdown,TestElasticsearch8PointInTimeExpressionPushdown,TestElasticsearch9ExpressionPushdown,TestElasticsearch9PointInTimeExpressionPushdown test
./mvnw -pl :trino-elasticsearch airstyle:check
```

## Kết quả kiểm thử mở rộng biểu thức: 26/11/2026

Phạm vi kiểm thử là **Elasticsearch 8.11.3 và 9.5.6**, với cả SCROLL và PIT.
Danh mục đã rà soát có 64 lớp kiểm thử cụ thể; loại bốn lớp ES7, còn 60 lớp trong
phạm vi hiện tại. **Không chạy ES7.**

Các kiểm thử đơn vị và kiểm thử chấp nhận biểu thức chạy chung một lượt. Các bộ
connector, metadata, ngữ nghĩa giá trị NULL và PIT chạy trên cluster test cô lập,
mỗi lần một lớp; dữ liệu index được dọn giữa các lớp. ES8 chạy với một worker;
các bộ connector song song của ES9 dùng hai worker. Metadata vẫn chạy theo
`SAME_THREAD`. Bộ dữ liệu kiểm thử kiểu phức hợp dùng cluster ES8 cô lập.
Benchmark chỉ chạy khi được bật bằng thuộc tính cấu hình.

### Môi trường và lần chạy lại do thiếu bộ nhớ

Các lượt hồi quy connector cuối dùng container tạm giới hạn **4 GB RAM, hai CPU**,
với `ES_JAVA_OPTS=-Xms1g -Xmx1g -XX:ActiveProcessorCount=2`.

Lần thử ES8 đầu tiên giới hạn 2 GB bị cơ chế quản lý bộ nhớ của container dừng do
OOM. Cả 71 ca báo lỗi trong lượt bị ngắt đều ghi nhận kết nối đã đóng. Bộ
connector bị ngắt đã được chạy lại trên cấu hình cuối và không còn lỗi.

### Kết quả kiểm thử chức năng và kiểm tra mã

- `TestConnectorExpressionTranslator,TestPushPredicateIntoTableScan`: **47 test,
  không có failure/error**. Bao gồm pushdown `TRY` có phần thân xác định và giữ
  phần thân không xác định, như `random()`, ở Trino.
- Kiểm thử đơn vị connector, kế hoạch projection và kiểm thử chấp nhận biểu thức
  ES8/ES9 với SCROLL/PIT: **395 test, không có failure/error, năm skip** do
  benchmark chưa được bật trong lượt này. Các kiểm tra kế hoạch thực sự có
  pushdown và so sánh kết quả khi bật/tắt pushdown đều qua.
- `verify -DskipTests -Pci` qua cho SPI, planner và connector, bao gồm các kiểm
  tra Airstyle và Checkstyle. Biên dịch sạch với
  `test-compile -Dair.check.skip-all=true -Perrorprone-compiler` qua cho planner
  và connector. Chốt cuối chống runtime field trùng tên cột vật lý cùng các test
  tương ứng cũng được biên dịch bằng Error Prone và qua kiểm tra CI cục bộ.

Các lượt chạy backend cô lập cuối đều **không có failure/error**:

| Bộ kiểm thử | Elasticsearch 8.11.3 | Elasticsearch 9.5.6 |
| --- | --- | --- |
| Metadata | 9 test | 9 test |
| Ngữ nghĩa giá trị NULL | 2 test | 2 test |
| Connector với SCROLL | 348 test, 174 skip do capability chưa hỗ trợ | 348 test, 174 skip do capability chưa hỗ trợ |
| Connector với PIT/streaming | 348 test, 174 skip do capability chưa hỗ trợ | 348 test, 174 skip do capability chưa hỗ trợ |

Số test trong bảng bao gồm cả các ca skip; skip do capability chưa hỗ trợ không
phải là lỗi kiểm thử. Bộ kiểu phức hợp cô lập qua bốn test. Benchmark
search-execution hiện có được chọn nhưng skip vì chưa bật điều kiện chạy.
Kết hợp với lượt kiểm thử tập trung, các lượt này bao phủ đủ 60 lớp connector
trong phạm vi hiện tại.

### Kiểm thử tăng tải đến 10 triệu tài liệu

Bộ tăng tải ES8/ES9 đo nhánh lọc bằng index chọn đúng 1% và các ca quét toàn bộ
để đối chứng. Ba hướng tăng tải gồm tăng shard, tăng số tài liệu và tăng cả hai,
đến 10 triệu tài liệu. Kết quả, nguồn gốc artifact và giới hạn phép đo được ghi
trong [báo cáo hiệu năng tiếng Việt](../../testing/elasticsearch-query-shape-lab/EXPRESSION-SCALING-20261126.vi.md).

Trước khi chốt artifact đo, đã sửa đơn vị `date_parse` cho timestamp(3) và
timestamp(6). Lượt kiểm tra sau sửa có **396 test, 391 đạt, năm benchmark tùy
chọn được bỏ qua, không lỗi**. CI cục bộ, Error Prone và Airstyle đều đạt cho
artifact đã đo. Các lượt hồi quy đầy đủ và benchmark 10.000 tài liệu dưới đây
chạy trước bản sửa precision này.

### Kết quả benchmark biểu thức

Cả **bốn test benchmark** ES8/ES9 × SCROLL/PIT đều qua. Mỗi bộ thêm 10.000 tài
liệu benchmark bên cạnh dữ liệu kiểm tra tính đúng, so sánh kết quả ở cả ba chế
độ, chạy làm nóng hai lần cho mỗi chế độ, rồi đo ba lần xen kẽ. Mọi lượt đều
cho kết quả tương đương.

Ba chế độ trong bảng, theo thứ tự từ trái sang phải trong mỗi ô số liệu:

1. **Local**: tắt pushdown vào connector, xử lý tại Trino.
2. **Native**: cho phép native query, tắt scalar script pushdown.
3. **Script**: cho phép script và computed projection; vẫn ưu tiên native query
   khi có thể, không ép native predicate chuyển thành script.

Đơn vị là **mili giây**, lấy trung vị của ba lần đo thời gian truy vấn từ đầu
đến cuối; số thấp hơn là nhanh hơn.

| Chiến lược | Truy vấn | ES8 Local / Native / Script (ms) | ES9 Local / Native / Script (ms) |
| --- | --- | --- | --- |
| SCROLL | Lọc khoảng bằng native query | 281 / 26 / 23 | 257 / 35 / 30 |
| SCROLL | Lọc bằng `sin` | 290 / 283 / 68 | 262 / 264 / 74 |
| SCROLL | Prefix kết hợp `sin` | 285 / 282 / 75 | 282 / 294 / 93 |
| SCROLL | Lọc bitwise | 260 / 293 / 67 | 250 / 254 / 75 |
| SCROLL | Computed projection | 286 / 267 / 335 | 308 / 294 / 381 |
| PIT | Lọc khoảng bằng native query | 353 / 58 / 60 | 251 / 23 / 23 |
| PIT | Lọc bằng `sin` | 338 / 329 / 88 | 252 / 249 / 65 |
| PIT | Prefix kết hợp `sin` | 328 / 311 / 86 | 260 / 284 / 67 |
| PIT | Lọc bitwise | 296 / 348 / 78 | 253 / 249 / 69 |
| PIT | Computed projection | 316 / 309 / 820 | 271 / 244 / 794 |

Ca native range đếm các dòng có `n > 5000`. Các ca lọc còn lại đếm các dòng
thỏa `sin(d) > 0`, prefix kết hợp `sin`, hoặc `bitwise_and(n, 1) = 1`.
Ca projection tính tổng một biểu thức `CASE` dùng `sin`.

Trong bộ dữ liệu này, script giúp các ca lọc `sin` và bitwise nhanh hơn khoảng
3–4 lần so với xử lý tại Trino. Computed projection bằng runtime field chậm hơn,
đặc biệt với PIT. Script pushdown vẫn cần được bật chủ động qua cấu hình.
Các số đo trên máy dùng chung phản ánh độ trễ truy vấn tổng thể, không đo riêng
CPU Elasticsearch và không khẳng định mọi workload đều nhanh hơn.

### Trạng thái CI

Workflow `elasticsearch-expression-pushdown.yml` đã được cấu hình để chạy test
planner và bộ kiểm tra connector theo ma trận ES8/ES9, dùng container mới.
**CI remote chưa chạy**; các kết quả cục bộ ở trên không thay thế cho một lượt
CI remote thành công.

## Quy trình kiểm thử khi thay đổi kiến trúc

Quy trình này áp dụng khi thay đổi bộ lập kế hoạch, biểu diễn trung gian của
điều kiện lọc, trạng thái table handle, vòng đời thực thi hoặc ranh giới kiến
trúc khác của connector Elasticsearch. Khi kiến trúc thay đổi, cần rà soát lại
các test hiện có để bảo đảm chúng vẫn kiểm tra hành vi đang dùng trong sản phẩm.

### Các bước bắt buộc

1. Lập danh mục toàn bộ bộ kiểm thử trong `plugin/trino-elasticsearch`.
2. Xác định các test chịu ảnh hưởng trực tiếp hoặc gián tiếp bởi thay đổi.
3. Ghi rõ mỗi test kiểm tra ngữ nghĩa SQL/Elasticsearch, kiến trúc hiện tại,
   nhánh tương thích còn được sử dụng hoặc phần triển khai đã được thay thế.
4. Trước khi sửa kết quả mong đợi, xác định hành vi đó còn là yêu cầu của sản phẩm.
5. Thay test của helper và biểu diễn đã ngừng dùng bằng test ở thành phần đang
   chịu trách nhiệm thực hiện hành vi đó.
6. Chạy lại toàn bộ bộ kiểm thử connector, gồm tích hợp Elasticsearch 8 và 9.
7. Rà soát độ bao phủ sau khi chạy để bảo đảm hành vi đã chuyển sang thành phần
   mới vẫn được kiểm tra.

### Điều kiện lọc sơ bộ phải giữ đủ dòng có thể khớp

Trino có thể kiểm tra lại các dòng ES trả về và loại những dòng không thỏa SQL.
Các dòng đã bị ES loại sẽ không được Trino khôi phục.

- `PREFILTER` là bộ lọc sơ bộ được phép trả thêm dòng. Nó phải giữ đủ mọi dòng
  thỏa SQL, sau đó Trino kiểm tra lại điều kiện gốc.
- `APPROXIMATE` là phép lọc gần đúng, có thể trả thêm hoặc bỏ sót dòng. Chỉ chế
  độ `UNSAFE` được bật rõ ràng mới cho phép hành vi này.

Biến đổi văn bản khi lập chỉ mục như loại từ dừng, rút gọn từ, đổi chữ hoa/thường,
bỏ dấu hoặc tách từ cần có chứng minh không bỏ sót dòng trước khi dùng để lọc
sơ bộ trong chế độ an toàn.

### Giữ quyết định của bộ lập kế hoạch

Hai trường trong mã có ý nghĩa riêng.

- `remaining` chứa cây con chưa do bộ lập kế hoạch xử lý. Nhánh tương thích có
  thể tiếp tục xem xét và dịch cây con đó.
- `residual` chứa phần bộ lập kế hoạch đã quyết định giữ tại Trino để kiểm tra
  lại. Nhánh tương thích phải tôn trọng quyết định này.

OR chỉ dịch được một phần, NOT chưa chứng minh đúng ngữ nghĩa, biểu thức vượt
ngân sách tài nguyên và dạng full-text bị chế độ SAFE từ chối đều thuộc quyết
định giữ tại Trino của bộ lập kế hoạch.

### Phân biệt điều kiện trên tài liệu và trên cùng một phần tử

Trường nhiều giá trị của ES có thể dùng các giá trị khác nhau để thỏa từng
điều kiện. Ví dụ, tài liệu chứa `[5, 25]` thỏa đồng thời hai điều kiện độc lập.

```text
Range(field > 10)
AND
Range(field < 20)
```

Giá trị 25 thỏa điều kiện đầu, còn 5 thỏa điều kiện sau. Gộp thành
`Range(10 < field < 20)` sẽ loại nhầm tài liệu này.

Bộ chuẩn hóa Remote Predicate IR được làm phẳng và loại trùng các biểu thức
boolean. Việc gộp khoảng chỉ được thực hiện ở thành phần chứng minh được hai
biên áp dụng cho cùng một giá trị, chẳng hạn bộ dịch lambda `any_match` khi hai
biên cùng áp dụng cho một phần tử mảng.

## Các lớp kiểm thử cần có

### 1. Kiểm thử đơn vị bộ dịch và IR

- Kết quả dịch và lý do chấp nhận hoặc từ chối.
- Mức thực thi `EXACT`, `PREFILTER` hoặc `APPROXIMATE`.
- Phần chưa xử lý và phần đã được quyết định giữ tại Trino.
- Chuẩn hóa IR bảo toàn ngữ nghĩa.
- Tuần tự hóa và đọc lại trạng thái table handle.

### 2. Kiểm thử bộ lập kế hoạch và ghép điều kiện

- AND và OR dịch được toàn bộ hoặc một phần.
- Các cách ghép mức `EXACT`, `PREFILTER` và `APPROXIMATE`.
- Giữ hoặc loại phần Trino kiểm tra lại.
- Gọi lặp `applyFilter` đạt trạng thái ổn định.
- Ghép với điều kiện đã được đẩy xuống ES.
- Phân biệt phạm vi tài liệu và cùng một phần tử mảng.
- Chỉ gộp khoảng cùng trường khi có chứng minh cùng giá trị.
- Giữ xử lý tại Trino khi vượt ngân sách tài nguyên.
- Giữ NOT tại Trino cho tới khi chứng minh tương đương với NULL và trường thiếu.
- Nhánh metadata cũ tôn trọng các quyết định từ chối của bộ lập kế hoạch.

### 3. Kiểm thử ranh giới metadata

`TestRuleBasedElasticsearchMetadata` kiểm tra điều phối thực thi và các nhánh
tương thích vẫn còn được sử dụng. Test nhận diện điều kiện và hạ biểu diễn đã
ngừng dùng cần được đặt ở thành phần hiện đang chịu trách nhiệm cho hành vi đó.

### 4. Kiểm thử sinh Query DSL

Kiểm tra cây truy vấn Elasticsearch sinh từ IR đã ghép, gồm cây boolean ổn định,
chia lô `terms`, khoảng giá trị, điều kiện full-text và các lớp bọc mức thực thi.

### 5. Kiểm thử chấp nhận Elasticsearch 8 và 9

Thay đổi kiến trúc ảnh hưởng tới điều kiện đẩy xuống ES cần chạy trên cả hai
phiên bản và đối chiếu kết quả với ngữ nghĩa SQL tại Trino.

- So sánh bằng, khoảng, LIKE và regexp trên cột scalar.
- Keyword và văn bản qua bộ phân tích.
- Bộ phân tích biến đổi văn bản nguồn, nhất là ca có thể bị bộ lọc sơ bộ bỏ sót.
- Điều kiện đồng thời trên cùng trường và nhiều trường.
- OR giữa các nhánh chính xác hoặc lọc sơ bộ đã được chứng minh an toàn.
- OR trộn nhánh dịch được và nhánh giữ tại Trino.
- Kiểm tra thuộc mảng kiểu nguyên thủy.
- Ràng buộc cùng phần tử của `any_match`.
- NULL, trường thiếu, mảng rỗng và phần tử NULL trong mảng nguồn.
- Giữ đúng chữ hoa/thường của tên trường ES.
- IN/Terms lớn và xử lý khi vượt ngân sách request.
- Bộ lọc động.
- Bảo toàn LIMIT và trạng thái tổng hợp khi table handle có điều kiện remote.

## Các quyết định rà soát P1.2

- `ElasticsearchPredicateTranslation` và `ElasticsearchPredicateComposer` là
  hai thành phần chính để kiểm tra ngữ nghĩa.
- OR chưa dịch đủ, NOT chưa chứng minh đúng, biểu thức vượt tài nguyên và
  full-text chưa chứng minh an toàn thuộc phần bộ lập kế hoạch giữ tại Trino.
- So sánh bằng và LIKE trên văn bản qua bộ phân tích chỉ được lọc sơ bộ ở chế
  độ SAFE khi chứng minh giữ đủ dòng có thể khớp. UNSAFE cho phép gần đúng.
- `ElasticsearchRemotePredicateNormalizer` làm phẳng, loại trùng và chuẩn hóa
  đệ quy. Gộp khoảng cùng giá trị thuộc các bộ dịch có chứng minh phù hợp,
  gồm bộ dịch `any_match` hiện có.
- Các khoảng độc lập có vẻ mâu thuẫn vẫn được giữ thành các nhánh riêng cho
  tới khi IR và chứng minh cùng giá trị cho phép rút gọn mạnh hơn.
- `TestRuleBasedElasticsearchMetadata` kiểm tra điểm ổn định của điều phối,
  phần Trino kiểm tra lại và việc tôn trọng ranh giới tương thích.
- Các test hạ full-text qua `TupleDomain` tổng hợp đã hết hiệu lực khi luồng
  thực thi chuyển trực tiếp sang Remote Predicate IR. Helper chỉ phục vụ những
  test đã hết hiệu lực cũng cần được loại bỏ.
- Bộ chấp nhận ES8/ES9 của P1.2 kế thừa các ca hồi quy bắt buộc từ P0 và P1.1.

## Lệnh kiểm tra trước khi hoàn tất

Trong lúc triển khai có thể chạy các lớp bị ảnh hưởng. Để chốt thay đổi kiến
trúc, cần chạy đầy đủ bộ kiểm thử module trong phạm vi ES8/ES9.

```bash
./mvnw -pl :trino-elasticsearch -Dtest=<affected-test-class> test
./mvnw -pl :trino-elasticsearch airstyle:check
./mvnw -pl :trino-elasticsearch '-Dtest=Test*,!TestElasticsearch7*' test
```

Ma trận GitHub CI cũng cần thành công. Phân tích riêng nguyên nhân lỗi connector,
biên dịch, Airstyle, Error Prone, ES8 và ES9.

## Bằng chứng để chốt giai đoạn

PR thay đổi kiến trúc cần ghi lại đầy đủ các mục sau.

- Các hợp đồng kiến trúc lâu dài đã thay đổi.
- Các lớp test hiện có đã được rà soát.
- Các test hết hiệu lực đã được bỏ hoặc viết lại, kèm lý do.
- Các test mới thay thế độ bao phủ ngữ nghĩa tương ứng.
- Kết quả đầy đủ của bộ connector.
- Kết quả Elasticsearch 8 và Elasticsearch 9.
- Xác nhận giai đoạn tiếp theo dùng được kiến trúc hiện tại.
