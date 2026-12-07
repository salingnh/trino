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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestSchema
{
    @TempDir
    Path directory;

    @Test
    void infersGetAndPostOpenApiAndSwagger()
            throws Exception
    {
        for (String method : List.of("GET", "POST")) {
            for (boolean swagger : List.of(true, false)) {
                var root = TestingRestReader.definition();
                var table = (ObjectNode) root.path("tables").path("orders");
                table.remove("columns");
                table.putObject("schema").put("source", "openapi").put("operationId", "searchOrders");
                var read = (ObjectNode) table.path("read");
                read.put("method", method).put("readOnly", true);
                var spec = RestClient.JSON.createObjectNode().put(swagger ? "swagger" : "openapi", swagger ? "2.0" : "3.1.1");
                var operation = spec.putObject("paths").putObject("/orders").putObject(method.toLowerCase(Locale.ENGLISH)).put("operationId", "searchOrders");
                var response = operation.putObject("responses").putObject("200");
                var schema = (swagger ? response : response.putObject("content").putObject("application/json")).putObject("schema");
                var fields = schema.put("type", "object").putObject("properties").putObject("data").put("type", "array").putObject("items").put("type", "object").putObject("properties");
                fields.putObject("id").put("type", "integer");
                fields.putObject("name").put("type", "string");
                assertThat(RestPlanParser.parse(new RestConfig().setBaseUri(URI.create("https://example.org")), root, spec).getFirst().columns()).extracting(RestColumn::type).containsExactly("bigint", "varchar");
                ((ObjectNode) table.path("read")).put("method", method.equals("GET") ? "POST" : "GET");
                assertThatThrownBy(() -> RestPlanParser.parse(new RestConfig().setBaseUri(URI.create("https://example.org")), root, spec)).hasMessageContaining("matching read operation");
            }
        }
    }

    @Test
    void loadsOpenApiLocationFromYamlAsFileOrUrl()
            throws Exception
    {
        var specification = RestClient.JSON.readTree(
                """
                {"openapi":"3.1.1","paths":{"/orders":{"get":{"operationId":"listOrders","responses":{"200":{"content":{"application/json":{"schema":{"type":"object","properties":{"data":{"type":"array","items":{"type":"object","properties":{"id":{"type":"integer"},"name":{"type":"string"}}}}}}}}}}}}}}
                """);
        Path schemaFile = directory.resolve("schema.json");
        RestClient.JSON.writeValue(schemaFile.toFile(), specification);
        try (var api = new TestingRestApi()) {
            var calls = new AtomicInteger();
            api.server.createContext("/openapi.json", exchange -> {
                try (exchange) {
                    assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
                    byte[] body = RestClient.JSON.writeValueAsBytes(specification);
                    exchange.sendResponseHeaders(calls.incrementAndGet() == 1 ? 503 : 200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            var config = TestingRestReader.config(api).setBearerToken("secret");
            String remote = config.getBaseUri().resolve("/openapi.json").toString();
            for (String location : List.of("schema.json", schemaFile.toString(), remote)) {
                var root = TestingRestReader.definition();
                root.put("openapi", location);
                ((ObjectNode) root.path("http")).put("maxRetries", 1);
                var table = (ObjectNode) root.path("tables").path("orders");
                table.remove("columns");
                table.putObject("schema").put("source", "openapi").put("operationId", "listOrders");
                Path mapping = directory.resolve("tables.yaml");
                new ObjectMapper(new YAMLFactory()).writeValue(mapping.toFile(), root);
                config.setMappingFile(mapping.toString());
                try (var client = new RestClient(config)) {
                    assertThat(RestSchema.load(config, client).getFirst().columns()).extracting(RestColumn::type).containsExactly("bigint", "varchar");
                }
            }
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void rejectsInvalidOpenApiLocationInYaml()
            throws Exception
    {
        var root = TestingRestReader.definition();
        Path mapping = directory.resolve("invalid-location.yaml");
        var config = new RestConfig().setBaseUri(URI.create("https://example.org")).setMappingFile(mapping.toString());
        for (var location : List.of(RestClient.JSON.nullNode(), RestClient.JSON.getNodeFactory().textNode(""), RestClient.JSON.createObjectNode())) {
            root.set("openapi", location);
            new ObjectMapper(new YAMLFactory()).writeValue(mapping.toFile(), root);
            try (var client = new RestClient(config)) {
                assertThatThrownBy(() -> RestSchema.load(config, client)).hasMessageContaining("openapi must be a nonempty");
            }
        }
    }

    @Test
    void remoteSchemaUsesHttpBudgetWithoutForwardingApiCredentials()
            throws Exception
    {
        var calls = new AtomicInteger();
        try (var api = new TestingRestApi()) {
            api.server.createContext("/schema", exchange -> {
                try (exchange) {
                    assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
                    assertThat(exchange.getRequestHeaders().getFirst("X-Api-Key")).isNull();
                    byte[] body = "{\"openapi\":\"3.1.1\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(calls.incrementAndGet() % 2 == 1 ? 503 : 200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            var config = TestingRestReader.config(api).setBearerToken("secret");
            var operation = RestOperationPlan.from(RestClient.JSON.createObjectNode(), RestClient.JSON.createObjectNode().put("timeout", "5s").put("maxRetries", 1));
            try (var client = new RestClient(config)) {
                for (int i = 0;
                        i < 2;
                        i++) {
                    assertThat(RestClient.JSON.readTree(client.document(config.getBaseUri().resolve("/schema").toString(), operation)).path("openapi").asText()).isEqualTo("3.1.1");
                }
                assertThat(calls).hasValue(4);
            }
        }
    }

    @Test
    void refsAllOfNullableAndRecursiveTypes()
            throws Exception
    {
        var spec = RestClient.JSON.readTree(
                """
                {"components":{"schemas":{"Node":{"allOf":[{"type":"object","properties":{"id":{"type":"integer"}}},{"type":"object","properties":{"label":{"type":["string","null"]},"child":{"$ref":"#/components/schemas/Node"}}}]}}}}
                """);
        assertThat(RestSchema.type(spec, spec.at("/components/schemas/Node"), new HashSet<>())).isEqualTo("row(\"id\" bigint,\"label\" varchar,\"child\" row(\"id\" bigint,\"label\" varchar,\"child\" json))");
        assertThatThrownBy(() -> RestSchema.type(spec, RestClient.JSON.readTree("{\"$ref\":\"other.yaml#/Node\"}"), new HashSet<>())).hasMessageContaining("bundled");
    }

    @Test
    void duplicateYamlAndMissingMappingFail()
            throws Exception
    {
        Path file = directory.resolve("invalid.yaml");
        Files.writeString(file, "version: 1\nversion: 1\ntables: {}\n");
        var config = new RestConfig().setBaseUri(URI.create("https://example.org")).setMappingFile(file.toString());
        try (var client = new RestClient(config)) {
            assertThatThrownBy(() -> RestSchema.load(config, client)).hasMessageContaining("Cannot load REST metadata");
            config.setMappingFile(null);
            assertThatThrownBy(() -> RestSchema.load(config, client)).hasMessageContaining("requires a YAML");
        }
    }

    @Test
    void apiContractOpenApiCanInferPostResponse()
            throws Exception
    {
        var docs = Files.readString(Path.of("../../docs/src/main/sphinx/connector/rest-api-contract.md"));
        var example = Pattern.compile("```yaml\n(.*?)\n```", Pattern.DOTALL).matcher(docs);
        assertThat(example.find()).isTrue();
        var spec = new ObjectMapper(new YAMLFactory()).readTree(example.group(1));
        var root = TestingRestReader.definition();
        var table = (ObjectNode) root.path("tables").path("orders");
        table.remove("columns");
        table.putObject("schema").put("source", "openapi").put("operationId", "searchCustomers");
        ((ObjectNode) table.path("read")).put("method", "POST").put("path", "/customers/search").put("readOnly", true);
        assertThat(RestPlanParser.parse(new RestConfig().setBaseUri(URI.create("https://example.org")), root, spec).getFirst().columns()).extracting(RestColumn::name).containsExactly("id", "name", "country");
    }

    @Test
    void loadsInlineMappingYamlAndValidatesSourceOptions()
            throws Exception
    {
        String inlineYaml =
                """
                version: 1
                tables:
                  orders:
                    schema:
                      source: inline
                    columns:
                      id: {type: bigint}
                      name: {type: varchar}
                    read:
                      method: GET
                      path: /orders
                """;
        var baseConfig = new RestConfig().setBaseUri(URI.create("https://example.org")).setMappingYaml(inlineYaml);
        try (var client = new RestClient(baseConfig)) {
            assertThat(RestSchema.load(baseConfig, client)).singleElement()
                    .satisfies(table -> {
                        assertThat(table.name()).isEqualTo("orders");
                        assertThat(table.columns()).extracting(RestColumn::name).containsExactly("id", "name");
                    });
        }

        var specification = RestClient.JSON.readTree(
                """
                {"openapi":"3.1.1","paths":{"/orders":{"get":{"operationId":"listOrders","responses":{"200":{"content":{"application/json":{"schema":{"type":"object","properties":{"data":{"type":"array","items":{"type":"object","properties":{"id":{"type":"integer"},"name":{"type":"string"}}}}}}}}}}}}}}
                """);
        Path schemaFile = directory.resolve("inline-schema.json");
        RestClient.JSON.writeValue(schemaFile.toFile(), specification);
        try (var api = new TestingRestApi()) {
            api.server.createContext("/openapi.json", exchange -> {
                try (exchange) {
                    byte[] body = RestClient.JSON.writeValueAsBytes(specification);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            String remote = TestingRestReader.config(api).getBaseUri().resolve("/openapi.json").toString();
            for (String location : List.of(schemaFile.toAbsolutePath().toString(), remote)) {
                String openApiYaml =
                        """
                        version: 1
                        openapi: %s
                        tables:
                          orders:
                            schema:
                              source: openapi
                              operationId: listOrders
                            read:
                              method: GET
                              path: /orders
                        """.formatted(location);
                var config = TestingRestReader.config(api).setMappingYaml(openApiYaml);
                try (var client = new RestClient(config)) {
                    assertThat(RestSchema.load(config, client).getFirst().columns()).extracting(RestColumn::type).containsExactly("bigint", "varchar");
                }
            }
        }

        String relativeOpenApiYaml =
                """
                version: 1
                openapi: schema.json
                tables:
                  orders:
                    schema:
                      source: openapi
                      operationId: listOrders
                    read:
                      method: GET
                      path: /orders
                """;
        var relativeConfig = new RestConfig().setBaseUri(URI.create("https://example.org")).setMappingYaml(relativeOpenApiYaml);
        try (var client = new RestClient(relativeConfig)) {
            assertThatThrownBy(() -> RestSchema.load(relativeConfig, client))
                    .hasMessageContaining("Relative openapi file path requires rest-api.mapping-file");
        }

        Path mappingFile = directory.resolve("tables.yaml");
        Files.writeString(mappingFile, inlineYaml);
        var bothConfig = new RestConfig()
                .setBaseUri(URI.create("https://example.org"))
                .setMappingFile(mappingFile.toString())
                .setMappingYaml(inlineYaml);
        try (var client = new RestClient(bothConfig)) {
            assertThatThrownBy(() -> RestSchema.load(bothConfig, client))
                    .hasMessageContaining("Configure only one");
        }

        for (String emptyYaml : List.of("", "   ", "# comment only\n")) {
            var emptyConfig = new RestConfig().setBaseUri(URI.create("https://example.org")).setMappingYaml(emptyYaml);
            try (var client = new RestClient(emptyConfig)) {
                assertThatThrownBy(() -> RestSchema.load(emptyConfig, client))
                        .hasMessageContaining("requires a YAML");
            }
        }

        var duplicateConfig = new RestConfig()
                .setBaseUri(URI.create("https://example.org"))
                .setMappingYaml("version: 1\nversion: 1\ntables: {}\n");
        try (var client = new RestClient(duplicateConfig)) {
            assertThatThrownBy(() -> RestSchema.load(duplicateConfig, client))
                    .hasMessageContaining("Cannot load REST metadata");
        }
    }

    @Test
    void infersObjectResponseShapeFromOpenApi()
            throws Exception
    {
        var spec = RestClient.JSON.readTree(
                """
                {"openapi":"3.1.1","paths":{"/info":{"get":{"operationId":"getInfo","responses":{"200":{"content":{"application/json":{"schema":{"type":"object","properties":{"id":{"type":"integer"},"name":{"type":"string"}}}}}}}}}}}
                """);
        var single = TestingRestReader.definition();
        var singleTable = (ObjectNode) single.path("tables").path("orders");
        singleTable.remove("columns");
        singleTable.putObject("schema").put("source", "openapi").put("operationId", "getInfo");
        var singleRead = (ObjectNode) singleTable.path("read");
        singleRead.remove("pagination");
        singleRead.put("path", "/info").put("mode", "single_request");
        singleRead.putObject("response").put("rows", "");
        assertThat(RestPlanParser.parse(new RestConfig().setBaseUri(URI.create("https://example.org")), single, spec).getFirst().columns())
                .extracting(RestColumn::type)
                .containsExactly("bigint", "varchar");

        var paged = TestingRestReader.definition();
        var pagedTable = (ObjectNode) paged.path("tables").path("orders");
        pagedTable.remove("columns");
        pagedTable.putObject("schema").put("source", "openapi").put("operationId", "getInfo");
        var pagedRead = (ObjectNode) pagedTable.path("read");
        pagedRead.put("path", "/info");
        pagedRead.putObject("response").put("rows", "");
        assertThatThrownBy(() -> RestPlanParser.parse(new RestConfig().setBaseUri(URI.create("https://example.org")), paged, spec))
                .hasMessageContaining("Paged responses must contain arrays");
    }
}
