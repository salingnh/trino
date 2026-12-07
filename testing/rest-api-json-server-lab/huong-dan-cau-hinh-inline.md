## Cấu hình inline

```yaml
version: 1                              # Phiên bản định dạng YAML của connector.

http:                                   # Cấu hình HTTP chung cho các bảng.
  timeout: 60s                          # Deadline gồm kết nối, đọc response, retry/backoff.
  maxRetries: 2                         # Tối đa 2 lần thử lại ngoài lần gọi đầu tiên.

tables:                                 # Danh sách bảng SQL được connector cung cấp.
  extract_source:                       # Tên bảng: rest.default.extract_source.
    schema:                             # Cách xác định schema của bảng.
      source: inline                    # Tự khai báo cột, không infer từ OpenAPI.

    columns:                            # Các cột SQL; mặc định đọc field JSON trùng tên.
      source_type: {type: bigint}        # Field source_type: số nguyên 64-bit.
      actor_id: {type: varchar}          # Field actor_id: chuỗi ID, dù chỉ chứa chữ số.
      actor_username: {type: varchar}    # Field actor_username: chuỗi tên tài khoản.
      url: {type: varchar}               # URL trả về; cũng là cột lấy input từ SQL.
      domain: {type: varchar}            # Field domain: ví dụ "facebook.com".
      is_social: {type: boolean}         # Field is_social: JSON true/false.
      type: {type: varchar}              # Cột tên type, kiểu SQL varchar; ví dụ "user".
      platform: {type: varchar}          # Field platform: ví dụ "facebook".
      platform_alias: {type: varchar}    # Field platform_alias: ví dụ "facebook.com".

    read:                               # Cách gọi API để đọc dữ liệu cho bảng.
      method: POST                      # Gọi HTTP POST để đọc/enrich; không bật SQL ghi.
      path: /api/scrap-command/v1/Scrap/ExtractSource # Endpoint ghép với base URI trong catalog.
      mode: single_request              # Một lần gọi logic mỗi scan, không phân trang; vẫn có thể retry.

      # Hai cờ parse_* gửi boolean false cố định; nghiệp vụ do API quy định.
      # {{sources}} thay bằng một URL; đặt trong [{{sources}}] vì template không tự bọc array.
      # Không thêm comment # vào bên trong JSON dưới đây.
      bodyTemplate: |                   # Chuỗi nhiều dòng; kết thúc khi YAML giảm mức thụt lề.
        {
          "parse_only": false,
          "parse_display_name": false,
          "sources": [{{sources}}]
        }

      bodyTemplateParameters:           # Khai báo giá trị cho các placeholder trong body.
        sources:                        # Khớp tên biến {{sources}} trong template.
          column: url                   # url = ... hoặc url IN (...) -> lặp 1 request cho mỗi URL.
          required: true                # Không có input/default thì lỗi trước HTTP; ở đây không có default.

      response:                         # Cách chuyển response JSON thành các dòng SQL.
        rows: /result                   # Chọn array result; mỗi phần tử là một dòng SQL.
```

## Cấu hình OpenAPI

```yaml
version: 1                              # Phiên bản định dạng YAML của connector.

# URL tài liệu OpenAPI trong mạng Docker; không phải URL gọi API enrich.
openapi: http://enrich-mock:3000/openapi.json
# Nếu dùng file, thay dòng openapi phía trên bằng một trong hai cách:
# openapi: /etc/trino/openapi.json        # Đường dẫn tuyệt đối bên trong container Trino.
# openapi: openapi.json                   # Tương đối từ thư mục chứa YAML mapping: /etc/trino.
# Với mount hiện tại, đặt file trên host tại:
# testing/rest-api-json-server-lab/etc-enrich/openapi.json

http:                                   # Cấu hình HTTP chung cho các bảng.
  timeout: 60s                          # Deadline gồm kết nối, đọc response, retry/backoff.
  maxRetries: 2                         # Tối đa 2 lần thử lại ngoài lần gọi đầu tiên.

tables:                                 # Danh sách bảng SQL được connector cung cấp.
  extract_source:                       # Tên bảng: rest.default.extract_source.
    schema:                             # Cách xác định schema của bảng.
      source: openapi                   # Infer tên cột và kiểu SQL từ tài liệu ở trường openapi.
      operationId: extractSources        # Chọn operation có ID này và method POST trong tài liệu.

    # Không cần columns: connector infer 9 cột từ schema các phần tử tại /result.
    # OpenAPI cung cấp schema; path, body binding và vị trí response vẫn khai báo bên dưới.
    read:                               # Cách gọi API để đọc dữ liệu cho bảng.
      method: POST                      # Gọi HTTP POST để đọc/enrich; không bật SQL ghi.
      path: /api/scrap-command/v1/Scrap/ExtractSource # Endpoint ghép với base URI trong catalog.
      mode: single_request              # Một lần gọi logic mỗi scan, không phân trang; vẫn có thể retry.

      # Hai cờ parse_* gửi boolean false cố định; nghiệp vụ do API quy định.
      # {{sources}} thay bằng một URL; đặt trong [{{sources}}] vì template không tự bọc array.
      # Không thêm comment # vào bên trong JSON dưới đây.
      bodyTemplate: |                   # Chuỗi nhiều dòng; kết thúc khi YAML giảm mức thụt lề.
        {
          "parse_only": false,
          "parse_display_name": false,
          "sources": [{{sources}}]
        }

      bodyTemplateParameters:           # Khai báo giá trị cho các placeholder trong body.
        sources:                        # Khớp tên biến {{sources}} trong template.
          column: url                   # url = ... hoặc url IN (...) -> lặp 1 request cho mỗi URL.
          required: true                # Không có input/default thì lỗi trước HTTP; ở đây không có default.

      response:                         # Cách chuyển response JSON thành các dòng SQL.
        rows: /result                   # Dùng để tìm schema trong OpenAPI và đọc dòng trong response.
```

