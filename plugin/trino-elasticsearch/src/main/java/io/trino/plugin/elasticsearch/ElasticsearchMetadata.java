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
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hashing;
import com.google.inject.Inject;
import io.airlift.log.Logger;
import io.airlift.slice.Slice;
import io.trino.plugin.base.expression.ConnectorExpressions;
import io.trino.plugin.base.projection.ApplyProjectionUtil;
import io.trino.plugin.base.projection.ApplyProjectionUtil.ProjectedColumnRepresentation;
import io.trino.plugin.elasticsearch.ElasticsearchAggregate.Function;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.plugin.elasticsearch.client.FieldStatistics;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.InferredMapping;
import io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ScaledFloatType;
import io.trino.plugin.elasticsearch.client.IndexStatistics;
import io.trino.plugin.elasticsearch.decoders.ArrayDecoder;
import io.trino.plugin.elasticsearch.decoders.BigintDecoder;
import io.trino.plugin.elasticsearch.decoders.BooleanDecoder;
import io.trino.plugin.elasticsearch.decoders.DateDecoder;
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.ExpressionDecoder;
import io.trino.plugin.elasticsearch.decoders.InferredValueDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.IpAddressDecoder;
import io.trino.plugin.elasticsearch.decoders.RawJsonDecoder;
import io.trino.plugin.elasticsearch.decoders.RealDecoder;
import io.trino.plugin.elasticsearch.decoders.RowDecoder;
import io.trino.plugin.elasticsearch.decoders.SmallintDecoder;
import io.trino.plugin.elasticsearch.decoders.TemporalBucketDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampWithTimeZoneDecoder;
import io.trino.plugin.elasticsearch.decoders.TinyintDecoder;
import io.trino.plugin.elasticsearch.decoders.VarbinaryDecoder;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.plugin.elasticsearch.ptf.RawQuery.RawQueryFunctionHandle;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.AggregateFunction;
import io.trino.spi.connector.AggregationApplicationResult;
import io.trino.spi.connector.Assignment;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ColumnMetadata;
import io.trino.spi.connector.ConnectorMetadata;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.ConnectorTableMetadata;
import io.trino.spi.connector.ConnectorTableProperties;
import io.trino.spi.connector.ConnectorTableVersion;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.ConstraintApplicationResult;
import io.trino.spi.connector.LimitApplicationResult;
import io.trino.spi.connector.ProjectionApplicationResult;
import io.trino.spi.connector.RelationColumnsMetadata;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.connector.SchemaTablePrefix;
import io.trino.spi.connector.SortItem;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.connector.TableColumnsMetadata;
import io.trino.spi.connector.TableFunctionApplicationResult;
import io.trino.spi.connector.TopNApplicationResult;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FieldDereference;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.function.table.ConnectorTableFunctionHandle;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.statistics.ColumnStatistics;
import io.trino.spi.statistics.DoubleRange;
import io.trino.spi.statistics.Estimate;
import io.trino.spi.statistics.TableStatistics;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.BigintType;
import io.trino.spi.type.BooleanType;
import io.trino.spi.type.DoubleType;
import io.trino.spi.type.IntegerType;
import io.trino.spi.type.RealType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.SmallintType;
import io.trino.spi.type.StandardTypes;
import io.trino.spi.type.TimestampType;
import io.trino.spi.type.TinyintType;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeDescriptor;
import io.trino.spi.type.TypeManager;
import io.trino.spi.type.VarcharType;
import org.elasticsearch.client.ResponseException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Verify.verify;
import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static io.airlift.slice.SliceUtf8.countCodePoints;
import static io.airlift.slice.SliceUtf8.getCodePointAt;
import static io.airlift.slice.SliceUtf8.lengthOfCodePoint;
import static io.trino.plugin.base.projection.ApplyProjectionUtil.extractSupportedProjectedColumns;
import static io.trino.plugin.base.projection.ApplyProjectionUtil.replaceWithNewVariables;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_INVALID_METADATA;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryBuilder.buildSearchQuery;
import static io.trino.plugin.elasticsearch.ElasticsearchSessionProperties.getFullTextPushdownMode;
import static io.trino.plugin.elasticsearch.ElasticsearchSessionProperties.getKeywordSubfieldPushdownWithIgnoreAbove;
import static io.trino.plugin.elasticsearch.ElasticsearchSessionProperties.isAggregationPushdownEnabled;
import static io.trino.plugin.elasticsearch.ElasticsearchSessionProperties.isScalarScriptPushdownEnabled;
import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.QUERY;
import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.SCAN;
import static io.trino.spi.StandardErrorCode.INVALID_FUNCTION_ARGUMENT;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LIKE_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.Timestamps.MICROSECONDS_PER_MILLISECOND;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyIterator;
import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;

