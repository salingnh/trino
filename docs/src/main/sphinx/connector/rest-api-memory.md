# Bộ nhớ và vận hành REST API connector với Trino

Cập nhật 07/12/2026, checkout 485-SNAPSHOT. Mỗi scan chỉ một split/worker; không có
NFS, caching, rate limit hoặc phục hồi worker. Workload dùng retry-policy=NONE.
HTTP retry trong worker không phải task/query retry của engine.

## 1. Dữ liệu nằm ở đâu

Response đi trực tiếp HTTP → parser tuần tự → output page → Trino. Chỉ giữ một
output page chờ consumer. Body POST được đóng một lần cho từng trang và giữ để
retry trong deadline; không dùng lại giữa các query.

RAM bao gồm heap Trino, buffer và record connector, schema, thư viện HTTP; ngoài
heap còn native/direct memory, stack, JVM metadata và page cache hệ điều hành.
Heap headroom nằm bên trong Xmx; RAM ngoài Xmx cần cho các thành phần ngoài heap.

## 2. Cấu hình connector và engine

Connector không có block `resources`, `read.safety` hoặc ngân sách RAM riêng.
Buffer đọc và output page là chi tiết nội bộ, dữ liệu được đọc theo luồng.
Bộ nhớ source được báo cho Trino qua MemoryContext và metrics; các giới hạn JVM,
query và container ở phần dưới do engine/hạ tầng quản lý.

Response và record không có trần byte riêng của connector. Record JSON vẫn cần
bộ nhớ để xử lý; object sau khi parse có thể chiếm nhiều RAM hơn số byte JSON.
Timeout mỗi trang gồm cả thời gian chờ consumer trước khi body được đọc hết.

## 3. Thuộc tính bộ nhớ Trino

| Thuộc tính | File/phạm vi | Mặc định trong repo | Ý nghĩa |
| --- | --- | --- | --- |
| `-Xmx` | jvm.config, mỗi tiến trình | Người triển khai đặt | Giới hạn Java heap |
| `memory.heap-headroom-per-node` | config.properties, mỗi node | 30% maximum heap | Dự phòng trong heap cho allocation chưa theo dõi |
| `query.max-memory-per-node` | config.properties, query trên worker | 30% maximum heap | Giới hạn user memory của một query trên một worker |
| `query.max-memory` | config.properties, query trên cluster | 20GB | Giới hạn user memory tổng các worker |
| `query.max-total-memory` | config.properties, query trên cluster | 2 lần query.max-memory | Giới hạn tổng tracked memory gồm revocable memory |
| `query.low-memory-killer.policy` | config.properties | total-reservation-on-blocked-nodes | Chọn query bị dừng khi thiếu bộ nhớ, dùng với NONE/QUERY retry |

Các giới hạn trong tài liệu áp dụng cho workload có `retry-policy=NONE`.

## 4. Ví dụ chọn heap theo phần cứng

Giả sử mỗi máy/container có RAM khả dụng như bảng dưới, không có dịch vụ nặng khác.
Các số lượng là ví dụ vận hành, cần xác nhận bằng thử tải và metric.

| RAM khả dụng | Heap ví dụ | Headroom trong heap | Query user memory/node, chế độ NONE |
| --- | --- | --- | --- |
| 16 GiB | `-Xmx10G` | `3GB` | `2GB` |
| 32 GiB | `-Xmx24G` | `6GB` | `6GB` |
| 64 GiB | `-Xmx48G` | `12GB` | `12GB` |
| 128 GiB | `-Xmx96G` | `24GB` | `24GB` |

Ví dụ node 64 GiB với heap 48 GiB dành khoảng 16 GiB cho phần ngoài heap và môi
trường chạy. Trong heap, 12 GiB headroom dành cho allocation chưa theo dõi. Pool
tracked memory còn khoảng 36 GiB, trước khi xét các thành phần và workload cụ thể.
Một query được giới hạn 12 GiB user memory trên worker trong profile NONE.

Khi đặt Xmx tường minh, kiểm tra các JVM options phần trăm heap đang có để tránh
hiểu nhầm cách chọn heap. Giữ các JVM options chuẩn của bản Trino đang chạy.
Hướng dẫn cài đặt trong repo thường đề xuất heap ở mức 70–85% RAM và chừa đủ phần
ngoài heap. Bảng trên chọn thận trọng hơn cho node nhỏ.
[Deployment và JVM config](../installation/deployment.md)

## 5. Profile A — chạy thông thường với engine spill

Profile này dành cho SELECT với `retry-policy=NONE`. Connector hỗ trợ GET/POST đọc;
không có cấu hình ngân sách ghi API. Dữ liệu được stream trực
tiếp, không lưu response trên filesystem.

