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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.trino.plugin.elasticsearch.DecoderDescriptor;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket;
import io.trino.plugin.elasticsearch.client.SearchDocument;
import io.trino.spi.block.BlockBuilder;

import java.util.Objects;
import java.util.OptionalLong;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Computes a {@link ElasticsearchTemporalBucket} directly in Java when a query falls back to scanning documents
 * instead of executing a composite {@code date_histogram} aggregation.
 */
public final class TemporalBucketDecoder
        implements Decoder
{
    private final ElasticsearchTemporalBucket bucket;

    public TemporalBucketDecoder(ElasticsearchTemporalBucket bucket)
    {
        this.bucket = requireNonNull(bucket, "bucket is null");
    }

    @Override
    public void decode(SearchDocument document, Supplier<Object> getter, BlockBuilder output)
    {
        OptionalLong epochMillis = TimestampDecoder.decodeEpochMillis(document, getter, bucket.field());
        if (epochMillis.isEmpty()) {
            output.appendNull();
            return;
        }
        long bucketMillis = bucket.bucketMillis(epochMillis.orElseThrow());
        bucket.writeBucketValue(output, bucketMillis);
    }

    public record Descriptor(
            @JsonProperty("bucket") ElasticsearchTemporalBucket bucket,
            @JsonProperty("sourceDecoder") DecoderDescriptor sourceDecoder)
            implements DecoderDescriptor
    {
        @JsonCreator
        public Descriptor
        {
            requireNonNull(bucket, "bucket is null");
            requireNonNull(sourceDecoder, "sourceDecoder is null");
        }

        @Override
        public Decoder createDecoder()
        {
            return new TemporalBucketDecoder(bucket);
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            Descriptor that = (Descriptor) o;
            return Objects.equals(bucket, that.bucket) && Objects.equals(sourceDecoder, that.sourceDecoder);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(bucket, sourceDecoder);
        }
    }
}
