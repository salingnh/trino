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

import java.time.Duration;
import java.util.List;

public final class RestPlan
{
    private final JsonNode catalog;
    private final JsonNode table;
    private final RestCatalogPlan compiled;
    private volatile String fingerprint;
    private final RestOperationPlan operation;
    private final RestBody body;

    RestPlan(RestCatalogPlan compiled, JsonNode table)
    {
        this.compiled = compiled;
        catalog = compiled.source();
        this.table = table.deepCopy();
        operation = RestOperationPlan.from(read(), catalog.path("http"));
        body = new RestBody((ObjectNode) read());
    }

    RestCatalogPlan compiled()
    {
        return compiled;
    }

    synchronized String fingerprint(List<RestColumn> columns)
    {
        if (fingerprint == null) {
            fingerprint = RestJson.hash(catalog.toString() + table.toString() + columns);
        }
        return fingerprint;
    }

    public JsonNode catalog()
    {
        return catalog;
    }

    public JsonNode table()
    {
        return table;
    }

    RestOperationPlan operation()
    {
        return operation;
    }

    RestBody body()
    {
        return body;
    }

    public JsonNode read()
    {
        return table.path("read");
    }

    public long pageLimit()
    {
        if (read().path("mode").asText().equals("single_request")) {
            return 1;
        }
        return read().path("limit").path("mode").asText().equals("pages") ? read().path("limit").path("count").asLong() : Long.MAX_VALUE;
    }

    public static Duration duration(JsonNode value, String fallback)
    {
        String text = value.asText(fallback).trim();
        for (String unit : new String[] {"ms", "s", "m", "h", "d"}) {
            if (text.endsWith(unit)) {
                long number = Long.parseLong(text.substring(0, text.length() - unit.length()));
                if (number <= 0) {
                    throw new IllegalArgumentException("Duration must be positive");
                }
                return switch (unit) {
                    case "ms" -> Duration.ofMillis(number);
                    case "s" -> Duration.ofSeconds(number);
                    case "m" -> Duration.ofMinutes(number);
                    case "h" -> Duration.ofHours(number);
                    default -> Duration.ofDays(number);
                };
            }
        }
        throw new IllegalArgumentException("Expected a duration with unit: " + text);
    }
}
