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
import io.trino.spi.TrinoException;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ColumnMetadata;
import io.trino.spi.connector.ConnectorMetadata;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.ConnectorTableMetadata;
import io.trino.spi.connector.ConnectorTableVersion;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.ConstraintApplicationResult;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.type.TypeManager;
import io.trino.spi.type.TypeUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;

final class RestMetadata
        implements ConnectorMetadata
{
    private final Map<String, RestTable> tables;
    private final TypeManager types;
    private final RestTableRegistry registry;

    RestMetadata(List<RestTable> tables, TypeManager types)
    {
        this.registry = new RestTableRegistry(tables);
        this.tables = new LinkedHashMap<>();
        this.types = types;
        tables.forEach(table -> {
            table.columns().forEach(column -> RestValues.validate(types.fromSqlType(column.type())));
            this.tables.put(table.name(), table);
        });
    }

    @Override
    public List<String> listSchemaNames(ConnectorSession session)
    {
        return List.of("default");
    }

    @Override
    public RestHandle getTableHandle(ConnectorSession session, SchemaTableName name, Optional<ConnectorTableVersion> start, Optional<ConnectorTableVersion> end)
    {
        if (start.isPresent() || end.isPresent()) {
            throw new TrinoException(NOT_SUPPORTED, "Versioned REST tables are unsupported");
        }
        RestTable table = tables.get(name.getTableName());
        return name.getSchemaName().equals("default") && table != null ? new RestHandle(table, table.parameters()) : null;
    }

    @Override
    public List<SchemaTableName> listTables(ConnectorSession session, Optional<String> schema)
    {
        if (schema.isPresent() && !schema.get().equals("default")) {
            return List.of();
        }
        return tables.keySet().stream().map(name -> new SchemaTableName("default", name)).toList();
    }

    @Override
    public ConnectorTableMetadata getTableMetadata(ConnectorSession session, ConnectorTableHandle handle)
    {
        RestTable table = registry.resolve((RestHandle) handle).table();
        return new ConnectorTableMetadata(new SchemaTableName("default", table.name()), table.columns().stream().map(this::metadata).toList());
    }

    private ColumnMetadata metadata(RestColumn column)
    {
        return ColumnMetadata.builder().setName(column.name()).setType(types.fromSqlType(column.type())).build();
    }

    @Override
    public Map<String, ColumnHandle> getColumnHandles(ConnectorSession session, ConnectorTableHandle handle)
    {
        Map<String, ColumnHandle> result = new LinkedHashMap<>();
        registry.resolve((RestHandle) handle).table().columns().forEach(column -> result.put(column.name(), column));
        return Map.copyOf(result);
    }

    @Override
    public ColumnMetadata getColumnMetadata(ConnectorSession session, ConnectorTableHandle table, ColumnHandle column)
    {
        return metadata((RestColumn) column);
    }

    @Override
    public Optional<ConstraintApplicationResult<ConnectorTableHandle>> applyFilter(ConnectorSession session, ConnectorTableHandle handle, Constraint constraint)
    {
        RestHandle table = registry.resolve((RestHandle) handle);
        Map<String, String> parameters = new LinkedHashMap<>(table.parameters());
        Map<String, List<JsonNode>> originalBody = table.bodyNodes();
        Map<String, List<JsonNode>> bodyValues = new LinkedHashMap<>(originalBody);
        constraint.getSummary().getDomains().orElse(Map.of()).forEach((columnHandle, domain) -> {
            RestColumn column = (RestColumn) columnHandle;
            String parameter = table.table().queryParameters().get(column.name());
            if (parameter != null && domain.isSingleValue()) {
                var type = types.fromSqlType(column.type());
                var builder = type.createBlockBuilder(null, 1);
                TypeUtils.writeNativeValue(type, builder, domain.getSingleValue());
                var value = RestValues.json(type, builder.build(), 0);
                if (value.isValueNode() && !value.isNull()) {
                    parameters.put(parameter, value.asText());
                }
            }
            table.table().plan().body().bindings().stream()
                    .filter(binding -> column.name().equals(binding.column()))
                    .forEach(binding -> {
                        List<JsonNode> values = binding.bind(domain, types.fromSqlType(column.type()));
                        if (!values.isEmpty()) {
                            bodyValues.put(binding.key(), values);
                        }
                    });
        });
        if (parameters.equals(table.parameters()) && bodyValues.equals(originalBody)) {
            return Optional.empty();
        }
        return Optional.of(new ConstraintApplicationResult<>(new RestHandle(table.table(), parameters, bodyValues), constraint.getSummary(), constraint.getExpression(), false));
    }
}
