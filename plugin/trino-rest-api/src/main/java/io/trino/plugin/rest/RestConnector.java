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

import com.google.inject.Inject;
import io.airlift.bootstrap.LifeCycleManager;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.Connector;
import io.trino.spi.connector.ConnectorMetadata;
import io.trino.spi.connector.ConnectorPageSource;
import io.trino.spi.connector.ConnectorPageSourceProvider;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorSplit;
import io.trino.spi.connector.ConnectorSplitManager;
import io.trino.spi.connector.ConnectorTableCredentials;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.ConnectorTransactionHandle;
import io.trino.spi.connector.DynamicFilter;
import io.trino.spi.connector.MemoryContext;
import io.trino.spi.connector.SystemTable;
import io.trino.spi.transaction.IsolationLevel;
import io.trino.spi.type.TypeManager;
import jakarta.annotation.PreDestroy;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public class RestConnector
        implements Connector
{
    private final RestClient client;
    private final RestMetadata metadata;
    private final TypeManager types;
    private final RestOperationsTable operations;
    private final RestRuntime runtime;
    private final RestTableRegistry registry;
    private final String nodeId;
    private final LifeCycleManager lifecycle;

    @Inject
    public RestConnector(RestConfig config, TypeManager types, RestCatalogContext catalog, LifeCycleManager lifecycle)
    {
        this.lifecycle = lifecycle;
        nodeId = catalog.nodeId();
        this.types = types;
        client = new RestClient(config);
        RestRuntime created = null;
        try {
            List<RestTable> tables = RestSchema.load(config, client);
            registry = new RestTableRegistry(tables);
            if (tables.getFirst().plan() == null) {
                throw new IllegalArgumentException("REST runtime requires an explicit YAML version: 1 mapping");
            }
            created = new RestRuntime(config);
            runtime = created;
            metadata = new RestMetadata(tables, types);
            operations = new RestOperationsTable(tables);
        }
        catch (RuntimeException e) {
            if (created != null) {
                try {
                    created.close();
                }
                catch (RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            client.close();
            throw e;
        }
    }

    @Override
    public Set<SystemTable> getSystemTables()
    {
        return Set.of(operations, new RestMetricsTable(runtime, nodeId));
    }

    @Override
    public ConnectorTransactionHandle beginTransaction(IsolationLevel isolation, boolean readOnly, boolean autoCommit)
    {
        return RestTransaction.INSTANCE;
    }

    @Override
    public ConnectorMetadata getMetadata(ConnectorSession session, ConnectorTransactionHandle transaction)
    {
        return metadata;
    }

    @Override
    public ConnectorSplitManager getSplitManager()
    {
        return (_, _, table, _, _) -> {
            registry.resolve((RestHandle) table);
            return new RestReadSplits();
        };
    }

    @Override
    public ConnectorPageSourceProvider getPageSourceProvider()
    {
        return new ConnectorPageSourceProvider()
        {
            @Override
            public ConnectorPageSource createPageSource(ConnectorTransactionHandle transaction, ConnectorSession session, ConnectorSplit split, ConnectorTableHandle table, Optional<ConnectorTableCredentials> credentials, List<ColumnHandle> columns, DynamicFilter filter, MemoryContext memory)
            {
                RestHandle resolved = registry.resolve((RestHandle) table);
                return new RestReadSource(runtime, resolved, session.getQueryId(), columns.stream().map(RestColumn.class::cast).toList(), types, memory);
            }
        };
    }

    @Override
    public void shutdown()
    {
        lifecycle.stop();
    }

    @PreDestroy
    public void closeResources()
    {
        if (runtime != null) {
            runtime.close();
        }
        client.close();
    }
}
