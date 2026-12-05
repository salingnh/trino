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
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.trino.plugin.rest.RestPlanParser.require;

final class RestBodyTemplate
{
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final List<String> literals = new ArrayList<>();
    private final List<String> names = new ArrayList<>();
    private final Map<String, Set<String>> paths = new HashMap<>();

    RestBodyTemplate(String source, String opening, String closing, Set<String> bindings)
    {
        require(!opening.isEmpty() && !closing.isEmpty() && !opening.equals(closing), "bodyTemplateDelimiters must contain two distinct nonempty strings");
        for (String delimiter : List.of(opening, closing)) {
            require(delimiter.chars().noneMatch(value -> Character.isWhitespace(value) || value == '"' || value == '\\'), "Invalid bodyTemplate delimiter");
        }
        boolean quoted = false;
        boolean escaped = false;
        int literalStart = 0;
        for (int index = 0; index < source.length(); index++) {
            if (source.startsWith(opening, index)) {
                require(!quoted, "bodyTemplate placeholders must be whole JSON values; remove surrounding quotes");
                int end = source.indexOf(closing, index + opening.length());
                require(end >= 0, "Unclosed bodyTemplate placeholder");
                String name = source.substring(index + opening.length(), end).trim();
                require(name.matches("[A-Za-z_][A-Za-z0-9_]*") && bindings.contains(name), "Unknown or invalid bodyTemplate placeholder: " + name);
                literals.add(source.substring(literalStart, index));
                names.add(name);
                index = end + closing.length() - 1;
                literalStart = index + 1;
                continue;
            }
            char value = source.charAt(index);
            if (quoted && escaped) {
                escaped = false;
            }
            else if (quoted && value == '\\') {
                escaped = true;
            }
            else if (value == '"') {
                quoted = !quoted;
            }
        }
        literals.add(source.substring(literalStart));
        require(Set.copyOf(names).equals(bindings), "Every bodyTemplateParameters binding must be used in bodyTemplate");
        Map<String, JsonNode> validation = new HashMap<>();
        bindings.forEach(name -> validation.put(name, JSON.nullNode()));
        render(validation);
        String prefix = RestJson.hash(source) + "_binding_";
        bindings.forEach(name -> validation.put(name, JSON.getNodeFactory().textNode(prefix + name)));
        collectPaths(render(validation), "", prefix);
    }

    Set<String> paths()
    {
        Set<String> result = new LinkedHashSet<>();
        paths.values().forEach(result::addAll);
        return Set.copyOf(result);
    }

    ObjectNode render(Map<String, JsonNode> values)
    {
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < names.size(); index++) {
            result.append(literals.get(index));
            result.append(new String(RestJson.encode(values.get(names.get(index))), StandardCharsets.UTF_8));
        }
        result.append(literals.getLast());
        try {
            JsonNode body = JSON.readTree(result.toString());
            require(body instanceof ObjectNode, "bodyTemplate must render one JSON object");
            return (ObjectNode) body;
        }
        catch (IOException e) {
            throw new IllegalArgumentException("Invalid bodyTemplate JSON", e);
        }
    }

    private void collectPaths(JsonNode node, String path, String prefix)
    {
        if (node.isObject()) {
            node.properties().forEach(entry -> collectPaths(entry.getValue(), path + "/" + entry.getKey().replace("~", "~0").replace("/", "~1"), prefix));
        }
        else if (node.isArray()) {
            for (int index = 0; index < node.size(); index++) {
                collectPaths(node.get(index), path + "/" + index, prefix);
            }
        }
        else if (node.isTextual() && node.asText().startsWith(prefix)) {
            paths.computeIfAbsent(node.asText().substring(prefix.length()), _ -> new LinkedHashSet<>()).add(path);
        }
    }
}
