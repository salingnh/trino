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

      # Dấu bọc mặc định là {{ và }}. Có thể đổi cặp dấu bên dưới nếu cần.
      bodyTemplateDelimiters: ["{{", "}}"]
      # Hai cờ parse_* gửi boolean false cố định; nghiệp vụ do API quy định.
      # {{sources}} sẽ thành array URL; không bọc placeholder trong dấu nháy.
      # Không thêm comment # vào bên trong JSON dưới đây.
      bodyTemplate: |                   # Chuỗi nhiều dòng; kết thúc khi YAML giảm mức thụt lề.
        {
          "parse_only": false,
          "parse_display_name": false,
          "sources": {{sources}}
        }

      bodyTemplateParameters:           # Khai báo giá trị cho các placeholder trong body.
        sources:                        # Khớp tên biến {{sources}} trong template.
          column: url                   # Lấy điều kiện SQL từ cột url.
          mode: values                  # url = ... hoặc url IN (...) -> một JSON array.
          required: true                # Không có input/default thì lỗi trước HTTP; ở đây không có default.

      response:                         # Cách chuyển response API thành các dòng SQL.
        format: json                    # Parse nội dung response dưới dạng JSON.
        shape: array                    # Vùng được chọn là array, không nhất thiết toàn bộ response.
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

      # Dấu bọc mặc định là {{ và }}. Có thể đổi cặp dấu bên dưới nếu cần.
      bodyTemplateDelimiters: ["{{", "}}"]
      # Hai cờ parse_* gửi boolean false cố định; nghiệp vụ do API quy định.
      # {{sources}} sẽ thành array URL; không bọc placeholder trong dấu nháy.
      # Không thêm comment # vào bên trong JSON dưới đây.
      bodyTemplate: |                   # Chuỗi nhiều dòng; kết thúc khi YAML giảm mức thụt lề.
        {
          "parse_only": false,
          "parse_display_name": false,
          "sources": {{sources}}
        }

      bodyTemplateParameters:           # Khai báo giá trị cho các placeholder trong body.
        sources:                        # Khớp tên biến {{sources}} trong template.
          column: url                   # Lấy điều kiện SQL từ cột url đã infer từ OpenAPI.
          mode: values                  # url = ... hoặc url IN (...) -> một JSON array.
          required: true                # Không có input/default thì lỗi trước HTTP; ở đây không có default.

      response:                         # Cách chuyển response API thành các dòng SQL.
        format: json                    # Parse nội dung response dưới dạng JSON.
        shape: array                    # Vùng được chọn là array, không nhất thiết toàn bộ response.
        rows: /result                   # Dùng để tìm schema trong OpenAPI và đọc dòng trong response.
```
