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

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestPlanParser
{
    private final RestConfig config = new RestConfig().setBaseUri(URI.create("https://api.example.com/v1/"));

    @Test
    void standardDefaultsAndHttpOverrides()
            throws Exception
    {
        var root = TestingRestReader.definition();
        root.remove("http");
        var table = TestingRestReader.table(config, root);
        assertThat(table.plan().operation().maxRetries()).isEqualTo(2);
        assertThat(table.plan().operation().timeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(table.plan().read().path("response").path("rows").asText()).isEqualTo("/data");
        ((ObjectNode) root.path("tables").path("orders").path("read")).putObject("http").put("maxRetries", 4).put("timeout", "2m");
        assertThat(TestingRestReader.table(config, root).plan().operation().maxRetries()).isEqualTo(4);
    }

    @Test
    void readOnlyDefaultsToTrueForGetAndPost()
            throws Exception
    {
        for (String method : List.of("GET", "POST")) {
            var root = TestingRestReader.definition();
            var read = (ObjectNode) root.path("tables").path("orders").path("read");
            read.put("method", method);
            var defaultTable = TestingRestReader.table(config, root);
            assertThat(defaultTable.plan().operation().method()).isEqualTo(method);
            assertThat(defaultTable.plan().read().path("readOnly").booleanValue()).isTrue();
            read.put("readOnly", true);
            assertThat(TestingRestReader.table(config, root).plan().read()).isEqualTo(defaultTable.plan().read());
            read.put("readOnly", false);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("REST operations must be read-only");
        }
    }

    @Test
    void getRejectsBodyTemplate()
            throws Exception
    {
        var root = TestingRestReader.definition();
        ((ObjectNode) root.path("tables").path("orders").path("read")).put("bodyTemplate", "{}");
        assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("GET does not accept");
    }

    @Test
    void rejectsRemovedYamlFieldsAndOtherMethods()
            throws Exception
    {
        for (String field : List.of("apis", "recovery", "rateLimit", "cache", "writeExecution", "resources")) {
            var root = TestingRestReader.definition();
            root.putObject(field);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("Unknown YAML field: " + field);
        }
        for (String field : List.of("parallelism", "recovery", "retry", "timeout", "rateLimit", "api", "cache", "safety")) {
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("tables").path("orders").path("read")).putObject(field);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("Unknown YAML field: " + field);
        }
        for (String method : List.of("PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) {
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("tables").path("orders").path("read")).put("method", method);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("Invalid mode");
        }
    }

    @Test
    void validatesHttpBudgets()
            throws Exception
    {
        for (String http : List.of("{\"maxRetries\":-1}", "{\"maxRetries\":1.5}", "{\"timeout\":\"0s\"}", "{\"statuses\":[500]}")) {
            var root = TestingRestReader.definition();
            root.set("http", RestClient.JSON.readTree(http));
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsRemovedStructuredBodyFields()
            throws Exception
    {
        for (String field : List.of("body", "bodyParameters")) {
            for (boolean withTemplate : List.of(false, true)) {
                var root = TestingRestReader.definition();
                var read = (ObjectNode) root.path("tables").path("orders").path("read");
                read.put("method", "POST").putObject(field);
                if (withTemplate) {
                    read.put("bodyTemplate", "{}");
                }
                assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("have been removed; use bodyTemplate");
            }
        }
    }

    @Test
    void rejectsRemovedResponseFormatAndShape()
            throws Exception
    {
        for (String format : List.of("json", "ndjson")) {
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("tables").path("orders").path("read")).putObject("response").put("format", format);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("response.format has been removed");
        }
        for (String shape : List.of("array", "object")) {
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("tables").path("orders").path("read")).putObject("response").put("shape", shape);
            assertThatThrownBy(() -> TestingRestReader.table(config, root)).hasMessageContaining("response.shape has been removed");
        }
    }

    @Test
    void compactHandleRoundTripChecksFingerprint()
            throws Exception
    {
        var table = TestingRestReader.table(config, TestingRestReader.definition());
        var handle = new RestHandle(table, Map.of("tenant", "a"), Map.of("id", List.of(RestClient.JSON.getNodeFactory().numberNode(42))));
        String json = RestClient.JSON.writeValueAsString(handle);
        assertThat(json).doesNotContain("columns", "pagination", "resources");
        var decoded = RestClient.JSON.readValue(json, RestHandle.class);
        assertThat(decoded).isEqualTo(handle);
        assertThat(new RestTableRegistry(List.of(table)).resolve(decoded).bodyNodes().get("id").getFirst().asLong()).isEqualTo(42);
        var invalid = new RestHandle(decoded.tableName(), "changed", decoded.parameters(), decoded.bodyValues(), null);
        assertThatThrownBy(() -> new RestTableRegistry(List.of(table)).resolve(invalid)).hasMessageContaining("fingerprint mismatch");
    }

    @Test
    void completeDocumentationExampleLoads()
            throws Exception
    {
        String docs = Files.readString(Path.of("../../docs/src/main/sphinx/connector/rest-api-spec.md"));
        var examples = Pattern.compile("```yaml\n(.*?)\n```", Pattern.DOTALL).matcher(docs);
        int complete = 0;
        var yaml = new ObjectMapper(new YAMLFactory());
        while (examples.find()) {
            var root = yaml.readTree(examples.group(1));
            if (root.has("version") && root.has("tables")) {
                assertThat(RestPlanParser.parse(config, root, null)).hasSize(3);
                complete++;
            }
        }
        assertThat(complete).isPositive();
    }
}
