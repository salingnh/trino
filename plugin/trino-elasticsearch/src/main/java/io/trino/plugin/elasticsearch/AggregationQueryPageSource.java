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
package io.trino.plugin.elasticsearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.plugin.elasticsearch.decoders.ExpressionDecoder;
import io.trino.plugin.elasticsearch.decoders.TemporalBucketDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampWithTimeZoneDecoder;
import io.trino.spi.Page;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.ConnectorPageSource;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.util.List;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchAggregate.Function.COUNT_ALL;
import static io.trino.plugin.elasticsearch.ElasticsearchAggregate.Function.SUM;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_INVALID_RESPONSE;
import static io.trino.plugin.elasticsearch.ElasticsearchPushdownDiagnostics.RemoteRequestKind.AGGREGATION;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryBuilder.buildAggregationQuery;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryBuilder.buildSearchQuery;
import static io.trino.spi.StandardErrorCode.TYPE_MISMATCH;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static java.lang.Float.floatToRawIntBits;
import static java.lang.Math.multiplyExact;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Serves a table handle carrying a pushed-down aggregation. A global aggregation runs a single {@code size:0} metric
 * query and returns one row; a {@code GROUP BY} runs a composite aggregation and pages through the buckets with the
 * {@code after} key, decoding each bucket into a row.
 */
