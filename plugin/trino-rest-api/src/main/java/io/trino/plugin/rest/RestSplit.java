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
import io.airlift.slice.SizeOf;
import io.trino.spi.HostAddress;
import io.trino.spi.SplitWeight;
import io.trino.spi.connector.ConnectorSplit;

import java.util.List;
import java.util.Optional;

public record RestSplit(String id)
        implements ConnectorSplit
{
    private static final int INSTANCE_SIZE = SizeOf.instanceSize(RestSplit.class);

    @Override
    @JsonIgnore
    public Optional<String> getAffinityKey()
    {
        return Optional.empty();
    }

    @Override
    @JsonIgnore
    public SplitWeight getSplitWeight()
    {
        return SplitWeight.standard();
    }

    @Override
    @JsonIgnore
    public boolean isRemotelyAccessible()
    {
        return true;
    }

    @Override
    @JsonIgnore
    public List<HostAddress> getAddresses()
    {
        return List.of();
    }

    @Override
    @JsonIgnore
    public long getRetainedSizeInBytes()
    {
        return INSTANCE_SIZE + SizeOf.estimatedSizeOf(id);
    }
}
