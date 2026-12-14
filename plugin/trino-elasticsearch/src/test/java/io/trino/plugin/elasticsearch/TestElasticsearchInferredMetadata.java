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
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.sun.net.httpserver.HttpServer;
import io.airlift.json.JsonCodecFactory;
import io.airlift.json.JsonMapperProvider;
import io.trino.plugin.base.TypeDeserializer;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.spi.Page;
import io.trino.spi.TrinoException;
import io.trino.spi.block.ArrayBlock;
import io.trino.spi.block.RowBlock;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FieldDereference;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.Range;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.predicate.ValueSet;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_INVALID_METADATA;
import static io.trino.spi.StandardErrorCode.TYPE_MISMATCH;
import static io.trino.spi.expression.Constant.TRUE;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static io.trino.type.InternalTypeManager.TESTING_TYPE_MANAGER;
import static java.lang.Math.toIntExact;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class TestElasticsearchInferredMetadata
{
    private static final JsonMapper JSON = new JsonMapperProvider().get();
    private static final String PROPERTIES =
            """
            "properties":{
              "users":{"type":"object","properties":{
                "city":{"type":"keyword"},
                "license_plate":{"type":"keyword"},
                "name":{"type":"keyword"}}},
              "flag":{"type":"keyword"},
              "age":{"type":"long"},
              "empty_age":{"type":"long"},
              "address":{"properties":{"updated":{"type":"date"}}},
              "ignored_age":{"type":"long","ignore_malformed":true},
              "local":{"type":"keyword","index":false},
              "alias_age":{"type":"long","doc_values":false},
              "published":{"type":"boolean"},
              "boolean_source":{"type":"boolean","doc_values":false},
              "occurred":{"type":"date","format":"yyyy/MM/dd HH:mm:ss||epoch_second"},
              "price":{"type":"scaled_float","scaling_factor":100},
              "ratio":{"type":"float"},
              "half_ratio":{"type":"half_float"}
            }
            """;
    private static final String EXPLICIT_META =
            """
            "_meta":{"trino":{
              "users":{"isArray":false,"city":{"isArray":false},"license_plate":{"isArray":false},"name":{"isArray":false}},
              "flag":{"isArray":false},
              "age":{"isArray":false},
              "empty_age":{"isArray":false},
              "address":{"isArray":false,"updated":{"isArray":false}},
              "ignored_age":{"isArray":false},
              "local":{"isArray":false},
              "alias_age":{"isArray":false},
              "published":{"isArray":false},
              "boolean_source":{"isArray":false},
              "occurred":{"isArray":false},
              "price":{"isArray":false},
              "ratio":{"isArray":false},
              "half_ratio":{"isArray":false}
            }}, \
            """;

    @Test
    void testLazySamplingMappingRefreshAndRead()
            throws Exception
    {
        try (Server server = new Server(true)) {
            assertThat(server.samples).isEmpty();

            server.metadata.beginQuery(server.session);
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            assertThat(server.samples).hasSize(2);
            assertThat(server.samples).allSatisfy(request -> assertThat(request.path("size").asInt()).isEqualTo(3));
            assertThat(server.samples.get(0).at("/query/match_all").isObject()).isTrue();
            assertThat(server.samples.get(1).at("/query/exists/field").asText()).isEqualTo("users.license_plate");
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle users = (ElasticsearchColumnHandle) columns.get("users");
            ElasticsearchColumnHandle flag = (ElasticsearchColumnHandle) columns.get("flag");
            assertThat(users.type()).isEqualTo(new ArrayType(RowType.rowType(
                    RowType.field("city", VARCHAR),
                    RowType.field("license_plate", new ArrayType(new ArrayType(VARCHAR))),
                    RowType.field("name", VARCHAR))));
            assertThat(flag.supportsPredicates()).isTrue();
            assertThat(users.inferred()).isTrue();

            var mapper = new JsonMapperProvider().get();
            mapper.registerModule(new SimpleModule().addDeserializer(Type.class, new TypeDeserializer(TESTING_TYPE_MANAGER)));
            var codec = new JsonCodecFactory(mapper).jsonCodec(ElasticsearchColumnHandle.class);
            assertThat(codec.fromJson(codec.toJson(users))).isEqualTo(users);
            assertThat(server.readDocuments(table, List.of(users, flag))).satisfies(page -> {
                assertThat(page.getPositionCount()).isEqualTo(1);
                RowBlock row = (RowBlock) ((ArrayBlock) page.getBlock(0)).getArray(0);
                assertThat(VARCHAR.getSlice(row.getFieldBlock(0), 0).toStringUtf8()).isEqualTo("[\"Huế\"]");
                assertThat(VARCHAR.getSlice(page.getBlock(1), 0).toStringUtf8()).isEqualTo("true");
            });
            server.drift.set(true);
            TrinoException failure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(users)));
            assertThat(failure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(failure).hasMessageContainingAll("events", "document '4'", "users.name", "ARRAY", "_meta.trino");

            server.explicit.set(true);
            assertThat(server.metadata.getColumnHandles(server.session, table).get("users")).isEqualTo(users);
            server.metadata.cleanupQuery(server.session);

            ElasticsearchColumnHandle explicit = (ElasticsearchColumnHandle) server.metadata.getColumnHandles(server.session, table).get("users");
            assertThat(explicit.inferred()).isFalse();
            assertThat(explicit.type().getDisplayName()).startsWith("row(");
            assertThat(server.samples).hasSize(2);
        }
    }

    @Test
    void testMappedScalarsUseIndexedValuesAndPushRange()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle age = (ElasticsearchColumnHandle) columns.get("age");
            ElasticsearchColumnHandle ignored = (ElasticsearchColumnHandle) columns.get("ignored_age");
            ElasticsearchColumnHandle empty = (ElasticsearchColumnHandle) columns.get("empty_age");
            ElasticsearchColumnHandle address = (ElasticsearchColumnHandle) columns.get("address");
            assertThat(age.type()).isEqualTo(BIGINT);
            assertThat(age.inferred()).isTrue();
            assertThat(age.supportsPredicates()).isTrue();
            assertThat(ignored.supportsPredicates()).isTrue();
            assertThat(((ElasticsearchColumnHandle) columns.get("local")).supportsPredicates()).isFalse();
            assertThat(((ElasticsearchColumnHandle) columns.get("alias_age")).supportsPredicates()).isFalse();

            Domain range = Domain.create(ValueSet.ofRanges(Range.greaterThan(BIGINT, 1L)), false);
            var filtered = server.metadata.applyFilter(
                    server.session,
                    table,
                    new Constraint(TupleDomain.withColumnDomains(Map.of(age, range)))).orElseThrow();
            assertThat(filtered.getRemainingFilter().isAll()).isTrue();

            assertThat(server.readDocuments((ElasticsearchTableHandle) filtered.getHandle(), List.of(age, ignored, empty, address))).satisfies(page -> {
                assertThat(BIGINT.getLong(page.getBlock(0), 0)).isEqualTo(2);
                assertThat(page.getBlock(1).isNull(0)).isTrue();
                assertThat(page.getBlock(2).isNull(0)).isTrue();
                RowBlock addressRow = (RowBlock) page.getBlock(3);
                assertThat(TIMESTAMP_MILLIS.getLong(addressRow.getFieldBlock(0), 0)).isEqualTo(3_600_000_000L);
            });
            assertThat(server.scanRequests.getLast().path("docvalue_fields").toString())
                    .isEqualTo("[\"age\",\"ignored_age\",\"empty_age\",{\"field\":\"address.updated\",\"format\":\"epoch_millis\"}]");
            assertThat(server.scanRequests.getLast().path("query").toString()).contains("\"range\"", "\"age\"");

            server.scalarDrift.set(true);
            TrinoException failure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(age)));
            assertThat(failure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(failure).hasMessageContainingAll("events", "document '4'", "age", "ARRAY", "_meta.trino");
        }
    }

    @Test
    void testBooleanAndFormattedDateUseMappedSemantics()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            var columns = server.metadata.getColumnHandles(server.session, table);
            var published = (ElasticsearchColumnHandle) columns.get("published");
            var source = (ElasticsearchColumnHandle) columns.get("boolean_source");
            var occurred = (ElasticsearchColumnHandle) columns.get("occurred");
            assertThat(published.type()).isEqualTo(BOOLEAN);
            assertThat(source.type()).isEqualTo(BOOLEAN);
            assertThat(occurred.type()).isEqualTo(TIMESTAMP_MILLIS);

            var filter = server.metadata.applyFilter(server.session, table,
                    new Constraint(TupleDomain.withColumnDomains(Map.of(
                            published, Domain.singleValue(BOOLEAN, true),
                            source, Domain.singleValue(BOOLEAN, false),
                            occurred, Domain.singleValue(TIMESTAMP_MILLIS, 1735689600000000L))))).orElseThrow();
            assertThat(filter.getRemainingFilter().isAll()).isTrue();
            var page = server.readDocuments((ElasticsearchTableHandle) filter.getHandle(), List.of(published, source, occurred));
            assertThat(BOOLEAN.getBoolean(page.getBlock(0), 0)).isTrue();
            assertThat(BOOLEAN.getBoolean(page.getBlock(1), 0)).isFalse();
            assertThat(TIMESTAMP_MILLIS.getLong(page.getBlock(2), 0)).isEqualTo(1735689600000000L);
            var request = server.scanRequests.getLast();
            assertThat(request.path("docvalue_fields").toString()).isEqualTo(
                    """
                    ["published",{"field":"occurred","format":"epoch_millis"}]""");
            assertThat(request.path("query").toString()).contains(
                    """
                    "term":{"published":true}""",
                    """
                    "term":{"boolean_source":false}""",
                    """
                    "occurred":{"gte":"1735689600000","lte":"1735689600000","format":"epoch_millis"}""");
        }
    }

    @Test
    void testMappedFloatingPointReadAndNativeRange()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            var columns = server.metadata.getColumnHandles(server.session, table);
            var price = (ElasticsearchColumnHandle) columns.get("price");
            var ratio = (ElasticsearchColumnHandle) columns.get("ratio");
            var halfRatio = (ElasticsearchColumnHandle) columns.get("half_ratio");
            assertThat(price.type()).isEqualTo(DOUBLE);
            assertThat(ratio.type()).isEqualTo(REAL);
            assertThat(halfRatio.type()).isEqualTo(DOUBLE);
            var filter = server.metadata.applyFilter(
                    server.session,
                    table,
                    new Constraint(TupleDomain.withColumnDomains(Map.of(
                            price, Domain.singleValue(DOUBLE, 2.34),
                            ratio, Domain.singleValue(REAL, (long) Float.floatToRawIntBits(0.1f)))))).orElseThrow();
            assertThat(filter.getRemainingFilter().isAll()).isTrue();
            var page = server.readDocuments((ElasticsearchTableHandle) filter.getHandle(), List.of(price, ratio, halfRatio));
            assertThat(DOUBLE.getDouble(page.getBlock(0), 0)).isEqualTo(2.34);
            assertThat(Float.intBitsToFloat(toIntExact(REAL.getLong(page.getBlock(1), 0)))).isEqualTo(0.1f);
            assertThat(DOUBLE.getDouble(page.getBlock(2), 0)).isEqualTo((double) Float.float16ToFloat(Float.floatToFloat16(0.1f)));
            var request = server.scanRequests.getLast();
            assertThat(request.path("query").toString()).contains(
                    """
                    "price":{"gte":2.335,"lte":2.345}""",
                    """
                    "term":{"ratio":0.1}""");
        }
    }

    @Test
    void testBatchedMsearchSamplingAndKeywordStatistics()
            throws Exception
    {
        try (Server server = new Server(true)) {
            server.metadata.beginQuery(server.session);
            try {
                var sparseTable = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "sparse"), Optional.empty(), Optional.empty());
                var columns = server.metadata.getColumnHandles(server.session, sparseTable);
                var b = (ElasticsearchColumnHandle) columns.get("b");
                assertThat(((ElasticsearchColumnHandle) columns.get("a")).type()).isEqualTo(BIGINT);
                assertThat(b.type()).isEqualTo(VARCHAR);
                assertThat(server.msearchQueries).containsExactly("max_concurrent_searches=2");
                assertThat(server.msearchBodies)
                        .singleElement()
                        .satisfies(body -> assertThat(body).contains("{\"allow_partial_search_results\":false}\n"));

                var filtered = server.metadata.applyFilter(
                        server.session,
                        sparseTable,
                        new Constraint(TupleDomain.withColumnDomains(Map.of(b, Domain.singleValue(VARCHAR, utf8Slice("ok")))))).orElseThrow();
                var stats = server.metadata.getTableStatistics(server.session, filtered.getHandle());
                assertThat(stats.getColumnStatistics()).containsKey(b);
            }
            finally {
                server.metadata.cleanupQuery(server.session);
            }

            server.msearchFail.set(true);
            TrinoException failure = catchThrowableOfType(TrinoException.class, () -> server.client.getIndexMetadata("sparse_fail"));
            assertThat(failure.getErrorCode()).isEqualTo(ELASTICSEARCH_INVALID_METADATA.toErrorCode());
        }
    }

    @Test
    void testExplicitAndDisabledInferenceSkipSampling()
            throws Exception
    {
        try (Server server = new Server(false)) {
            assertThat(server.client.getIndexMetadata("events").schema().fields().getFirst().inferredMapping()).isEmpty();
            assertThat(server.samples).isEmpty();
        }
        try (Server server = new Server(true)) {
            server.explicit.set(true);
            assertThat(server.client.getIndexMetadata("events").schema().fields().getFirst().inferredMapping()).isEmpty();
            assertThat(server.samples).isEmpty();
        }
    }

    @Test
    void testEmptyAndFailedIndexSamplesAreIsolated()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var empty = server.client.getIndexMetadata("empty").schema().fields().getFirst();
            assertThat(empty.asRawJson()).isFalse();
            assertThat(empty.inferredMapping()).isEmpty();
            server.populated.set(true);
            var populated = server.client.getIndexMetadata("empty").schema().fields().getFirst();
            assertThat(populated.isArray()).isTrue();
            assertThat(populated.inferredMapping()).isPresent();
            TrinoException failure = catchThrowableOfType(TrinoException.class, () -> server.client.getIndexMetadata("failed"));
            assertThat(failure.getErrorCode()).isEqualTo(ELASTICSEARCH_INVALID_METADATA.toErrorCode());
            assertThat(server.client.getIndexMetadata("events").schema().fields().getFirst().isArray()).isTrue();
            assertThat(server.samples).hasSize(2);
        }
    }

    @Test
    void testInvalidExplicitMetadataFallsBackToInference()
            throws Exception
    {
        for (String meta : List.of(
                "\"_meta\":{\"trino\":{}}, ",
                "\"_meta\":{\"trino\":{\"\":{\"isArray\":true},\"age\":{\"isArray\":\"yes\"}}}, ",
                "\"_meta\":{\"presto\":{\"meta\":{\"actor_id\":{\"type\":\"text\",\"fields\":{\"keyword\":{\"type\":\"keyword\"}}}}}}, ")) {
            try (Server server = new Server(true)) {
                server.eventsMeta.set(meta);
                var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
                assertThat(table).isNotNull();
                Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
                ElasticsearchColumnHandle users = (ElasticsearchColumnHandle) columns.get("users");
                ElasticsearchColumnHandle age = (ElasticsearchColumnHandle) columns.get("age");
                assertThat(users.inferred()).isTrue();
                assertThat(users.type()).isEqualTo(new ArrayType(RowType.rowType(
                        RowType.field("city", VARCHAR),
                        RowType.field("license_plate", new ArrayType(new ArrayType(VARCHAR))),
                        RowType.field("name", VARCHAR))));
                assertThat(age.type()).isEqualTo(BIGINT);
                assertThat(age.supportsPredicates()).isTrue();

                Domain range = Domain.create(ValueSet.ofRanges(Range.greaterThan(BIGINT, 1L)), false);
                var filtered = server.metadata.applyFilter(
                        server.session,
                        table,
                        new Constraint(TupleDomain.withColumnDomains(Map.of(age, range)))).orElseThrow();
                assertThat(filtered.getRemainingFilter().isAll()).isTrue();

                Page page = server.readDocuments((ElasticsearchTableHandle) filtered.getHandle(), List.of(users, age));
                assertThat(page.getPositionCount()).isEqualTo(1);
                RowBlock row = (RowBlock) ((ArrayBlock) page.getBlock(0)).getArray(0);
                assertThat(VARCHAR.getSlice(row.getFieldBlock(0), 0).toStringUtf8()).isEqualTo("[\"Huế\"]");
                assertThat(BIGINT.getLong(page.getBlock(1), 0)).isEqualTo(2);
                assertThat(server.scanRequests.getLast().path("query").toString()).contains("\"range\"", "\"age\"");
            }
        }

        try (Server server = new Server(true)) {
            server.emptyMeta.set("\"_meta\":{\"trino\":{\"\":{\"isArray\":true},\"age\":{\"isArray\":\"yes\"}}}, ");
            var emptyAge = server.client.getIndexMetadata("empty").schema().fields().getFirst();
            assertThat(emptyAge.isArray()).isFalse();
            assertThat(emptyAge.inferredMapping()).isEmpty();
        }
    }

    @Test
    void testPerFieldExplicitAndInferredFallback()
            throws Exception
    {
        try (Server server = new Server(true)) {
            server.eventsMeta.set(
                    "\"_meta\":{\"trino\":{\"\":{\"isArray\":true},\"flag\":{\"asRawJson\":true},\"address\":{\"isArray\":false,\"updated\":{\"isArray\":false}},\"age\":{\"isArray\":\"yes\"}}}, ");
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle flag = (ElasticsearchColumnHandle) columns.get("flag");
            ElasticsearchColumnHandle address = (ElasticsearchColumnHandle) columns.get("address");
            ElasticsearchColumnHandle age = (ElasticsearchColumnHandle) columns.get("age");
            ElasticsearchColumnHandle users = (ElasticsearchColumnHandle) columns.get("users");
            assertThat(flag.inferred()).isFalse();
            assertThat(flag.type()).isEqualTo(VARCHAR);
            assertThat(address.inferred()).isFalse();
            assertThat(address.type()).isEqualTo(RowType.rowType(RowType.field("updated", TIMESTAMP_MILLIS)));
            assertThat(age.inferred()).isTrue();
            assertThat(age.type()).isEqualTo(BIGINT);
            assertThat(age.supportsPredicates()).isTrue();
            assertThat(users.inferred()).isTrue();
            assertThat(users.type()).isEqualTo(new ArrayType(RowType.rowType(
                    RowType.field("city", VARCHAR),
                    RowType.field("license_plate", new ArrayType(new ArrayType(VARCHAR))),
                    RowType.field("name", VARCHAR))));

            Domain range = Domain.create(ValueSet.ofRanges(Range.greaterThan(BIGINT, 1L)), false);
            var filtered = server.metadata.applyFilter(
                    server.session,
                    table,
                    new Constraint(TupleDomain.withColumnDomains(Map.of(age, range)))).orElseThrow();
            Page page = server.readDocuments((ElasticsearchTableHandle) filtered.getHandle(), List.of(flag, address, age, users));
            assertThat(page.getPositionCount()).isEqualTo(1);
            assertThat(VARCHAR.getSlice(page.getBlock(0), 0).toStringUtf8()).isEqualTo("true");
            RowBlock addressRow = (RowBlock) page.getBlock(1);
            assertThat(TIMESTAMP_MILLIS.getLong(addressRow.getFieldBlock(0), 0)).isEqualTo(3_600_000_000L);
            assertThat(BIGINT.getLong(page.getBlock(2), 0)).isEqualTo(2);
            RowBlock userRow = (RowBlock) ((ArrayBlock) page.getBlock(3)).getArray(0);
            assertThat(VARCHAR.getSlice(userRow.getFieldBlock(0), 0).toStringUtf8()).isEqualTo("[\"Huế\"]");
            assertThat(server.scanRequests.getLast().path("docvalue_fields").toString()).isEqualTo("[\"address.updated\",\"age\"]");
        }

        try (Server server = new Server(true)) {
            server.eventsMeta.set("\"_meta\":{\"trino\":{\"users\":{\"isArray\":true,\"name\":{\"isArray\":false}}}}, ");
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "events"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle users = (ElasticsearchColumnHandle) columns.get("users");
            assertThat(users.inferred()).isTrue();
            assertThat(users.type()).isEqualTo(new ArrayType(RowType.rowType(
                    RowType.field("city", VARCHAR),
                    RowType.field("license_plate", new ArrayType(new ArrayType(VARCHAR))),
                    RowType.field("name", VARCHAR))));
            Page page = server.readDocuments(table, List.of(users));
            assertThat(page.getPositionCount()).isEqualTo(1);
            RowBlock userRow = (RowBlock) ((ArrayBlock) page.getBlock(0)).getArray(0);
            assertThat(VARCHAR.getSlice(userRow.getFieldBlock(0), 0).toStringUtf8()).isEqualTo("[\"Huế\"]");
            assertThat(VARCHAR.getSlice(userRow.getFieldBlock(2), 0).toStringUtf8()).isEqualTo("Bình");
        }
    }

    @Test
    void testTextNumbersAndAllNullNestedScalarPushdown()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "text_null"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle comment = (ElasticsearchColumnHandle) columns.get("comment");
            ElasticsearchColumnHandle nullKeyword = (ElasticsearchColumnHandle) columns.get("null_keyword");
            ElasticsearchColumnHandle textWithKeyword = (ElasticsearchColumnHandle) columns.get("text_kw");
            ElasticsearchColumnHandle col = (ElasticsearchColumnHandle) columns.get("col");
            assertThat(comment.inferred()).isTrue();
            assertThat(comment.type()).isEqualTo(VARCHAR);
            assertThat(nullKeyword.inferred()).isTrue();
            assertThat(nullKeyword.type()).isEqualTo(VARCHAR);
            assertThat(textWithKeyword.inferred()).isTrue();
            assertThat(textWithKeyword.type()).isEqualTo(VARCHAR);
            assertThat(textWithKeyword.supportsPredicates()).isTrue();

            var projection = server.metadata.applyProjection(
                    server.session,
                    table,
                    List.of(new FieldDereference(BIGINT, new Variable("col", col.type()), 0)),
                    Map.of("col", col)).orElseThrow();
            ElasticsearchColumnHandle colA = (ElasticsearchColumnHandle) projection.getAssignments().getFirst().getColumn();
            assertThat(colA.type()).isEqualTo(BIGINT);
            assertThat(colA.supportsPredicates()).isTrue();
            assertThat(colA.predicateMappingSafe()).isTrue();

            var filtered = server.metadata.applyFilter(
                    server.session,
                    projection.getHandle(),
                    new Constraint(TupleDomain.withColumnDomains(Map.of(colA, Domain.notNull(BIGINT))))).orElseThrow();
            assertThat(filtered.getRemainingFilter().isAll()).isTrue();
            Page page = server.readDocuments((ElasticsearchTableHandle) filtered.getHandle(), List.of(comment, colA, nullKeyword), "text_null");
            assertThat(page.getPositionCount()).isEqualTo(2);
            assertThat(VARCHAR.getSlice(page.getBlock(0), 0).toStringUtf8()).isEqualTo("123");
            assertThat(VARCHAR.getSlice(page.getBlock(0), 1).toStringUtf8()).isEqualTo("1.5");
            assertThat(page.getBlock(1).isNull(0)).isTrue();
            assertThat(VARCHAR.getSlice(page.getBlock(2), 0).toStringUtf8()).isEqualTo("32");
            assertThat(page.getBlock(2).isNull(1)).isTrue();
            assertThat(server.scanRequests.getLast().path("docvalue_fields").toString()).isEqualTo("[\"col.a\",\"null_keyword\"]");
            assertThat(server.scanRequests.getLast().path("query").toString()).contains("\"exists\"", "\"col.a\"");

            server.textNullMode.set(1);
            TrinoException failure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(comment), "text_null"));
            assertThat(failure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(failure).hasMessageContainingAll("text_null", "comment", "ARRAY");

            server.textNullMode.set(2);
            TrinoException rowChildFailure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(col), "text_null"));
            assertThat(rowChildFailure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(rowChildFailure).hasMessageContainingAll("text_null", "col.a", "ARRAY");

            server.textNullMode.set(3);
            TrinoException rowArrayFailure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(col), "text_null"));
            assertThat(rowArrayFailure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(rowArrayFailure).hasMessageContainingAll("text_null", "col", "ROW");

            server.textNullMode.set(4);
            TrinoException keywordSubfieldNumericFailure = catchThrowableOfType(TrinoException.class, () -> server.readDocuments(table, List.of(textWithKeyword), "text_null"));
            assertThat(keywordSubfieldNumericFailure.getErrorCode()).isEqualTo(TYPE_MISMATCH.toErrorCode());
            assertThat(keywordSubfieldNumericFailure).hasMessageContainingAll("text_null", "text_kw", "REAL");
        }
    }

    @Test
    void testInferredNestedAndPrimitiveArraysPushDownByPolicy()
            throws Exception
    {
        try (Server server = new Server(true)) {
            var table = server.metadata.getTableHandle(server.session, new SchemaTableName("default", "nested_eav"), Optional.empty(), Optional.empty());
            assertThat(table).isNotNull();
            Map<String, ColumnHandle> columns = server.metadata.getColumnHandles(server.session, table);
            ElasticsearchColumnHandle metadataColumn = (ElasticsearchColumnHandle) columns.get("metadata");
            ElasticsearchColumnHandle addressesColumn = (ElasticsearchColumnHandle) columns.get("addresses");
            assertThat(metadataColumn.inferred()).isTrue();
            assertThat(addressesColumn.inferred()).isTrue();
            assertThat(addressesColumn.predicateMappingSafe()).isTrue();

            ArrayType metadataType = (ArrayType) metadataColumn.type();
            RowType entryType = (RowType) metadataType.getElementType();
            int typeIndex = entryType.getFields().get(0).getName().orElseThrow().equals("type") ? 0 : 1;
            int valueIndex = 1 - typeIndex;
            Variable element = new Variable("e", entryType);
            Call nestedFilter = new Call(
                    BOOLEAN,
                    new FunctionName("any_match"),
                    List.of(
                            new Variable("metadata", metadataType),
                            new Lambda(
                                    new FunctionType(List.of(entryType), BOOLEAN),
                                    List.of(element),
                                    new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                                            new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(
                                                    new FieldDereference(VARCHAR, element, typeIndex),
                                                    new Constant(utf8Slice("name"), VARCHAR))),
                                            new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(
                                                    new FieldDereference(VARCHAR, element, valueIndex),
                                                    new Constant(utf8Slice("Joe Biden"), VARCHAR))))))));

            Call containsFilter = new Call(
                    BOOLEAN,
                    new FunctionName("contains"),
                    List.of(new Variable("addresses", addressesColumn.type()), new Constant(utf8Slice("Việt Nam"), VARCHAR)));

            var properties = new ElasticsearchSessionProperties(new ElasticsearchConfig()).getSessionProperties();
            TestingConnectorSession disabledSession = TestingConnectorSession.builder()
                    .setPropertyMetadata(properties)
                    .setPropertyValues(Map.of(ElasticsearchSessionProperties.INFERRED_ARRAY_PUSHDOWN_MODE, "DISABLED"))
                    .build();
            TestingConnectorSession prefilterSession = TestingConnectorSession.builder()
                    .setPropertyMetadata(properties)
                    .setPropertyValues(Map.of(ElasticsearchSessionProperties.INFERRED_ARRAY_PUSHDOWN_MODE, "PREFILTER"))
                    .build();
            TestingConnectorSession exactSession = TestingConnectorSession.builder()
                    .setPropertyMetadata(properties)
                    .setPropertyValues(Map.of(ElasticsearchSessionProperties.INFERRED_ARRAY_PUSHDOWN_MODE, "EXACT"))
                    .build();

            for (Call filter : List.of(nestedFilter, containsFilter)) {
                Map<String, ColumnHandle> assignments = filter == nestedFilter
                        ? Map.of("metadata", metadataColumn)
                        : Map.of("addresses", addressesColumn);
                Constraint constraint = new Constraint(TupleDomain.all(), filter, assignments);

                assertThat(server.metadata.applyFilter(disabledSession, table, constraint)).isEmpty();

                var prefilter = server.metadata.applyFilter(prefilterSession, table, constraint).orElseThrow();
                assertThat(prefilter.getRemainingExpression()).contains(filter);
                ElasticsearchTableHandle prefilterHandle = (ElasticsearchTableHandle) prefilter.getHandle();
                assertThat(prefilterHandle.remotePredicate()).isPresent();
                assertThat(prefilterHandle.remotePredicate().orElseThrow().isExact()).isFalse();

                var exact = server.metadata.applyFilter(exactSession, table, constraint).orElseThrow();
                assertThat(exact.getRemainingExpression()).contains(TRUE);
                ElasticsearchTableHandle exactHandle = (ElasticsearchTableHandle) exact.getHandle();
                assertThat(exactHandle.remotePredicate()).isPresent();
                assertThat(exactHandle.remotePredicate().orElseThrow().isExact()).isTrue();
            }
        }
    }

    private static final class Server
            implements AutoCloseable
    {
        private final HttpServer server;
        private final ElasticsearchClient client;
        private final ElasticsearchMetadata metadata;
        private final TestingConnectorSession session;
        private final AtomicBoolean populated = new AtomicBoolean();
        private final AtomicBoolean explicit = new AtomicBoolean();
        private final AtomicReference<String> eventsMeta = new AtomicReference<>("");
        private final AtomicReference<String> emptyMeta = new AtomicReference<>("");
        private final AtomicBoolean drift = new AtomicBoolean();
        private final AtomicBoolean scalarDrift = new AtomicBoolean();
        private final AtomicInteger textNullMode = new AtomicInteger();
        private final AtomicBoolean msearchFail = new AtomicBoolean();
        private final List<JsonNode> samples = new CopyOnWriteArrayList<>();
        private final List<String> msearchQueries = new CopyOnWriteArrayList<>();
        private final List<String> msearchBodies = new CopyOnWriteArrayList<>();
        private final List<JsonNode> scanRequests = new CopyOnWriteArrayList<>();

        private Server(boolean enabled)
                throws IOException
        {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    String response = switch (path) {
                        case "/_cat/indices" -> """
                                                [{"index":"empty","docs.count":"0","docs.deleted":"0"},
                                                 {"index":"failed","docs.count":"1","docs.deleted":"0"},
                                                 {"index":"events","docs.count":"4","docs.deleted":"0"},
                                                 {"index":"nested_eav","docs.count":"1","docs.deleted":"0"}]
                                                """;
                        case "/nested_eav", "/nested_eav/_mappings" -> """
                                                                       {"nested_eav":{"settings":{"index.uuid":"nested_eav"},"mappings":{"properties":{
                                                                         "id":{"type":"keyword"},
                                                                         "addresses":{"type":"keyword"},
                                                                         "metadata":{"type":"nested","properties":{"type":{"type":"keyword"},"value":{"type":"keyword"}}}
                                                                       }}}}
                                                                       """;
                        case "/nested_eav/_search" -> """
                                                      {"hits":{"hits":[{"_id":"1","_source":{"id":"1","addresses":["Việt Nam"],"metadata":[{"type":"name","value":"Joe Biden"}]}}]}}
                                                      """;
                        case "/empty" -> """
                                         {"empty":{"settings":{"index.uuid":"empty"},"mappings":{%s"properties":{"age":{"type":"long"}}}}}
                                         """.formatted(emptyMeta.get());
                        case "/failed" -> """
                                          {"failed":{"settings":{"index.uuid":"failed"},"mappings":{"properties":{"age":{"type":"long"}}}}}
                                          """;
                        case "/sparse", "/sparse/_mappings" -> """
                                                               {"sparse":{"settings":{"index.uuid":"sparse"},"mappings":{"properties":{"a":{"type":"long"},"b":{"type":"keyword"}}}}}
                                                               """;
                        case "/sparse_fail", "/sparse_fail/_mappings" -> """
                                                                         {"sparse_fail":{"settings":{"index.uuid":"sparse_fail"},"mappings":{"properties":{"a":{"type":"long"},"b":{"type":"keyword"}}}}}
                                                                         """;
                        case "/empty/_search" -> populated.get()
                                ? """
                                  {"hits":{"hits":[{"_id":"1","_source":{"age":[1]}}]}}
                                  """
                                : """
                                  {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[]}}
                                  """;
                        case "/failed/_search" -> """
                                                  {"timed_out":true,"_shards":{"failed":0},"hits":{"hits":[]}}
                                                  """;
                        case "/sparse/_search", "/sparse_fail/_search" -> {
                            JsonNode request = JSON.readTree(exchange.getRequestBody());
                            if (request.path("size").asInt(-1) == 0) {
                                yield """
                                      {"timed_out":false,"_shards":{"failed":0},"hits":{"total":{"value":2,"relation":"eq"}},"aggregations":{
                                        "f0_card":{"value":2},
                                        "f0_count":{"value":2}
                                      }}
                                      """;
                            }
                            yield """
                                  {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"1","_source":{}}]}}
                                  """;
                        }
                        case "/sparse/_msearch", "/sparse_fail/_msearch" -> {
                            if (!msearchFail.get()) {
                                msearchQueries.add(exchange.getRequestURI().getRawQuery());
                                msearchBodies.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                                yield """
                                      {"responses":[
                                        {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"2","_source":{"a":1}}]}},
                                        {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"3","_source":{"b":"ok"}}]}}
                                      ]}
                                      """;
                            }
                            yield """
                                  {"responses":[
                                    {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_id":"2","_source":{"a":1}}]}},
                                    {"timed_out":true,"_shards":{"failed":0},"hits":{"hits":[]}}
                                  ]}
                                  """;
                        }
                        case "/events", "/events/_mappings" -> """
                                                               {"events":{"settings":{"index.uuid":"a"},"mappings":{%s%s}}}
                                                               """.formatted(explicit.get() ? EXPLICIT_META : eventsMeta.get(), PROPERTIES);
                        case "/text_null", "/text_null/_mappings" -> """
                                                                     {"text_null":{"settings":{"index.uuid":"text_null"},"mappings":{"_meta":{"trino":{"col":{"b":{"isArray":true}}}},"properties":{
                                                                       "comment":{"type":"text"},
                                                                       "null_keyword":{"type":"keyword"},
                                                                       "text_kw":{"type":"text","fields":{"keyword":{"type":"keyword"}}},
                                                                       "col":{"properties":{"a":{"type":"long"},"b":{"type":"double"}}}
                                                                     }}}}
                                                                     """;
                        case "/text_null/_search" -> {
                            JsonNode request = JSON.readTree(exchange.getRequestBody());
                            if (exchange.getRequestURI().getRawQuery() != null && exchange.getRequestURI().getRawQuery().contains("scroll=")) {
                                scanRequests.add(request);
                                yield switch (textNullMode.get()) {
                                    case 1 -> """
                                              {"hits":{"hits":[{"_id":"4","_source":{"comment":["bad"]}}]}}
                                              """;
                                    case 2 -> """
                                              {"hits":{"hits":[{"_id":"4","_source":{"col":{"a":["bad"],"b":[0.5]}}}]}}
                                              """;
                                    case 3 -> """
                                              {"hits":{"hits":[{"_id":"4","_source":{"col":[{"a":1,"b":[0.5]}]}}]}}
                                              """;
                                    case 4 -> """
                                              {"hits":{"hits":[{"_id":"4","_source":{"text_kw":1.5}}]}}
                                              """;
                                    default -> """
                                               {"hits":{"hits":[
                                                 {"_id":"4","fields":{"null_keyword":["32"]},"_source":{"comment":123,"null_keyword":32,"text_kw":"ok","col":{"a":null,"b":[null,0.5]}}},
                                                 {"_id":"5","_source":{"comment":1.5,"text_kw":"ok2","col":{"a":null,"b":[0.5]}}}
                                               ]}}
                                               """;
                                };
                            }
                            samples.add(request);
                            if (request.path("query").has("match_all")) {
                                yield """
                                      {"hits":{"hits":[
                                        {"_id":"1","_source":{"comment":"hello","text_kw":"ok","col":{"a":null,"b":[null,0.5]}}},
                                        {"_id":"2","_source":{"comment":123,"text_kw":"ok2","col":{"a":null,"b":[0.5]}}},
                                        {"_id":"3","_source":{"comment":1.5}}
                                      ]}}
                                      """;
                            }
                            yield """
                                  {"hits":{"hits":[]}}
                                  """;
                        }
                        case "/text_null/_msearch" -> """
                                                      {"responses":[
                                                        {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[]}},
                                                        {"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[]}}
                                                      ]}
                                                      """;
                        case "/events/_search" -> {
                            JsonNode request = JSON.readTree(exchange.getRequestBody());
                            if (request.path("size").asInt(-1) == 0) {
                                yield """
                                      {"timed_out":false,"_shards":{"failed":0},"hits":{"total":{"value":2,"relation":"eq"}},"aggregations":{
                                        "f0_card":{"value":2},
                                        "f0_count":{"value":2}
                                      }}
                                      """;
                            }
                            if (exchange.getRequestURI().getRawQuery() != null && exchange.getRequestURI().getRawQuery().contains("scroll=")) {
                                scanRequests.add(request);
                                yield """
                                      {"hits":{"hits":[{"_id":"4","fields":{"age":[2],"flag":["true"],"address.updated":["3600000"],"published":[true],
                                            "occurred":["1735689600000"],"price":[2.34],"ratio":[0.10000000149011612],"half_ratio":[0.0999755859375]},
                                        "_source":{"flag":true,"age":%s,"ignored_age":"N/A","empty_age":"","address":{"updated":"1970-01-01T02:00:00+0100"},"published":"true","boolean_source":"",
                                            "occurred":"2025/01/01 00:00:00","price":2.341,"ratio":0.1,"half_ratio":0.1,"users":[
                                        {"name":%s,"city":["Huế"],"license_plate":[["29"],["A54321"]]}]}}]}}
                                      """.formatted(scalarDrift.get() ? "[2]" : "\"2.5\"", drift.get() ? "[\"Bình\"]" : "\"Bình\"");
                            }
                            samples.add(request);
                            if (request.path("query").has("match_all")) {
                                yield """
                                      {"hits":{"hits":[
                                        {"_id":"1","_source":{"users":[{"name":"An","city":"Hà Nội"}],"flag":true,"age":1,"ignored_age":1,"empty_age":"","address":{"updated":0},"local":"hit","alias_age":1,
                                          "published":true,"boolean_source":false,"occurred":"2025/01/01 00:00:00","price":1,"ratio":1,"half_ratio":1}},
                                        {"_id":"2","_source":{"users":[{"name":"Bình","city":["Huế"]}],"flag":"false","age":"02","ignored_age":"N/A","local":"miss","alias_age":"02",
                                          "published":"false","boolean_source":"","occurred":1735689600,"price":2.341,"ratio":0.1,"half_ratio":0.1}},
                                        {"_id":"3","_source":{"users":[]}}]}}
                                      """;
                            }
                            yield """
                                  {"hits":{"hits":[{"_id":"4","_source":{"users":[{"name":"Bình","license_plate":[["29"],["A54321"]]}]}}]}}
                                  """;
                        }
                        default -> throw new IllegalArgumentException("Unexpected test request: " + path);
                    };
                    byte[] body = response.getBytes(UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();

            ElasticsearchConfig config = new ElasticsearchConfig()
                    .setHosts(List.of(server.getAddress().getAddress().getHostAddress()))
                    .setPort(server.getAddress().getPort())
                    .setSchemaInferenceEnabled(enabled);
            client = new ElasticsearchClient(config, Optional.empty(), Optional.empty());
            metadata = new RuleBasedElasticsearchMetadata(TESTING_TYPE_MANAGER, client, config);
            session = TestingConnectorSession.builder().setPropertyMetadata(new ElasticsearchSessionProperties(config).getSessionProperties()).build();
        }

        private Page readDocuments(ElasticsearchTableHandle table, List<ElasticsearchColumnHandle> columns)
        {
            return readDocuments(table, columns, "events");
        }

        private Page readDocuments(ElasticsearchTableHandle table, List<ElasticsearchColumnHandle> columns, String index)
        {
            try (ScanQueryPageSource pageSource = new ScanQueryPageSource(
                    client,
                    TESTING_TYPE_MANAGER,
                    table,
                    new ElasticsearchSplit(index, 0, Optional.empty()),
                    columns)) {
                return pageSource.getNextSourcePage().getPage();
            }
        }

        @Override
        public void close()
                throws IOException
        {
            try {
                client.close();
            }
            finally {
                server.stop(0);
            }
        }
    }
}
