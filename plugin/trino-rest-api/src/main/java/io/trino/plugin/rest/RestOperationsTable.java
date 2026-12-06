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

import io.trino.spi.connector.ColumnMetadata;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableMetadata;
import io.trino.spi.connector.ConnectorTransactionHandle;
import io.trino.spi.connector.InMemoryRecordSet;
import io.trino.spi.connector.RecordCursor;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.connector.SystemTable;
import io.trino.spi.predicate.TupleDomain;

import java.util.List;

import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.VarcharType.VARCHAR;

final class RestOperationsTable
        implements SystemTable
{
    private final List<RestTable> tables;
    private final ConnectorTableMetadata metadata = new ConnectorTableMetadata(new SchemaTableName("system", "table_operations"), List.of(
            new ColumnMetadata("table_name", VARCHAR),
            new ColumnMetadata("operation", VARCHAR),
            new ColumnMetadata("enabled", BOOLEAN),
            new ColumnMetadata("reason", VARCHAR)));

    RestOperationsTable(List<RestTable> tables)
    {
        this.tables = List.copyOf(tables);
    }

    @Override
    public Distribution getDistribution()
    {
        return Distribution.SINGLE_COORDINATOR;
    }

    @Override
    public ConnectorTableMetadata getTableMetadata()
    {
        return metadata;
    }

    @Override
    public RecordCursor cursor(ConnectorTransactionHandle transaction, ConnectorSession session, TupleDomain<Integer> constraint)
    {
        var rows = InMemoryRecordSet.builder(metadata);
        for (RestTable table : tables) {
            rows.addRow(table.name(), "SELECT", true, "Configured " + table.plan().operation().method() + " read operation");
        }
        return rows.build().cursor();
    }
}
