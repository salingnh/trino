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

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RestSchema
{
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature()));

    private RestSchema() {}

    public static List<RestTable> load(RestConfig config, RestClient client)
    {
        try {
            if (config.getMappingFile() != null && config.getMappingYaml() != null) {
                throw new IllegalArgumentException("Configure only one of rest-api.mapping-file or rest-api.mapping-yaml");
            }
            boolean hasFile = config.getMappingFile() != null && !config.getMappingFile().isBlank();
            boolean hasYaml = config.getMappingYaml() != null && !config.getMappingYaml().isBlank();
            if (!hasFile && !hasYaml) {
                throw new IllegalArgumentException("REST requires a YAML version: 1 mapping via rest-api.mapping-file or rest-api.mapping-yaml");
            }
            Path mappingFile = hasFile ? Path.of(config.getMappingFile()).toAbsolutePath() : null;
            JsonNode mappings = mappingFile != null ? YAML.readTree(metadataFile(mappingFile)) : YAML.readTree(config.getMappingYaml());
            if (mappings == null || mappings.isMissingNode()) {
                throw new IllegalArgumentException("REST requires a YAML version: 1 mapping via rest-api.mapping-file or rest-api.mapping-yaml");
            }
            JsonNode specification = null;
            if (mappings.has("openapi")) {
                if (!mappings.path("openapi").isTextual() || mappings.path("openapi").asText().isBlank()) {
                    throw new IllegalArgumentException("openapi must be a nonempty file path or HTTP(S) URL");
                }
                String location = mappings.path("openapi").asText();
                if (location.startsWith("https://") || location.startsWith("http://")) {
                    specification = YAML.readTree(client.document(location, RestOperationPlan.from(RestClient.JSON.createObjectNode(), mappings.path("http"))));
                }
                else {
                    if (location.contains("://")) {
                        throw new IllegalArgumentException("OpenAPI URL must use HTTP or HTTPS");
                    }
                    Path specPath = Path.of(location);
                    if (mappingFile == null) {
                        if (!specPath.isAbsolute()) {
                            throw new IllegalArgumentException("Relative openapi file path requires rest-api.mapping-file; use an HTTP(S) URL or absolute path with rest-api.mapping-yaml");
                        }
                        specification = YAML.readTree(metadataFile(specPath));
                    }
                    else {
                        specification = YAML.readTree(metadataFile(mappingFile.getParent().resolve(specPath)));
                    }
                }
                String version = specification.path("openapi").asText(specification.path("swagger").asText());
                if (!version.startsWith("3.0.") && !version.startsWith("3.1.") && !version.equals("2.0")) {
                    throw new IllegalArgumentException("Supported specifications: Swagger 2.0, OpenAPI 3.0 and 3.1");
                }
            }
            return RestPlanParser.parse(config, mappings, specification);
        }
        catch (IOException e) {
            throw new IllegalArgumentException("Cannot load REST metadata", e);
        }
    }

    private static byte[] metadataFile(Path path)
            throws IOException
    {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(16777217);
            if (bytes.length > 16777216) {
                throw new IOException("REST metadata exceeds 16 MiB limit");
            }
            return bytes;
        }
    }

    private static List<String> strings(JsonNode node)
    {
        List<String> values = new ArrayList<>();
        node.forEach(value -> values.add(value.asText()));
        return List.copyOf(values);
    }

    static JsonNode resolve(JsonNode document, JsonNode schema, Set<String> references)
    {
        if (schema.has("$ref")) {
            String ref = schema.path("$ref").asText();
            if (!ref.startsWith("#/")) {
                throw new IllegalArgumentException("External references require a bundled specification: " + ref);
            }
            if (!references.add(ref)) {
                return YAML.createObjectNode().put("type", "json");
            }
            JsonNode resolved = document.at(ref.substring(1));
            if (resolved.isMissingNode()) {
                throw new IllegalArgumentException("Unresolved reference: " + ref);
            }
            return resolve(document, resolved, references);
        }
        if (schema.has("allOf")) {
            ObjectNode result = YAML.createObjectNode().put("type", "object");
            ObjectNode properties = result.putObject("properties");
            var required = result.putArray("required");
            for (JsonNode part : schema.path("allOf")) {
                JsonNode resolved = resolve(document, part, new HashSet<>(references));
                resolved.path("properties").properties().forEach(entry -> {
                    if (properties.has(entry.getKey()) && !properties.get(entry.getKey()).equals(entry.getValue())) {
                        throw new IllegalArgumentException("Conflicting allOf property: " + entry.getKey());
                    }
                    properties.set(entry.getKey(), entry.getValue());
                });
                resolved.path("required").forEach(required::add);
            }
            return result;
        }
        return schema;
    }

    static String type(JsonNode document, JsonNode node, Set<String> references)
    {
        node = resolve(document, node, references);
        if (node.has("oneOf") || node.has("anyOf")) {
            return "json";
        }
        String kind = node.path("type").asText();
        if (node.path("type").isArray()) {
            List<String> kinds = strings(node.path("type")).stream().filter(value -> !value.equals("null")).toList();
            if (kinds.size() == 1) {
                kind = kinds.getFirst();
            }
        }
        if (kind.equals("array")) {
            return "array(" + type(document, node.path("items"), new HashSet<>(references)) + ")";
        }
        if (kind.equals("object") || node.has("properties")) {
            List<String> fields = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : node.path("properties").properties()) {
                fields.add("\"" + entry.getKey().replace("\"", "\"\"") + "\" " + type(document, entry.getValue(), new HashSet<>(references)));
            }
            if (!fields.isEmpty()) {
                return "row(" + String.join(",", fields) + ")";
            }
            if (node.path("additionalProperties").isObject()) {
                return "map(varchar," + type(document, node.path("additionalProperties"), new HashSet<>(references)) + ")";
            }
            return "json";
        }
        return switch (kind) {
            case "integer" -> "bigint";
            case "number" -> "double";
            case "boolean" -> "boolean";
            case "string" -> switch (node.path("format").asText()) {
                case "date" -> "date";
                case "date-time" -> "timestamp(3) with time zone";
                default -> "varchar";
            };
            default -> "json";
        };
    }
}