public class ElasticsearchMetadata
        implements ConnectorMetadata
{
    private static final Logger log = Logger.get(ElasticsearchMetadata.class);

    private static final String PASSTHROUGH_QUERY_RESULT_COLUMN_NAME = "result";
    private static final ColumnMetadata PASSTHROUGH_QUERY_RESULT_COLUMN_METADATA = ColumnMetadata.builder()
            .setName(PASSTHROUGH_QUERY_RESULT_COLUMN_NAME)
            .setType(VARCHAR)
            .setNullable(true)
            .setHidden(false)
            .build();

    private static final Map<String, ColumnHandle> PASSTHROUGH_QUERY_COLUMNS = ImmutableMap.of(
            PASSTHROUGH_QUERY_RESULT_COLUMN_NAME, new ElasticsearchColumnHandle(
                    ImmutableList.of(PASSTHROUGH_QUERY_RESULT_COLUMN_NAME),
                    VARCHAR,
                    new IndexMetadata.PrimitiveType("text"),
                    new VarcharDecoder.Descriptor(PASSTHROUGH_QUERY_RESULT_COLUMN_NAME),
                    false));

    // See https://www.elastic.co/guide/en/elasticsearch/reference/current/regexp-syntax.html
    private static final FunctionName STARTS_WITH_FUNCTION_NAME = new FunctionName("starts_with");
    private static final FunctionName SUBSTR_FUNCTION_NAME = new FunctionName("substr");
    private static final FunctionName SUBSTRING_FUNCTION_NAME = new FunctionName("substring");
    private static final Set<Integer> REGEXP_RESERVED_CHARACTERS = IntStream.of('.', '?', '+', '*', '|', '{', '}', '[', ']', '(', ')', '"', '#', '@', '&', '<', '>', '~')
            .boxed()
            .collect(toImmutableSet());

    private final Type ipAddressType;
    private final ElasticsearchClient client;
    private final String schemaName;
    private final boolean statisticsEnabled;
    private final long statisticsMaxIndexDocuments;
    private final int statisticsMaxColumns;
    private final Map<String, Map<String, IndexMetadata>> querySchemas = new ConcurrentHashMap<>();

    @Inject
    public ElasticsearchMetadata(TypeManager typeManager, ElasticsearchClient client, ElasticsearchConfig config)
    {
        this.ipAddressType = typeManager.getType(new TypeDescriptor(StandardTypes.IPADDRESS));
        this.client = requireNonNull(client, "client is null");
        this.schemaName = config.getDefaultSchema();
        this.statisticsEnabled = config.isStatisticsEnabled();
        this.statisticsMaxIndexDocuments = config.getStatisticsMaxIndexDocuments();
        this.statisticsMaxColumns = config.getStatisticsMaxColumns();
    }

    @Override
    public List<String> listSchemaNames(ConnectorSession session)
    {
        return ImmutableList.of(schemaName);
    }

    @Override
    public void beginQuery(ConnectorSession session)
    {
        querySchemas.putIfAbsent(session.getQueryId(), new ConcurrentHashMap<>());
    }

    @Override
    public void cleanupQuery(ConnectorSession session)
    {
        querySchemas.remove(session.getQueryId());
    }

    @Override
    public ElasticsearchTableHandle getTableHandle(ConnectorSession session, SchemaTableName tableName, Optional<ConnectorTableVersion> startVersion, Optional<ConnectorTableVersion> endVersion)
    {
        if (startVersion.isPresent() || endVersion.isPresent()) {
            throw new TrinoException(NOT_SUPPORTED, "This connector does not support versioned tables");
        }

        requireNonNull(tableName, "tableName is null");

        if (tableName.getSchemaName().equals(schemaName)) {
            String[] parts = tableName.getTableName().split(":", 2);
            String table = parts[0];
            Optional<String> query = Optional.empty();
            if (parts.length == 2) {
                query = Optional.of(parts[1]);
            }

            if (client.indexExists(table) && !schema(session, table).schema().fields().isEmpty()) {
                return new ElasticsearchTableHandle(SCAN, schemaName, table, query);
            }
        }

        return null;
    }

    @Override
    public ConnectorTableMetadata getTableMetadata(ConnectorSession session, ConnectorTableHandle table)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;

        if (isPassthroughQuery(handle)) {
            return new ConnectorTableMetadata(
                    new SchemaTableName(handle.schema(), handle.index()),
                    ImmutableList.of(PASSTHROUGH_QUERY_RESULT_COLUMN_METADATA));
        }
        return getTableMetadata(session, handle.schema(), handle.index());
    }

    private ConnectorTableMetadata getTableMetadata(ConnectorSession session, String schemaName, String tableName)
    {
        InternalTableMetadata internalTableMetadata = makeInternalTableMetadata(session, schemaName, tableName);
        return new ConnectorTableMetadata(new SchemaTableName(schemaName, tableName), internalTableMetadata.columnMetadata());
    }

    private IndexMetadata schema(ConnectorSession session, String tableName)
    {
        boolean useBoundedKeyword = getKeywordSubfieldPushdownWithIgnoreAbove(session);
        Map<String, IndexMetadata> schemas = querySchemas.get(session.getQueryId());
        if (schemas == null) {
            return client.getIndexMetadata(tableName, useBoundedKeyword);
        }
        return schemas.computeIfAbsent(tableName, name -> client.getIndexMetadata(name, useBoundedKeyword));
    }

    private InternalTableMetadata makeInternalTableMetadata(ConnectorSession session, String schema, String tableName)
    {
        List<IndexMetadata.Field> fields = getColumnFields(schema(session, tableName));
        return new InternalTableMetadata(new SchemaTableName(schema, tableName), makeColumnMetadata(fields), makeColumnHandles(fields));
    }

    private List<IndexMetadata.Field> getColumnFields(IndexMetadata metadata)
    {
        Map<String, Long> counts = metadata.schema()
                .fields().stream()
                .collect(Collectors.groupingBy(f -> f.name().toLowerCase(ENGLISH), Collectors.counting()));

        return metadata.schema().fields().stream()
                .filter(field -> toTrino(field) != null && counts.get(field.name().toLowerCase(ENGLISH)) <= 1)
                .collect(toImmutableList());
    }

    private List<ColumnMetadata> makeColumnMetadata(List<IndexMetadata.Field> fields)
    {
        ImmutableList.Builder<ColumnMetadata> result = ImmutableList.builder();

        for (BuiltinColumns builtinColumn : BuiltinColumns.values()) {
            result.add(builtinColumn.getMetadata());
        }

        for (IndexMetadata.Field field : fields) {
            result.add(ColumnMetadata.builder()
                    .setName(field.name())
                    .setType(toTrino(field).type())
                    .build());
        }
        return result.build();
    }

    private Map<String, ColumnHandle> makeColumnHandles(List<IndexMetadata.Field> fields)
    {
        ImmutableMap.Builder<String, ColumnHandle> result = ImmutableMap.builder();

        for (BuiltinColumns builtinColumn : BuiltinColumns.values()) {
            result.put(builtinColumn.getName(), builtinColumn.getColumnHandle());
        }

        for (IndexMetadata.Field field : fields) {
            TypeAndDecoder converted = toTrino(field);
            result.put(field.name(), new ElasticsearchColumnHandle(
                    ImmutableList.of(field.name()),
                    converted.type(),
                    field.type(),
                    converted.decoderDescriptor(),
                    supportsPredicates(field.type(), converted.type, converted.decoderDescriptor()),
                    field.supportsQueryShapes(),
                    field.predicateMappingSafe(),
                    hasInferredField(field)));
        }

        return result.buildOrThrow();
    }

    private static boolean hasInferredField(IndexMetadata.Field field)
    {
        if (field.inferredMapping().isPresent()) {
            return true;
        }
        if (field.type() instanceof ObjectType objectType) {
            return objectType.fields().stream().anyMatch(ElasticsearchMetadata::hasInferredField);
        }
        return false;
    }

    private TypeAndDecoder toTrino(IndexMetadata.Field field)
    {
        return toTrino("", field);
    }

    private TypeAndDecoder toTrino(String prefix, IndexMetadata.Field field)
    {
        String path = appendPath(prefix, field.name());

        checkArgument(!field.asRawJson() || !field.isArray(), "A column, (%s) cannot be declared as a Trino array and also be rendered as json.", path);

        if (field.asRawJson()) {
            return new TypeAndDecoder(VARCHAR, new RawJsonDecoder.Descriptor(path));
        }

        if (field.isArray()) {
            TypeAndDecoder element = toTrino(prefix, elementField(field));
            if (element == null) {
                return null;
            }
            TypeAndDecoder array = new TypeAndDecoder(new ArrayType(element.type()), new ArrayDecoder.Descriptor(element.decoderDescriptor()));
            if (field.inferredMapping().isPresent()) {
                return withInferredDecoder(path, array, Set.of("ARRAY"), false);
            }
            return array;
        }

        IndexMetadata.Type type = field.type();
        if (field.inferredMapping().isPresent() && !(type instanceof ObjectType)) {
            InferredMapping inferred = field.inferredMapping().orElseThrow();
            IndexMetadata.Type decodedType = inferred.primitiveType()
                    .<IndexMetadata.Type>map(PrimitiveType::new)
                    .orElse(type);
            TypeAndDecoder mapping;
            if (inferred.scalarMode().usesDocValues() && decodedType instanceof DateTimeType) {
                mapping = new TypeAndDecoder(TIMESTAMP_MILLIS, new TimestampDecoder.Descriptor(path));
            }
            else if (inferred.scalarMode().usesDocValues() && decodedType instanceof PrimitiveType primitive && primitive.name().equals("half_float")) {
                mapping = new TypeAndDecoder(DOUBLE, new DoubleDecoder.Descriptor(path));
            }
            else {
                mapping = toTrino(prefix, new IndexMetadata.Field(false, false, field.name(), decodedType));
            }
            if (mapping == null) {
                return null;
            }
            Set<String> acceptedTypes = inferred.observedTypes();
            if (decodedType instanceof DateTimeType) {
                // Dates can alternate between strings and epoch milliseconds without changing the SQL type.
                acceptedTypes = Set.of("INTEGER", "STRING");
            }
            else if (acceptedTypes.isEmpty()) {
                acceptedTypes = switch (decodedType) {
                    case PrimitiveType primitive -> switch (primitive.name()) {
                        case "byte", "short", "integer", "long" -> Set.of("INTEGER");
                        case "float", "double" -> Set.of("INTEGER", "REAL");
                        case "boolean" -> Set.of("BOOLEAN");
                        default -> Set.of("STRING");
                    };
                    case ScaledFloatType _ -> Set.of("INTEGER", "REAL");
                    default -> throw new IllegalStateException("Unsupported inferred type: " + decodedType);
                };
            }
            if (inferred.scalarMode() != InferredScalarMode.SOURCE) {
                Set<String> mappedTypes;
                if (inferred.scalarMode().usesDocValues()) {
                    mappedTypes = Set.of("INTEGER", "REAL", "STRING", "BOOLEAN");
                }
                else if (mapping.type().equals(BOOLEAN)) {
                    mappedTypes = Set.of("BOOLEAN", "STRING");
                }
                else if (decodedType instanceof PrimitiveType primitive && primitive.name().equals("text") && primitive.keyword().isEmpty()) {
                    mappedTypes = Set.of("STRING", "INTEGER", "REAL");
                }
                else {
                    mappedTypes = Set.of("STRING");
                }
                return withInferredDecoder(path, mapping, mappedTypes, false, inferred.scalarMode());
            }
            return withInferredDecoder(path, mapping, acceptedTypes, inferred.primitiveType().filter("keyword"::equals).isPresent());
        }
        if (type instanceof PrimitiveType primitiveType) {
            return switch (primitiveType.name()) {
                case "float" -> new TypeAndDecoder(REAL, new RealDecoder.Descriptor(path));
                case "double" -> new TypeAndDecoder(DOUBLE, new DoubleDecoder.Descriptor(path));
                case "byte" -> new TypeAndDecoder(TINYINT, new TinyintDecoder.Descriptor(path));
                case "short" -> new TypeAndDecoder(SMALLINT, new SmallintDecoder.Descriptor(path));
                case "integer" -> new TypeAndDecoder(INTEGER, new IntegerDecoder.Descriptor(path));
                case "long" -> new TypeAndDecoder(BIGINT, new BigintDecoder.Descriptor(path));
                case "text", "keyword" -> new TypeAndDecoder(VARCHAR, new VarcharDecoder.Descriptor(path));
                case "ip" -> new TypeAndDecoder(ipAddressType, new IpAddressDecoder.Descriptor(path, ipAddressType));
                case "boolean" -> new TypeAndDecoder(BOOLEAN, new BooleanDecoder.Descriptor(path));
                case "binary" -> new TypeAndDecoder(VARBINARY, new VarbinaryDecoder.Descriptor(path));
                default -> null;
            };
        }
        else if (type instanceof ScaledFloatType) {
            return new TypeAndDecoder(DOUBLE, new DoubleDecoder.Descriptor(path));
        }
        else if (type instanceof DateTimeType dateTimeType) {
            if (dateTimeType.formats().isEmpty()) {
                return new TypeAndDecoder(TIMESTAMP_MILLIS, new TimestampDecoder.Descriptor(path));
            }
            // otherwise, skip -- we don't support custom formats, yet
        }
        else if (type instanceof ObjectType objectType) {
            ImmutableList.Builder<RowType.Field> rowFieldsBuilder = ImmutableList.builder();
            ImmutableList.Builder<RowDecoder.NameAndDescriptor> decoderFields = ImmutableList.builder();
            for (IndexMetadata.Field rowField : objectType.fields()) {
                String name = rowField.name();
                TypeAndDecoder child = toTrino(path, rowField);

                if (child != null) {
                    decoderFields.add(new RowDecoder.NameAndDescriptor(name, child.decoderDescriptor()));
                    rowFieldsBuilder.add(RowType.field(name, child.type()));
                }
            }

            List<RowType.Field> rowFields = rowFieldsBuilder.build();
            if (!rowFields.isEmpty()) {
                return new TypeAndDecoder(RowType.from(rowFields), new RowDecoder.Descriptor(path, decoderFields.build()));
            }

            // otherwise, skip -- row types must have at least 1 field
        }

        return null;
    }

    private static TypeAndDecoder withInferredDecoder(String path, TypeAndDecoder mapping, Set<String> acceptedTypes, boolean stringify)
    {
        return withInferredDecoder(path, mapping, acceptedTypes, stringify, InferredScalarMode.SOURCE);
    }

    private static TypeAndDecoder withInferredDecoder(String path, TypeAndDecoder mapping, Set<String> acceptedTypes, boolean stringify, InferredScalarMode scalarMode)
    {
        return new TypeAndDecoder(mapping.type(), new InferredValueDecoder.Descriptor(
                path, mapping.type().getDisplayName().toUpperCase(ENGLISH), acceptedTypes, stringify, scalarMode, mapping.decoderDescriptor()));
    }

    private static String appendPath(String base, String element)
    {
        if (base.isEmpty()) {
            return element;
        }

        return base + "." + element;
    }

    public static IndexMetadata.Field elementField(IndexMetadata.Field field)
    {
        checkArgument(field.isArray(), "Cannot get element field from a non-array field");
        Optional<InferredMapping> elementMapping = field.inferredMapping().map(inferred -> new InferredMapping(
                inferred.arrayDepth() - 1,
                inferred.primitiveType(),
                inferred.observedTypes(),
                inferred.integersFitDouble()));
        boolean elementIsArray = elementMapping.map(inferred -> inferred.arrayDepth() > 0).orElse(false);
        return new IndexMetadata.Field(field.asRawJson(), elementIsArray, field.name(), field.type(), field.supportsQueryShapes(), field.predicateMappingSafe(), elementMapping);
    }

    @Override
    public List<SchemaTableName> listTables(ConnectorSession session, Optional<String> schemaName)
    {
        if (schemaName.isPresent() && !schemaName.get().equals(this.schemaName)) {
            return ImmutableList.of();
        }

        ImmutableList.Builder<SchemaTableName> result = ImmutableList.builder();
        Set<String> indexes = ImmutableSet.copyOf(client.getIndexes());

        indexes.stream()
                .map(index -> new SchemaTableName(this.schemaName, index))
                .forEach(result::add);

        client.getAliases().entrySet().stream()
                .filter(entry -> indexes.contains(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream()
                        .map(alias -> new SchemaTableName(this.schemaName, alias)))
                .distinct()
                .forEach(result::add);

        return result.build();
    }

    @Override
    public Map<String, ColumnHandle> getColumnHandles(ConnectorSession session, ConnectorTableHandle tableHandle)
    {
        ElasticsearchTableHandle table = (ElasticsearchTableHandle) tableHandle;

        if (isPassthroughQuery(table)) {
            return PASSTHROUGH_QUERY_COLUMNS;
        }

        InternalTableMetadata tableMetadata = makeInternalTableMetadata(session, table.schema(), table.index());
        return tableMetadata.columnHandles();
    }

    @Override
    public ColumnMetadata getColumnMetadata(ConnectorSession session, ConnectorTableHandle tableHandle, ColumnHandle columnHandle)
    {
        ElasticsearchTableHandle table = (ElasticsearchTableHandle) tableHandle;
        ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) columnHandle;

        if (isPassthroughQuery(table)) {
            if (column.name().equals(PASSTHROUGH_QUERY_RESULT_COLUMN_METADATA.getName())) {
                return PASSTHROUGH_QUERY_RESULT_COLUMN_METADATA;
            }

            throw new IllegalArgumentException(format("Unexpected column for table '%s$query': %s", table.index(), column.name()));
        }

        return BuiltinColumns.of(column.name())
                .map(BuiltinColumns::getMetadata)
                .orElse(ColumnMetadata.builder()
                        .setName(column.name())
                        .setType(column.type())
                        .build());
    }

    @Override
    public Map<SchemaTableName, List<ColumnMetadata>> listTableColumns(ConnectorSession session, SchemaTablePrefix prefix)
    {
        throw new UnsupportedOperationException("The deprecated listTableColumns is not supported because streamTableColumns is implemented instead");
    }

    @Override
    public Iterator<TableColumnsMetadata> streamTableColumns(ConnectorSession session, SchemaTablePrefix prefix)
    {
        throw new UnsupportedOperationException("The deprecated streamTableColumns is not supported because streamRelationColumns is implemented instead");
    }

    @Override
    public Iterator<RelationColumnsMetadata> streamRelationColumns(
            ConnectorSession session,
            Optional<String> schemaName,
            UnaryOperator<Set<SchemaTableName>> relationFilter)
    {
        if (schemaName.isPresent() && !schemaName.get().equals(this.schemaName)) {
            return emptyIterator();
        }

        Map<SchemaTableName, RelationColumnsMetadata> relationColumns = new HashMap<>();
        listTables(session, schemaName).stream()
                .flatMap(name -> {
                    try {
                        ConnectorTableMetadata tableMetadata = getTableMetadata(session, name.getSchemaName(), name.getTableName());
                        return Stream.of(TableColumnsMetadata.forTable(tableMetadata.getTable(), tableMetadata.getColumns()));
                    }
                    catch (TrinoException e) {
                        // this may happen when table is being deleted concurrently
                        if (e.getCause() instanceof ResponseException cause && cause.getResponse().getStatusLine().getStatusCode() == 404) {
                            return Stream.empty();
                        }
                        // this may happen when table contains unsupported types
                        if (e.getErrorCode().equals(ELASTICSEARCH_INVALID_METADATA.toErrorCode())) {
                            log.warn(e, "Failed to parse metadata of table %s during streaming table columns", name);
                            return Stream.empty();
                        }
                        throw e;
                    }
                })
                .forEach(columnsMetadata -> {
                    SchemaTableName name = columnsMetadata.getTable();
                    relationColumns.put(name, columnsMetadata.getColumns()
                            .map(columns -> RelationColumnsMetadata.forTable(name, columns))
                            .orElseGet(() -> RelationColumnsMetadata.forRedirectedTable(name)));
                });

        return relationFilter.apply(relationColumns.keySet()).stream()
                .map(relationColumns::get)
                .iterator();
    }

    @Override
    public ConnectorTableProperties getTableProperties(ConnectorSession session, ConnectorTableHandle table)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;

        return new ConnectorTableProperties(
                handle.constraint(),
                Optional.empty(),
                Optional.empty(),
                ImmutableList.of());
    }

    @Override
    public TableStatistics getTableStatistics(ConnectorSession session, ConnectorTableHandle table)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;
        if (!statisticsEnabled || isPassthroughQuery(handle) || handle.aggregation().isPresent()
                || !ElasticsearchQueryBuilder.runtimeMappings(handle).isEmpty()) {
            return TableStatistics.empty();
        }

        JsonNode query = buildSearchQuery(handle);

        // The row count is cheap (no aggregations) and always valuable to the optimizer; fetch it first, and fall back to
        // no statistics if even that fails rather than failing query planning.
        long rowCount;
        try {
            rowCount = client.getIndexStatistics(handle.index(), query, ImmutableList.of(), ImmutableSet.of(), false).documentCount();
        }
        catch (RuntimeException e) {
            return TableStatistics.empty();
        }
        TableStatistics.Builder tableStatistics = TableStatistics.builder()
                .setRowCount(Estimate.of(rowCount));

        if (handle.limit().isPresent()) {
            return TableStatistics.builder().setRowCount(Estimate.of(Math.min(rowCount, handle.limit().orElseThrow()))).build();
        }
        // Non-exact remote predicates (PREFILTER / APPROXIMATE) still yield a useful document count bound for join
        // ordering and dynamic filtering, but skip per-column aggregations because residual rows are not yet pruned.
        if (rowCount > statisticsMaxIndexDocuments
                || handle.remotePredicate().filter(predicate -> !predicate.isExact()).isPresent()) {
            return tableStatistics.build();
        }

        // Per-column statistics scan every matching document and are attempted only below the document threshold.
        // The request has a short timeout and no retries, so a slow aggregation degrades to the row count instead of
        // blocking planning for minutes.
        List<ElasticsearchColumnHandle> columns;
        try {
            columns = statisticsColumns(session, handle);
        }
        catch (RuntimeException e) {
            return tableStatistics.build();
        }
        if (!columns.isEmpty()) {
            // Text fields with a safe keyword sub-field are aggregated on the sub-field, so use the predicate field name
            List<String> fields = columns.stream()
                    .map(ElasticsearchColumnHandle::predicateName)
                    .collect(toImmutableList());
            Set<String> rangeFields = columns.stream()
                    .filter(column -> hasRange(column.type()))
                    .map(ElasticsearchColumnHandle::predicateName)
                    .collect(toImmutableSet());
            try {
                IndexStatistics indexStatistics = client.getIndexStatistics(handle.index(), query, fields, rangeFields, true);
                for (ElasticsearchColumnHandle column : columns) {
                    FieldStatistics fieldStatistics = indexStatistics.fields().get(column.predicateName());
                    if (fieldStatistics != null) {
                        tableStatistics.setColumnStatistics(column, columnStatistics(column.type(), rowCount, fieldStatistics));
                    }
                }
            }
            catch (RuntimeException e) {
                // Per-column statistics unavailable (e.g. the aggregation timed out) — the row count is still reported
            }
        }
        return tableStatistics.build();
    }

    private List<ElasticsearchColumnHandle> statisticsColumns(ConnectorSession session, ElasticsearchTableHandle handle)
    {
        // Only collect per-column statistics for columns the query references (filters, GROUP BY, sort). Those are the
        // columns whose distinct-count / null-fraction / range the optimizer actually consults; output-only columns
        // (e.g. from SELECT *) have those statistics ignored, so aggregating them is wasted work. Join keys are absent
        // here — joins are not pushed to the connector. When nothing is referenced only the row count is collected.
        Set<String> referenced = queryReferencedFields(handle);
        if (referenced.isEmpty()) {
            return ImmutableList.of();
        }
        Map<String, IndexMetadata> schemas = querySchemas.get(session.getQueryId());
        IndexMetadata metadata = schemas == null ? null : schemas.get(handle.index());
        if (metadata == null) {
            metadata = client.getIndexMetadataForStatistics(handle.index(), getKeywordSubfieldPushdownWithIgnoreAbove(session));
        }
        return makeColumnHandles(getColumnFields(metadata)).values().stream()
                .map(ElasticsearchColumnHandle.class::cast)
                .filter(column -> column.path().size() == 1)
                // Array columns are excluded: value_count aggregates every array element and can exceed the row count
                .filter(column -> !(column.type() instanceof ArrayType))
                .filter(column -> !BuiltinColumns.isBuiltinColumn(column.name()))
                .filter(column -> isAggregatable(column.elasticsearchType()))
                .filter(ElasticsearchMetadata::statisticsValuesMatchScan)
                .filter(column -> referenced.contains(column.name()) || referenced.contains(column.predicateName()))
                .limit(statisticsMaxColumns)
                .collect(toImmutableList());
    }

    private static boolean statisticsValuesMatchScan(ElasticsearchColumnHandle column)
    {
        if (column.inferred()) {
            return column.supportsQueryShapes()
                    && column.decoderDescriptor() instanceof InferredValueDecoder.Descriptor inferred
                    && inferred.scalarMode() != InferredScalarMode.SOURCE;
        }
        // The explicit mapping path exposes the original source value for scaled_float.
        return !(column.elasticsearchType() instanceof ScaledFloatType);
    }

    // Fields the query references directly — the columns whose per-column statistics the optimizer is most likely to use.
    // Join keys are intentionally absent: joins are not pushed to the connector, so the join column is unknown at plan time.
    private static Set<String> queryReferencedFields(ElasticsearchTableHandle handle)
    {
        ImmutableSet.Builder<String> fields = ImmutableSet.builder();
        handle.constraint().getDomains().ifPresent(domains -> domains.keySet().forEach(column -> {
            ElasticsearchColumnHandle columnHandle = (ElasticsearchColumnHandle) column;
            fields.add(columnHandle.name());
            fields.add(columnHandle.predicateName());
        }));
        handle.aggregation().ifPresent(aggregation -> aggregation.groupingColumns().forEach(column -> {
            if (column.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor bucketDesc) {
                fields.add(bucketDesc.bucket().field());
            }
            else if (!(column.decoderDescriptor() instanceof ExpressionDecoder.Descriptor)) {
                fields.add(column.name());
                fields.add(column.predicateName());
            }
        }));
        fields.addAll(handle.regexes().keySet());
        fields.addAll(handle.prefixes().keySet());
        fields.addAll(handle.matchPhrasePrefixes().keySet());
        handle.sortOrder().forEach(sort -> fields.add(sort.field()));
        handle.remotePredicate().ifPresent(predicate -> addReferencedFields(predicate, fields));
        return fields.build();
    }

    private static void addReferencedFields(ElasticsearchRemotePredicate predicate, ImmutableSet.Builder<String> fields)
    {
        switch (predicate) {
            case ElasticsearchRemotePredicate.And and -> and.predicates().forEach(child -> addReferencedFields(child, fields));
            case ElasticsearchRemotePredicate.Or or -> or.predicates().forEach(child -> addReferencedFields(child, fields));
            case ElasticsearchRemotePredicate.Not not -> addReferencedFields(not.predicate(), fields);
            case ElasticsearchRemotePredicate.Nested nested -> addReferencedFields(nested.predicate(), fields);
            case ElasticsearchRemotePredicate.Enforced enforced -> addReferencedFields(enforced.predicate(), fields);
            case ElasticsearchRemotePredicate.Term term -> fields.add(term.field());
            case ElasticsearchRemotePredicate.Terms terms -> fields.add(terms.field());
            case ElasticsearchRemotePredicate.Range range -> fields.add(range.field());
            case ElasticsearchRemotePredicate.Prefix prefix -> fields.add(prefix.field());
            case ElasticsearchRemotePredicate.Regexp regexp -> fields.add(regexp.field());
            case ElasticsearchRemotePredicate.MatchPhrase match -> fields.add(match.field());
            case ElasticsearchRemotePredicate.MatchPhrasePrefix match -> fields.add(match.field());
            case ElasticsearchRemotePredicate.Exists exists -> fields.add(exists.field());
            case ElasticsearchRemotePredicate.ScalarScript script -> fields.addAll(script.inputFields());
            case ElasticsearchRemotePredicate.ScriptPredicate script -> fields.add(script.field());
            case ElasticsearchRemotePredicate.MatchNone _ -> {}
        }
    }

    private static boolean isAggregatable(IndexMetadata.Type type)
    {
        if (type instanceof PrimitiveType primitiveType) {
            return primitiveType.aggregatable();
        }
        if (type instanceof DateTimeType dateTimeType) {
            return dateTimeType.aggregatable();
        }
        if (type instanceof ScaledFloatType scaledFloatType) {
            return scaledFloatType.aggregatable();
        }
        return false;
    }

    private static boolean hasRange(Type type)
    {
        return type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER) || type.equals(BIGINT)
                || type.equals(REAL) || type.equals(DOUBLE) || type.equals(TIMESTAMP_MILLIS);
    }

    private static ColumnStatistics columnStatistics(Type type, long rowCount, FieldStatistics statistics)
    {
        ColumnStatistics.Builder columnStatistics = ColumnStatistics.builder();
        statistics.cardinality().ifPresent(distinct -> columnStatistics.setDistinctValuesCount(Estimate.of(distinct)));
        if (rowCount > 0) {
            // value_count counts every value, so a multi-valued field can report more values than documents; clamp to
            // avoid a negative nullsFraction (which ColumnStatistics rejects)
            statistics.valueCount().ifPresent(valueCount ->
                    columnStatistics.setNullsFraction(Estimate.of(valueCount >= rowCount ? 0.0 : (double) (rowCount - valueCount) / rowCount)));
        }
        if (statistics.min().isPresent() && statistics.max().isPresent()) {
            double min = statistics.min().orElseThrow();
            double max = statistics.max().orElseThrow();
            if (type.equals(TIMESTAMP_MILLIS)) {
                // Elasticsearch returns epoch milliseconds; the statistics domain for timestamp(3) is epoch microseconds
                min *= MICROSECONDS_PER_MILLISECOND;
                max *= MICROSECONDS_PER_MILLISECOND;
            }
            if (Double.isFinite(min) && Double.isFinite(max) && min <= max) {
                columnStatistics.setRange(new DoubleRange(min, max));
            }
        }
        return columnStatistics.build();
    }

    @Override
    public Optional<LimitApplicationResult<ConnectorTableHandle>> applyLimit(ConnectorSession session, ConnectorTableHandle table, long limit)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;

        if (isPassthroughQuery(handle)) {
            // limit pushdown currently not supported passthrough query
            return Optional.empty();
        }

        if (handle.aggregation().isPresent()) {
            return Optional.empty();
        }

        if (handle.limit().isPresent() && handle.limit().orElseThrow() <= limit) {
            return Optional.empty();
        }

        handle = new ElasticsearchTableHandle(
                handle.type(),
                handle.schema(),
                handle.index(),
                handle.constraint(),
                handle.regexes(),
                handle.prefixes(),
                handle.matchPhrasePrefixes(),
                handle.query(),
                OptionalLong.of(limit),
                handle.sortOrder(),
                handle.columns(),
                handle.aggregation());

        return Optional.of(new LimitApplicationResult<>(handle, false, false));
    }

    @Override
    public Optional<TopNApplicationResult<ConnectorTableHandle>> applyTopN(
            ConnectorSession session,
            ConnectorTableHandle table,
            long topNCount,
            List<SortItem> sortItems,
            Map<String, ColumnHandle> assignments)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;
        if (isPassthroughQuery(handle)) {
            return Optional.empty();
        }

        if (handle.aggregation().isPresent()) {
            return Optional.empty();
        }

        ImmutableList.Builder<ElasticsearchColumnSort> sortOrder = ImmutableList.builder();
        for (SortItem sortItem : sortItems) {
            ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) assignments.get(sortItem.getName());
            if (column == null || BuiltinColumns.isBuiltinColumn(column.name()) || (!column.supportsQueryShapes() || !isAggregatable(column.elasticsearchType()))
                    || column.type().equals(REAL) || column.type().equals(DOUBLE)
                    || column.elasticsearchType() instanceof ScaledFloatType
                    || !(isSupportedGroupingType(column.type()) || column.type().equals(TIMESTAMP_MILLIS))) {
                return Optional.empty();
            }
            SortOrder order = sortItem.getSortOrder();
            sortOrder.add(new ElasticsearchColumnSort(column.predicateName(), order.isAscending(), order.isNullsFirst()));
        }
        List<ElasticsearchColumnSort> newSortOrder = sortOrder.build();

        // Sorting above an already limited relation must not select a different subset of the original table.
        if (handle.limit().isPresent() && (!handle.sortOrder().equals(newSortOrder) || handle.limit().orElseThrow() < topNCount)) {
            return Optional.empty();
        }

        if (handle.sortOrder().equals(newSortOrder) && handle.limit().equals(OptionalLong.of(topNCount))) {
            return Optional.empty();
        }

        // topNGuaranteed is false: each split returns its own sorted top N and the engine merges the partial results
        return Optional.of(new TopNApplicationResult<>(handle.withTopN(topNCount, newSortOrder), false, false));
    }

    @Override
    public Optional<AggregationApplicationResult<ConnectorTableHandle>> applyAggregation(
            ConnectorSession session,
            ConnectorTableHandle table,
            List<AggregateFunction> aggregates,
            Map<String, ColumnHandle> assignments,
            List<List<ColumnHandle>> groupingSets)
    {
        if (!isAggregationPushdownEnabled(session)) {
            return Optional.empty();
        }

        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;

        if (isPassthroughQuery(handle) || handle.aggregation().isPresent() || handle.limit().isPresent()) {
            // Push only one level of aggregation, and never on top of an already pushed-down limit
            return Optional.empty();
        }
        // Only a single grouping set is supported (no GROUPING SETS / CUBE / ROLLUP)
        if (groupingSets.size() != 1) {
            return Optional.empty();
        }

        ImmutableSet.Builder<ElasticsearchColumnHandle> outputColumns = ImmutableSet.builder();
        ImmutableList.Builder<ConnectorExpression> projections = ImmutableList.builder();
        ImmutableList.Builder<Assignment> resultAssignments = ImmutableList.builder();
        ImmutableMap.Builder<ColumnHandle, ColumnHandle> groupingColumnMapping = ImmutableMap.builder();

        ImmutableList.Builder<ElasticsearchColumnHandle> groupingColumns = ImmutableList.builder();
        for (ColumnHandle columnHandle : groupingSets.get(0)) {
            ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) columnHandle;
            if (column.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor) {
                // Temporal buckets become composite date_histogram sources
            }
            else if (column.decoderDescriptor() instanceof ExpressionDecoder.Descriptor) {
                if (!isScalarScriptPushdownEnabled(session)
                        || column.type().equals(REAL) || column.type().equals(DOUBLE)
                        || !(isSupportedGroupingType(column.type())
                        || column.type().equals(DATE)
                        || column.type().equals(TIMESTAMP_MILLIS)
                        || column.type().equals(TIMESTAMP_TZ_MILLIS))) {
                    return Optional.empty();
                }
            }
            // Grouping keys become composite terms sources: the field must be aggregatable (doc_values), exact, and a type we can decode
            else if (BuiltinColumns.isBuiltinColumn(column.name()) || (!column.supportsQueryShapes() || !isAggregatable(column.elasticsearchType()))
                    || column.elasticsearchType() instanceof ScaledFloatType
                    || column.type().equals(REAL) || column.type().equals(DOUBLE)
                    || !(isSupportedGroupingType(column.type()) || column.type().equals(TIMESTAMP_MILLIS))) {
                return Optional.empty();
            }
            // Grouping columns pass through unchanged: they belong only in the grouping-column mapping,
            // not in the projections/assignments, which the SPI reserves for the aggregate outputs
            groupingColumns.add(column);
            outputColumns.add(column);
            groupingColumnMapping.put(column, column);
        }

        ImmutableList.Builder<ElasticsearchAggregate> metrics = ImmutableList.builder();
        Set<String> outputNames = new HashSet<>(assignments.keySet());
        assignments.values().stream().map(ElasticsearchColumnHandle.class::cast).map(ElasticsearchColumnHandle::name).forEach(outputNames::add);
        groupingSets.get(0).stream().map(ElasticsearchColumnHandle.class::cast).map(ElasticsearchColumnHandle::name).forEach(outputNames::add);
        int counter = 0;
        for (AggregateFunction aggregate : aggregates) {
            String outputName = "agg_" + counter;
            while (outputNames.contains(outputName) || outputNames.contains(outputName + "_count")) {
                outputName = "_" + outputName;
            }
            outputNames.add(outputName);
            outputNames.add(outputName + "_count");
            Optional<ElasticsearchAggregate> converted = toElasticsearchAggregate(aggregate, assignments, outputName);
            if (converted.isEmpty()) {
                return Optional.empty();
            }
            ElasticsearchAggregate metric = converted.get();
            metrics.add(metric);

            ElasticsearchColumnHandle column = aggregationColumnHandle(metric);
            outputColumns.add(column);
            projections.add(new Variable(metric.outputName(), aggregate.getOutputType()));
            resultAssignments.add(new Assignment(metric.outputName(), column, aggregate.getOutputType()));
            counter++;
        }

        List<ElasticsearchColumnHandle> grouping = groupingColumns.build();
        List<ElasticsearchAggregate> aggregateList = metrics.build();
        if (grouping.isEmpty() && aggregateList.isEmpty()) {
            return Optional.empty();
        }

        ElasticsearchTableHandle aggregatedHandle = new ElasticsearchTableHandle(
                handle.type(),
                handle.schema(),
                handle.index(),
                handle.constraint(),
                handle.regexes(),
                handle.prefixes(),
                handle.matchPhrasePrefixes(),
                handle.query(),
                OptionalLong.empty(),
                ImmutableList.of(),
                outputColumns.build(),
                Optional.of(new ElasticsearchAggregation(grouping, aggregateList)));

        return Optional.of(new AggregationApplicationResult<>(
                aggregatedHandle,
                projections.build(),
                resultAssignments.build(),
                groupingColumnMapping.buildOrThrow(),
                false));
    }

    private static Optional<ElasticsearchAggregate> toElasticsearchAggregate(AggregateFunction aggregate, Map<String, ColumnHandle> assignments, String outputName)
    {
        if (aggregate.isDistinct() || aggregate.getFilter().isPresent() || !aggregate.getSortItems().isEmpty()) {
            // Exact DISTINCT aggregates, filtered aggregates, or ordered aggregates cannot be pushed down
            return Optional.empty();
        }
        Type outputType = aggregate.getOutputType();
        List<ConnectorExpression> arguments = aggregate.getArguments();
        return switch (aggregate.getFunctionName()) {
            case "count" -> arguments.isEmpty()
                    ? Optional.of(new ElasticsearchAggregate(outputName, Function.COUNT_ALL, Optional.empty(), outputType))
                    : countAggregate(outputName, Function.COUNT, arguments, assignments, outputType);
            case "approx_distinct" -> countAggregate(outputName, Function.COUNT_DISTINCT, arguments, assignments, outputType);
            case "sum" -> numericAggregate(outputName, Function.SUM, arguments, assignments, outputType);
            case "avg" -> numericAggregate(outputName, Function.AVG, arguments, assignments, outputType);
            case "min" -> numericAggregate(outputName, Function.MIN, arguments, assignments, outputType);
            case "max" -> numericAggregate(outputName, Function.MAX, arguments, assignments, outputType);
            default -> Optional.empty();
        };
    }

    private static Optional<ElasticsearchAggregate> countAggregate(String outputName, Function function, List<ConnectorExpression> arguments, Map<String, ColumnHandle> assignments, Type outputType)
    {
        Optional<ElasticsearchColumnHandle> column = aggregateColumn(arguments, assignments);
        // Reject array columns: value_count/cardinality aggregate individual array elements, not rows (the same
        // exclusion statisticsColumns applies)
        if (column.isEmpty() || column.get().type() instanceof ArrayType || (!column.get().supportsQueryShapes() || !isAggregatable(column.get().elasticsearchType()))) {
            return Optional.empty();
        }
        return Optional.of(new ElasticsearchAggregate(outputName, function, Optional.of(column.get().predicateName()), outputType));
    }

    private static Optional<ElasticsearchAggregate> numericAggregate(String outputName, Function function, List<ConnectorExpression> arguments, Map<String, ColumnHandle> assignments, Type outputType)
    {
        Optional<ElasticsearchColumnHandle> column = aggregateColumn(arguments, assignments);
        // scaled_float doc values are rounded, while the scan decoder returns the original _source value.
        if (column.isEmpty() || (!column.get().supportsQueryShapes() || !isAggregatable(column.get().elasticsearchType()))
                || column.get().elasticsearchType() instanceof ScaledFloatType || !supportsNumericAggregate(function, column.get().type())) {
            return Optional.empty();
        }
        return Optional.of(new ElasticsearchAggregate(outputName, function, Optional.of(column.get().predicateName()), outputType));
    }

    private static Optional<ElasticsearchColumnHandle> aggregateColumn(List<ConnectorExpression> arguments, Map<String, ColumnHandle> assignments)
    {
        if (arguments.size() != 1 || !(arguments.get(0) instanceof Variable variable)) {
            return Optional.empty();
        }
        ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) assignments.get(variable.getName());
        if (column == null || BuiltinColumns.isBuiltinColumn(column.name())) {
            return Optional.empty();
        }
        return Optional.of(column);
    }

    private static boolean isNumericType(Type type)
    {
        return type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER) || type.equals(BIGINT) || type.equals(REAL) || type.equals(DOUBLE);
    }

    private static boolean supportsNumericAggregate(Function function, Type type)
    {
        // Elasticsearch computes metric aggregations in double precision, so pushdown is only exact within a double's
        // 2^53 integer range. Integral SUM must remain in Trino; AVG returns DOUBLE, including for integral inputs.
        // MIN/MAX return an actual value, so only a 64-bit bigint can exceed the exact range.
        return switch (function) {
            case SUM -> type.equals(DOUBLE) || type.equals(REAL);
            case AVG -> isNumericType(type);
            case MIN, MAX -> isNumericType(type) && !type.equals(BIGINT);
            case COUNT_ALL, COUNT, COUNT_DISTINCT -> false;
        };
    }

    private static boolean isSupportedGroupingType(Type type)
    {
        // Types the composite bucket key can be decoded into (see AggregationQueryPageSource)
        return type instanceof VarcharType || isNumericType(type) || type.equals(BOOLEAN);
    }

    private static ElasticsearchColumnHandle aggregationColumnHandle(ElasticsearchAggregate aggregate)
    {
        Type type = aggregate.outputType();
        DecoderDescriptor decoder;
        if (type.equals(REAL) || type.equals(DOUBLE)) {
            decoder = new DoubleDecoder.Descriptor(aggregate.outputName());
        }
        else {
            decoder = new BigintDecoder.Descriptor(aggregate.outputName());
        }
        // The Elasticsearch type and decoder are placeholders: aggregation results are read from the composite response, not from _source
        return new ElasticsearchColumnHandle(
                ImmutableList.of(aggregate.outputName()),
                type,
                new IndexMetadata.PrimitiveType("_aggregation"),
                decoder,
                false);
    }

    @Override
    public Optional<ConstraintApplicationResult<ConnectorTableHandle>> applyFilter(ConnectorSession session, ConnectorTableHandle table, Constraint constraint)
    {
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) table;

        if (isPassthroughQuery(handle)) {
            // filter pushdown currently not supported for passthrough query
            return Optional.empty();
        }

        if (handle.aggregation().isPresent()) {
            // Filters above an aggregation (HAVING) are not pushed into the composite aggregation
            return Optional.empty();
        }

        FullTextPushdownMode fullTextMode = getFullTextPushdownMode(session);
        Map<ColumnHandle, Domain> supported = new HashMap<>();
        Map<ColumnHandle, Domain> unsupported = new HashMap<>();
        Map<ColumnHandle, Domain> domains = constraint.getSummary().getDomains().orElseThrow(() -> new IllegalArgumentException("constraint summary is NONE"));
        for (Entry<ColumnHandle, Domain> entry : domains.entrySet()) {
            ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) entry.getKey();

            if (column.supportsPredicates() && ElasticsearchRemotePredicateTranslator.canTranslateDomain(entry.getValue()) &&
                    (!ElasticsearchMappedScalarPredicates.handles(column) || ElasticsearchRemotePredicateTranslator.translateDomain(column, entry.getValue()).isPresent())) {
                supported.put(column, entry.getValue());
            }
            else if (column.predicateMappingSafe() && fullTextMode != FullTextPushdownMode.DISABLED && isFullTextCandidate(column, entry.getValue())) {
                // Push an analyzed text predicate as a full-text match_phrase query
                supported.put(column, entry.getValue());
                if (fullTextMode == FullTextPushdownMode.SAFE) {
                    // Keep the exact predicate as a residual so the engine re-applies it over the full-text pre-filter
                    unsupported.put(column, entry.getValue());
                }
            }
            else {
                unsupported.put(column, entry.getValue());
            }
        }

        TupleDomain<ColumnHandle> oldDomain = handle.constraint();
        TupleDomain<ColumnHandle> newDomain = oldDomain.intersect(TupleDomain.withColumnDomains(supported));

        ConnectorExpression oldExpression = constraint.getExpression();
        Map<String, String> newRegexes = new HashMap<>(handle.regexes());
        Map<String, String> newPrefixes = new HashMap<>(handle.prefixes());
        Map<String, String> newMatchPhrasePrefixes = new HashMap<>(handle.matchPhrasePrefixes());
        List<ConnectorExpression> expressions = ConnectorExpressions.extractConjuncts(constraint.getExpression());
        List<ConnectorExpression> notHandledExpressions = new ArrayList<>();
        for (ConnectorExpression expression : expressions) {
            if (expression instanceof Call call) {
                if (isSupportedLikeCall(call)) {
                    List<ConnectorExpression> arguments = call.getArguments();
                    String variableName = ((Variable) arguments.get(0)).getName();
                    ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) constraint.getAssignments().get(variableName);
                    verifyNotNull(column, "No assignment for %s", variableName);
                    Object pattern = ((Constant) arguments.get(1)).getValue();
                    Optional<Slice> escape = Optional.empty();
                    if (arguments.size() == 3) {
                        escape = Optional.of((Slice) ((Constant) arguments.get(2)).getValue());
                    }

                    boolean exactLike = supportsLikePushdown(column);
                    boolean fullTextLike = !exactLike && column.predicateMappingSafe() && fullTextMode != FullTextPushdownMode.DISABLED && column.type() instanceof VarcharType;
                    if (pattern instanceof Slice slice && (exactLike || fullTextLike)) {
                        String predicateName = column.predicateName();
                        if (!newRegexes.containsKey(predicateName) && !newPrefixes.containsKey(predicateName) && !newMatchPhrasePrefixes.containsKey(predicateName)) {
                            Optional<String> prefix = likePrefix(slice, escape);
                            boolean pushed = true;
                            if (prefix.isPresent() && exactLike) {
                                // A pure prefix pattern (literal%) on a keyword field maps to a fast, exact prefix query
                                newPrefixes.put(predicateName, prefix.get());
                            }
                            else if (prefix.isPresent()) {
                                // On analyzed text a match_phrase_prefix keeps a multi-token prefix as a phrase, which a
                                // per-token prefix query cannot match
                                newMatchPhrasePrefixes.put(predicateName, prefix.get());
                            }
                            else if (exactLike || !patternSpansTokens(pattern)) {
                                // Exact keyword, or a single-token full-text pattern a per-token regexp can still match
                                newRegexes.put(predicateName, likeToRegexp(slice, escape));
                            }
                            else {
                                // A multi-token full-text contains pattern would match nothing per token; leave it to the engine
                                pushed = false;
                            }
                            // Exact (keyword) or UNSAFE full text is authoritative; SAFE full text keeps the exact residual
                            if (pushed && (exactLike || fullTextMode == FullTextPushdownMode.UNSAFE)) {
                                continue;
                            }
                        }
                    }
                }

                Optional<Map.Entry<ElasticsearchColumnHandle, String>> prefixPredicate = prefixFromCall(call, constraint);
                if (prefixPredicate.isPresent()) {
                    String predicateName = prefixPredicate.get().getKey().predicateName();
                    if (!newRegexes.containsKey(predicateName) && !newPrefixes.containsKey(predicateName)) {
                        newPrefixes.put(predicateName, prefixPredicate.get().getValue());
                        continue;
                    }
                }
            }
            notHandledExpressions.add(expression);
        }

        ConnectorExpression newExpression = ConnectorExpressions.and(notHandledExpressions);
        if (oldDomain.equals(newDomain) && oldExpression.equals(newExpression)
                && handle.regexes().equals(newRegexes) && handle.prefixes().equals(newPrefixes)
                && handle.matchPhrasePrefixes().equals(newMatchPhrasePrefixes)) {
            return Optional.empty();
        }

        handle = new ElasticsearchTableHandle(
                handle.type(),
                handle.schema(),
                handle.index(),
                newDomain,
                newRegexes,
                newPrefixes,
                newMatchPhrasePrefixes,
                handle.query(),
                handle.limit(),
                handle.sortOrder(),
                handle.columns(),
                handle.aggregation());

        return Optional.of(new ConstraintApplicationResult<>(handle, TupleDomain.withColumnDomains(unsupported), newExpression, false));
    }

    protected static boolean isSupportedLikeCall(Call call)
    {
        if (!LIKE_FUNCTION_NAME.equals(call.getFunctionName())) {
            return false;
        }

        List<ConnectorExpression> arguments = call.getArguments();
        if (arguments.size() < 2 || arguments.size() > 3) {
            return false;
        }

        if (!(arguments.get(0) instanceof Variable) || !(arguments.get(1) instanceof Constant)) {
            return false;
        }

        if (arguments.size() == 3) {
            return arguments.get(2) instanceof Constant;
        }

        return true;
    }

    private static boolean isFullTextCandidate(ElasticsearchColumnHandle column, Domain domain)
    {
        // An analyzed text column (not exact-match pushable) with only discrete values (= / IN) can be a full-text match
        return column.type() instanceof VarcharType && domain.getValues().isDiscreteSet();
    }

    /**
     * Recognizes a prefix predicate — {@code starts_with(col, 'x')} or {@code substr(col, 1, n) = 'x'} (with
     * {@code n} equal to the length of {@code 'x'}) — and returns the column plus the literal prefix. Both are exact
     * on a keyword field, so they are pushed as an Elasticsearch {@code prefix} query.
     */
    private static Optional<Map.Entry<ElasticsearchColumnHandle, String>> prefixFromCall(Call call, Constraint constraint)
    {
        List<ConnectorExpression> arguments = call.getArguments();
        if (STARTS_WITH_FUNCTION_NAME.equals(call.getFunctionName())
                && arguments.size() == 2
                && arguments.get(0) instanceof Variable variable
                && arguments.get(1) instanceof Constant constant
                && constant.getValue() instanceof Slice prefix) {
            return prefixColumn(variable, prefix, constraint);
        }
        if (EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName()) && arguments.size() == 2) {
            // substr(col, 1, n) = 'x' matches only when n equals the character length of 'x' (else it can never hold or is exact)
            for (int i = 0; i < 2; i++) {
                if (arguments.get(i) instanceof Call inner
                        && (SUBSTR_FUNCTION_NAME.equals(inner.getFunctionName()) || SUBSTRING_FUNCTION_NAME.equals(inner.getFunctionName()))
                        && inner.getArguments().size() == 3
                        && inner.getArguments().get(0) instanceof Variable variable
                        && inner.getArguments().get(1) instanceof Constant start && start.getValue() instanceof Long from && from == 1L
                        && inner.getArguments().get(2) instanceof Constant length && length.getValue() instanceof Long count
                        && arguments.get(1 - i) instanceof Constant constant && constant.getValue() instanceof Slice prefix
                        && count == countCodePoints(prefix)) {
                    return prefixColumn(variable, prefix, constraint);
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Map.Entry<ElasticsearchColumnHandle, String>> prefixColumn(Variable variable, Slice prefix, Constraint constraint)
    {
        ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) constraint.getAssignments().get(variable.getName());
        // Only exact-match (keyword or text-with-keyword) columns can honor a prefix query
        if (column == null || !supportsLikePushdown(column)) {
            return Optional.empty();
        }
        return Optional.of(Map.entry(column, prefix.toStringUtf8()));
    }

    protected static Optional<String> likePrefix(Slice pattern, Optional<Slice> escape)
    {
        Optional<Character> escapeChar = escape.map(ElasticsearchMetadata::getEscapeChar);
        StringBuilder prefix = new StringBuilder();
        boolean escaped = false;
        int position = 0;
        while (position < pattern.length()) {
            int currentChar = getCodePointAt(pattern, position);
            position += lengthOfCodePoint(currentChar);
            checkEscape(!escaped || currentChar == '%' || currentChar == '_' || currentChar == escapeChar.get());
            if (!escaped && escapeChar.isPresent() && currentChar == escapeChar.get()) {
                escaped = true;
            }
            else {
                if (!escaped && currentChar == '%') {
                    // A literal prefix followed by a single trailing '%' is a prefix match; a '%' elsewhere is not
                    if (position == pattern.length()) {
                        return Optional.of(prefix.toString());
                    }
                    return Optional.empty();
                }
                if (!escaped && currentChar == '_') {
                    // '_' matches exactly one character, which a prefix query cannot express
                    return Optional.empty();
                }
                prefix.appendCodePoint(currentChar);
                escaped = false;
            }
        }

        // No trailing '%': the pattern is an exact match, left to regexp (equality is normally a domain predicate)
        checkEscape(!escaped);
        return Optional.empty();
    }

    protected static String likeToRegexp(Slice pattern, Optional<Slice> escape)
    {
        Optional<Character> escapeChar = escape.map(ElasticsearchMetadata::getEscapeChar);
        StringBuilder regex = new StringBuilder();
        boolean escaped = false;
        int position = 0;
        while (position < pattern.length()) {
            int currentChar = getCodePointAt(pattern, position);
            position += lengthOfCodePoint(currentChar);
            checkEscape(!escaped || currentChar == '%' || currentChar == '_' || currentChar == escapeChar.get());
            if (!escaped && escapeChar.isPresent() && currentChar == escapeChar.get()) {
                escaped = true;
            }
            else {
                switch (currentChar) {
                    case '%' -> {
                        regex.append(escaped ? "%" : ".*");
                        escaped = false;
                    }
                    case '_' -> {
                        regex.append(escaped ? "_" : ".");
                        escaped = false;
                    }
                    case '\\' -> {
                        regex.append("\\\\");
                        escaped = false;
                    }
                    default -> {
                        // escape special regex characters
                        if (REGEXP_RESERVED_CHARACTERS.contains(currentChar)) {
                            regex.append('\\');
                        }

                        regex.appendCodePoint(currentChar);
                        escaped = false;
                    }
                }
            }
        }

        checkEscape(!escaped);
        return regex.toString();
    }

    private static void checkEscape(boolean condition)
    {
        if (!condition) {
            throw new TrinoException(INVALID_FUNCTION_ARGUMENT, "Escape character must be followed by '%', '_' or the escape character itself");
        }
    }

    private static char getEscapeChar(Slice escape)
    {
        String escapeString = escape.toStringUtf8();
        if (escapeString.length() == 1) {
            return escapeString.charAt(0);
        }
        throw new TrinoException(INVALID_FUNCTION_ARGUMENT, "Escape string must be a single character");
    }

    private static boolean isPassthroughQuery(ElasticsearchTableHandle table)
    {
        return table.type().equals(QUERY);
    }

    @Override
    public Optional<ProjectionApplicationResult<ConnectorTableHandle>> applyProjection(
            ConnectorSession session,
            ConnectorTableHandle handle,
            List<ConnectorExpression> projections,
            Map<String, ColumnHandle> assignments)
    {
        if (projections.stream().anyMatch(expression -> expression instanceof Call && !isSupportedIntegerWidening(expression))
                && !isPassthroughQuery((ElasticsearchTableHandle) handle)
                && ((ElasticsearchTableHandle) handle).aggregation().isEmpty()) {
            Optional<ProjectionApplicationResult<ConnectorTableHandle>> temporalBuckets = applyTemporalBucketProjection(session, (ElasticsearchTableHandle) handle, projections, assignments);
            if (temporalBuckets.isPresent()) {
                return temporalBuckets;
            }
            if (isScalarScriptPushdownEnabled(session)) {
                Optional<ProjectionApplicationResult<ConnectorTableHandle>> expressions = applyExpressionProjection(session, (ElasticsearchTableHandle) handle, projections, assignments);
                if (expressions.isPresent()) {
                    return expressions;
                }
            }
        }

        // Create projected column representations for supported sub expressions. Simple column references and chain of
        // dereferences on a variable are supported right now.
        Set<ConnectorExpression> projectedExpressions = projections.stream()
                .flatMap(expression -> isSupportedIntegerWidening(expression) && !isInferredProjection(expression, assignments)
                        ? Stream.of(expression)
                        : extractSupportedProjectedColumns(expression, ElasticsearchMetadata::isSupportedForPushdown).stream())
                .collect(toImmutableSet());

        Map<ConnectorExpression, ProjectedColumnRepresentation> columnProjections = projectedExpressions.stream()
                .collect(toImmutableMap(identity(), expression -> ApplyProjectionUtil.createProjectedColumnRepresentation(projectionInput(expression))));

        ElasticsearchTableHandle elasticsearchTableHandle = (ElasticsearchTableHandle) handle;

        // all references are simple variables
        if (projectedExpressions.stream().noneMatch(ElasticsearchMetadata::isSupportedIntegerWidening)
                && columnProjections.values().stream().allMatch(ProjectedColumnRepresentation::isVariable)) {
            Set<ElasticsearchColumnHandle> projectedColumns = assignments.values().stream()
                    .map(ElasticsearchColumnHandle.class::cast)
                    .collect(toImmutableSet());
            if (elasticsearchTableHandle.columns().equals(projectedColumns)) {
                return Optional.empty();
            }
            List<Assignment> assignmentsList = assignments.entrySet().stream()
                    .map(assignment -> new Assignment(
                            assignment.getKey(),
                            assignment.getValue(),
                            ((ElasticsearchColumnHandle) assignment.getValue()).type()))
                    .collect(toImmutableList());

            return Optional.of(new ProjectionApplicationResult<>(
                    elasticsearchTableHandle.withColumns(projectedColumns),
                    projections,
                    assignmentsList,
                    false));
        }

        Map<String, Assignment> newAssignments = new HashMap<>();
        ImmutableMap.Builder<ConnectorExpression, Variable> newVariablesBuilder = ImmutableMap.builder();
        ImmutableSet.Builder<ElasticsearchColumnHandle> columns = ImmutableSet.builder();

        for (Entry<ConnectorExpression, ProjectedColumnRepresentation> entry : columnProjections.entrySet()) {
            ConnectorExpression expression = entry.getKey();
            ProjectedColumnRepresentation projectedColumn = entry.getValue();

            ElasticsearchColumnHandle baseColumnHandle = (ElasticsearchColumnHandle) assignments.get(projectedColumn.getVariable().getName());
            ElasticsearchColumnHandle projectedColumnHandle = projectColumn(baseColumnHandle, projectedColumn.getDereferenceIndices(), projectionInput(expression).getType());
            String projectedColumnName = projectedColumnHandle.name();
            if (isSupportedIntegerWidening(expression)) {
                // AVG over narrow integers is resolved by the engine as AVG(CAST(column AS BIGINT)).
                // This cast is lossless and can be decoded directly while preserving the mapping proof.
                projectedColumnHandle = new ElasticsearchColumnHandle(
                        projectedColumnHandle.path(),
                        BIGINT,
                        projectedColumnHandle.elasticsearchType(),
                        new BigintDecoder.Descriptor(projectedColumnHandle.name()),
                        projectedColumnHandle.supportsPredicates(),
                        projectedColumnHandle.supportsQueryShapes(),
                        projectedColumnHandle.predicateMappingSafe(),
                        projectedColumnHandle.inferred());
                projectedColumnName += "$bigint";
            }
            while (newAssignments.containsKey(projectedColumnName)
                    && !newAssignments.get(projectedColumnName).getColumn().equals(projectedColumnHandle)) {
                projectedColumnName = "_" + projectedColumnName;
            }

            Variable projectedColumnVariable = new Variable(projectedColumnName, expression.getType());
            Assignment newAssignment = new Assignment(projectedColumnName, projectedColumnHandle, expression.getType());
            newAssignments.putIfAbsent(projectedColumnName, newAssignment);

            newVariablesBuilder.put(expression, projectedColumnVariable);
            columns.add(projectedColumnHandle);
        }

        // Modify projections to refer to new variables
        Map<ConnectorExpression, Variable> newVariables = newVariablesBuilder.buildOrThrow();
        List<ConnectorExpression> newProjections = projections.stream()
                .map(expression -> replaceWithNewVariables(expression, newVariables))
                .collect(toImmutableList());

        List<Assignment> outputAssignments = newAssignments.values().stream().collect(toImmutableList());
        return Optional.of(new ProjectionApplicationResult<>(
                elasticsearchTableHandle.withColumns(columns.build()),
                newProjections,
                outputAssignments,
                false));
    }

    private static Optional<ProjectionApplicationResult<ConnectorTableHandle>> applyTemporalBucketProjection(
            ConnectorSession session,
            ElasticsearchTableHandle table,
            List<ConnectorExpression> projections,
            Map<String, ColumnHandle> assignments)
    {
        Map<String, ColumnHandle> outputColumns = new LinkedHashMap<>(assignments);
        List<ConnectorExpression> output = new ArrayList<>();
        boolean changed = false;
        for (ConnectorExpression expression : projections) {
            Optional<ElasticsearchTemporalBucket> matched = ElasticsearchTemporalBucketTranslator.matchBucket(session, expression, assignments);
            if (matched.isEmpty()) {
                output.add(expression);
                continue;
            }
            ElasticsearchTemporalBucket bucket = matched.orElseThrow();
            Optional<ElasticsearchTemporalBucketTranslator.ExtractedTimestamp> extracted = switch (expression) {
                case Call call when call.getFunctionName().getName().equals("date_trunc") -> ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, call.getArguments().get(1), assignments, false);
                case Call call when call.getFunctionName().getName().equals("date") || call.getFunctionName().equals(CAST_FUNCTION_NAME) -> ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, call.getArguments().get(0), assignments, false);
                case Call call -> ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, ((Call) ((Call) call.getArguments().get(2)).getArguments().get(1)).getArguments().get(2), assignments, false);
                default -> Optional.empty();
            };
            if (extracted.isEmpty()) {
                output.add(expression);
                continue;
            }
            ElasticsearchColumnHandle baseColumn = extracted.orElseThrow().column();
            String name = bucket.syntheticName();
            var descriptor = new TemporalBucketDecoder.Descriptor(bucket, baseColumn.decoderDescriptor());
            ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                    List.of(name),
                    bucket.outputType(),
                    new PrimitiveType("_temporal_bucket"),
                    descriptor,
                    false,
                    false,
                    false);
            if ((outputColumns.containsKey(name) && !outputColumns.get(name).equals(column))
                    || assignments.values().stream().map(ElasticsearchColumnHandle.class::cast).anyMatch(input -> input.remoteName().equals(name) && !input.equals(column))) {
                output.add(expression);
                continue;
            }
            outputColumns.put(name, column);
            output.add(new Variable(name, bucket.outputType()));
            changed = true;
        }
        if (!changed) {
            return Optional.empty();
        }
        Set<String> needed = output.stream().flatMap(expression -> ConnectorExpressions.extractVariables(expression).stream()).map(Variable::getName).collect(toImmutableSet());
        List<Assignment> resultAssignments = outputColumns.entrySet().stream()
                .filter(entry -> needed.contains(entry.getKey()))
                .map(entry -> new Assignment(entry.getKey(), entry.getValue(), ((ElasticsearchColumnHandle) entry.getValue()).type()))
                .toList();
        Set<ElasticsearchColumnHandle> columns = resultAssignments.stream().map(assignment -> (ElasticsearchColumnHandle) assignment.getColumn()).collect(toImmutableSet());
        return Optional.of(new ProjectionApplicationResult<>(table.withColumns(columns), output, resultAssignments, false));
    }

    private static Optional<ProjectionApplicationResult<ConnectorTableHandle>> applyExpressionProjection(
            ConnectorSession session,
            ElasticsearchTableHandle table,
            List<ConnectorExpression> projections,
            Map<String, ColumnHandle> assignments)
    {
        Map<String, ColumnHandle> outputColumns = new LinkedHashMap<>(assignments);
        List<ConnectorExpression> output = new ArrayList<>();
        boolean changed = false;
        for (ConnectorExpression expression : projections) {
            Map<Variable, ElasticsearchColumnHandle> inputs = new LinkedHashMap<>();
            boolean valid = expression instanceof Call && !isSupportedIntegerWidening(expression);
            for (Variable variable : ConnectorExpressions.extractVariables(expression)) {
                if (!(assignments.get(variable.getName()) instanceof ElasticsearchColumnHandle column)
                        || column.decoderDescriptor() instanceof ExpressionDecoder.Descriptor
                        || column.decoderDescriptor() instanceof TemporalBucketDecoder.Descriptor) {
                    valid = false;
                    break;
                }
                inputs.put(variable, column);
            }
            Optional<ElasticsearchExpressionScriptTranslator.Projection> compiled = valid
                    ? ElasticsearchExpressionScriptTranslator.translateProjection(expression, inputs, ElasticsearchPredicateCompositionPolicy.DEFAULT, session.getTimeZoneKey())
                    : Optional.empty();
            if (compiled.isEmpty()) {
                output.add(expression);
                continue;
            }
            var projection = compiled.orElseThrow();
            String name = "__trino_expr_" + Hashing.sha256().hashString(projection.source() + projection.type() + projection.constantZone().orElse("") + new TreeMap<>(projection.parameters()), UTF_8);
            Type type = projection.type();
            DecoderDescriptor decoder;
            if (type.equals(TINYINT)) {
                decoder = new TinyintDecoder.Descriptor(name);
            }
            else if (type.equals(SMALLINT)) {
                decoder = new SmallintDecoder.Descriptor(name);
            }
            else if (type.equals(INTEGER)) {
                decoder = new IntegerDecoder.Descriptor(name);
            }
            else if (type.equals(BIGINT)) {
                decoder = new BigintDecoder.Descriptor(name);
            }
            else if (type.equals(REAL)) {
                decoder = new RealDecoder.Descriptor(name);
            }
            else if (type.equals(DOUBLE)) {
                decoder = new DoubleDecoder.Descriptor(name);
            }
            else if (type.equals(BOOLEAN)) {
                decoder = new BooleanDecoder.Descriptor(name);
            }
            else if (type.equals(DATE)) {
                decoder = new DateDecoder.Descriptor(name);
            }
            else if (type.equals(TIMESTAMP_MILLIS)) {
                decoder = new TimestampDecoder.Descriptor(name);
            }
            else if (type.equals(TIMESTAMP_TZ_MILLIS)) {
                decoder = new TimestampWithTimeZoneDecoder.Descriptor(name, projection.constantZone().orElseThrow());
            }
            else {
                decoder = new VarcharDecoder.Descriptor(name);
            }
            var descriptor = new ExpressionDecoder.Descriptor(name, projection.runtimeType(), projection.source(), projection.parameters(), decoder);
            ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(List.of(name), type, new PrimitiveType(projection.runtimeType()), descriptor, false, false, false);
            if ((outputColumns.containsKey(name) && !outputColumns.get(name).equals(column))
                    || assignments.values().stream().map(ElasticsearchColumnHandle.class::cast).anyMatch(input -> input.remoteName().equals(name))) {
                output.add(expression);
                continue;
            }
            outputColumns.put(name, column);
            output.add(new Variable(name, type));
            changed = true;
        }
        if (!changed) {
            return Optional.empty();
        }
        Set<String> needed = output.stream().flatMap(expression -> ConnectorExpressions.extractVariables(expression).stream()).map(Variable::getName).collect(toImmutableSet());
        List<Assignment> resultAssignments = outputColumns.entrySet().stream().filter(entry -> needed.contains(entry.getKey()))
                .map(entry -> new Assignment(entry.getKey(), entry.getValue(), ((ElasticsearchColumnHandle) entry.getValue()).type())).toList();
        Set<ElasticsearchColumnHandle> columns = resultAssignments.stream().map(assignment -> (ElasticsearchColumnHandle) assignment.getColumn()).collect(toImmutableSet());
        return Optional.of(new ProjectionApplicationResult<>(table.withColumns(columns), output, resultAssignments, false));
    }

    private static ConnectorExpression projectionInput(ConnectorExpression expression)
    {
        return isSupportedIntegerWidening(expression) ? ((Call) expression).getArguments().getFirst() : expression;
    }

    private static boolean isInferredProjection(ConnectorExpression expression, Map<String, ColumnHandle> assignments)
    {
        ProjectedColumnRepresentation input = ApplyProjectionUtil.createProjectedColumnRepresentation(projectionInput(expression));
        return assignments.get(input.getVariable().getName()) instanceof ElasticsearchColumnHandle column && column.inferred();
    }

    private static boolean isSupportedIntegerWidening(ConnectorExpression expression)
    {
        if (!(expression instanceof Call call) || !call.getFunctionName().equals(CAST_FUNCTION_NAME)
                || !call.getType().equals(BIGINT) || call.getArguments().size() != 1) {
            return false;
        }
        ConnectorExpression input = call.getArguments().getFirst();
        Type type = input.getType();
        return (type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER))
                && extractSupportedProjectedColumns(input, ElasticsearchMetadata::isSupportedForPushdown).equals(List.of(input));
    }

    private static boolean isSupportedForPushdown(ConnectorExpression connectorExpression)
    {
        if (connectorExpression instanceof Variable) {
            return true;
        }
        if (connectorExpression instanceof FieldDereference fieldDereference) {
            RowType rowType = (RowType) fieldDereference.getTarget().getType();
            RowType.Field field = rowType.getFields().get(fieldDereference.getField());
            return field.getName().isPresent();
        }
        return false;
    }

    private static ElasticsearchColumnHandle projectColumn(ElasticsearchColumnHandle baseColumn, List<Integer> indices, Type projectedColumnType)
    {
        if (indices.isEmpty()) {
            return baseColumn;
        }
        ImmutableList.Builder<String> path = ImmutableList.builder();
        path.addAll(baseColumn.path());

        DecoderDescriptor decoderDescriptor = baseColumn.decoderDescriptor();
        IndexMetadata.Type elasticsearchType = baseColumn.elasticsearchType();
        Type type = baseColumn.type();
        boolean supportsQueryShapes = baseColumn.supportsQueryShapes();
        boolean predicateMappingSafe = baseColumn.predicateMappingSafe();
        boolean inferred = baseColumn.inferred();

        for (int index : indices) {
            verify(type instanceof RowType, "type should be Row type");
            RowType rowType = (RowType) type;
            RowType.Field field = rowType.getFields().get(index);
            path.add(field.getName()
                    .orElseThrow(() -> new TrinoException(NOT_SUPPORTED, "ROW type does not have field name declared: " + rowType)));
            type = field.getType();

            verify(decoderDescriptor instanceof RowDecoder.Descriptor, "decoderDescriptor should be RowDecoder.Descriptor type");
            decoderDescriptor = ((RowDecoder.Descriptor) decoderDescriptor).getFields().get(index).getDescriptor();
            IndexMetadata.Field mappingField = ((IndexMetadata.ObjectType) elasticsearchType).fields().stream()
                    .filter(candidate -> candidate.name().equals(field.getName().orElseThrow()))
                    .findFirst().orElseThrow();
            supportsQueryShapes &= mappingField.supportsQueryShapes();
            predicateMappingSafe &= mappingField.predicateMappingSafe();
            inferred = hasInferredField(mappingField);
            elasticsearchType = mappingField.type();
        }

        return new ElasticsearchColumnHandle(
                path.build(),
                projectedColumnType,
                elasticsearchType,
                decoderDescriptor,
                supportsPredicates(elasticsearchType, projectedColumnType, decoderDescriptor),
                supportsQueryShapes,
                predicateMappingSafe,
                inferred);
    }

    @Override
    public Optional<TableFunctionApplicationResult<ConnectorTableHandle>> applyTableFunction(ConnectorSession session, ConnectorTableFunctionHandle handle)
    {
        if (!(handle instanceof RawQueryFunctionHandle rawQueryFunctionHandle)) {
            return Optional.empty();
        }

        ConnectorTableHandle tableHandle = rawQueryFunctionHandle.getTableHandle();
        List<ColumnHandle> columnHandles = ImmutableList.copyOf(getColumnHandles(session, tableHandle).values());
        return Optional.of(new TableFunctionApplicationResult<>(tableHandle, columnHandles));
    }

    private static boolean supportsPredicates(IndexMetadata.Type type, Type trinoType, DecoderDescriptor decoderDescriptor)
    {
        return supportsPredicates(type, trinoType)
                || (type instanceof ScaledFloatType
                && decoderDescriptor instanceof InferredValueDecoder.Descriptor inferred
                && inferred.scalarMode().usesDocValues());
    }

    private static boolean supportsPredicates(IndexMetadata.Type type, Type trinoType)
    {
        return switch (trinoType) {
            case TimestampType _, BooleanType _, TinyintType _, SmallintType _, IntegerType _, BigintType _, RealType _ -> true;
            case DoubleType _ -> !(type instanceof ScaledFloatType);
            case VarcharType _ when type instanceof PrimitiveType primitiveType && (primitiveType.name().toLowerCase(ENGLISH).equals("keyword") || primitiveType.keyword().isPresent()) -> true;
            default -> false;
        };
    }

    private static boolean patternSpansTokens(Object pattern)
    {
        // Whitespace in a LIKE pattern almost always crosses an analyzer token boundary, where a per-token
        // prefix/regexp query cannot match; used to keep full-text LIKE pushdown from silently dropping rows
        return pattern instanceof Slice slice && slice.toStringUtf8().codePoints().anyMatch(Character::isWhitespace);
    }

    private static boolean supportsLikePushdown(ElasticsearchColumnHandle column)
    {
        return column.supportsPredicates()
                && column.elasticsearchType() instanceof PrimitiveType primitiveType
                && primitiveType.supportsPatternQueries()
                && (primitiveType.name().toLowerCase(ENGLISH).equals("keyword") || primitiveType.keyword().isPresent());
    }

    private record InternalTableMetadata(SchemaTableName tableName, List<ColumnMetadata> columnMetadata, Map<String, ColumnHandle> columnHandles) {}

    private record TypeAndDecoder(Type type, DecoderDescriptor decoderDescriptor) {}
}
