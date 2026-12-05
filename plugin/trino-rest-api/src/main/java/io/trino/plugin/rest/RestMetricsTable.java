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

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.VarcharType.VARCHAR;

final class RestMetricsTable
        implements SystemTable
{
    private final RestRuntime runtime;
    private final String nodeId;
    private final ConnectorTableMetadata metadata = new ConnectorTableMetadata(new SchemaTableName("system", "runtime_metrics"), List.of(new ColumnMetadata("node_id", VARCHAR), new ColumnMetadata("metric", VARCHAR), new ColumnMetadata("value", BIGINT)));

    RestMetricsTable(RestRuntime runtime, String nodeId)
    {
        this.runtime = runtime;
        this.nodeId = nodeId;
    }

    @Override
    public Distribution getDistribution()
    {
        return Distribution.ALL_NODES;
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
        runtime.metrics().forEach((key, value) -> rows.addRow(nodeId, key, value));
        return rows.build().cursor();
    }
}
