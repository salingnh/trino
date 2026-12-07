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

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.Scopes;
import com.google.inject.multibindings.OptionalBinder;
import io.airlift.configuration.ConfigBinder;
import io.trino.Session;
import io.trino.execution.FailureInjector;
import io.trino.execution.TestingFailureInjectionConfig;
import io.trino.execution.TestingFailureInjector;
import io.trino.spi.ErrorType;
import io.trino.testing.DistributedQueryRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static io.trino.testing.TestingSession.testSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestSql
{
    @TempDir
    Path directory;

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void singleWorkerScansJoinPostFilteringAndNoCaching()
            throws Exception
    {
        var methods = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();
        try (var api = new TestingRestApi()) {
            api.server.createContext("/orders", exchange -> {
                try (exchange) {
                    methods.add(exchange.getRequestMethod());
                    String query = exchange.getRequestURI().getQuery();
                    boolean second = query != null && query.contains("cursor=");
                    byte[] bytes = ("{\"data\":[{\"id\":" + (second ? 2 : 1) + ",\"name\":\"order\",\"customer_id\":42}],\"next_cursor\":" + (second ? "null" : "\"next\"") + "}").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            api.server.createContext("/customers/search", exchange -> {
                try (exchange) {
                    methods.add(exchange.getRequestMethod());
                    String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    bodies.add(requestBody);
                    String data = requestBody.contains("99")
                            ? "[{\"id\":99,\"name\":\"Tran\",\"active\":true}]"
                            : "[{\"id\":42,\"name\":\"Nguyen\",\"active\":true}]";
                    byte[] bytes = ("{\"data\":" + data + ",\"next_cursor\":null}").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            var config = TestingRestReader.config(api);
            var root = TestingRestReader.definition();
            var tables = (ObjectNode) root.path("tables");
            ((ObjectNode) tables.path("orders").path("columns")).putObject("customer_id").put("type", "bigint");
            var customers = tables.putObject("customers");
            customers.putObject("schema").put("source", "inline");
            var columns = customers.putObject("columns");
            columns.putObject("id").put("type", "bigint");
            columns.putObject("name").put("type", "varchar");
            columns.putObject("active").put("type", "boolean");
            var read = customers.putObject("read").put("method", "POST").put("path", "/customers/search");
            read.put("bodyTemplate", "{\"filters\":{\"id\":{{id}},\"active\":{{active}}}}");
            var parameters = read.putObject("bodyTemplateParameters");
            parameters.putObject("id").put("column", "id").putNull("default");
            parameters.putObject("active").put("column", "active").putNull("default");
            read.putObject("pagination").put("type", "cursor");
            var template = customers.deepCopy();
            var templateRead = (ObjectNode) template.path("read");
            templateRead.put("bodyTemplate", "{\"filters\":{\"id\":<<customer>>,\"active\":<<enabled>>}}");
            templateRead.putArray("bodyTemplateDelimiters").add("<<").add(">>");
            var templateParameters = templateRead.putObject("bodyTemplateParameters");
            templateParameters.putObject("customer").put("column", "id").putNull("default");
            templateParameters.putObject("enabled").put("column", "active").putNull("default");
            tables.set("customers_template", template);
            var array = customers.deepCopy();
            var arrayRead = (ObjectNode) array.path("read");
            arrayRead.put("bodyTemplate", "{\"groups\":[{\"ids\":[{{id}}],\"active\":{{active}}}]}");
            var arrayBindings = arrayRead.putObject("bodyTemplateParameters");
            arrayBindings.putObject("id").put("column", "id").putNull("default");
            arrayBindings.putObject("active").put("column", "active").putNull("default");
            tables.set("customers_array", array);
            Path mapping = directory.resolve("tables.json");
            RestClient.JSON.writeValue(mapping.toFile(), root);
            try (var runner = DistributedQueryRunner.builder(testSessionBuilder().setCatalog("rest").setSchema("default").build()).setWorkerCount(2)
                    .setExtraProperties(Map.of("retry-policy", "NONE"))
                    .setAdditionalModule(binder -> {
                        ConfigBinder.configBinder(binder).bindConfig(TestingFailureInjectionConfig.class);
                        OptionalBinder.newOptionalBinder(binder, FailureInjector.class).setBinding().to(TestingFailureInjector.class).in(Scopes.SINGLETON);
                    }).build()) {
                runner.installPlugin(new RestPlugin());
                runner.createCatalog("rest", "rest_api", Map.of("rest-api.base-uri", config.getBaseUri().toString(), "rest-api.mapping-file", mapping.toString()));
                assertThat(runner.execute("SHOW TABLES").getRowCount()).isEqualTo(4);
                assertThat(runner.execute("SELECT reason FROM rest.system.table_operations WHERE table_name = 'orders'").getOnlyValue())
                        .isEqualTo("Configured GET read operation");
                assertThat(runner.execute("SELECT reason FROM rest.system.table_operations WHERE table_name = 'customers'").getOnlyValue())
                        .isEqualTo("Configured POST read operation");
                assertThat(methods).isEmpty();
                assertThat(runner.execute("SELECT count(*) FROM orders").getOnlyValue()).isEqualTo(2L);
                assertThat(methods).containsExactly("GET", "GET");
                assertThat(runner.execute("SELECT count(*) FROM rest.system.runtime_metrics WHERE metric = 'Requests' AND value > 0").getOnlyValue()).isEqualTo(1L);
                runner.execute("SELECT count(*) FROM orders");
                assertThat(methods).hasSize(4);
                assertThat(runner.execute("SELECT name FROM customers WHERE id = 42 AND active = true").getOnlyValue()).isEqualTo("Nguyen");
                var body = RestClient.JSON.readTree(bodies.getLast());
                assertThat(body.at("/filters/id").isIntegralNumber()).isTrue();
                assertThat(body.at("/filters/active").isBoolean()).isTrue();
                assertThat(runner.execute("SELECT name FROM customers_template WHERE id = 42 AND active = true").getOnlyValue()).isEqualTo("Nguyen");
                var templated = RestClient.JSON.readTree(bodies.getLast());
                assertThat(templated.at("/filters/id").asLong()).isEqualTo(42);
                assertThat(templated.at("/filters/active").booleanValue()).isTrue();
                int beforeIn = bodies.size();
                assertThat(runner.execute("SELECT name FROM customers_array WHERE id IN (42, 99) AND active = true ORDER BY name").getOnlyColumnAsSet())
                        .containsExactly("Nguyen", "Tran");
                List<String> arrayIds = bodies.subList(beforeIn, bodies.size()).stream()
                        .map(bodyText -> {
                            try {
                                return RestClient.JSON.readTree(bodyText).at("/groups/0/ids").toString();
                            }
                            catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        })
                        .toList();
                assertThat(arrayIds).containsExactly("[42]", "[99]");
                assertThat(runner.execute("SELECT count(*) FROM orders o JOIN customers_template c ON o.customer_id = c.id").getOnlyValue()).isEqualTo(2L);
                assertThat(runner.execute("SELECT count(*) FROM orders o JOIN customers c ON o.customer_id = c.id").getOnlyValue()).isEqualTo(2L);
                int requests = methods.size();
                for (String sql : List.of("INSERT INTO orders (name) VALUES ('x')", "UPDATE orders SET name='x'", "DELETE FROM orders", "CREATE TABLE copy AS SELECT * FROM orders", "CREATE TABLE empty_table (id bigint)", "DROP TABLE orders", "TRUNCATE TABLE orders", "MERGE INTO orders t USING (VALUES (1, 'x')) s(id,name) ON t.id=s.id WHEN MATCHED THEN UPDATE SET name=s.name")) {
                    assertThatThrownBy(() -> runner.execute(sql)).hasMessageMatching("(?is).*(not support|unsupported).*");
                    assertThat(methods).hasSize(requests);
                }
                String token = "read-worker-failure";
                runner.injectTaskFailure(token, 1, 0, 0, FailureInjector.InjectedFailureType.TASK_FAILURE, Optional.of(ErrorType.INTERNAL_ERROR));
                var session = Session.builder(runner.getDefaultSession()).setTraceToken(Optional.of(token)).build();
                assertThatThrownBy(() -> runner.execute(session, "SELECT count(*) FROM orders")).hasMessageMatching("(?is).*injected.*");
                try (var files = Files.list(directory)) {
                    assertThat(files.map(path -> path.getFileName().toString()).toList()).containsExactly("tables.json");
                }
                assertThatThrownBy(() -> runner.createCatalog("obsolete", "rest_api", Map.of("rest-api.base-uri", config.getBaseUri().toString(), "rest-api.mapping-file", mapping.toString(), "rest-api.control-uri", "http://127.0.0.1:8098"))).hasMessageContaining("Defunct");
            }
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void createCatalogWithInlineMappingYaml()
            throws Exception
    {
        var bodies = new CopyOnWriteArrayList<String>();
        try (var api = new TestingRestApi()) {
            String spec =
                    """
                    {"openapi":"3.1.1","paths":{"/items":{"get":{"operationId":"listItems","responses":{"200":{"content":{"application/json":{"schema":{"type":"object","properties":{"data":{"type":"array","items":{"type":"object","properties":{"id":{"type":"integer"},"label":{"type":"string"}}}}}}}}}}}}}}
                    """;
            api.server.createContext("/openapi.json", exchange -> {
                try (exchange) {
                    byte[] bytes = spec.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            api.server.createContext("/items", exchange -> {
                try (exchange) {
                    byte[] bytes = "{\"data\":[{\"id\":10,\"label\":\"alpha\"}]}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            api.server.createContext("/items/search", exchange -> {
                try (exchange) {
                    String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    bodies.add(requestBody);
                    String response = requestBody.contains("20")
                            ? "{\"data\":[{\"id\":20,\"label\":\"beta\"}]}"
                            : "{\"data\":[{\"id\":10,\"label\":\"alpha\"}]}";
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            api.server.createContext("/v2/items", exchange -> {
                try (exchange) {
                    byte[] bytes = "{\"data\":[{\"code\":\"ok\"}]}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });

            String baseUri = TestingRestReader.config(api).getBaseUri().toString();
            String yamlV1 =
                    """
                    version: 1
                    openapi: %s
                    tables:
                      items:
                        schema:
                          source: openapi
                          operationId: listItems
                        read:
                          method: GET
                          path: /items
                      items_search:
                        schema:
                          source: inline
                        columns:
                          id: {type: bigint}
                          label: {type: varchar}
                        read:
                          method: POST
                          path: /items/search
                          bodyTemplateDelimiters: ["${", "}"]
                          bodyTemplate: '{"sources":[${id}]}'
                          bodyTemplateParameters:
                            id:
                              column: id
                              default: null
                    """.formatted(TestingRestReader.config(api).getBaseUri().resolve("/openapi.json"));
            String yamlV2 =
                    """
                    version: 1
                    tables:
                      items_v2:
                        schema:
                          source: inline
                        columns:
                          code: {type: varchar}
                        read:
                          method: GET
                          path: /v2/items
                    """;

            try (var runner = DistributedQueryRunner.builder(testSessionBuilder().build())
                    .setWorkerCount(2)
                    .setExtraProperties(Map.of("retry-policy", "NONE"))
                    .build()) {
                runner.installPlugin(new RestPlugin());
                runner.execute(
                        """
                        CREATE CATALOG dynamic_rest USING rest_api
                        WITH (
                          "rest-api.base-uri" = '%s',
                          "rest-api.mapping-yaml" = '%s'
                        )
                        """.formatted(baseUri, yamlV1.replace("'", "''")));

                assertThat(runner.execute("SELECT label FROM dynamic_rest.default.items WHERE id = 10").getOnlyValue())
                        .isEqualTo("alpha");
                assertThat(runner.execute("SELECT label FROM dynamic_rest.default.items_search WHERE id IN (10, 20) ORDER BY label").getOnlyColumnAsSet())
                        .containsExactly("alpha", "beta");
                List<String> searchBodies = bodies.stream()
                        .map(bodyText -> {
                            try {
                                return RestClient.JSON.readTree(bodyText).toString();
                            }
                            catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        })
                        .toList();
                assertThat(searchBodies).containsExactly("{\"sources\":[10]}", "{\"sources\":[20]}");

                runner.execute("DROP CATALOG dynamic_rest");
                runner.execute(
                        """
                        CREATE CATALOG dynamic_rest USING rest_api
                        WITH (
                          "rest-api.base-uri" = '%s',
                          "rest-api.mapping-yaml" = '%s'
                        )
                        """.formatted(baseUri, yamlV2.replace("'", "''")));
                assertThat(runner.execute("SELECT code FROM dynamic_rest.default.items_v2").getOnlyValue())
                        .isEqualTo("ok");

                Path mappingFile = directory.resolve("tables.yaml");
                Files.writeString(mappingFile, yamlV2);
                assertThatThrownBy(() -> runner.execute(
                        """
                        CREATE CATALOG invalid_both USING rest_api
                        WITH (
                          "rest-api.base-uri" = '%s',
                          "rest-api.mapping-file" = '%s',
                          "rest-api.mapping-yaml" = '%s'
                        )
                        """.formatted(baseUri, mappingFile.toString().replace("'", "''"), yamlV2.replace("'", "''"))))
                        .hasMessageContaining("Configure only one");
                assertThatThrownBy(() -> runner.execute(
                        """
                        CREATE CATALOG invalid_none USING rest_api
                        WITH (
                          "rest-api.base-uri" = '%s'
                        )
                        """.formatted(baseUri)))
                        .hasMessageContaining("requires a YAML");
            }
        }
    }
}
