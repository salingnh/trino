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
import io.trino.spi.predicate.Domain;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.trino.plugin.rest.RestPlanParser.fields;
import static io.trino.plugin.rest.RestPlanParser.require;

final class RestBody
{
    record Binding(String key, String column, boolean required, JsonNode fallback)
    {
        List<JsonNode> bind(Domain domain, Type type)
        {
            if (domain.isNullAllowed() || !domain.getValues().isDiscreteSet()) {
                return List.of();
            }
            return domain.getValues().getDiscreteSet().stream()
                    .map(value -> json(type, value))
                    .toList();
        }

        private static JsonNode json(Type type, Object nativeValue)
        {
            var block = type.createBlockBuilder(null, 1);
            TypeUtils.writeNativeValue(type, block, nativeValue);
            return RestValues.json(type, block.build(), 0);
        }
    }

    private final List<Binding> bindings;
    private final RestBodyTemplate template;

    RestBody(ObjectNode read)
    {
        require(read.has("bodyTemplate") || (!read.has("bodyTemplateParameters") && !read.has("bodyTemplateDelimiters")), "Template options require bodyTemplate");
        List<Binding> configured = new ArrayList<>();
        JsonNode parameters = read.path("bodyTemplateParameters");
        if (!parameters.isMissingNode()) {
            require(parameters.isObject(), "Body parameters must be an object");
            parameters.properties().forEach(entry -> {
                JsonNode config = entry.getValue();
                if (!config.isTextual()) {
                    require(!config.has("mode"), "bodyTemplateParameters.mode has been removed; placeholders always bind one value per request and SQL IN values repeat the request");
                    fields(config, "column", "required", "default");
                }
                require(entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]*"), "Invalid bodyTemplate parameter name");
                String column = config.isTextual() ? config.asText() : config.path("column").asText(null);
                require(column != null || config.has("default"), "Template parameter requires column or default");
                require(column == null || !column.isBlank(), "Body parameter column must be nonempty");
                require(!config.has("column") || config.path("column").isTextual(), "Template column must be a string");
                require(!config.has("required") || config.path("required").isBoolean(), "required must be a boolean");
                JsonNode fallback = config.has("default") ? config.path("default").deepCopy() : RestClient.JSON.missingNode();
                configured.add(new Binding(entry.getKey(), column, config.path("required").asBoolean(fallback.isMissingNode()), fallback));
            });
        }
        bindings = List.copyOf(configured);
        if (read.has("bodyTemplate")) {
            require(read.path("bodyTemplate").isTextual() && !read.path("bodyTemplate").asText().isBlank(), "bodyTemplate must be a nonempty string");
            if (!read.has("bodyTemplateDelimiters")) {
                read.putArray("bodyTemplateDelimiters").add("{{").add("}}");
            }
            JsonNode delimiters = read.path("bodyTemplateDelimiters");
            require(delimiters.isArray() && delimiters.size() == 2 && delimiters.get(0).isTextual() && delimiters.get(1).isTextual(), "bodyTemplateDelimiters must be [opening, closing]");
            template = new RestBodyTemplate(read.path("bodyTemplate").asText(), delimiters.get(0).asText(), delimiters.get(1).asText(), bindings.stream().map(Binding::key).collect(Collectors.toUnmodifiableSet()));
        }
        else {
            template = null;
        }
    }

    List<Binding> bindings()
    {
        return bindings;
    }

    List<String> paths()
    {
        return template == null ? List.of() : List.copyOf(template.paths());
    }

    void validateColumns(List<RestColumn> columns)
    {
        bindings.forEach(binding -> require(binding.column() == null || columns.stream().anyMatch(column -> column.name().equals(binding.column())), "Unknown body parameter column: " + binding.column()));
    }

    List<Map<String, JsonNode>> expand(Map<String, List<JsonNode>> supplied)
    {
        List<Map<String, JsonNode>> combinations = List.of(Map.of());
        Map<String, List<Binding>> groups = new LinkedHashMap<>();
        for (Binding binding : bindings) {
            if (binding.column() != null) {
                groups.computeIfAbsent(binding.column(), _ -> new ArrayList<>()).add(binding);
            }
        }
        Set<String> handledColumns = new HashSet<>();
        for (Binding binding : bindings) {
            if (binding.column() == null) {
                JsonNode value = binding.fallback();
                require(!binding.required() || !value.isMissingNode(), "Missing required REST body parameter: " + binding.key());
                JsonNode resolved = value.isMissingNode() ? RestClient.JSON.nullNode() : value;
                combinations = appendValue(combinations, List.of(binding), resolved);
                continue;
            }
            if (!handledColumns.add(binding.column())) {
                continue;
            }
            List<Binding> group = groups.get(binding.column());
            List<JsonNode> values = group.stream()
                    .map(item -> supplied.getOrDefault(item.key(), List.of()))
                    .filter(list -> !list.isEmpty())
                    .findFirst()
                    .orElse(List.of());
            if (!values.isEmpty()) {
                List<Map<String, JsonNode>> expanded = new ArrayList<>();
                for (JsonNode value : values) {
                    expanded.addAll(appendValue(combinations, group, value));
                }
                combinations = List.copyOf(expanded);
            }
            else {
                for (Binding item : group) {
                    JsonNode fallback = item.fallback();
                    require(!item.required() || !fallback.isMissingNode(), "Missing required REST body parameter: " + item.key());
                    JsonNode resolved = fallback.isMissingNode() ? RestClient.JSON.nullNode() : fallback;
                    combinations = appendValue(combinations, List.of(item), resolved);
                }
            }
        }
        return combinations;
    }

    private static List<Map<String, JsonNode>> appendValue(List<Map<String, JsonNode>> combinations, List<Binding> group, JsonNode value)
    {
        List<Map<String, JsonNode>> next = new ArrayList<>(combinations.size());
        for (Map<String, JsonNode> existing : combinations) {
            Map<String, JsonNode> updated = new LinkedHashMap<>(existing);
            for (Binding item : group) {
                updated.put(item.key(), value);
            }
            next.add(Map.copyOf(updated));
        }
        return List.copyOf(next);
    }

    ObjectNode build(Map<String, JsonNode> supplied)
    {
        Map<String, JsonNode> values = new LinkedHashMap<>();
        for (Binding binding : bindings) {
            JsonNode value = supplied.getOrDefault(binding.key(), binding.fallback());
            require(!binding.required() || !value.isMissingNode(), "Missing required REST body parameter: " + binding.key());
            values.put(binding.key(), value.isMissingNode() ? RestClient.JSON.nullNode() : value);
        }
        return template == null ? RestClient.JSON.createObjectNode() : template.render(values);
    }
}
