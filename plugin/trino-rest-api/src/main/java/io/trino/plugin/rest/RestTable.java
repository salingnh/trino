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

import com.fasterxml.jackson.core.JsonPointer;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static java.util.Objects.requireNonNull;

public record RestTable(String name, List<RestColumn> columns, Map<String, String> parameters, Map<String, String> queryParameters, List<String> requiredParameters, RestPlan plan)
{
    public RestTable
    {
        requireNonNull(name, "name is null");
        requireNonNull(plan, "plan is null");
        columns = List.copyOf(columns);
        parameters = Map.copyOf(parameters);
        queryParameters = Map.copyOf(queryParameters);
        requiredParameters = List.copyOf(requiredParameters);
        if (!name.matches("[a-z_][a-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid REST table name: " + name);
        }
        for (RestColumn column : columns) {
            if (!column.name().equals(column.name().toLowerCase(Locale.ENGLISH)) || column.type().isBlank() || !column.pointer().startsWith("/")) {
                throw new IllegalArgumentException("Invalid REST column: " + column.name());
            }
            JsonPointer.compile(column.pointer());
        }
        for (String column : queryParameters.keySet()) {
            if (columns.stream().noneMatch(value -> value.name().equals(column))) {
                throw new IllegalArgumentException("Unknown parameter column: " + column);
            }
        }
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("Table requires columns: " + name);
        }
        if (columns.stream().map(RestColumn::name).distinct().count() != columns.size()) {
            throw new IllegalArgumentException("Duplicate columns: " + name);
        }
    }
}
