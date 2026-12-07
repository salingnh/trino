# Đặc tả REST API connector và YAML v1

Cập nhật ngày 07/12/2026 cho checkout `485-SNAPSHOT`, nền `internal/production`.

## Các nhóm cấu hình chính

| Nhóm cấu hình | Câu hỏi cần trả lời | Ví dụ |
| --- | --- | --- |
| **Request HTTP** | Gọi API nào, gửi tham số gì? | `method`, `path`, `queryParameters` |
| **Vị trí JSON** | Lấy dữ liệu ở đâu trong response? | `rows`, `pointer` |
| **Cột SQL** | Trino nhìn thấy cột nào, kiểu gì? | `columns`, `type` |
| **Phân trang** | Lấy trang tiếp theo và dừng thế nào? | `pagination`, `end`, `limit` |
| **HTTP** | Deadline và số lần thử lại là bao nhiêu? | `http.timeout`, `http.maxRetries` |

## Bắt đầu từ ví dụ lab enrich

Lab Docker mặc định chạy Trino và mock enrich tại `127.0.0.1:18096`, bảng
`rest.default.extract_source`. Mock có một triệu source profiles trong SQLite;
endpoint POST bắt buộc truyền `sources`, không có API list. Các mock khác trong
lab (`large-mock`, `openapi-mock`) dùng để tham chiếu thêm các kiểu phân trang
và schema.

| Thành phần | Vị trí |
| --- | --- |
| API enrich | `http://127.0.0.1:13000/api/scrap-command/v1/Scrap/ExtractSource` |
| YAML mẫu | `testing/rest-api-json-server-lab/etc-enrich/rest-enrich.yaml` |
| OpenAPI | `http://127.0.0.1:13000/openapi.json` |
| JDBC | `jdbc:trino://127.0.0.1:18096/rest/default` |

```sql
SELECT actor_id, actor_username, url, is_social
FROM rest.default.extract_source
WHERE url IN ('https://facebook.com/user0000001', 'https://facebook.com/user1000000');
```

SQL trên lần lượt gửi hai request POST (mỗi URL một request) với `"sources": [{{sources}}]`.
YAML dùng `bodyTemplate`, binding `sources` lấy cột `url`, `required: true`; response đọc
array tại `/result`. Không có input thì báo lỗi trước HTTP. Các cột infer từ
OpenAPI operation `extractSources`. Actor ID là varchar, is_social là boolean.

**File catalog chọn base URI và YAML.** Catalog `rest` mẫu:

```properties
# File: testing/rest-api-json-server-lab/etc-enrich/catalog/rest.properties
connector.name=rest_api
rest-api.base-uri=http://enrich-mock:3000/
rest-api.mapping-file=/etc/trino/rest-enrich.yaml
```

Docker mount thư mục `etc-enrich` vào `/etc/trino`. `enrich-mock` là tên service
Docker. Các ví dụ posts/comments/customers dưới đây giải thích những kiểu API
khác nhau trong các lab tham chiếu.
Hướng dẫn mock enrich nằm trong `testing/rest-api-json-server-lab/README-enrich.md`
của repository.

## Phân biệt path, rows và pointer trước khi đọc YAML

API `GET /comments` trả JSON như sau (đã rút gọn danh sách bản ghi):

```json
{
  "pages": 1000,
  "items": 10000000,
  "data": [
    {"id": "3", "text": "Comment 3", "postId": "2"},
    {"id": "4", "text": "Comment 4", "postId": "2"}
  ]
}
```

| Cấu hình | Điểm bắt đầu tìm | Ý nghĩa |
| --- | --- | --- |
| `path: /comments` | Base URI của catalog | Gọi endpoint HTTP `/comments` |
| `rows: /data` | Root response | Lấy mảng record tại field `data` |
| `end.pointer: /pages` | Root response | Đọc số `1000` để biết tổng số trang |
| `post_id.pointer: /postId` | Từng record trong `data` | Lấy `"2"` làm giá trị cột SQL `post_id` |

**Dấu `/` của JSON Pointer nghĩa là đi vào một field trong JSON.** `/pages` không
phải API cần gọi thêm. `pages` là metadata điều khiển scan, không cần khai báo
thành cột SQL.

### Vì sao có cột có pointer, có cột không?

Nếu bỏ pointer của cột, mặc định connector lấy field trùng tên cột. Hai khai báo
sau tương đương:

```yaml
id: {type: varchar}
```

Hoặc viết rõ pointer:

```yaml
id: {type: varchar, pointer: /id}
```

Khi đổi tên cột, phải chỉ rõ vị trí:

```yaml
post_id:
  type: varchar
  pointer: /postId   # SQL là post_id, JSON là postId.
```

Bản YAML đầy đủ bên dưới khai báo mọi pointer để dễ theo dõi. Với
`end.type: total_pages`, luôn cần chỉ rõ field chứa tổng số trang: `/pages`,
`/total_pages` hay đường dẫn khác tùy API.

### Array hay object?

Connector **tự suy diễn** giá trị tại `rows` là array hay object từ schema
OpenAPI (khi `source: openapi`) và từ dữ liệu JSON trả về; không cần khai báo
`format` hay `shape` trong `response`.

