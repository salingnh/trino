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
package io.trino.plugin.elasticsearch.decoders;

import io.trino.plugin.elasticsearch.DecoderDescriptor;
import io.trino.plugin.elasticsearch.client.SearchDocument;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Value;
import io.trino.spi.block.BlockBuilder;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

public final class ExpressionDecoder
        implements Decoder
{
    private final String name;
    private final Decoder output;

    private ExpressionDecoder(String name, Decoder output)
    {
        this.name = name;
        this.output = output;
    }

    @Override
    public void decode(SearchDocument document, Supplier<Object> getter, BlockBuilder builder)
    {
        List<Object> values = document.fields().getOrDefault(name, List.of());
        checkArgument(values.size() <= 1, "Scalar runtime projection returned multiple values: %s", name);
        output.decode(document, () -> values.isEmpty() ? null : values.getFirst(), builder);
    }

    public record Descriptor(String name, String runtimeType, String source, Map<String, Value> parameters, DecoderDescriptor output)
            implements DecoderDescriptor
    {
        public Descriptor
        {
            requireNonNull(name, "name is null");
            requireNonNull(runtimeType, "runtimeType is null");
            requireNonNull(source, "source is null");
            parameters = Map.copyOf(parameters);
            requireNonNull(output, "output is null");
        }

        @Override
        public Decoder createDecoder()
        {
            return new ExpressionDecoder(name, output.createDecoder());
        }
    }
}
