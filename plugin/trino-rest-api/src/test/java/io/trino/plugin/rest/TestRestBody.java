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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.TupleDomain;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestBody
{
    private final RestConfig config = new RestConfig().setBaseUri(URI.create("https://example.org"));

    @Test
    void templatePreservesTypesEscapesStringsAndUsesDefaults()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.put("bodyTemplate", "{\"tenant\":{{tenant}},\"groups\":[{\"id\":{{id}},\"name\":{{name}},\"active\":{{active}}}]}");
        var parameters = read.putObject("bodyTemplateParameters");
        parameters.put("id", "id");
        parameters.put("name", "name");
        parameters.put("active", "active");
        parameters.putObject("tenant").put("default", "example");
        var table = TestingRestReader.table(config, root);
        assertThat(table.plan().read().path("bodyTemplateDelimiters")).isEqualTo(json("[\"{{\",\"}}\"]"));
        String text = "Tiếng Việt \"quoted\" \\ newline\n {{id}} ],\"injected\":true";
        Map<String, JsonNode> values = Map.of("id", json("42"), "name", RestClient.JSON.getNodeFactory().textNode(text), "active", json("true"));
        var body = table.plan().body().build(values);
        assertThat(body.at("/groups/0/id").isIntegralNumber()).isTrue();
        assertThat(body.at("/groups/0/active").isBoolean()).isTrue();
        assertThat(body.at("/groups/0/name").asText()).isEqualTo(text);
        assertThat(body.path("tenant").asText()).isEqualTo("example");
        assertThat(body.has("injected")).isFalse();
    }

    @Test
    void customDelimitersAreLiteralAndDoNotReplaceOtherSyntax()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.put("bodyTemplate", "{\"id\":$[ id ]$,\"literal\":\"{{other_system}}\"}");
        read.putArray("bodyTemplateDelimiters").add("$[").add("]$");
        read.putObject("bodyTemplateParameters").put("id", "id");
        var body = TestingRestReader.table(config, root).plan().body().build(Map.of("id", json("42")));
        assertThat(body).isEqualTo(json("{\"id\":42,\"literal\":\"{{other_system}}\"}"));
    }

    @Test
    void templateExpandsSqlInValuesIntoSeparateRequests()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.put("bodyTemplate", "{\"filters\":{\"groups\":[{\"ids\":[{{id}}],\"active\":{{active}}}]}}");
        var bindings = read.putObject("bodyTemplateParameters");
        bindings.putObject("id").put("column", "id").put("required", true);
        bindings.put("active", "active");
        var table = TestingRestReader.table(config, root);
        var handle = filtered(table);
        var rendered = table.plan().body().expand(handle.bodyNodes()).stream()
                .map(table.plan().body()::build)
                .toList();
        assertThat(rendered).hasSize(2);
        assertThat(rendered.stream().map(node -> node.at("/filters/groups/0/ids").toString())).containsExactly("[42]", "[99]");
        assertThat(rendered).allSatisfy(node -> assertThat(node.at("/filters/groups/0/active").booleanValue()).isTrue());
        assertThat(table.plan().read().path("bodyTemplate").asText()).contains("[{{id}}]");
    }

    @Test
    void templateExpandsSqlInValuesAndSupportsOptionalNull()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.put("bodyTemplate", "{\"sources\":[{{id}}],\"active\":{{enabled}},\"name\":{{name}}}");
        var bindings = read.putObject("bodyTemplateParameters");
        bindings.put("id", "id");
        bindings.put("enabled", "active");
        bindings.putObject("name").put("column", "name").put("required", false);
        var table = TestingRestReader.table(config, root);
        List<JsonNode> rendered = table.plan().body().expand(filtered(table).bodyNodes()).stream()
                .map(table.plan().body()::build)
                .map(JsonNode.class::cast)
                .toList();
        assertThat(rendered).containsExactly(
                json("{\"sources\":[42],\"active\":true,\"name\":null}"),
                json("{\"sources\":[99],\"active\":true,\"name\":null}"));
    }

    @Test
    void handleTransportPreservesTypesWithoutPluginJacksonValues()
            throws Exception
    {
        var table = TestingRestReader.table(config, definition());
        var values = Map.of(
                "id", List.of(json("42"), json("99")),
                "active", List.of(json("true")),
                "name", List.of(json("\"Tiếng Việt \\\"quoted\\\"\"")),
                "optional", List.of(json("null")));
        var handle = new RestHandle(table, Map.of(), values);
        String encoded = RestClient.JSON.writeValueAsString(handle);
        var wire = json(encoded).path("bodyValues");
        values.keySet().forEach(key -> {
            assertThat(wire.path(key).isArray()).isTrue();
            wire.path(key).forEach(element -> assertThat(element.isTextual()).isTrue());
        });
        var decoded = RestClient.JSON.readValue(encoded, RestHandle.class);
        assertThat(decoded).isEqualTo(handle);
        assertThat(new RestTableRegistry(List.of(table)).resolve(decoded).bodyNodes()).isEqualTo(values);
    }

    @Test
    void missingRequiredBindingFailsBeforeHttpRequest()
            throws Exception
    {
        var root = definition();
        read(root).put("bodyTemplate", "{\"id\":{{id}}}").putObject("bodyTemplateParameters").put("id", "id");
        var table = TestingRestReader.table(config, root);
        try (var runtime = new RestRuntime(config)) {
            assertThatThrownBy(() -> RestReadSource.request(runtime, new RestHandle(table, Map.of()), 0, null, null)).hasMessageContaining("Missing required REST body parameter: id");
            assertThat(runtime.metrics().get("Requests")).isZero();
        }
    }

    @Test
    void rejectsInvalidTemplatesAndOptionsAtCatalogLoad()
            throws Exception
    {
        for (String template : List.of("{\"id\":\"{{id}}\"}", "{\"id\":{{missing}}}", "{\"id\":{{id}", "{\"id\":{{id}},\"id\":1}", "{\"id\":{{id}}} {}", "[{{id}}]", "{\"id\":1{{id}}}")) {
            var root = definition();
            read(root).put("bodyTemplate", template).putObject("bodyTemplateParameters").put("id", "id");
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String delimiters : List.of("[]", "[\"\",\"}}\"]", "[\"same\",\"same\"]", "[1,2]", "[\"{{ \",\"}}\"]")) {
            var root = definition();
            read(root).put("bodyTemplate", "{}").set("bodyTemplateDelimiters", json(delimiters));
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String parameters : List.of("{\"id\":{\"column\":\"missing\"}}", "{\"id\":{\"column\":\"id\",\"pointer\":\"/id\"}}")) {
            var root = definition();
            read(root).put("bodyTemplate", "{\"id\":{{id}}}").set("bodyTemplateParameters", json(parameters));
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String mode : List.of("values", "scalar")) {
            var root = definition();
            read(root).put("bodyTemplate", "{\"id\":{{id}}}").set("bodyTemplateParameters", json("{\"id\":{\"column\":\"id\",\"mode\":\"" + mode + "\"}}"));
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("bodyTemplateParameters.mode has been removed");
        }
        for (String option : List.of("bodyTemplateParameters", "bodyTemplateDelimiters")) {
            var root = definition();
            read(root).putObject(option);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("require bodyTemplate");
        }
        var root = definition();
        read(root).put("bodyTemplate", "{}");
        read(root).put("method", "GET");
        assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("GET does not accept");
    }

    @Test
    void rejectsPaginationBindingConflicts()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.remove("mode");
        read.putObject("pagination").put("type", "cursor");
        read.put("bodyTemplate", "{\"cursor\":{{id}}}").putObject("bodyTemplateParameters").put("id", "id");
        assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("cannot override pagination");
    }

    @Test
    void paginationIsAddedAfterRenderingAndBodySignatureIsStable()
            throws Exception
    {
        var root = definition();
        var read = read(root);
        read.remove("mode");
        read.putObject("pagination").put("type", "cursor").put("pageSize", 5);
        read.put("bodyTemplate", "{\"groups\":[{\"id\":{{id}}}]}").putObject("bodyTemplateParameters").put("id", "id");
        var table = TestingRestReader.table(config, root);
        var handle = new RestHandle(table, Map.of(), Map.of("id", List.of(json("42"))));
        try (var runtime = new RestRuntime(config)) {
            var first = RestReadSource.request(runtime, handle, 0, null, null);
            var same = RestReadSource.request(runtime, handle, 0, null, null);
            assertThat(same.body()).isEqualTo(first.body());
            assertThat(same.signature("POST")).isEqualTo(first.signature("POST"));
            assertThat(json(first.body()).path("cursor").isNull()).isTrue();
            var next = json(RestReadSource.request(runtime, handle, 1, "token\"\\", null).body());
            assertThat(next.path("cursor").asText()).isEqualTo("token\"\\");
            assertThat(next.path("page_size").asInt()).isEqualTo(5);
            assertThat(next.at("/groups/0/id").asInt()).isEqualTo(42);
        }
    }

    private RestHandle filtered(RestTable table)
    {
        var metadata = new RestMetadata(List.of(table), TestingRestReader.TYPES);
        var handle = metadata.getTableHandle(null, new SchemaTableName("default", "orders"), Optional.empty(), Optional.empty());
        var columns = metadata.getColumnHandles(null, handle);
        TupleDomain<ColumnHandle> domains = TupleDomain.withColumnDomains(Map.of(columns.get("id"), Domain.multipleValues(BIGINT, List.of(42L, 99L)), columns.get("active"), Domain.singleValue(BOOLEAN, true)));
        var result = metadata.applyFilter(null, handle, new Constraint(domains)).orElseThrow();
        assertThat(result.getRemainingFilter()).isEqualTo(domains);
        return (RestHandle) result.getHandle();
    }

    private ObjectNode definition()
            throws Exception
    {
        var root = TestingRestReader.definition();
        ((ObjectNode) root.path("tables").path("orders").path("columns")).putObject("active").put("type", "boolean");
        read(root).remove("pagination");
        read(root).put("method", "POST").put("mode", "single_request");
        return root;
    }

    private ObjectNode read(ObjectNode root)
    {
        return (ObjectNode) root.path("tables").path("orders").path("read");
    }

    private JsonNode json(String value)
            throws Exception
    {
        return RestClient.JSON.readTree(value);
    }

    private JsonNode json(byte[] value)
            throws Exception
    {
        return RestClient.JSON.readTree(value);
    }
}