**Array: mỗi object trong mảng thành một dòng SQL.** Với JSON comments phía
trên, dùng:

```yaml
response:
  rows: /data
```

**Object: object được chọn thành một dòng SQL.** API `/profile` trả:

```json
{"name": "typicode"}
```

Dùng cấu hình:

```yaml
read:
  method: GET
  path: /profile
  mode: single_request
  response:
    rows: ''         # Chuỗi rỗng chọn ngay root response.
```

Nếu response là mảng ngay root, ví dụ `[{"id":"1"},{"id":"2"}]`, cũng chỉ cần
`rows: ''`. Object response chỉ dùng với `single_request`.

## Request lấy tham số từ câu SQL như thế nào?

```yaml
queryParameters:
  post_id: postId    # Trái: tên cột SQL. Phải: tên query parameter API.
```

```sql
SELECT * FROM rest.default.comments WHERE post_id = '2';
```

Request tương ứng có dạng:

```http
GET /comments?postId=2&_page=1&_per_page=10000 HTTP/1.1
Host: json-server:3000
```

Đây là binding điều kiện bằng, không nhúng cả câu SQL vào URL. Giá trị query
parameter đi qua URL dưới dạng chuỗi; kiểu cột response vẫn giữ theo schema.
Những điều kiện không hỗ trợ pushdown được Trino kiểm tra sau khi đọc dữ liệu.

`pointer: /postId` và `post_id: postId` có vai trò khác nhau: pointer lấy giá trị
**response → cột SQL**; queryParameters lấy filter **SQL → request HTTP**.

## Phân trang: pageSize và limit khác nhau

```yaml
pagination:
  type: page
  pageParameter: _page
  firstPage: 1
  sizeParameter: _per_page
  pageSize: 10000
  end:
    type: total_pages
    pointer: /pages
limit:
  mode: all
```

- `pageSize: 10000`: xin 10.000 dòng mỗi trang. Với 10 triệu dòng, scan đủ bảng
  cần 1.000 request, lần lượt `_page=1` đến `_page=1000`.
- `limit.mode: all`: chủ đích đọc hết các trang cần thiết. Muốn giới hạn có chủ
  đích, dùng `limit: {mode: pages, count: 5}`.
- `end.pointer: /pages`: API trả `pages: 1000` thì dừng sau trang cuối, không
  cần khai báo trần số trang.

## Timeout HTTP và theo dõi bộ nhớ

| Cấu hình hiện tại | Phạm vi áp dụng | Khi vượt giới hạn |
| --- | --- | --- |
| `timeout: 60s` | Một lần lấy trang, gồm kết nối, đọc body, retry/backoff | Request/query lỗi |
| `maxRetries: 2` | Tối đa hai lần thử lại sau lần đầu, trong cùng deadline | Hết lượt thì lỗi nếu request chưa thành công |

Timeout 60 giây là **mỗi trang**, không phải toàn bộ câu SQL. Ba attempt không
được cộng thành 180 giây. Retry chỉ áp dụng lỗi đủ điều kiện; không tự đọc lại
một response đang được tiêu thụ dở.

**Streaming có sẵn**, không cần khai báo `streaming: true`. Connector đọc và
parse dần, không nạp cả bảng vào RAM và không lưu response ra đĩa. RAM của JOIN,
aggregation và sort còn chịu các giới hạn riêng của Trino, xem
[hướng dẫn bộ nhớ](rest-api-memory.md).

## YAML đầy đủ của catalog rest, chú thích từng dòng

Nội dung sau `#` là chú thích, không thay đổi cấu hình. Bản này dùng cùng ý nghĩa cấu hình với dataset lớn trên VM.

