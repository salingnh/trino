# Hợp đồng API đọc cho Trino

Hợp đồng nội bộ, cập nhật 01/12/2026. Đây là yêu cầu dành cho đội phát triển API.
Connector mặc định GET/POST là chỉ đọc, không cần khai báo `readOnly` trong YAML;
connector không thể chứng minh API thực tế không thay đổi dữ liệu.

## 1. Request và response

GET nhận path/query parameter và không có body. POST tìm kiếm nhận application/json,
không thay đổi dữ liệu nghiệp vụ và có thể gửi lại cùng request an toàn. Ghi log,
metrics và audit request vẫn được phép. Auth dùng Bearer token cấu hình bằng
`rest-api.bearer-token` trong catalog; connector tự thêm tiền tố `Bearer`.
Không cấu hình token thì không gửi header Authorization. Token không được gửi
khi tải tài liệu OpenAPI.

POST tìm kiếm mẫu:

```http
POST /v1/customers/search HTTP/1.1
Content-Type: application/json
Cache-Control: no-store

{"tenant":"example","filters":{"country":"VN"},"page_size":500,"cursor":null}
```

Response thành công bắt buộc HTTP 200, Content-Type application/json,
Cache-Control no-store, có data là mảng object và next_cursor là chuỗi hoặc null:

```json
{"data":[{"id":42,"name":"Nguyen","country":"VN"}],"next_cursor":"opaque-token"}
```

Kết quả rỗng trả data: []; trang cuối trả next_cursor: null. Không dùng HTTP 204
cho response dữ liệu. Schema tên field và kiểu dữ liệu nhất quán giữa các trang.
Thiếu field hoặc JSON null được đọc thành SQL NULL.

## 2. Phân trang và tính nhất quán

Dùng cursor opaque. GET nhận cursor/page_size ở query; POST ở body. Cursor gắn với
filter, thứ tự và page size. API phải từ chối token không hợp lệ/hết hạn rõ ràng;
không tự bắt đầu lại từ đầu hoặc trả token lặp. Không kết thúc bằng page rỗng
nếu next_cursor vẫn còn. Có thứ tự ổn định với khóa phân biệt duy nhất.

Nếu cần dữ liệu tại một thời điểm, API phải cung cấp snapshot/as_of và người gọi
cố định giá trị cho toàn scan. Connector không lưu snapshot response, không phục
hồi worker và không bảo đảm snapshot cho các scan riêng. JOIN không tự tạo một
snapshot chung giữa nhiều API.

Một trang hữu hạn, giới hạn số dòng/byte rõ ràng; đội API nên chọn default 500 và
maximum phù hợp dung lượng record. HTTP chunked là cách truyền response hữu hạn;
SSE hoặc stream vô hạn không thuộc hợp đồng. Không đổi dữ liệu để phục vụ query.

## 3. Retry, timeout và lỗi

Connector có thể gọi lại cùng GET/POST trước khi tiêu thụ body khi gặp lỗi mạng
hoặc 408/429/500/502/503/504. API không được tạo mutation từ POST tìm kiếm.
MaxRetries là số lần thử lại sau lần đầu. Timeout bao gồm attempt và backoff của
một trang. Retry-After được tôn trọng trong deadline còn lại; đây không phải limiter.
Sau khi body đã bắt đầu được tiêu thụ, lỗi làm query thất bại, không nối response.

Trả status đúng: 400 request sai, 401/403 xác thực/quyền, 404 resource không có,
429 quá tải, 5xx lỗi server. Đề xuất error body application/problem+json với type,
title, status, detail, instance theo [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html).
Không đặt lỗi nghiệp vụ vào HTTP 200 có data giả. Không trả token/credential nhạy
cảm trong error detail. Request ID để đối chiếu log có thể đặt trong response header.

POST không mặc nhiên idempotent theo HTTP. Thỏa thuận endpoint tìm kiếm chỉ đọc
là cơ sở cho retry, như [RFC 9110 §9.2.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.2.2).

## 4. OpenAPI mẫu

Schema response GET/POST phải có operationId duy nhất, response 200 và field data
là mảng object. Các reference phải được bundle trong cùng tài liệu. Khai báo
requestBody cho POST và parameter cho GET theo
[OpenAPI 3.1](https://spec.openapis.org/oas/v3.1.1.html).

```yaml
openapi: 3.1.1
info: {title: Read API for Trino, version: '1.0'}
paths:
  /customers/search:
    post:
      operationId: searchCustomers
      summary: Read-only, replay-safe customer search
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              properties:
                filters:
                  type: object
                  properties:
                    country: {type: string}
                    id: {type: integer, format: int64}
                page_size: {type: integer, minimum: 1, default: 500}
                cursor: {type: [string, 'null']}
      responses:
        '200':
          description: A finite page of customers
          content:
            application/json:
              schema:
                type: object
                required: [data, next_cursor]
                properties:
                  data:
                    type: array
                    items: {$ref: '#/components/schemas/Customer'}
                  next_cursor: {type: [string, 'null']}
components:
  schemas:
    Customer:
      type: object
      properties:
        id: {type: integer, format: int64}
        name: {type: string}
        country: {type: string}
```

Bộ kiểm thử tuân thủ gồm: schema đúng; page cuối/null; dữ liệu rỗng; token không lặp;
filter không đổi qua trang; POST gửi lại không mutation; type không đổi; status và
Retry-After đúng; response hữu hạn. Tuân thủ schema chưa chứng minh không có side
effect hoặc snapshot ổn định, các phần đó cần test với dữ liệu và log phía API.
