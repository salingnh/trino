# Trino REST connector: các môi trường mock

Stack độc lập trên `172.16.11.138`, đặt tại `/opt/trino-rest-api-demo`.
VM hiện dùng **mock enrich: 1 triệu source profiles thật trong SQLite trên đĩa**,
chỉ nhận input qua POST; không có API list. Xem [hướng dẫn enrich](README-enrich.md)
để biết curl, SQL, YAML và cách triển khai. Stack hiện chỉ có Trino và enrich-mock,
dùng `compose.enrich.yaml`. Các container JSON Server/SQLite lớn và OpenAPI cũ đã
được thay thế. File cấu hình và dữ liệu cũ được giữ để tham chiếu; các phần bên
dưới mô tả những chế độ cũ, có thể khởi chạy riêng khi cần.

| Thành phần | Địa chỉ |
| --- | --- |
| Trino UI / HTTP / JDBC | `http://172.16.11.138:18096` |
| Mock REST API | `http://172.16.11.138:13000` |
| Mock OpenAPI đang chạy | `http://172.16.11.138:13000/openapi.json` |
| Bảng SQL đang chạy | `rest.default.extract_source` |

Trino chạy một node, dùng base image hiện có
`trino-production-ee86bc0a2e9:485-SNAPSHOT-amd64`, bổ sung plugin được build
từ workspace này. Bytecode của 725 class SPI trong base image khớp SPI dùng
để biên dịch plugin. Phiên bản server hiển thị theo commit base `ee86bc0`.
JSON Server được ghim `1.0.0-beta.15`, dependencies nằm trong
`mock/package-lock.json`.

## Dữ liệu và mapping

### Chế độ SQLite lớn cũ, đã dừng trên VM

`compose.large.yaml` thay backend của service có tên `json-server` bằng mock
Python/SQLite chỉ đọc. Đây là mock riêng có cùng endpoint và envelope phân
trang, không phải tiến trình JSON Server. Python chỉ dùng standard library.

- DB: `/opt/trino-rest-api-demo/large-data/large.sqlite`, mount read-only,
  dung lượng 770.048.000 bytes sau khi tạo đủ dữ liệu và index.
- `posts`: 10.000.000 dòng, ID chuỗi `1`..`10000000`, title `Post <id>`,
  views bằng `id % 1000`.
- `comments`: 10.000.000 dòng, text `Comment <id>`, postId bằng
  `floor((id - 1) / 2) + 1`: mỗi post trong nửa đầu có hai comments.
- `profile`: vẫn là một object `{"name":"typicode"}`.
- Mapping trên host: `etc/rest-tables-large.yaml`, mount đè vào
  `/etc/trino/rest-tables.yaml` trong container. Catalog vẫn là `rest`.
- Mỗi trang 10.000 dòng, tổng 1.000 trang/bảng. Response chứa `data`, `items`,
  `pages`, `first`, `prev`, `next`, `last`. Không truyền tham số phân trang thì
  `/posts` và `/comments` trả envelope trang đầu, không trả cả mười triệu dòng.
- Filter `id`, `views`, `postId` dùng SQLite index. Mock giữ đúng kiểu ID chuỗi,
  nên mapping lớn bật pushdown `id`, `views`, `post_id`. Các cột khác do Trino lọc.
- Không có filter thì truy vấn SQLite theo khoảng primary key của trang,
  tránh quét OFFSET sâu. Tối ưu này dùng dataset có ID liên tiếp, bất biến.
- POST/PUT/PATCH/DELETE trả 405. Không có response cache; SQLite đọc theo trang,
  không nạp cả bảng vào RAM.

```sh
curl 'http://172.16.11.138:13000/metadata'
curl 'http://172.16.11.138:13000/posts?_page=1000&_per_page=10000'
```

`.env` trên VM thêm `COMPOSE_FILE=compose.yaml:compose.large.yaml:compose.openapi.yaml`, vì vậy các
lệnh `docker compose` thông thường tự áp dụng chế độ lớn. Chuyển chế độ thủ công:

