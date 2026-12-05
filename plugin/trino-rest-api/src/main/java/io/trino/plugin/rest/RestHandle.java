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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import io.trino.spi.connector.ConnectorTableHandle;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;

public record RestHandle(String tableName, String fingerprint, Map<String, String> parameters, Map<String, String> bodyValues, @JsonIgnore RestTable table)
        implements ConnectorTableHandle
{
    public RestHandle(RestTable table, Map<String, String> parameters)
    {
        this(table, parameters, Map.of());
    }

    public RestHandle(RestTable table, Map<String, String> parameters, Map<String, JsonNode> bodyValues)
    {
        this(table.name(), fingerprint(table), parameters, bodyValues.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().toString())), table);
    }

    public RestHandle
    {
        requireNonNull(tableName, "tableName is null");
        requireNonNull(fingerprint, "fingerprint is null");
        parameters = Map.copyOf(parameters);
        bodyValues = Map.copyOf(bodyValues);
    }

    @JsonIgnore
    Map<String, JsonNode> bodyNodes()
    {
        // Handle transport crosses the server/plugin Jackson classloader boundary.
        return bodyValues.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> {
            try {
                return RestClient.JSON.readTree(entry.getValue());
            }
            catch (IOException e) {
                throw RestJson.failure(e);
            }
        }));
    }

    @Override
    public boolean equals(Object other)
    {
        if (this == other) {
            return true;
        }
        if (!(other instanceof RestHandle that)) {
            return false;
        }
        return tableName.equals(that.tableName)
                && fingerprint.equals(that.fingerprint)
                && parameters.equals(that.parameters)
                && bodyValues.equals(that.bodyValues);
    }

    @Override
    public int hashCode()
    {
        return Objects.hash(tableName, fingerprint, parameters, bodyValues);
    }

    static String fingerprint(RestTable table)
    {
        return table.plan().fingerprint(table.columns());
    }
}
