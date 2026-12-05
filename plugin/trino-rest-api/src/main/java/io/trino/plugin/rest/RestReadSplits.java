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

import io.trino.spi.connector.ConnectorSplit;
import io.trino.spi.connector.ConnectorSplitSource;
import io.trino.spi.connector.DynamicFilterSnapshot;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class RestReadSplits
        implements ConnectorSplitSource
{
    private boolean finished;

    @Override
    public synchronized CompletableFuture<List<ConnectorSplit>> getNextBatch(int maxSize, DynamicFilterSnapshot filter)
    {
        if (maxSize < 1) {
            throw new IllegalArgumentException("Split batch size must be positive");
        }
        if (finished) {
            return CompletableFuture.completedFuture(List.of());
        }
        finished = true;
        return CompletableFuture.completedFuture(List.of(new RestSplit(UUID.randomUUID().toString())));
    }

    @Override
    public synchronized boolean isFinished()
    {
        return finished;
    }

    @Override
    public synchronized void close()
    {
        finished = true;
    }
}
