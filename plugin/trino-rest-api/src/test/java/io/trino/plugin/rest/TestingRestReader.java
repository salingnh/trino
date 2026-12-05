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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.trino.spi.connector.MemoryContext;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.TypeManager;
import io.trino.testing.TestingConnectorContext;

import java.net.URI;

final class TestingRestReader
{
    static final TypeManager TYPES = new TestingConnectorContext().getTypeManager();

    private TestingRestReader() {}

    static ObjectNode definition()
            throws Exception
    {
        return (ObjectNode) new ObjectMapper(new YAMLFactory()).readTree(
                """
                version: 1
                http: {timeout: 5s, maxRetries: 0}
                tables:
                  orders:
                    schema: {source: inline}
                    columns:
                      id: {type: bigint}
                      name: {type: varchar}
                    read:
                      method: GET
                      path: /orders
                      pagination: {type: cursor, pageSize: 2}
                """);
    }

    static RestConfig config(TestingRestApi api)
    {
        return new RestConfig().setBaseUri(URI.create("http://127.0.0.1:" + api.server.getAddress().getPort()));
    }

    static RestTable table(RestConfig config, ObjectNode document)
    {
        return RestPlanParser.parse(config, document, null).getFirst();
    }

    static RestReadSource source(RestRuntime runtime, RestTable table)
    {
        return new RestReadSource(runtime, new RestHandle(table, table.parameters()), "query", table.columns(), TYPES, MemoryContext.NO_LIMIT);
    }

    static SourcePage next(RestReadSource source)
    {
        while (!source.isFinished()) {
            SourcePage page = source.getNextSourcePage();
            if (page != null) {
                return page;
            }
            source.isBlocked().handle((_, _) -> null).join();
        }
        return null;
    }

    static long count(RestReadSource source)
    {
        long count = 0;
        while (!source.isFinished()) {
            var page = next(source);
            if (page != null) {
                count += page.getPositionCount();
            }
        }
        return count;
    }
}
