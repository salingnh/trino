/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.plugin.rest;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class RestPlanParser
{
    private RestPlanParser() {}

    static List<RestTable> parse(RestConfig config, JsonNode document, JsonNode specification)
    {
        fields(document, "version", "http", "tables", "openapi");
        require(document.path("version").isIntegralNumber() && document.path("version").canConvertToInt() && document.path("version").intValue() == 1, "Expected YAML version: 1");
        object(document.path("tables"), "tables");
        require(!document.path("tables").isEmpty(), "At least one table is required");
        http(document.path("http"));
        if (document.has("openapi")) {
            required(document, "openapi");
        }
        ObjectNode catalog = document.deepCopy();
        catalog.remove("tables");
        catalog.put("_baseUri", config.getBaseUri().toString());
        RestCatalogPlan compiled = RestCatalogPlan.compile(catalog);
        List<RestTable> result = new ArrayList<>();
        document.path("tables").properties().forEach(entry -> {
            ObjectNode table = entry.getValue().deepCopy();
            fields(table, "schema", "columns", "read");
            fields(table.path("schema"), "source", "operationId");
            choice(required(table.path("schema"), "source"), "inline", "openapi");
            require(!table.path("read").has("body") && !table.path("read").has("bodyParameters"), "body and bodyParameters have been removed; use bodyTemplate and bodyTemplateParameters");
            fields(table.path("read"), "method", "path", "readOnly", "http", "mode", "response", "parameters", "requiredParameters", "queryParameters", "bodyTemplate", "bodyTemplateParameters", "bodyTemplateDelimiters", "pagination", "limit");
            object(table.path("read"), "read");
            ObjectNode read = (ObjectNode) table.path("read");
            choice(required(read, "method"), "GET", "POST");
            required(read, "path");
            require(!read.has("readOnly") || read.path("readOnly").asBoolean(), "REST operations must be read-only");
            read.put("readOnly", true);
            if (read.path("method").asText().equals("GET")) {
                require(!read.has("bodyTemplate") && !read.has("bodyTemplateParameters") && !read.has("bodyTemplateDelimiters"), "GET does not accept body template options");
            }
            http(read.path("http"));
            for (String map : List.of("parameters", "queryParameters")) {
                if (read.has(map)) {
                    object(read.path(map), map);
                }
            }
            for (String map : List.of("queryParameters")) {
                read.path(map).properties().forEach(binding -> {
                    require(binding.getValue().isTextual() && !binding.getValue().asText().isBlank(), "Parameter mapping must be a nonempty string");
                });
            }
            if (!read.has("mode")) {
                read.put("mode", read.has("pagination") ? "paged" : "single_request");
            }
            choice(read.path("mode").asText(), "single_request", "paged");
            if (!read.has("response")) {
                read.putObject("response");
            }
            object(read.path("response"), "response");
            ObjectNode defaults = (ObjectNode) read.path("response");
            if (!defaults.has("format")) {
                defaults.put("format", "json");
            }
            if (!defaults.has("shape")) {
                defaults.put("shape", "array");
            }
            if (defaults.path("format").asText().equals("json") && !defaults.has("rows")) {
                defaults.put("rows", "/data");
            }
            if (read.path("mode").asText().equals("paged")) {
                if (!read.has("limit")) {
                    read.putObject("limit").put("mode", "all");
                }
                normalizePaging(read);
            }
            RestPlan plan = new RestPlan(compiled, table);
            JsonNode response = read.path("response");
            fields(response, "format", "shape", "rows");
            choice(response.path("format").asText("json"), "json", "ndjson");
            choice(response.path("shape").asText("array"), "array", "object");
            if (response.path("format").asText("json").equals("json")) {
                require(response.has("rows") && response.path("rows").isTextual(), "JSON response requires rows pointer");
                pointer(response.path("rows"));
            }
            else {
                require(!response.has("rows"), "NDJSON does not accept rows");
            }
            JsonNode paging = read.path("pagination");
            if (read.path("mode").asText().equals("single_request")) {
                require(!read.has("pagination") && !read.has("limit"), "single_request does not accept pagination or limit");
            }
            else {
                pagination(paging);
                require(!response.path("shape").asText("array").equals("object"), "Paged responses must contain arrays");
                fields(read.path("limit"), "mode", "count");
                choice(required(read.path("limit"), "mode"), "all", "pages");
                if (read.path("limit").path("mode").asText().equals("pages")) {
                    positive(read.path("limit").path("count"), 0);
                }
                if (response.path("format").asText().equals("ndjson")) {
                    require(!paging.path("next").path("location").asText().equals("body") && !paging.path("end").path("type").asText().equals("total_pages"), "NDJSON pagination metadata must use headers");
                }
            }
            if (table.path("schema").path("source").asText().equals("openapi")) {
                require(specification != null, "OpenAPI schema requires openapi in YAML");
                required(table.path("schema"), "operationId");
            }
            List<RestColumn> columns = new ArrayList<>();
            if (table.has("columns")) {
                object(table.path("columns"), "columns");
                table.path("columns").properties().forEach(column -> {
                    fields(column.getValue(), "type", "pointer");
                    columns.add(new RestColumn(column.getKey(), required(column.getValue(), "type"), column.getValue().path("pointer").asText("/" + column.getKey().replace("~", "~0").replace("/", "~1"))));
                });
            }
            else {
                require(table.path("schema").path("source").asText().equals("openapi") && specification != null, "Inline schema requires columns; OpenAPI requires openapi in YAML");
                columns.addAll(columns(specification, required(table.path("schema"), "operationId"), read));
            }
            plan.body().validateColumns(columns);
            validateBodyPointers(read, plan.body().paths());
            result.add(new RestTable(entry.getKey(), columns, strings(read.path("parameters")), strings(read.path("queryParameters")), list(read.path("requiredParameters")), plan));
        });
        return List.copyOf(result);
    }

    private static void pagination(JsonNode node)
    {
        fields(node, "type", "pageParameter", "firstPage", "sizeParameter", "pageSize", "offsetParameter", "firstOffset", "request", "next", "end");
        String kind = required(node, "type");
        if (node.has("pageSize")) {
            positive(node.path("pageSize"), 0);
        }
        choice(kind, "page", "offset", "cursor", "next_url");
        if (Set.of("page", "offset").contains(kind)) {
            required(node, kind.equals("page") ? "pageParameter" : "offsetParameter");
            required(node, "sizeParameter");
            positive(node.path("pageSize"), 0);
            require(!node.has("firstOffset") || (node.path("firstOffset").isIntegralNumber() && node.path("firstOffset").canConvertToLong() && node.path("firstOffset").asLong() >= 0), "firstOffset must be nonnegative");
            if (kind.equals("page")) {
                require(node.path("firstPage").isIntegralNumber() && node.path("firstPage").canConvertToInt() && (node.path("firstPage").asInt() == 0 || node.path("firstPage").asInt() == 1), "firstPage must be 0 or 1");
            }
        }
        fields(node.path("end"), "type", "pointer");
        String end = required(node.path("end"), "type");
        if (Set.of("page", "offset").contains(kind)) {
            choice(end, "short_page", "empty_page", "total_pages");
        }
        else {
            choice(end, "missing_or_empty_next");
        }
        if (end.equals("total_pages")) {
            require(kind.equals("page"), "total_pages requires page mode");
            required(node.path("end"), "pointer");
            pointer(node.path("end").path("pointer"));
        }
        if (kind.equals("cursor")) {
            fields(node.path("request"), "location", "name", "pointer");
            choice(required(node.path("request"), "location"), "query", "header", "body");
            if (node.path("request").path("location").asText().equals("body")) {
                assignmentPointer(node.path("request").path("pointer"));
            }
            else {
                required(node.path("request"), "name");
            }
        }
        if (Set.of("cursor", "next_url").contains(kind)) {
            JsonNode next = node.path("next");
            fields(next, "location", "pointer", "name", "rel");
            choice(required(next, "location"), "body", "header", "link_header");
            if (next.path("location").asText().equals("body")) {
                required(next, "pointer");
                pointer(next.path("pointer"));
            }
            else {
                required(next, "name");
            }
            if (next.path("location").asText().equals("link_header")) {
                require(kind.equals("next_url"), "Link header is for next_url");
                required(next, "rel");
            }
        }
    }

    private static void http(JsonNode node)
    {
        fields(node, "timeout", "maxRetries");
        require(RestPlan.duration(node.path("timeout"), "60s").toNanos() > 0, "timeout must be positive");
        if (node.has("maxRetries")) {
            require(node.path("maxRetries").isIntegralNumber() && node.path("maxRetries").canConvertToInt() && node.path("maxRetries").asInt() >= 0 && node.path("maxRetries").asInt() <= 1000, "maxRetries must be an integer from 0 to 1000");
        }
    }

    private static void normalizePaging(ObjectNode read)
    {
        object(read.path("pagination"), "pagination");
        ObjectNode paging = (ObjectNode) read.path("pagination");
        boolean post = read.path("method").asText().equals("POST");
        String type = required(paging, "type");
        if (type.equals("cursor")) {
            if (!paging.has("request")) {
                paging.putObject("request").put("location", post ? "body" : "query").put(post ? "pointer" : "name", post ? "/cursor" : "cursor");
            }
            if (!paging.has("next")) {
                paging.putObject("next").put("location", "body").put("pointer", "/next_cursor");
            }
            if (!paging.has("end")) {
                paging.putObject("end").put("type", "missing_or_empty_next");
            }
        }
        if (!type.equals("next_url")) {
            if (!paging.has("pageSize")) {
                paging.put("pageSize", 500);
            }
            if (!paging.has("sizeParameter")) {
                paging.put("sizeParameter", "page_size");
            }
        }
        if (type.equals("page")) {
            if (!paging.has("pageParameter")) {
                paging.put("pageParameter", "page");
            }
            if (!paging.has("firstPage")) {
                paging.put("firstPage", 1);
            }
        }
        if (type.equals("offset")) {
            if (!paging.has("offsetParameter")) {
                paging.put("offsetParameter", "offset");
            }
            if (!paging.has("firstOffset")) {
                paging.put("firstOffset", 0);
            }
        }
        require(!post || !type.equals("next_url"), "POST pagination supports cursor, page or offset");
        require(!paging.path("request").path("location").asText().equals("body") || post, "Body cursor requires POST");
    }

    private static void validateBodyPointers(JsonNode read, List<String> bound)
    {
        JsonNode paging = read.path("pagination");
        if (read.path("method").asText().equals("POST") && !paging.isMissingNode()) {
            List<String> reserved = new ArrayList<>();
            reserved.add("/" + paging.path("sizeParameter").asText().replace("~", "~0").replace("/", "~1"));
            if (paging.path("type").asText().equals("page")) {
                reserved.add("/" + paging.path("pageParameter").asText().replace("~", "~0").replace("/", "~1"));
            }
            if (paging.path("type").asText().equals("offset")) {
                reserved.add("/" + paging.path("offsetParameter").asText().replace("~", "~0").replace("/", "~1"));
            }
            if (paging.path("request").path("location").asText().equals("body")) {
                reserved.add(paging.path("request").path("pointer").asText());
            }
            for (String pointer : reserved) {
                require(bound.stream().noneMatch(value -> overlaps(value, pointer)), "SQL body binding cannot override pagination field: " + pointer);
            }
        }
    }

    private static boolean overlaps(String left, String right)
    {
        return left.equals(right) || left.startsWith(right + "/") || right.startsWith(left + "/");
    }

    private static List<RestColumn> columns(JsonNode spec, String operationId, JsonNode read)
    {
        List<JsonNode> matches = new ArrayList<>();
        spec.path("paths").properties().forEach(path -> path.getValue().properties().forEach(method -> {
            if (method.getKey().equals(read.path("method").asText().toLowerCase(Locale.ENGLISH)) && method.getValue().path("operationId").asText().equals(operationId)) {
                matches.add(method.getValue());
            }
        }));
        require(matches.size() == 1, "operationId must identify one matching read operation: " + operationId);
        JsonNode response = RestSchema.resolve(spec, matches.getFirst().path("responses").path("200"), new HashSet<>());
        JsonNode shape = response.has("schema") ? response.path("schema") : response.path("content").path("application/json").path("schema");
        shape = RestSchema.resolve(spec, shape, new HashSet<>());
        var pointer = JsonPointer.compile(read.path("response").path("rows").asText(""));
        while (!pointer.matches()) {
            shape = RestSchema.resolve(spec, shape.path("properties").path(pointer.getMatchingProperty()), new HashSet<>());
            pointer = pointer.tail();
        }
        if (!read.path("response").path("shape").asText("array").equals("object")) {
            shape = RestSchema.resolve(spec, shape.path("items"), new HashSet<>());
        }
        List<RestColumn> columns = new ArrayList<>();
        shape.path("properties").properties().forEach(field -> columns.add(new RestColumn(field.getKey().toLowerCase(Locale.ENGLISH), RestSchema.type(spec, field.getValue(), new HashSet<>()), "/" + field.getKey().replace("~", "~0").replace("/", "~1"))));
        return List.copyOf(columns);
    }

    static Map<String, String> strings(JsonNode node)
    {
        Map<String, String> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            require(entry.getValue().isValueNode() && !entry.getValue().isNull(), "Parameter must be scalar: " + entry.getKey());
            values.put(entry.getKey(), entry.getValue().asText());
        });
        return Map.copyOf(values);
    }

    static List<String> list(JsonNode node)
    {
        if (node.isMissingNode()) {
            return List.of();
        }
        require(node.isArray(), "Expected a list");
        List<String> values = new ArrayList<>();
        node.forEach(value -> {
            require(value.isTextual() && !value.asText().isBlank(), "Expected a nonempty string in list");
            require(!values.contains(value.asText()), "Duplicate list entry");
            values.add(value.asText());
        });
        return List.copyOf(values);
    }

    static void fields(JsonNode node, String... allowed)
    {
        if (node.isMissingNode()) {
            return;
        }
        object(node, "configuration");
        Set<String> names = Set.of(allowed);
        node.properties().forEach(entry -> {
            require(names.contains(entry.getKey()), "Unknown YAML field: " + entry.getKey());
            if (Set.of("onTransportError", "respectRetryAfter", "readOnly").contains(entry.getKey())) {
                require(entry.getValue().isBoolean(), "Expected a boolean: " + entry.getKey());
            }
        });
    }

    private static void object(JsonNode node, String name)
    {
        require(node.isObject(), name + " must be an object");
    }

    private static String required(JsonNode node, String name)
    {
        require(node.path(name).isTextual() && !node.path(name).asText().isBlank(), "Required field: " + name);
        return node.path(name).asText();
    }

    private static void assignmentPointer(JsonNode node)
    {
        require(node.isTextual() && node.asText().startsWith("/"), "Body pointer must select a field");
        pointer(node);
    }

    private static void pointer(JsonNode node)
    {
        JsonPointer.compile(node.asText());
    }

    private static void positive(JsonNode node, long fallback)
    {
        require(node.isMissingNode() ? fallback > 0 : node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0, "Expected a positive integer: " + node);
    }

    private static void choice(String value, String... allowed)
    {
        require(Set.of(allowed).contains(value), "Invalid mode: " + value);
    }

    static void require(boolean valid, String message)
    {
        if (!valid) {
            throw new IllegalArgumentException(message);
        }
    }
}
