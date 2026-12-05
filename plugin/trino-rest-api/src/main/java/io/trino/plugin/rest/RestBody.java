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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.trino.plugin.rest.RestPlanParser.fields;
import static io.trino.plugin.rest.RestPlanParser.require;

final class RestBody
{
    record Binding(String key, String column, boolean values, boolean required, JsonNode fallback)
    {
        JsonNode bind(Domain domain, Type type)
        {
            if (values) {
                if (domain.isNullAllowed() || !domain.getValues().isDiscreteSet()) {
                    return null;
                }
                var result = RestClient.JSON.createArrayNode();
                domain.getValues().getDiscreteSet().forEach(value -> result.add(json(type, value)));
                return result;
            }
            return domain.isSingleValue() ? json(type, domain.getSingleValue()) : null;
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
                    fields(config, "column", "mode", "required", "default");
                }
                require(entry.getKey().matches("[A-Za-z_][A-Za-z0-9_]*"), "Invalid bodyTemplate parameter name");
                String column = config.isTextual() ? config.asText() : config.path("column").asText(null);
                require(column != null || config.has("default"), "Template parameter requires column or default");
                require(column == null || !column.isBlank(), "Body parameter column must be nonempty");
                String mode = config.path("mode").asText("scalar");
                require(!config.has("mode") || config.path("mode").isTextual(), "Body parameter mode must be a string");
                require(!config.has("column") || config.path("column").isTextual(), "Template column must be a string");
                require(Set.of("scalar", "values").contains(mode), "Invalid body parameter mode");
                require(!config.has("required") || config.path("required").isBoolean(), "required must be a boolean");
                JsonNode fallback = config.has("default") ? config.path("default").deepCopy() : RestClient.JSON.missingNode();
                require(!mode.equals("values") || fallback.isMissingNode() || fallback.isArray(), "values default must be an array");
                configured.add(new Binding(entry.getKey(), column, mode.equals("values"), config.path("required").asBoolean(fallback.isMissingNode()), fallback));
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
