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

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class RestTableRegistry
{
    private final Map<String, RestTable> tables;

    RestTableRegistry(List<RestTable> tables)
    {
        this.tables = tables.stream().collect(Collectors.toUnmodifiableMap(RestTable::name, Function.identity()));
    }

    RestHandle resolve(RestHandle handle)
    {
        RestTable table = tables.get(handle.tableName());
        if (table == null || !RestHandle.fingerprint(table).equals(handle.fingerprint())) {
            throw new IllegalArgumentException("REST table configuration fingerprint mismatch: " + handle.tableName());
        }
        return new RestHandle(handle.tableName(), handle.fingerprint(), handle.parameters(), handle.bodyValues(), table);
    }
}