```yaml
# CẤU HÌNH: catalog rest, schema SQL default. Base URI ở catalog/rest.properties.
# /data và /pages chỉ vị trí trong JSON response, không phải endpoint HTTP.
version: 1                         # Phiên bản định dạng cấu hình connector.
http:                              # Mặc định chung cho mọi bảng.
  timeout: 60s                     # Deadline MỘT trang, gồm body + retry + backoff.
  maxRetries: 2                    # Tối đa 3 attempt trong cùng deadline 60s.
tables:                            # Tên bên dưới trở thành tên bảng SQL.
  posts:                           # SELECT * FROM rest.default.posts
    schema:
      source: inline               # Tự khai báo cột, không infer từ OpenAPI.
    columns:
      id:
        type: varchar              # ID API là chuỗi, ví dụ "2".
        pointer: /id               # Field id TRONG TỪNG RECORD của data.
      title:
        type: varchar
        pointer: /title            # Field title trong từng record.
      views:
        type: bigint               # Số nguyên SQL 64 bit.
        pointer: /views
    read:
      method: GET                  # Phương thức HTTP chỉ đọc.
      path: /posts                 # Endpoint: base URI + /posts.
      mode: paged                  # Đọc các trang tuần tự, một split cho scan.
      queryParameters:             # TRÁI: cột SQL. PHẢI: query parameter HTTP.
        id: id                     # WHERE id = '2' -> ?id=2
        views: views               # WHERE views = 200 -> ?views=200
      response:
        rows: /data                # Chọn mảng data từ ROOT response.
      pagination:
        type: page                 # Dùng số trang, không dùng cursor/offset.
        pageParameter: _page       # Query parameter số trang: ?_page=1
        firstPage: 1               # Trang đầu mang số 1.
        sizeParameter: _per_page   # Query parameter số dòng/trang.
        pageSize: 10000            # Yêu cầu 10.000 dòng/trang, không giới hạn toàn SQL.
        end:
          type: total_pages        # Dừng sau tổng số trang API công bố.
          pointer: /pages          # Field pages từ ROOT response, ví dụ 1000.
      limit:
        mode: all                  # Chủ đích đọc hết các trang cần thiết.
  comments:                        # SELECT * FROM rest.default.comments
    schema:
      source: inline
    columns:
      id:
        type: varchar
        pointer: /id
      comment_text:
        type: varchar
        pointer: /text             # SQL comment_text lấy từ JSON text: đổi tên cột.
      post_id:
        type: varchar
        pointer: /postId           # SQL post_id lấy từ JSON postId, đúng chữ hoa I.
    read:
      method: GET
      path: /comments              # Endpoint HTTP, khác với pointer trong JSON.
      mode: paged
      queryParameters:
        id: id                     # WHERE id = '4' -> ?id=4
        post_id: postId            # WHERE post_id = '2' -> ?postId=2
      response:
        rows: /data                # /data là mảng: mỗi phần tử -> một dòng SQL.
      pagination:
        type: page
        pageParameter: _page
        firstPage: 1
        sizeParameter: _per_page
        pageSize: 10000            # 10 triệu dòng -> 1.000 trang khi quét hết.
        end:
          type: total_pages
          pointer: /pages          # Field pages ngoài data, không phải cột SQL.
      limit:
        mode: all
  profile:                         # SELECT * FROM rest.default.profile
    schema:
      source: inline
    columns:
      name:
        type: varchar
        pointer: /name             # Field name trong object được chọn.
    read:
      method: GET
      path: /profile
      mode: single_request         # Một request; không khai báo pagination/limit.
      response:
        rows: ''                   # Pointer rỗng chọn ROOT: {"name":"typicode"}.
```

## OpenAPI giúp bỏ phần khai báo columns

Catalog `openapi` khai báo tài liệu như sau:

```properties
connector.name=rest_api
rest-api.base-uri=http://openapi-mock:3000/
rest-api.mapping-file=/etc/trino/rest-openapi.yaml
```

Nguồn OpenAPI nằm trong chính YAML mapping:

```yaml
openapi: http://openapi-mock:3000/openapi.json
```

Hoặc dùng file đã mount trong container:

```yaml
openapi: /opt/rest-api/openapi.json
```

Đường dẫn tương đối được tính từ thư mục chứa YAML. URL hỗ trợ HTTP/HTTPS.
Trên host, tài liệu mẫu ở `testing/rest-api-json-server-lab/openapi-mock/openapi.json`;
có thể xem tại `http://127.0.0.1:13001/openapi.json`.

YAML chọn operation và quy tắc đọc; **không khai báo columns**:

```yaml
tables:
  customers:
    schema:
      source: openapi
      operationId: listCustomers
    read:
      method: GET
      path: /customers
      mode: paged
      response:
        rows: /data
      pagination:
        type: page
        pageParameter: page
        firstPage: 1
        sizeParameter: page_size
        pageSize: 2
        end:
          type: total_pages
          pointer: /pages
```

Đoạn trên là block `tables` minh họa; file hoàn chỉnh vẫn có `version: 1` và
các cấu hình chung. Connector tìm `operationId: listCustomers`, đọc schema
response 200 rồi tìm schema từng phần tử tại `data[]`.

| Schema trong OpenAPI | Kiểu SQL được suy ra |
| --- | --- |
| `id: integer` | `bigint` |
| `name: string` | `varchar` |
| `active: boolean` | `boolean` |
| `birth_date: string, format: date` | `date` |
| `address: object` có `city`, `country` | `row(city varchar, country varchar)` |
| `tags: array` có items là string | `array(varchar)` |
| `total: number` | `double` |
| `ordered_at: string, format: date-time` | `timestamp(3) with time zone` |

**Infer schema không đồng nghĩa tự đoán phân trang.** Endpoint/method,
`response.rows`, filter binding và quy tắc phân trang vẫn khai báo trong YAML.
Schema được nạp lúc tạo catalog; sửa schema cần nạp lại catalog/restart Trino.

```sql
DESCRIBE openapi.default.customers;
SELECT id, name, address.city, tags FROM openapi.default.customers;

SELECT c.name, count(o.id), sum(o.total)
FROM openapi.default.customers c
LEFT JOIN openapi.default.orders o ON c.id = o.customer_id
GROUP BY c.name ORDER BY c.name;
```