## Tạo catalog trực tiếp bằng SQL (`rest-api.mapping-yaml`)

Khi Trino bật `catalog.management=dynamic` (và mount thư mục `catalog` ở chế độ ghi nếu cần giữ qua restart), có thể tạo catalog trực tiếp từ SQL mà không cần tạo file `.properties`/`.yaml` thủ công trên các node:

```sql
CREATE CATALOG my_enrich USING rest_api
WITH (
  "rest-api.base-uri" = 'http://enrich-mock:3000/',
  "rest-api.mapping-yaml" = 'version: 1
http:
  timeout: 60s
  maxRetries: 2
tables:
  extract_source:
    schema:
      source: inline
    columns:
      source_type: {type: bigint}
      actor_id: {type: varchar}
      actor_username: {type: varchar}
      url: {type: varchar}
      domain: {type: varchar}
      is_social: {type: boolean}
      type: {type: varchar}
      platform: {type: varchar}
      platform_alias: {type: varchar}
    read:
      method: POST
      path: /api/scrap-command/v1/Scrap/ExtractSource
      mode: single_request
      bodyTemplate: |
        {
          "parse_only": false,
          "parse_display_name": false,
          "sources": [{{sources}}]
        }
      bodyTemplateParameters:
        sources:
          column: url
          required: true
      response:
        rows: /result
  mock_metadata:
    schema:
      source: inline
    columns:
      mock: {type: boolean}
      rows: {type: bigint}
      storage: {type: varchar}
    read:
      method: GET
      path: /metadata
      mode: single_request
      response:
        rows: ""'
);
```

- Chỉ chọn đúng một trong hai: `rest-api.mapping-file` hoặc `rest-api.mapping-yaml` (không đặt cả hai hoặc bỏ trống cả hai).
- Khi dùng `rest-api.mapping-yaml`, nếu có `openapi` thì phải là URL HTTP/HTTPS hoặc đường dẫn tuyệt đối có mặt trên mọi node (không dùng đường dẫn tương đối).
- Dấu nháy đơn `'` bên trong chuỗi SQL YAML cần escape thành `''` (ví dụ trong chuỗi SQL viết `rows: ''''` cho giá trị YAML `rows: ''`, hoặc dùng nháy kép `rows: ""` để tránh escape).
- Muốn cập nhật YAML cho catalog đã tạo, chạy `DROP CATALOG my_enrich;` rồi `CREATE CATALOG` lại với cấu hình mới.

## Các trường đã loại bỏ

Các cấu hình cũ sau đã bị loại bỏ khỏi connector và sẽ bị từ chối ngay khi nạp catalog:

- `bodyTemplateDelimiters`: không còn tùy chỉnh; placeholder luôn dùng cặp dấu cố định `{{` và `}}`.
- `bodyTemplateParameters.<name>.mode`: mỗi placeholder luôn bind đúng một giá trị đơn trong một request; với `WHERE col IN (...)`, connector tự lặp lại request tuần tự cho từng giá trị.
- `response.format`: connector chỉ hỗ trợ response JSON.
- `response.shape`: connector tự suy diễn array hay object tại `response.rows` (từ schema OpenAPI và cấu trúc JSON trả về; response dạng object chỉ dùng với `mode: single_request`).