```sh
docker compose -f compose.yaml -f compose.large.yaml -f compose.openapi.yaml up -d  # SQLite lớn + OpenAPI
docker compose -f compose.yaml -f compose.openapi.yaml up -d                       # JSON Server nhỏ + OpenAPI
```

Để tạo lại dataset ở vị trí mới (generator từ chối ghi đè DB có sẵn):

```sh
python3 large-mock/seed.py --database large-data/large.sqlite --rows 10000000
```

Generator insert từng batch 100.000 dòng, tạo index, xác nhận COUNT thực tế và
`PRAGMA quick_check`, sau đó đổi tên file `.building` thành DB hoàn chỉnh.
Trước khi tạo cần đủ đĩa cho ước lượng DB và tối thiểu 2 GiB dự phòng.

### Chế độ JSON Server nhỏ

`mock/data/db.json` dùng dữ liệu mẫu trong README của
[JSON Server](https://github.com/typicode/json-server): hai posts, hai comments
cùng thuộc post `1`, và một profile. ID của JSON Server v1 là chuỗi,
mapping dùng `varchar`.

`etc/catalog/rest.properties` trỏ tới `http://json-server:3000/` qua Docker DNS.
`etc/rest-tables.yaml` khai báo ba bảng:

| Bảng SQL | API | Cách đọc |
| --- | --- | --- |
| `rest.default.posts` | `GET /posts` | `_page`, `_per_page`, rows `/data`, tổng trang `/pages` |
| `rest.default.comments` | `GET /comments` | giống posts, đổi `text` thành `comment_text`, `postId` thành `post_id` |
| `rest.default.profile` | `GET /profile` | một request, response object ở root |

`pageSize: 1` cố ý tạo hai request cho một lần scan hai bản ghi để kiểm tra
phân trang. Có thể tăng lên `100` khi dùng dữ liệu lớn hơn.
`WHERE views = 200` được bind thành query parameter `views=200`.
Các cột chuỗi được Trino lọc sau khi đọc: JSON Server beta.15 tự ép query
parameter dạng số thành number, nên `id=2` không khớp ID chuỗi `"2"`.
Mapping cố ý không pushdown filter chuỗi để giữ đúng kết quả SQL.

```sh
curl 'http://172.16.11.138:13000/posts?_page=1&_per_page=1'
```

```sql
SELECT p.id, p.title, count(c.id) AS comment_count
FROM rest.default.posts p
LEFT JOIN rest.default.comments c ON p.id = c.post_id
GROUP BY p.id, p.title
ORDER BY p.id;
```

Kết quả mong đợi: post `1` có hai comments, post `2` có không comments.
JOIN do Trino thực hiện trên dữ liệu đọc từ hai API.

Stock JSON Server hỗ trợ POST để **tạo** bản ghi, vì vậy mapping này chỉ dùng
GET. Muốn thử khả năng POST để đọc của connector cần API search thực sự chỉ
đọc. Connector mặc định `readOnly: true`, không cần khai báo trường này trong YAML.
SQL INSERT/UPDATE/DELETE không được hỗ trợ.

## Tài nguyên và streaming

Auth API chỉ có một thuộc tính catalog: `rest-api.bearer-token` (giá trị chỉ chứa
token; connector tự thêm `Bearer`). Hai mock hiện không yêu cầu auth nên bỏ dòng
này. API cần auth có thể dùng `rest-api.bearer-token=${ENV:REST_API_BEARER_TOKEN}`
và truyền biến môi trường vào container Trino. Token không được gửi khi lấy schema.

Trino container giới hạn 4 GiB RAM, không dùng swap, JVM heap 2 GiB; mock API
giới hạn 256 MiB. Trino đặt query memory 1 GB, per-node 768 MB, heap headroom
512 MB. Đây là cấu hình lab nhỏ, cần điều chỉnh theo workload thực tế.

Connector giữ streaming JSON và báo bộ nhớ cho Trino; không có cấu hình quota
RAM, trần byte response/record hay số trang tối đa riêng. Timeout HTTP là `60s`, tối đa hai
lần retry đủ điều kiện. Không có response cache, rate limit, chia scan song song
hoặc failover worker; Trino đặt `retry-policy=NONE`.

Dataset SQLite lớn bất biến và mount read-only. JSON Server nhỏ dùng JSON file,
không có đảm bảo snapshot khi dữ liệu thay đổi giữa các trang. Full JOIN vẫn cần
bộ nhớ Trino theo kích thước dữ liệu phía build của JOIN. Các metrics connector
vẫn có trong `rest.system.runtime_metrics`.

## Vận hành trên VM

```sh
cd /opt/trino-rest-api-demo
docker compose ps
docker compose logs --tail 100 trino json-server
docker compose restart trino
```

Sau khi sửa mapping hoặc cấu hình Trino, restart service `trino`.
`restart: unless-stopped` bật khởi động lại container; không phải query failover.
Log mỗi service giới hạn ba file, mỗi file 10 MB.

Dừng stack bằng `docker compose down`. Không thêm `-v` nếu muốn giữ volume
Trino. Dữ liệu nhỏ ở `mock/data/db.json`, dữ liệu lớn ở `large-data/large.sqlite`.

## Build lại

Từ root repository, build plugin theo hướng dẫn phát triển của repository,
sau đó giải nén ZIP plugin vào `runtime/plugin`:

```sh
python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile
target = Path('testing/rest-api-json-server-lab/runtime/plugin')
target.mkdir(parents=True, exist_ok=True)
with ZipFile('plugin/trino-rest-api/target/trino-rest-api-485-SNAPSHOT.zip') as archive:
    for item in archive.infolist():
        if item.filename.endswith('.jar'):
            (target / Path(item.filename).name).write_bytes(archive.read(item))
PY
```

Copy thư mục lab và runtime sang VM, giữ `.env` hiện có. Khi triển khai lần
đầu, copy `.env.example` thành `.env` (dataset nhỏ + OpenAPI);
thêm `compose.large.yaml` vào `COMPOSE_FILE` như trên sau khi đã tạo DB lớn.
Base image Trino nêu trên phải tồn tại trên Docker host.
Nếu chỉ cập nhật plugin và tag base cũ đã được dọn, có thể dùng image lab đã
xác nhận cùng SPI làm base qua `--build-arg TRINO_BASE_IMAGE=<image-tag>`.

```sh
cd /opt/trino-rest-api-demo
chown -R 1000:1000 mock/data
docker compose config --quiet
docker compose build
docker compose up -d
```

## Kiểm tra qua HTTP và SQL

Python 3 standard library, không cần cài dependencies. Với dataset lớn:

```sh
cd /opt/trino-rest-api-demo
python3 -m unittest discover -s large-mock -p 'test_*.py' -v
python3 verify-large.py
```

`verify-large.py` kiểm tra trang đầu/giữa/cuối, filter ID cuối, JOIN có filter,
sau đó quét đủ 20 triệu dòng qua connector bằng SQL COUNT/MIN/MAX/SUM.
Kết quả ở `results/verification-large.json`, bao gồm thời gian và số API requests.
Truy vấn COUNT đọc toàn bộ dữ liệu, không lấy COUNT từ metadata của API.

## Mock OpenAPI và tài liệu Markdown

Mock riêng ở `http://172.16.11.138:13001`, dataset ba khách hàng và sáu đơn hàng,
không thay đổi dataset SQLite 20 triệu dòng. Hướng dẫn tiếng Việt nằm trong
[rest-api-spec.md](../../docs/src/main/sphinx/connector/rest-api-spec.md), dùng
ví dụ và chú thích từng dòng để giải thích YAML. Bản sao trên VM:
`/opt/trino-rest-api-demo/rest-api-spec.md`.

- `/openapi.json`: tài liệu OpenAPI 3.0.3, có operationId và response schema.
- `/customers`, `/orders`: GET phân trang bằng `page`, `page_size`.
- `/customers/search`: POST chỉ đọc; nhận filter trong array lồng nhau và phân
  trang qua body. Bảng `customers_template` gọi endpoint này bằng JSON template;
  body chỉ hỗ trợ thay placeholder trong chuỗi `bodyTemplate`.
- `/info`: GET trả object root; phương thức ghi trả 405.
- `/rest-tables-large.yaml`, `/rest-openapi.yaml`: tải cấu hình gốc.

Catalog `openapi`, schema `default`, dùng `etc/catalog/openapi.properties` và
`etc/rest-openapi.yaml`. Không có `columns` trong YAML của catalog này. Tên cột và
kiểu SQL suy ra từ schema response của operationId tương ứng. Endpoint, shape/rows,
filter binding và quy tắc phân trang vẫn khai báo trong YAML.

Nguồn schema khai báo trong `etc/rest-openapi.yaml`:

```yaml
openapi: http://openapi-mock:3000/openapi.json
```

Có thể đổi cùng trường này thành `/opt/rest-api/openapi.json` để dùng file đã
mount từ `openapi-mock/openapi.json`. Path tương đối tính từ thư mục chứa YAML;
URL hỗ trợ HTTP/HTTPS. `rest-api.spec-location` trong catalog đã được bỏ.
Schema được nạp lúc tạo catalog; sửa tài liệu phải nạp lại catalog/restart Trino.

```sql
DESCRIBE openapi.default.customers;
SELECT id, name, address.city, tags FROM openapi.default.customers;
SELECT id, name FROM openapi.default.customers_template
WHERE id IN (1, 3) AND active = true;
SELECT c.name, count(o.id), sum(o.total)
FROM openapi.default.customers c
LEFT JOIN openapi.default.orders o ON c.id = o.customer_id
GROUP BY c.name ORDER BY c.name;
```

DBeaver: `jdbc:trino://172.16.11.138:18096/openapi/default`, username bất kỳ,
password trống, SSL tắt. Kết nối cũ tới catalog `rest` vẫn dùng được.

Sau khi sửa schema hoặc mock, từ thư mục lab:

```sh
python3 openapi-mock/build_spec.py
python3 -m unittest discover -s openapi-mock -p 'test_*.py' -v
docker compose build openapi-mock
docker compose up -d
docker compose restart trino
python3 verify-openapi.py
```

Nếu VM không truy cập được Docker Hub, có thể build mock từ image đã sao lưu:

```sh
docker compose build --build-arg MOCK_BASE_IMAGE=trino-rest-api-openapi-mock:before-body-template openapi-mock
```

`verify-openapi.py` đối chiếu checksum tài liệu, DESCRIBE các kiểu scalar, row,
array, date/time; kiểm tra phân trang, filter, JOIN và catalog lớn hiện có.
Bảng POST được kiểm tra cả quét nhiều trang, binding kiểu number/boolean,
SQL IN thành JSON array và JOIN. `etc/rest-openapi.yaml` có sẵn ví dụ;
template dùng `bodyTemplateDelimiters: ["{{", "}}"]`, có thể đổi cặp dấu nếu cần.
Không cần build lại Java plugin khi chỉ sửa chú thích, mock hoặc mapping.

Với dataset nhỏ:

```sh
cd /opt/trino-rest-api-demo
python3 verify.py
```

Script kiểm tra health, ba bảng, phân trang, filter, kết quả rỗng, JOIN,
hai lần scan tạo thêm bốn API requests (không cache), INSERT bị từ chối và
nội dung mock không đổi. Kết quả lưu `results/verification.json`.
Các câu SQL tương ứng nằm trong `manual-tests.sql`.