JOIN do Trino thực hiện sau khi connector đọc các API, không đẩy cả phép JOIN
xuống mock. Phần dưới là tra cứu đầy đủ các trường, giá trị mặc định và chế độ
GET/POST chỉ đọc.

## 1. Phạm vi

Connector chỉ đọc qua GET hoặc POST tìm kiếm. Mỗi scan có một split, một worker
đọc các trang tuần tự. JOIN hai bảng có hai scan; Trino vẫn có thể đặt chúng trên
các worker khác nhau. Query độc lập có thể chạy đồng thời.

Không có response/result cache, capture xuống đĩa, NFS, checkpoint, retention,
rate limit, permit hoặc control server. Mỗi scan mới gọi lại API. Body và output
page đang xử lý chỉ là dữ liệu tạm trong RAM, không dùng lại giữa query.

Đặt `retry-policy=NONE` trong cấu hình Trino. Worker chết làm query thất bại.
Connector không có failover hoặc khôi phục trang đã đọc. HTTP retry chỉ thực hiện
trên worker đang chạy; không bật TASK/QUERY retry cho workload này.

SQL INSERT, UPDATE, DELETE, MERGE, CREATE TABLE, CTAS, DROP và TRUNCATE không được
hỗ trợ. GET và POST mặc định `readOnly: true`, không cần khai báo trường này trong
YAML. Cấu hình cũ có `readOnly: true` vẫn hợp lệ; `false` bị từ chối. POST phải
không thay đổi dữ liệu nghiệp vụ và có thể gửi lại an toàn. Mặc định này không
biến một API ghi thành API đọc.

## 2. Catalog

```properties
connector.name=rest_api
rest-api.base-uri=https://api.example.com/v1/
rest-api.mapping-file=/etc/trino/rest/tables.yaml
```

| Thuộc tính | Ý nghĩa |
| --- | --- |
| `rest-api.base-uri` | Origin và prefix chung; `/orders` với base `/v1/` thành `/v1/orders` |
| `rest-api.mapping-file` | Đường dẫn file YAML v1 trên node; dùng một trong hai với `rest-api.mapping-yaml` |
| `rest-api.mapping-yaml` | Nội dung YAML v1 truyền trực tiếp qua cấu hình hoặc SQL `CREATE CATALOG`; không cần đặt file lên worker |
| `rest-api.bearer-token` | Token API, không gồm tiền tố `Bearer`; bỏ trống thì không gửi auth; giá trị được che trong log cấu hình |

### Tạo catalog động bằng SQL (`rest-api.mapping-yaml`)

Khi Trino bật `catalog.management=dynamic`, có thể truyền trực tiếp nội dung
YAML qua `CREATE CATALOG` mà không cần restart Trino hay copy file YAML lên các
worker:

```sql
CREATE CATALOG my_rest USING rest_api
WITH (
  "rest-api.base-uri" = 'https://api.example.com/v1/',
  "rest-api.mapping-yaml" = 'version: 1
tables:
  orders:
    schema:
      source: inline
    columns:
      id: {type: bigint}
      name: {type: varchar}
    read:
      method: GET
      path: /orders'
);
```

- Chỉ chọn đúng một trong hai thuộc tính: `rest-api.mapping-file` hoặc
  `rest-api.mapping-yaml`. Nếu đặt cả hai hoặc bỏ trống cả hai sẽ báo lỗi.
- Khi dùng `rest-api.mapping-yaml`, trường `openapi` (nếu có) phải là URL
  HTTP/HTTPS hoặc đường dẫn tuyệt đối có mặt trên mọi node; không hỗ trợ đường
  dẫn tương đối. Nếu nội dung YAML có dấu nháy đơn `'`, escape thành `''` trong
  chuỗi SQL.
- Để cập nhật YAML sau khi tạo, chạy `DROP CATALOG my_rest;` rồi `CREATE CATALOG`
  lại với nội dung mới.

### Auth chỉ cần một tham số Bearer token

Khai báo trong file catalog `.properties`, không đặt token trong YAML:

```properties
rest-api.bearer-token=${ENV:REST_API_BEARER_TOKEN}
```

Biến môi trường `REST_API_BEARER_TOKEN` chỉ chứa token, ví dụ `example-token`.
Connector tự gửi header `Authorization: Bearer example-token` cho các request
dữ liệu, kể cả trang tiếp theo và retry. Không ghi thêm chữ `Bearer` trong giá trị.
Nếu API không cần auth thì bỏ dòng này; giá trị rỗng cũng không gửi header.
Token không được gửi khi tải tài liệu OpenAPI. Token không được tự refresh;
đổi token trong cấu hình/môi trường cần nạp lại catalog/restart Trino.

Ba cấu hình cũ `rest-api.authorization`, `rest-api.api-key-header`,
`rest-api.api-key` đã bỏ và bị từ chối khi khởi động. Khi nâng cấp, xóa chúng và
chuyển sang `rest-api.bearer-token`. Connector chỉ hỗ trợ Bearer token hoặc không auth.

