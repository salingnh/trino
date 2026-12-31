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

import com.google.common.collect.ImmutableList;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient.DocValueField;
import io.trino.plugin.elasticsearch.client.SearchDocument;
import io.trino.plugin.elasticsearch.decoders.Decoder;
import io.trino.plugin.elasticsearch.decoders.ExpressionDecoder;
import io.trino.plugin.elasticsearch.decoders.InferredValueDecoder;
import io.trino.plugin.elasticsearch.decoders.RowDecoder;
import io.trino.plugin.elasticsearch.decoders.TemporalBucketDecoder;
import io.trino.spi.Page;
import io.trino.spi.TrinoException;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.PageBuilderStatus;
import io.trino.spi.connector.ConnectorPageSource;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.stream.Stream;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static io.trino.plugin.elasticsearch.BuiltinColumns.SOURCE;
import static io.trino.plugin.elasticsearch.BuiltinColumns.isBuiltinColumn;
import static io.trino.spi.StandardErrorCode.TYPE_MISMATCH;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static java.util.function.Predicate.isEqual;
import static java.util.stream.Collectors.toList;

public class ScanQueryPageSource
        implements ConnectorPageSource
{
    private final List<Decoder> decoders;

    private final SearchExecution iterator;
    private final BlockBuilder[] columnBuilders;
    private final List<ElasticsearchColumnHandle> columns;
    private final ElasticsearchPushdownDiagnostics diagnostics;
    private final String index;
    private long totalBytes;

    public ScanQueryPageSource(
            ElasticsearchClient client,
            TypeManager typeManager,
            ElasticsearchTableHandle table,
            ElasticsearchSplit split,
            List<ElasticsearchColumnHandle> columns)
    {
        this(client, typeManager, table, split, columns, new ElasticsearchPushdownDiagnostics());
    }

    ScanQueryPageSource(
            ElasticsearchClient client,
            TypeManager typeManager,
            ElasticsearchTableHandle table,
            ElasticsearchSplit split,
            List<ElasticsearchColumnHandle> columns,
            ElasticsearchPushdownDiagnostics diagnostics)
    {
        requireNonNull(client, "client is null");
        requireNonNull(typeManager, "typeManager is null");
        requireNonNull(columns, "columns is null");
        this.diagnostics = requireNonNull(diagnostics, "diagnostics is null");
        this.index = split.index();

        this.columns = ImmutableList.copyOf(columns);

        decoders = createDecoders(columns);

        // When the _source field is requested, we need to bypass column pruning when fetching the document
        boolean needAllFields = columns.stream()
                .map(ElasticsearchColumnHandle::name)
                .anyMatch(isEqual(SOURCE.getName()));

        // Columns to fetch as doc_fields instead of pulling them out of the JSON source
        // This is convenient for types such as DATE, TIMESTAMP, etc, which have multiple possible
        // representations in JSON, but a single normalized representation as doc_field.
        List<DocValueField> documentFields = Stream.concat(
                        columns.stream().filter(column -> column.decoderDescriptor() instanceof ExpressionDecoder.Descriptor)
                                .map(column -> {
                                    var expression = (ExpressionDecoder.Descriptor) column.decoderDescriptor();
                                    return new DocValueField(column.name(), Optional.empty(), Optional.of(ElasticsearchRemotePredicateQueryBuilder.runtimeField(expression.runtimeType(), expression.source(), expression.parameters())));
                                }),
                        Stream.concat(
                                flattenFields(columns).entrySet().stream()
                                        .filter(entry -> entry.getValue().equals(TIMESTAMP_MILLIS))
                                        .map(entry -> new DocValueField(entry.getKey())),
                                collectInferredDocValueFields(columns).stream()))
                .distinct()
                .collect(toImmutableList());

        columnBuilders = columns.stream()
                .map(ElasticsearchColumnHandle::type)
                .map(type -> type.createBlockBuilder(null, 1))
                .toArray(BlockBuilder[]::new);

        List<String> requiredFields = columns.stream()
                .filter(column -> !(column.decoderDescriptor() instanceof ExpressionDecoder.Descriptor))
                .map(column -> column.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor bucketDesc
                        ? bucketDesc.bucket().field()
                        : column.name())
                .filter(name -> !isBuiltinColumn(name))
                .distinct()
                .collect(toList());

        this.iterator = new SearchExecution(
                SearchExecutionStrategies.create(client, table, split, needAllFields ? Optional.empty() : Optional.of(requiredFields), documentFields, diagnostics),
                table.limit(),
                diagnostics);
    }

    @Override
    public long getCompletedBytes()
    {
        return totalBytes;
    }

    @Override
    public long getReadTimeNanos()
    {
        return iterator.getReadTimeNanos();
    }

    @Override
    public boolean isFinished()
    {
        return iterator.isClosed() || !iterator.hasNext();
    }

    @Override
    public void close()
    {
        iterator.close();
    }

    @Override
    public SourcePage getNextSourcePage()
    {
        if (iterator.isClosed()) {
            return null;
        }
        try {
            return readPage();
        }
        catch (RuntimeException e) {
            iterator.fail();
            throw e;
        }
    }

    private SourcePage readPage()
    {
        long size = 0;
        while (size < PageBuilderStatus.DEFAULT_MAX_PAGE_SIZE_IN_BYTES && iterator.hasNext()) {
            SearchDocument document = iterator.next();
            Map<String, Object> source = document.sourceAsMap();

            for (int i = 0; i < decoders.size(); i++) {
                ElasticsearchColumnHandle columnHandle = columns.get(i);
                List<String> sourcePath = columnHandle.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor bucketDesc
                        ? bucketDesc.bucket().sourcePath()
                        : columnHandle.path();
                try {
                    Map<String, Object> parent = resolveField(source, sourcePath);
                    decoders.get(i).decode(
                            document,
                            () -> parent == null ? null : getField(parent, sourcePath.getLast()),
                            columnBuilders[i]);
                }
                catch (TrinoException e) {
                    if (!columnHandle.inferred() || !e.getErrorCode().equals(TYPE_MISMATCH.toErrorCode())) {
                        throw e;
                    }
                    throw inferenceMismatch(index, document.id(), columnHandle, e);
                }
            }

            totalBytes += document.sourceLength();
            diagnostics.recordDecodedRows(1, document.sourceLength());
            iterator.documentDecoded();

            size = Arrays.stream(columnBuilders)
                    .mapToLong(BlockBuilder::getSizeInBytes)
                    .sum();
        }

        Block[] blocks = new Block[columnBuilders.length];
        for (int i = 0; i < columnBuilders.length; i++) {
            blocks[i] = columnBuilders[i].build();
            columnBuilders[i] = columnBuilders[i].newBlockBuilderLike(null);
        }

        diagnostics.recordPageReturned();
        return SourcePage.create(new Page(blocks));
    }

    private static TrinoException inferenceMismatch(String index, String documentId, ElasticsearchColumnHandle column, TrinoException cause)
    {
        return new TrinoException(TYPE_MISMATCH, format(
                "Inferred schema for Elasticsearch index '%s', document '%s', column '%s' (%s) did not match _source. %s. Provide _meta.trino for this index (use asRawJson for mixed shapes).",
                index,
                documentId,
                column.name(),
                column.type(),
                cause.getMessage()), cause);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolveField(Map<String, Object> document, List<String> path)
    {
        Map<String, Object> current = document;
        for (int i = 0; current != null && i < path.size() - 1; i++) {
            String name = path.get(i);
            Object value = getField(current, name);
            if (value != null && !(value instanceof Map<?, ?>)) {
                throw new TrinoException(TYPE_MISMATCH, format("Expected object for field '%s', found %s", String.join(".", path.subList(0, i + 1)), value.getClass().getSimpleName()));
            }
            current = (Map<String, Object>) value;
        }
        return current;
    }

    public static Object getField(Map<String, Object> document, String field)
    {
        Object value = document.get(field);
        if (value == null) {
            Map<String, Object> result = new HashMap<>();
            String prefix = field + ".";
            for (Entry<String, Object> entry : document.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith(prefix)) {
                    result.put(key.substring(prefix.length()), entry.getValue());
                }
            }

            if (!result.isEmpty()) {
                return result;
            }
        }

        return value;
    }

    private Map<String, Type> flattenFields(List<ElasticsearchColumnHandle> columns)
    {
        Map<String, Type> result = new HashMap<>();

        for (ElasticsearchColumnHandle column : columns) {
            flattenFields(result, column.name(), column.type(), column.decoderDescriptor());
        }

        return result;
    }

    private void flattenFields(Map<String, Type> result, String fieldName, Type type, DecoderDescriptor decoder)
    {
        if (decoder instanceof InferredValueDecoder.Descriptor) {
            return;
        }
        if (decoder instanceof TemporalBucketDecoder.Descriptor bucketDesc) {
            if (!(bucketDesc.sourceDecoder() instanceof InferredValueDecoder.Descriptor)) {
                result.put(bucketDesc.bucket().field(), TIMESTAMP_MILLIS);
            }
            return;
        }
        if (type instanceof RowType rowType && decoder instanceof RowDecoder.Descriptor rowDecoder) {
            List<RowType.Field> fields = rowType.getFields();
            List<RowDecoder.NameAndDescriptor> descriptors = rowDecoder.getFields();
            for (int i = 0; i < fields.size(); i++) {
                flattenFields(result, appendPath(fieldName, fields.get(i).getName().get()), fields.get(i).getType(), descriptors.get(i).getDescriptor());
            }
        }
        else {
            result.put(fieldName, type);
        }
    }

    private static List<DocValueField> collectInferredDocValueFields(List<ElasticsearchColumnHandle> columns)
    {
        ImmutableList.Builder<DocValueField> result = ImmutableList.builder();
        for (ElasticsearchColumnHandle column : columns) {
            collectInferredDocValueFields(result, column.name(), column.type(), column.decoderDescriptor());
        }
        return result.build();
    }

    private static void collectInferredDocValueFields(ImmutableList.Builder<DocValueField> result, String fieldName, Type type, DecoderDescriptor decoder)
    {
        if (decoder instanceof TemporalBucketDecoder.Descriptor bucketDesc) {
            collectInferredDocValueFields(result, bucketDesc.bucket().field(), TIMESTAMP_MILLIS, bucketDesc.sourceDecoder());
            return;
        }
        if (decoder instanceof InferredValueDecoder.Descriptor inferred) {
            if (inferred.scalarMode().usesDocValues()) {
                result.add(new DocValueField(fieldName, type.equals(TIMESTAMP_MILLIS) ? Optional.of("epoch_millis") : Optional.empty()));
            }
            return;
        }
        if (type instanceof RowType rowType && decoder instanceof RowDecoder.Descriptor rowDecoder) {
            List<RowType.Field> fields = rowType.getFields();
            List<RowDecoder.NameAndDescriptor> descriptors = rowDecoder.getFields();
            for (int i = 0; i < fields.size(); i++) {
                collectInferredDocValueFields(result, appendPath(fieldName, fields.get(i).getName().orElseThrow()), fields.get(i).getType(), descriptors.get(i).getDescriptor());
            }
        }
    }

    private List<Decoder> createDecoders(List<ElasticsearchColumnHandle> columns)
    {
        return columns.stream()
                .map(ElasticsearchColumnHandle::decoderDescriptor)
                .map(DecoderDescriptor::createDecoder)
                .collect(toImmutableList());
    }

    private static String appendPath(String base, String element)
    {
        if (base.isEmpty()) {
            return element;
        }

        return base + "." + element;
    }
}