Trong `etc/jvm.config` trên worker 64 GiB, đặt dòng heap tương ứng.

```text
-Xmx48G
```

Phần tài nguyên của `etc/config.properties`.

```properties
retry-policy=NONE
memory.heap-headroom-per-node=12GB
query.max-memory-per-node=12GB
query.max-memory=24GB
query.max-total-memory=32GB
query.low-memory-killer.policy=total-reservation-on-blocked-nodes

spill-enabled=true
spiller-spill-path=/var/lib/trino/spill
spiller-max-used-space-threshold=0.9
max-spill-per-node=100GB
query-max-spill-per-node=20GB
spill-compression-codec=LZ4
spill-encryption-enabled=true
```

Ví dụ cluster bốn worker, mỗi worker 64 GiB. Một query có thể dùng tối đa 12 GiB
user memory trên từng worker và 24 GiB user memory tổng cluster. Total tracked
memory của query có giới hạn 32 GiB. Ba giới hạn áp dụng đồng thời, không cộng
chúng thành dung lượng cần cấp trước.

### 5.1. Giải thích engine spill

| Thuộc tính | Ý nghĩa |
| --- | --- |
| `spill-enabled` | Thử spill dữ liệu operator có hỗ trợ khi cần |
| `spiller-spill-path` | Một hoặc nhiều thư mục local để engine ghi spill |
| `spiller-max-used-space-threshold` | Đĩa vượt tỷ lệ sử dụng này bị loại khỏi lựa chọn spill |
| `max-spill-per-node` | Tổng engine spill của các query trên một node |
| `query-max-spill-per-node` | Engine spill của một query trên một node |
| `spill-compression-codec` | Nén page spill để đổi CPU lấy I/O thấp hơn |
| `spill-encryption-enabled` | Mã hóa file spill bằng key phục vụ query/file |

Các thư mục spill cần đủ dung lượng theo workload, tài khoản Trino ghi được và
được theo dõi I/O. Dùng volume local phù hợp, giữ ổ hệ thống và ổ log đủ tài nguyên.
Engine spill là chức năng legacy theo tài liệu Trino. Bật spill vẫn có thể gặp
operator hoặc record cần nhiều bộ nhớ khi xử lý lại.
[Spilling properties](../admin/properties-spilling.md)


## 6. Spill, concurrency và quan sát

`spill-enabled=true` chỉ tác động operator có hỗ trợ spill của Trino. Connector
không spill hoặc cache dữ liệu ra đĩa. Một scan không tự chia cho nhiều worker;
nhiều scan/query vẫn có thể chạy đồng thời, mỗi source có buffer/record/page riêng.
Dùng scheduling và resource groups của Trino để quản lý workload; không có limiter
hoặc maxConcurrentSplits của connector.

Ước lượng RAM connector: tổng source hoạt động × (HTTP buffer + record/parser +
output page + body POST), cộng schema và HTTP overhead. Chọn page size phù hợp để
giảm áp lực bộ nhớ. Theo dõi heap, GC, RSS và
cgroup. Không cần mount storage cho connector, control port hoặc control secret.

```sql
SELECT node_id, metric, value
FROM rest.system.runtime_metrics
ORDER BY node_id, metric;
```

Metrics: Requests, Retries, Timeouts, ActiveRequests, TrackedMemoryBytes. Source
báo RestPagesRead, RestResponseBytes, RestPeakBufferBytes. Engine query timeout
độc lập với HTTP timeout của từng trang. Worker chết làm query fail; không có
checkpoint để worker khác tiếp tục và không hỗ trợ TASK/QUERY retry cho workload.

## 7. Quy trình triển khai

1. Cài cùng plugin và credential trên mọi node; với `rest-api.mapping-file` cần copy cùng file YAML lên mọi node (còn `rest-api.mapping-yaml` với `catalog.management=dynamic` không cần copy file YAML sang worker); nguồn OpenAPI nằm trong YAML (nếu trỏ file cục bộ thì file đó phải có mặt trên mọi node).
2. Đặt retry-policy=NONE; cấu hình heap/headroom và giới hạn query theo từng node.
3. Chọn page size và timeout phù hợp payload.
4. Thử GET/POST, pagination, query lặp, 429, timeout, JSON lỗi và cancel.
5. Thử response lớn hơn RAM buffer; kiểm tra RAM giảm về mức nền sau query.
6. Kiểm tra không có file dữ liệu connector hoặc control listener.

Xem [đặc tả YAML](rest-api-spec.md) và [hợp đồng API](rest-api-contract.md).
Các thuộc tính engine được đối chiếu từ tài liệu trong checkout:
[resource management](../admin/properties-resource-management.md),
[spilling](../admin/properties-spilling.md) và
[query management](../admin/properties-query-management.md).