Mọi request dữ liệu và next URL phải cùng origin với base URI. Không tự follow
redirect. Schema remote được lấy lúc tạo catalog; các file đọc từ đĩa
(`rest-api.mapping-file` hoặc `openapi` cục bộ) và OpenAPI tải qua HTTP/HTTPS có
giới hạn 16 MiB (chuỗi `rest-api.mapping-yaml` không có trần kích thước riêng của
connector); fetch schema HTTP/HTTPS dùng ngân sách `http` ở gốc YAML và không gửi
credential API sang URL schema. Khi dùng `rest-api.mapping-file`, mọi node phải nạp
cùng file YAML; khi dùng `catalog.management=dynamic` với `rest-api.mapping-yaml`,
Trino phân phối cấu hình catalog qua coordinator mà không cần copy file YAML sang
worker (vẫn cần cùng plugin, `base-uri`, credential API và file OpenAPI cục bộ nếu
khai báo đường dẫn đĩa). Handle mang fingerprint cấu hình; worker từ chối handle
không khớp.

## 3. Cấu hình HTTP

```yaml
http:
  timeout: 60s
  maxRetries: 2
```

Có thể đặt cùng block `http` dưới `tables.<name>.read` để override từng thuộc tính.

| Trường | Mặc định | Ý nghĩa |
| --- | --- | --- |
| `timeout` | `60s` | Deadline chung cho một lần lấy trang, gồm kết nối, gửi request, đọc body, retry và backoff |
| `maxRetries` | `2` | Số lần thử lại sau lần đầu; 0 nghĩa không retry; số nguyên 0–1000 |

Ví dụ `maxRetries: 2` cho tối đa ba attempt trong cùng 60 giây. Hết thời gian thì
dừng dù chưa dùng hết lượt retry. Mỗi trang có deadline riêng. Timeout toàn SQL
do Trino quản lý. Consumer chậm trước khi body được đọc hết vẫn tiêu thụ deadline;
chọn page size và timeout phù hợp.

Chính sách retry được cố định trong code: lỗi transport trước response và HTTP
408, 429, 500, 502, 503, 504. Không retry lỗi JSON/schema, 400/401/403/404 hoặc lỗi
sau khi body streaming bắt đầu được tiêu thụ. Không ghép một phần response cũ với
response mới. Backoff exponential có jitter, từ khoảng 100–200 ms, trần 5 giây;
`Retry-After` có thể dài hơn nếu nằm trong deadline còn lại. Nếu vượt deadline,
request thất bại rõ ràng. POST retry giữ nguyên URL, header và body đã serialize.

Hủy source đóng response, ngắt producer và dừng chờ retry. Các timer không làm I/O
trực tiếp. Request gửi `Cache-Control: no-store`; xem hợp đồng API cho response.

## 4. Schema, request và body binding

| Trường của bảng | Ý nghĩa |
| --- | --- |
| `schema.source` | Bắt buộc: `inline` hoặc `openapi` |
| `schema.operationId` | Bắt buộc khi source openapi; chọn duy nhất operation đúng method GET/POST |
| `columns` | Bắt buộc inline; nếu có trong source openapi thì thay danh sách cột infer |
| `columns.<name>.type` | Kiểu SQL bắt buộc |
| `columns.<name>.pointer` | JSON Pointer trong từng dòng; mặc định `/<name>` |

Hỗ trợ bigint, double, boolean, varchar, date, timestamp(3) with time zone,
array, row, map(varchar,T), json. Varchar yêu cầu JSON string; bigint yêu cầu số
nguyên trong miền int64. Field thiếu hoặc JSON null trở thành SQL NULL. Timestamp
giữ instant và offset theo phút. Các `$ref` phải bundle trong cùng tài liệu.
Swagger 2.0 và OpenAPI 3.0/3.1 được hỗ trợ.

| Trường dưới `read` | Ý nghĩa |
| --- | --- |
| `method` | Bắt buộc: GET hoặc POST |
| `path` | Bắt buộc; có thể có path parameter như `/customers/{id}` |
| `readOnly` | Không bắt buộc; mặc định true cho GET/POST; false bị từ chối |
| `http` | Override timeout/maxRetries của bảng |
| `parameters` | Tham số path/query cố định, scalar; URL encode trước gửi |
| `requiredParameters` | Danh sách tham số path/query phải có trước request |
| `queryParameters` | Ánh xạ tên cột SQL sang tên query parameter |
| `bodyTemplate` | Chuỗi JSON có placeholder `{{...}}`, chỉ POST; là cách duy nhất khai báo request body |
| `bodyTemplateParameters` | Khai báo các placeholder, cột SQL và giá trị mặc định |
| `mode` | `single_request` hoặc `paged`; mặc định paged khi có pagination, ngược lại single_request |
| `response` | Vị trí dòng JSON qua `rows`; mặc định `/data` (tự suy diễn array hoặc object) |
| `pagination` | Quy tắc trang; chỉ dùng với paged |
| `limit` | Đọc hết hay giới hạn số trang có chủ đích |

### Request body chỉ dùng JSON template

