# Mock enrich một triệu bản ghi

Stack tại `/opt/trino-rest-api-demo` trên VM `172.16.11.138`, gồm hai container:
`trino` và `enrich-mock`. Các container demo cũ đã được thay thế; file dữ liệu
SQLite 20 triệu posts/comments cũ vẫn được giữ, không chạy service cũ.

| Thành phần | Địa chỉ |
| --- | --- |
| Trino HTTP/JDBC | `172.16.11.138:18096` |
| POST enrich | `http://172.16.11.138:13000/api/scrap-command/v1/Scrap/ExtractSource` |
| OpenAPI | `http://172.16.11.138:13000/openapi.json` |
| Metadata số bản ghi | `http://172.16.11.138:13000/metadata` |
| Bảng SQL | `rest.default.extract_source` |
| YAML trên host | `/opt/trino-rest-api-demo/etc-enrich/rest-enrich.yaml` |
| Catalog trên host | `/opt/trino-rest-api-demo/etc-enrich/catalog/rest.properties` |

## Dữ liệu

DB `/opt/trino-rest-api-demo/enrich-data/enrich.sqlite` chứa **1.000.000 dòng
thật**, có unique index theo `url`, được mount read-only. Dữ liệu là synthetic:
mock không truy cập Facebook, không crawl và không sửa dữ liệu khi gọi enrich.

- Dòng 1 giữ nguyên response mẫu: URL `https://facebook.com/sangnv`, actor ID
  `100001614198876`, username `sangnv`.
- Dòng 2..1.000.000 có username `user0000002`..`user1000000`, URL tương ứng
  `https://facebook.com/<username>`. Actor ID là `100001614198875 + số thứ tự`,
  được lưu và trả dưới dạng chuỗi.
- Các field còn lại: `source_type: 1`, `domain: facebook.com`, `is_social: true`,
  `type: user`, `platform: facebook`, `platform_alias: facebook.com`.

API chỉ tra cứu URL trong array `sources`. Không truyền input, array rỗng hoặc
sai kiểu trả HTTP 400. URL không có trong DB không tạo dòng kết quả. Flags
`parse_only` và `parse_display_name` nhận boolean; mock kiểm tra kiểu và trả dữ
liệu synthetic đã seed, không thực hiện các nghiệp vụ parse của API thật.
GET trên endpoint enrich trả 405; không có đường dẫn để list toàn bộ một triệu
dòng. Response được ghi lần lượt từng item; SQLite chỉ đọc các URL có index,
không nạp cả DB vào RAM. Mỗi request hợp lệ là một lần tra cứu mới, không cache
response. Cả `application/json` và `application/json-patch+json` đều được chấp
nhận để mô phỏng API mẫu; nội dung body là object JSON thông thường.

## Gọi API

```sh
curl -X POST \
  'http://172.16.11.138:13000/api/scrap-command/v1/Scrap/ExtractSource' \
  -H 'Accept: text/plain' \
  -H 'Content-Type: application/json' \
  -d '{"parse_only":false,"parse_display_name":false,"sources":["https://facebook.com/sangnv"]}'
```

```json
{
  "statusCode": 200,
  "message": "POST Request successful.",
  "result": [{
    "source_type": 1,
    "actor_id": "100001614198876",
    "actor_username": "sangnv",
    "url": "https://facebook.com/sangnv",
    "domain": "facebook.com",
    "is_social": true,
    "type": "user",
    "platform": "facebook",
    "platform_alias": "facebook.com"
  }]
}
```

## SQL và YAML

DBeaver dùng `jdbc:trino://172.16.11.138:18096/rest/default`, username bất kỳ,
password trống, SSL tắt.

```sql
DESCRIBE rest.default.extract_source;

SELECT actor_id, actor_username, url, is_social
FROM rest.default.extract_source
WHERE url = 'https://facebook.com/sangnv';

SELECT actor_username, url
FROM rest.default.extract_source
WHERE url IN (
  'https://facebook.com/sangnv',
  'https://facebook.com/user1000000'
);
```

`url = ...` tạo array một phần tử; `url IN (...)` tạo array nhiều phần tử trong
**một POST**. Không cần phân trang, vì API trả các kết quả cho input đã cung cấp.
`SELECT * FROM rest.default.extract_source` không có điều kiện cung cấp URL sẽ
báo thiếu `sources` trước HTTP; không được hiểu là list toàn bộ dữ liệu.

`etc-enrich/rest-enrich.yaml` chỉ dùng `bodyTemplate`, dấu bọc mặc định `{{`/`}}`.
Placeholder `sources` lấy cột SQL `url`, `mode: values`, `required: true`, không
có default. Các cột được infer từ OpenAPI operation `extractSources`, tại array
`/result`. Response echo đúng URL đã tra cứu để Trino kiểm tra lại filter SQL.

## Build, tạo DB và vận hành

Từ thư mục lab, tạo dataset một lần; generator từ chối ghi đè DB đã có:

```sh
python3 enrich-mock/build_spec.py
python3 -m unittest discover -s enrich-mock -p 'test_*.py' -v
python3 enrich-mock/seed.py --database enrich-data/enrich.sqlite --rows 1000000
```

Build plugin và giải nén ZIP vào `runtime/plugin` như hướng dẫn ở README chính.
`.env` chọn `COMPOSE_FILE=compose.enrich.yaml`. Cấu hình Trino nằm riêng trong
`etc-enrich`; không nạp hai catalog của các mock cũ.

```sh
docker compose build
docker compose up -d
docker compose ps
python3 verify-enrich.py
```

VM giữ image Trino cũ tại tag `trino-rest-api-demo:before-enrich`. Có thể build
overlay bằng `--build-arg TRINO_BASE_IMAGE=trino-rest-api-demo:before-enrich`.
Base Python có thể chọn qua `MOCK_BASE_IMAGE`; trên VM có tag local
`trino-rest-api-enrich-python:local` để không cần tải từ Docker Hub.

Mock giới hạn container 256 MiB; Trino 4 GiB, JVM heap 2 GiB, giữ streaming và
`retry-policy=NONE`. YAML HTTP có timeout `60s`, maxRetries `2`. Không thêm quota
bộ nhớ, cache hay rate limit vào connector.

`verify-enrich.py` kiểm tra HTTP, schema infer, URL đầu/cuối, batch, IN, JOIN,
thiếu input không phát HTTP, không cache, từ chối SQL ghi và giải phóng bộ nhớ.
Kết quả lưu trong `results/verification-enrich.json`. Số dòng vật lý và index
của DB được kiểm tra riêng khi seed và khi triển khai.
