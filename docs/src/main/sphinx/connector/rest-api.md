# REST API connector

The connector exposes read-only GET and POST search endpoints as SQL tables.
Each table scan has exactly one split, assigned to one worker, and reads pages
sequentially. JOINs and independent scans are scheduled by Trino normally.

There is no response cache, disk capture, NFS checkpoint, worker recovery,
rate limiter or coordinator control server. Data is streamed through bounded
buffers. Configure Trino with `retry-policy=NONE`; a failed worker fails the query.
The connector retries eligible HTTP requests on the same worker within a shared
request deadline. GET and POST reads default to `readOnly: true`; this field can
be omitted from the YAML. POST endpoints must provide read-only, replay-safe
semantics. SQL writes remain unsupported.

```properties
connector.name=rest_api
rest-api.base-uri=https://api.example.com/v1/
rest-api.mapping-file=/etc/trino/rest/tables.yaml
```

You can supply the YAML mapping either from a local file via
`rest-api.mapping-file` or directly as an inline string via
`rest-api.mapping-yaml` (configure exactly one of the two). With
`catalog.management=dynamic`, you can register catalogs from SQL without
restarting Trino or distributing YAML files to worker nodes (to update an
inline mapping, run `DROP CATALOG` followed by `CREATE CATALOG`):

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

The YAML starts with `version: 1`, `http: {timeout: 60s, maxRetries: 2}` and
`tables`. Read method, path and optional POST body are declared directly under
`tables.<name>.read`. Schemas can be inferred from OpenAPI/Swagger responses or
provided inline. Set the document file path or HTTP(S) URL in the root YAML field
`openapi`. Relative `openapi` paths require `rest-api.mapping-file` and resolve
from the mapping file directory; with `rest-api.mapping-yaml`, use an HTTP(S)
URL or an absolute path present on all nodes. There are no connector
memory/response/record/page safety quotas, control ports or shared filesystem
requirements. Trino memory accounting and monitoring remain active.

POST bodies use a JSON string in `bodyTemplate` with named bindings in
`bodyTemplateParameters`. Placeholders always use `{{` and `}}` delimiters and
occupy whole JSON values without surrounding quotes. Values are JSON encoded,
preserving types and escaping strings. Each placeholder binds a single value per
request, and finite SQL `IN` filters repeat the request sequentially for each
matching value. Only JSON responses are supported, and array vs. object response
shape is inferred automatically at `response.rows` (default `/data`); object
responses are supported only with `single_request` (paged responses must return
arrays). The
removed `body`, `bodyParameters`, `bodyTemplateParameters.mode`,
`bodyTemplateDelimiters`, `response.format`, and `response.shape` YAML fields
are rejected at catalog startup.

API authentication uses one optional catalog property:

```properties
rest-api.bearer-token=${ENV:REST_API_BEARER_TOKEN}
```

Supply only the token. The connector adds the `Bearer` prefix to the
`Authorization` header. Omit the property for APIs without authentication.
Tokens are redacted in configuration logs and are not sent when fetching OpenAPI
documents. The removed `rest-api.authorization`, `rest-api.api-key-header` and
`rest-api.api-key` properties are rejected at startup.

Detailed documentation is available in Vietnamese:

- [YAML specification and examples](rest-api-spec.md)
- [API read contract for service owners](rest-api-contract.md)
- [Trino memory and operations guide](rest-api-memory.md)