class AggregationQueryPageSource
        implements ConnectorPageSource
{
    private final int compositeSize;

    private final ElasticsearchClient client;
    private final String index;
    private final JsonNode filterQuery;
    private final JsonNode runtimeMappings;
    private final List<ElasticsearchColumnHandle> groupingColumns;
    private final List<ElasticsearchAggregate> aggregates;
    private final List<Output> outputs;
    private final ElasticsearchPushdownDiagnostics diagnostics;

    private long readTimeNanos;
    private Optional<JsonNode> afterKey = Optional.empty();
    private boolean finished;

    public AggregationQueryPageSource(ElasticsearchClient client, ElasticsearchTableHandle table, List<ElasticsearchColumnHandle> columns)
    {
        this(client, table, columns, new ElasticsearchPushdownDiagnostics());
    }

    public AggregationQueryPageSource(ElasticsearchClient client, ElasticsearchTableHandle table, List<ElasticsearchColumnHandle> columns, ElasticsearchPushdownDiagnostics diagnostics)
    {
        this(client, table, columns, diagnostics, 10_000);
    }

    public AggregationQueryPageSource(ElasticsearchClient client, ElasticsearchTableHandle table, List<ElasticsearchColumnHandle> columns, ElasticsearchPushdownDiagnostics diagnostics, int compositeSize)
    {
        checkArgument(compositeSize > 0, "compositeSize must be positive");
        this.compositeSize = compositeSize;
        this.client = requireNonNull(client, "client is null");
        this.diagnostics = requireNonNull(diagnostics, "diagnostics is null");
        requireNonNull(table, "table is null");
        this.index = table.index();
        this.filterQuery = buildSearchQuery(table, diagnostics);
        this.runtimeMappings = ElasticsearchQueryBuilder.runtimeMappings(table);
        ElasticsearchAggregation aggregation = table.aggregation().orElseThrow(() -> new IllegalArgumentException("table handle has no aggregation"));
        this.groupingColumns = aggregation.groupingColumns();
        this.aggregates = aggregation.aggregates();

        ImmutableList.Builder<Output> outputs = ImmutableList.builder();
        for (ElasticsearchColumnHandle column : columns) {
            outputs.add(resolveOutput(column));
        }
        this.outputs = outputs.build();
    }

    private Output resolveOutput(ElasticsearchColumnHandle column)
    {
        for (int i = 0; i < groupingColumns.size(); i++) {
            ElasticsearchColumnHandle grouping = groupingColumns.get(i);
            if (grouping.name().equals(column.name())) {
                Optional<ElasticsearchTemporalBucket> temporalBucket = grouping.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor bucketDesc
                        ? Optional.of(bucketDesc.bucket())
                        : Optional.empty();
                Optional<String> constantTimeZone = Optional.empty();
                if (grouping.decoderDescriptor() instanceof ExpressionDecoder.Descriptor expression
                        && expression.output() instanceof TimestampWithTimeZoneDecoder.Descriptor tzDesc) {
                    constantTimeZone = Optional.of(tzDesc.getTimeZone());
                }
                return new Output(column.type(), "g" + i, Optional.empty(), temporalBucket, constantTimeZone);
            }
        }
        for (ElasticsearchAggregate aggregate : aggregates) {
            if (aggregate.outputName().equals(column.name())) {
                return new Output(column.type(), aggregate.outputName(), Optional.of(aggregate.function()), Optional.empty(), Optional.empty());
            }
        }
        throw new IllegalArgumentException("Column is neither a grouping key nor an aggregate: " + column.name());
    }

    @Override
    public boolean isFinished()
    {
        return finished;
    }

    @Override
    public SourcePage getNextSourcePage()
    {
        if (finished) {
            return null;
        }
        long start = System.nanoTime();
        try {
            SourcePage page = groupingColumns.isEmpty() ? globalPage() : groupedPage();
            diagnostics.recordPageReturned();
            diagnostics.recordAggregationOutput(page.getPositionCount(), page.getSizeInBytes());
            return page;
        }
        catch (RuntimeException e) {
            finished = true;
            diagnostics.recordFailure();
            throw e;
        }
        finally {
            readTimeNanos += System.nanoTime() - start;
        }
    }

    private SourcePage globalPage()
    {
        ObjectNode body = buildAggregationQuery(filterQuery, groupingColumns, aggregates, compositeSize, Optional.empty());
        if (!runtimeMappings.isEmpty()) {
            body.set("runtime_mappings", runtimeMappings);
        }
        JsonNode response = request(body);
        if (!response.path("hits").path("total").path("relation").asText().equals("eq")) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Aggregation returned an inexact document count");
        }
        JsonNode count = response.path("hits").path("total").path("value");
        if (!count.isIntegralNumber() || !count.canConvertToLong() || count.longValue() < 0) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Aggregation returned an invalid document count");
        }
        long totalHits = count.longValue();
        JsonNode metrics = response.path("aggregations");

        BlockBuilder[] builders = createBuilders(1);
        // A global aggregation has no grouping keys, so every output is a metric
        for (int i = 0; i < outputs.size(); i++) {
            appendMetric(builders[i], outputs.get(i), metrics, totalHits);
        }
        finished = true;
        return page(builders, 1);
    }

    private SourcePage groupedPage()
    {
        ObjectNode body = buildAggregationQuery(filterQuery, groupingColumns, aggregates, compositeSize, afterKey);
        if (!runtimeMappings.isEmpty()) {
            body.set("runtime_mappings", runtimeMappings);
        }
        JsonNode groups = request(body).path("aggregations").path("groups");
        JsonNode buckets = groups.path("buckets");
        if (!buckets.isArray()) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Aggregation response has no bucket array");
        }

        BlockBuilder[] builders = createBuilders(buckets.size());
        for (JsonNode bucket : buckets) {
            JsonNode key = bucket.path("key");
            long docCount = bucket.path("doc_count").asLong();
            for (int i = 0; i < outputs.size(); i++) {
                Output output = outputs.get(i);
                if (output.function().isEmpty()) {
                    appendGroupingValue(builders[i], output, key.path(output.key()));
                }
                else {
                    appendMetric(builders[i], output, bucket, docCount);
                }
            }
        }

        // A composite page smaller than the requested size is the last page
        if (buckets.size() < compositeSize || groups.path("after_key").isMissingNode()) {
            finished = true;
        }
        else {
            JsonNode nextKey = groups.path("after_key");
            if (!nextKey.isObject() || afterKey.filter(nextKey::equals).isPresent()) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Aggregation returned an invalid or non-progressing after_key");
            }
            afterKey = Optional.of(nextKey);
        }
        return page(builders, buckets.size());
    }

    private JsonNode request(JsonNode body)
    {
        diagnostics.recordRemoteRequest(AGGREGATION);
        JsonNode response = client.aggregate(index, body);
        if (!response.path("timed_out").isBoolean() || !response.path("_shards").path("failed").isIntegralNumber()
                || response.path("timed_out").asBoolean() || response.path("_shards").path("failed").bigIntegerValue().signum() != 0
                || (body.has("aggs") && !response.path("aggregations").isObject())) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Aggregation returned incomplete results");
        }
        diagnostics.recordRemotePageReceived();
        return response;
    }

    private static void appendMetric(BlockBuilder builder, Output output, JsonNode metrics, long count)
    {
        ElasticsearchAggregate.Function function = output.function().orElseThrow();
        if (function == COUNT_ALL) {
            output.type().writeLong(builder, count);
            return;
        }
        if (function == SUM) {
            // sum() is 0 over an all-null group; a value_count of 0 means SQL sum() is NULL there
            if (metrics.path(output.key() + "_count").path("value").asLong() == 0) {
                builder.appendNull();
                return;
            }
        }
        appendValue(builder, output.type(), metrics.path(output.key()).path("value"));
    }

    private static void appendGroupingValue(BlockBuilder builder, Output output, JsonNode value)
    {
        if (value == null || value.isNull() || value.isMissingNode()) {
            builder.appendNull();
            return;
        }
        if (output.temporalBucket().isPresent()) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Invalid temporal bucket aggregation key: " + value);
            }
            output.temporalBucket().orElseThrow().writeBucketValue(builder, value.longValue());
            return;
        }
        Type type = output.type();
        if (type.equals(DATE)) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Invalid date aggregation key: " + value);
            }
            DATE.writeLong(builder, value.longValue());
            return;
        }
        if (type.equals(TIMESTAMP_TZ_MILLIS)) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Invalid timestamp with time zone aggregation key: " + value);
            }
            String zone = output.constantTimeZone().orElseThrow(() -> new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Missing time zone for timestamp with time zone aggregation key"));
            try {
                type.writeLong(builder, packDateTimeWithZone(value.longValue(), TimeZoneKey.getTimeZoneKey(zone)));
            }
            catch (IllegalArgumentException e) {
                throw new TrinoException(TYPE_MISMATCH, "Timestamp with time zone aggregation key is outside Trino's supported range: " + value, e);
            }
            return;
        }
        appendValue(builder, type, value);
    }

    @VisibleForTesting
    static void appendValue(BlockBuilder builder, Type type, JsonNode value)
    {
        if (value == null || value.isNull() || value.isMissingNode()) {
            builder.appendNull();
            return;
        }
        if (type.equals(TIMESTAMP_MILLIS)) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Invalid timestamp aggregation key: " + value);
            }
            type.writeLong(builder, multiplyExact(value.longValue(), 1000));
        }
        else if (type.equals(BIGINT) || type.equals(INTEGER) || type.equals(SMALLINT) || type.equals(TINYINT)) {
            type.writeLong(builder, value.asLong());
        }
        else if (type.equals(DOUBLE)) {
            type.writeDouble(builder, value.asDouble());
        }
        else if (type.equals(REAL)) {
            type.writeLong(builder, floatToRawIntBits((float) value.asDouble()));
        }
        else if (type.equals(BOOLEAN)) {
            if (value.isBoolean()) {
                type.writeBoolean(builder, value.asBoolean());
            }
            else if (value.isNumber()) {
                double numeric = value.asDouble();
                if (numeric == 1.0) {
                    type.writeBoolean(builder, true);
                }
                else if (numeric == 0.0) {
                    type.writeBoolean(builder, false);
                }
                else {
                    throw new TrinoException(TYPE_MISMATCH, format("Cannot parse value for field as BOOLEAN: %s", value));
                }
            }
            else if (value.isTextual()) {
                String text = value.asText().trim();
                if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
                    type.writeBoolean(builder, true);
                }
                else if ("false".equalsIgnoreCase(text) || "0".equals(text) || "".equals(text)) {
                    type.writeBoolean(builder, false);
                }
                else {
                    throw new TrinoException(TYPE_MISMATCH, format("Cannot parse value for field as BOOLEAN: %s", text));
                }
            }
            else {
                throw new TrinoException(TYPE_MISMATCH, format("Cannot parse value for field as BOOLEAN: %s", value));
            }
        }
        else if (type instanceof VarcharType) {
            type.writeSlice(builder, utf8Slice(value.asText()));
        }
        else {
            throw new UnsupportedOperationException("Unsupported aggregation output type: " + type);
        }
    }

    private BlockBuilder[] createBuilders(int positions)
    {
        BlockBuilder[] builders = new BlockBuilder[outputs.size()];
        for (int i = 0; i < outputs.size(); i++) {
            builders[i] = outputs.get(i).type().createBlockBuilder(null, Math.max(positions, 1));
        }
        return builders;
    }

    private static SourcePage page(BlockBuilder[] builders, int positionCount)
    {
        Block[] blocks = new Block[builders.length];
        for (int i = 0; i < builders.length; i++) {
            blocks[i] = builders[i].build();
        }
        return SourcePage.create(new Page(positionCount, blocks));
    }

    @Override
    public long getReadTimeNanos()
    {
        return readTimeNanos;
    }

    @Override
    public long getCompletedBytes()
    {
        return 0;
    }

    @Override
    public void close()
    {
        if (!finished) {
            diagnostics.recordCancellation();
            finished = true;
        }
    }

    private record Output(
            Type type,
            String key,
            Optional<ElasticsearchAggregate.Function> function,
            Optional<ElasticsearchTemporalBucket> temporalBucket,
            Optional<String> constantTimeZone) {}
}
