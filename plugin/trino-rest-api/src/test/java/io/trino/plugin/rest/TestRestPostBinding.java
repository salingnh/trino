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

final class TestRestPostBinding
{
    @Test
    void sqlFilterBindsTypedBodyAndRetainsResidual()
            throws Exception
    {
        var root = TestingRestReader.definition();
        var node = (ObjectNode) root.path("tables").path("orders");
        ((ObjectNode) node.path("columns")).putObject("active").put("type", "boolean");
        var read = (ObjectNode) node.path("read");
        read.put("method", "POST").put("readOnly", true).put("bodyTemplate", "{\"tenant\":\"example\",\"filters\":{\"id\":{{id}},\"active\":{{active}}}}");
        read.putObject("bodyTemplateParameters").put("id", "id").put("active", "active");
        var config = new RestConfig().setBaseUri(URI.create("https://example.org"));
        var table = TestingRestReader.table(config, root);
        var metadata = new RestMetadata(List.of(table), TestingRestReader.TYPES);
        var handle = metadata.getTableHandle(null, new SchemaTableName("default", "orders"), Optional.empty(), Optional.empty());
        var columns = metadata.getColumnHandles(null, handle);
        TupleDomain<ColumnHandle> domains = TupleDomain.withColumnDomains(Map.of(columns.get("id"), Domain.singleValue(BIGINT, 42L), columns.get("active"), Domain.singleValue(BOOLEAN, true)));
        var result = metadata.applyFilter(null, handle, new Constraint(domains)).orElseThrow();
        assertThat(result.getRemainingFilter()).isEqualTo(domains);
        try (var runtime = new RestRuntime(config)) {
            var filtered = (RestHandle) result.getHandle();
            var request = RestReadSource.request(runtime, filtered, 0, null, null);
            var body = RestClient.JSON.readTree(request.body());
            assertThat(body.at("/filters/id").isIntegralNumber()).isTrue();
            assertThat(body.at("/filters/id").asLong()).isEqualTo(42);
            assertThat(body.at("/filters/active").isBoolean()).isTrue();
            assertThat(body.path("tenant").asText()).isEqualTo("example");
            assertThat(body.path("cursor").isNull()).isTrue();
            var next = RestClient.JSON.readTree(RestReadSource.request(runtime, filtered, 1, "a/b \" c", null).body());
            assertThat(next.path("cursor").asText()).isEqualTo("a/b \" c");
            assertThat(table.plan().read().path("bodyTemplate").asText()).doesNotContain("cursor");
        }
    }

    @Test
    void unsafeOriginAndMissingParametersFailBeforeRequest()
            throws Exception
    {
        var config = new RestConfig().setBaseUri(URI.create("https://example.org/api/"));
        var root = TestingRestReader.definition();
        var read = (ObjectNode) root.path("tables").path("orders").path("read");
        read.put("path", "/orders/{id}");
        var table = TestingRestReader.table(config, root);
        try (var runtime = new RestRuntime(config)) {
            assertThatThrownBy(() -> RestReadSource.request(runtime, new RestHandle(table, Map.of()), 0, null, null)).hasMessageContaining("Missing path");
            assertThatThrownBy(() -> runtime.http.uri("https://evil.example/orders", Map.of())).hasMessageContaining("origin");
        }
    }

    @Test
    void serializesPostBodyWithoutConnectorByteLimit()
            throws Exception
    {
        var config = new RestConfig().setBaseUri(URI.create("https://example.org"));
        var root = TestingRestReader.definition();
        var read = (ObjectNode) root.path("tables").path("orders").path("read");
        read.put("method", "POST");
        read.put("bodyTemplate", "{\"filters\":{\"name\":{{name}}}}").putObject("bodyTemplateParameters").put("name", "name");
        var table = TestingRestReader.table(config, root);
        try (var runtime = new RestRuntime(config)) {
            String name = "x".repeat(9 * 1024 * 1024);
            var handle = new RestHandle(table, Map.of(), Map.of("name", List.of(RestClient.JSON.getNodeFactory().textNode(name))));
            byte[] body = RestReadSource.request(runtime, handle, 0, null, null).body();
            assertThat(RestClient.JSON.readTree(body).at("/filters/name").asText()).isEqualTo(name);
            assertThat(runtime.metrics().get("Requests")).isZero();
        }
    }
}