Khai báo request body bằng chuỗi JSON nhiều dòng trong `bodyTemplate`, đặt
placeholder ngay tại vị trí cần gán. Connector thay placeholder bằng giá trị
được JSON encode, rồi gửi JSON đến API. Không cần khai báo JSON Pointer cho
biến trong body. Các trường `body` và `bodyParameters` đã bị loại bỏ; YAML còn
sử dụng chúng sẽ bị từ chối khi nạp catalog. Chuyển nội dung object cũ thành
chuỗi JSON và thay từng vị trí binding bằng placeholder tương ứng.

GET không nhận cấu hình body. POST gửi `Content-Type: application/json` và yêu
cầu body gốc là một object JSON; chưa hỗ trợ body dạng text, XML, form hoặc array
ở root. Nếu không khai báo `bodyTemplate`, POST gửi object rỗng `{}`; template
không có biến có thể viết ngắn là `bodyTemplate: '{"tenant":"example"}'`.

Giá trị SQL giữ kiểu JSON: bigint thành number, boolean thành boolean,
varchar thành string, date/timestamp thành chuỗi ISO. Connector kiểm tra lại
filter SQL trên kết quả API. Các cột dùng để bind phải tồn tại trong schema
response; chưa có tham số SQL ảo chỉ dùng cho đầu vào.

### Ví dụ SQL → YAML → body với array lồng nhau

Ví dụ dưới đây là phần `read` của bảng có cột `id` kiểu bigint và `active` kiểu
boolean. SQL:

```sql
SELECT id, name
FROM openapi.default.customers_template
WHERE id IN (1, 3) AND active = true;
```

YAML:

```yaml
read:
  method: POST
  path: /customers/search
  bodyTemplate: |
    {
      "tenant": "example",
      "filters": {
        "groups": [{"ids": [{{id}}], "active": {{active}}}]
      }
    }
  bodyTemplateParameters:
    id:                            # Tên placeholder {{id}}.
      column: id                   # Lấy điều kiện từ cột SQL id.
      default: null                # SELECT * gửi null.
    active:
      column: active
      default: null                # SELECT * gửi null.
  response: {rows: /data}
```

Body được gửi lần lượt cho hai request (`id = 1`, rồi `id = 3`):

```json
{
  "tenant": "example",
  "filters": {"groups": [{"ids": [1], "active": true}]}
}
```

```json
{
  "tenant": "example",
  "filters": {"groups": [{"ids": [3], "active": true}]}
}
```

Mỗi placeholder luôn thay đúng **một giá trị đơn** cho mỗi request (ví dụ đặt
bên trong array `"sources": [{{url}}]`). Khi SQL dùng `IN (...)`, connector tự
lặp lại request tuần tự cho từng giá trị thay vì tự đóng thành array. Không cần
khai báo index hay đường dẫn binding.

Khi không có WHERE, ví dụ trên dùng default `id: null`, `active: null`. Mock quy
ước đó là không lọc; API khác có thể có quy ước khác. Để bắt buộc SQL cung cấp
input, bỏ default và đặt `required: true`.

Dấu `|` là cú pháp YAML để giữ chuỗi nhiều dòng; không có dấu kết thúc riêng.
Khối kết thúc khi gặp dòng không trống có độ thụt lề ít hơn mức nội dung. Trong
ví dụ, dòng `bodyTemplateParameters:` đã ra khỏi chuỗi. Placeholder được xử lý
sau khi đọc YAML.

Placeholder phải chiếm **toàn bộ một giá trị JSON**, không bọc trong dấu nháy.
Ví dụ `"name": {{name}}` đúng; `"name": "{{name}}"` và
`"name": "prefix-{{name}}"` bị từ chối. Connector tự JSON encode chuỗi, thêm
nháy và escape ký tự cần thiết. Số và boolean giữ nguyên kiểu; giá trị `default`
dạng object hoặc array cũng giữ nguyên cấu trúc JSON thay vì biến thành string. Chuỗi chứa dấu nháy, xuống dòng hoặc cả `{{...}}` từ dữ liệu
SQL được xem là dữ liệu, không bị thay thế lần thứ hai. Không có vòng lặp,
biểu thức hoặc thực thi code trong template.

### Các trường của bodyTemplateParameters

`bodyTemplateParameters` ánh xạ tên placeholder sang tên cột SQL bằng cú pháp
ngắn `name: name`, hoặc object:

| Trường | Mặc định | Ý nghĩa |
| --- | --- | --- |
| `column` | Không có | Cột SQL để lấy điều kiện; nếu bỏ thì phải có `default` |
| `default` | Không có | Giá trị JSON khi không có binding; có thể là string, number, boolean, object, array hoặc null |
| `required` | `true` nếu không có default, ngược lại `false` | Thiếu giá trị thì lỗi trước HTTP; false và không có default thì render null |

Ví dụ `tenant: {default: example}` là một placeholder có giá trị cố định.
`name: name` yêu cầu SQL cung cấp điều kiện bằng cho cột name. Mỗi placeholder
phải được khai báo, và mỗi khai báo phải được dùng trong template. Tên chỉ gồm
chữ, số, dấu gạch dưới và không bắt đầu bằng số. Một placeholder có thể lặp lại
ở nhiều vị trí. JSON sai, key trùng hoặc binding đè lên trường phân trang bị
phát hiện khi nạp catalog. JSON gửi đi có thể được chuẩn hóa khoảng trắng.

