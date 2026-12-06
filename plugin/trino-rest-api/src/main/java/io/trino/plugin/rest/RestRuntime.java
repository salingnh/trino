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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static io.airlift.concurrent.Threads.daemonThreadsNamed;

final class RestRuntime
        implements AutoCloseable
{
    final RestHttp http;
    final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(daemonThreadsNamed("rest-api-timeout-%s"));
    private final Map<String, Long> memory = new HashMap<>();
    private long totalMemory;

    RestRuntime(RestConfig config)
    {
        http = new RestHttp(config, scheduler, this::adjustMemory);
    }

    long memoryQuantum()
    {
        return 65536;
    }

    synchronized void adjustMemory(String query, long delta)
    {
        long next = Math.addExact(memory.getOrDefault(query, 0L), delta);
        if (next < 0 || totalMemory + delta < 0) {
            throw new IllegalStateException("REST memory accounting underflow");
        }
        if (next == 0) {
            memory.remove(query);
        }
        else {
            memory.put(query, next);
        }
        totalMemory += delta;
    }

    synchronized Map<String, Long> metrics()
    {
        Map<String, Long> result = new LinkedHashMap<>(http.metrics());
        result.put("TrackedMemoryBytes", totalMemory);
        return Map.copyOf(result);
    }

    @Override
    public void close()
    {
        http.close();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }
}