### Dấu bọc placeholder

Placeholder trong `bodyTemplate` luôn dùng cặp dấu cố định `{{` và `}}` (ví dụ
`{{id}}`). Tùy chọn `bodyTemplateDelimiters` đã bị loại bỏ và bị từ chối khi
nạp catalog. Template chỉ áp dụng cho body, chưa áp dụng cho path, query hay
header.

### Điều kiện SQL nào được bind?

`queryParameters` chỉ bind điều kiện bằng một giá trị scalar khác NULL. Body
`bodyTemplateParameters` bind tập giá trị hữu hạn từ điều kiện bằng hoặc `IN`
(mỗi giá trị chạy một request tuần tự theo template); trường `mode` cũ đã bị
loại bỏ và bị từ chối khi nạp catalog. Nhiều placeholder cùng bind vào một cột SQL
nhận cùng một giá trị trong mỗi request; khi `IN (...)` xuất hiện trên nhiều cột
SQL khác nhau, connector chạy tuần tự qua tích Đề-các (Cartesian product) các giá
trị đó và reset phân trang cho từng tổ hợp. Các điều kiện khoảng, IS NULL, biểu thức
không thể chuyển thành tập giá trị và giá trị cấu trúc không được bind. Trino
vẫn lọc lại các điều kiện đó trên response API; nếu tham số bắt buộc không bind
được thì query thất bại trước HTTP. Chọn default phù hợp với quy ước API nếu cần
hỗ trợ SELECT không có WHERE.

Query parameter dùng chuỗi URL. Body dùng JSON đúng kiểu như phần trên. Sau khi
thay placeholder trong template, connector mới thêm tham số phân trang. Retry
cùng trang giữ nguyên body đã serialize; các trang tiếp theo thay giá trị phân
trang theo cấu hình chung.

## 5. Phân trang tuần tự

API mới nên tuân thủ [hợp đồng cursor chung](rest-api-contract.md). Một trang:

```json
{"data":[{"id":1,"name":"example"}],"next_cursor":"opaque-token"}
```

Trang cuối có `next_cursor: null`. Chuỗi cursor được giữ trong RAM trong suốt scan.
Connector không probe hoặc chia phạm vi trang cho worker khác.

| Trường | Cursor mặc định |
| --- | --- |
| `pagination.type` | Bắt buộc; cursor, page, offset hoặc next_url |
| `pageSize` | 500, số nguyên dương; áp dụng cursor/page/offset |
| `sizeParameter` | `page_size`; query với GET, field body gốc với POST |
| `request.location` | query với GET, body với POST; có thể khai báo header |
| `request.name` | `cursor` với GET; bắt buộc khi dùng header hoặc query tùy biến |
| `request.pointer` | `/cursor` với POST; bắt buộc nếu khai báo location body thủ công |
| `next.location` | body; có thể chọn header hoặc link_header |
| `next.pointer` | `/next_cursor` |
| `end.type` | missing_or_empty_next |

POST gửi `cursor: null` ở trang đầu; GET bỏ tham số cursor trang đầu. Trang tiếp
sử dụng token nhận từ server. URL có thể giữ nguyên khi POST; kiểm tra lặp tính cả
method, URL, header và body. Chuỗi token/URL lặp làm query thất bại.

Page mode dùng `pageParameter` mặc định page, `firstPage` mặc định 1 (chỉ 0 hoặc 1),
sizeParameter và pageSize. Offset dùng offsetParameter mặc định offset,
firstOffset mặc định 0, tăng pageSize sau mỗi trang. POST đặt các giá trị này trong
body, GET trong query. Hai mode phải khai báo `end.type` là short_page, empty_page
hoặc total_pages; total_pages chỉ page và cần `end.pointer`.

GET next_url dùng URL tiếp theo từ body/header/Link; không hỗ trợ POST next_url.
Header next cần name; Link header cần name và rel. Next URL phải cùng origin;
URL tương đối được resolve từ response hiện tại. Connector chỉ hỗ trợ JSON;
`response.format` và `response.shape` đã bị loại bỏ và bị từ chối khi nạp catalog.

`limit` mặc định `{mode: all}` khi paged. Đọc N trang dùng `{mode: pages, count: N}`.
Giới hạn này chủ đích kết thúc scan. Connector không có trần số trang riêng.
Single_request không nhận pagination hoặc limit. Object response chỉ single_request.

Không có cache/snapshot phục hồi. Thứ tự, cursor và tính nhất quán giữa các trang
là trách nhiệm API; dữ liệu thay đổi có thể ảnh hưởng kết quả scan.

## 6. Ví dụ hoàn chỉnh ba API

GET orders đọc page; POST customers tìm kiếm bằng cursor; GET inventory một response.

```yaml
version: 1
http:
  timeout: 60s
  maxRetries: 2
tables:
  orders:
    schema: {source: inline}
    columns:
      id: {type: bigint}
      customer_id: {type: bigint}
      status: {type: varchar}
    read:
      method: GET
      path: /orders
      parameters: {tenant: example}
      requiredParameters: [tenant]
      queryParameters: {status: status}
      pagination:
        type: page
        pageSize: 500
        end: {type: total_pages, pointer: /total_pages}
      limit: {mode: pages, count: 100}
  customers:
    schema: {source: inline}
    columns:
      id: {type: bigint}
      name: {type: varchar}
      country: {type: varchar}
    read:
      method: POST
      path: /customers/search
      bodyTemplate: |
        {"tenant": "example", "filters": {"id": {{id}}, "country": {{country}}}}
      bodyTemplateParameters:
        id: {column: id, default: null}
        country: {column: country, default: null}
      pagination: {type: cursor, pageSize: 500}
      http: {timeout: 2m}
  inventory:
    schema: {source: inline}
    columns:
      sku: {type: varchar}
      quantity: {type: bigint}
    read:
      method: GET
      path: /inventory
      mode: single_request
      response: {rows: ''}
```

```sql
SELECT id, name FROM rest.default.customers WHERE id = 42 AND country = 'VN';
```

Body POST tương ứng chứa `filters.id: 42` (number), `filters.country: "VN"`,
`tenant: "example"`, `page_size: 500`, `cursor: null`.

```sql
SELECT o.id, c.name
FROM rest.default.orders o
JOIN rest.default.customers c ON o.customer_id = c.id;
```

JOIN do Trino thực hiện. Connector chưa tự gom khóa JOIN thành danh sách ID gửi
POST; một split cho mỗi scan không đồng nghĩa cả câu JOIN chỉ có một worker.

## 7. Giám sát

Connector không có cấu hình giới hạn RAM, số trang tối đa, kích thước response
hoặc record. Không có block `resources` hay `read.safety`. `limit` vẫn dùng khi
muốn chủ đích chỉ đọc một số trang, còn timeout/retry thuộc block `http`.

Dữ liệu được parse theo luồng, chỉ giữ record đang xử lý và một output page chờ
consumer; buffer đọc HTTP là chi tiết nội bộ. Bộ nhớ source được báo cho Trino
qua MemoryContext, không áp ngân sách RAM riêng của connector. Giới hạn JVM,
query và container vẫn do Trino/hạ tầng quản lý.

```sql
SELECT node_id, metric, value
FROM rest.system.runtime_metrics
ORDER BY node_id, metric;
```

Metrics: Requests, Retries, Timeouts, ActiveRequests, TrackedMemoryBytes.
Page source báo RestPagesRead, RestResponseBytes, RestPeakBufferBytes. Đây là
thông tin quan sát, không phải cấu hình quota hoặc giới hạn dữ liệu.

## 8. Migration và nghiệm thu

YAML cũ chứa `apis`, `recovery`, `rateLimit`, `parallelism`, `write` hoặc `writeExecution` bị
từ chối. Các thuộc tính catalog `rest-api.control-*` đã defunct và làm startup lỗi.
Đặt `method`/`path` trực tiếp trong `read`; thay retry cũ bằng `http.timeout`/`http.maxRetries`;
xóa scope partition trong `limit`. Xóa `resources`, `read.safety` và các thuộc tính
`rest-api.max-pages`, `rest-api.max-response-bytes`. Chuyển `rest-api.spec-location`
sang trường `openapi` ở gốc YAML, và chuyển `rest-api.authorization`, `rest-api.api-key-header`,
`rest-api.api-key` sang `rest-api.bearer-token`. Có thể truyền nội dung YAML trực tiếp qua
`rest-api.mapping-yaml` (hoặc giữ `rest-api.mapping-file`). Các trường YAML đã bỏ và bị từ chối
khi nạp catalog gồm: `body`, `bodyParameters` (chuyển sang `bodyTemplate` và
`bodyTemplateParameters`), `bodyTemplateDelimiters` (luôn dùng `{{` và `}}`),
`bodyTemplateParameters.<name>.mode` (placeholder luôn bind đơn giá trị và tự lặp request tuần tự
khi SQL dùng `IN`), `response.format` và `response.shape` (chỉ hỗ trợ JSON, connector tự suy
diễn array/object tại `response.rows`). Mapping vẫn giữ `version: 1` vì connector chưa phát hành.
Dừng query cũ trước khi thay handle/plugin; dữ liệu NFS cũ do vận hành đối soát và dọn.

Nghiệm thu: GET/POST đúng payload, retry giữ body, deadline gồm body/backoff,
không retry giữa response, không cache giữa query, không tạo file dữ liệu,
một split không probe API, JOIN và SQL ghi bị từ chối. Thử response lớn, lỗi JSON, token lặp, timeout và cancel. Retry policy của workload là NONE.

```bash
./mvnw -pl plugin/trino-rest-api verify
```

Artifact: `plugin/trino-rest-api/target/trino-rest-api-485-SNAPSHOT.zip`.
Giải nén các JAR vào plugin/rest-api trên mọi node. Xem
[hướng dẫn bộ nhớ](rest-api-memory.md) và [hợp đồng API](rest-api-contract.md).
