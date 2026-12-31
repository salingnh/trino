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
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.airlift.json.JsonMapperProvider;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket.CalendarUnit;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket.Kind;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.decoders.BigintDecoder.Descriptor;
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.ExpressionDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.TemporalBucketDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.Range;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.predicate.ValueSet;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.IntStream;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryBuilder.buildAggregationQuery;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryBuilder.buildSearchQuery;
import static io.trino.plugin.elasticsearch.ElasticsearchRemotePredicateTranslator.withRemotePredicate;
import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.SCAN;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

public class TestElasticsearchQueryBuilder
{
    private static final JsonMapper JSON_MAPPER = new JsonMapperProvider().get();

    private static final ElasticsearchColumnHandle NAME = new ElasticsearchColumnHandle(ImmutableList.of("name"), VARCHAR, new IndexMetadata.PrimitiveType("text"), new VarcharDecoder.Descriptor("name"), true);
    private static final ElasticsearchColumnHandle AGE = new ElasticsearchColumnHandle(ImmutableList.of("age"), INTEGER, new IndexMetadata.PrimitiveType("int"), new IntegerDecoder.Descriptor("age"), true);
    private static final ElasticsearchColumnHandle SCORE = new ElasticsearchColumnHandle(ImmutableList.of("score"), DOUBLE, new IndexMetadata.PrimitiveType("double"), new DoubleDecoder.Descriptor("score"), true);
    private static final ElasticsearchColumnHandle LENGTH = new ElasticsearchColumnHandle(ImmutableList.of("length"), DOUBLE, new IndexMetadata.PrimitiveType("double"), new DoubleDecoder.Descriptor("length"), true);

    @Test
    public void testRenderingDiagnosticsPreserveQueryAndHandle()
    {
        ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.Terms("name", List.of("ngô", "văn"));
        ElasticsearchTableHandle table = withRemotePredicate(
                new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty()),
                Optional.of(predicate));
        ElasticsearchPushdownDiagnostics diagnostics = new ElasticsearchPushdownDiagnostics();
        JsonNode expected = buildSearchQuery(table);

        assertThat(buildSearchQuery(table, diagnostics)).isEqualTo(expected);
        assertThat(buildSearchQuery(table, diagnostics)).isEqualTo(expected);
        assertThat(table.remotePredicate()).contains(predicate);
        assertThat(diagnostics.snapshot().renderedQueries()).isEqualTo(2);
        assertThat(diagnostics.snapshot().renderedQueryBytes()).isEqualTo(2L * expected.toString().getBytes(UTF_8).length);
        assertThat(diagnostics.snapshot().remotePredicateNodes()).isEqualTo(2);
        assertThat(diagnostics.snapshot().termsValues()).isEqualTo(4);
        assertThat(diagnostics.getRenderedQueries()).isEqualTo(diagnostics.snapshot().renderedQueries());
        assertThat(diagnostics.getRenderedQueryBytes()).isEqualTo(diagnostics.snapshot().renderedQueryBytes());
        assertThat(diagnostics.getTranslationNodes()).isZero();

        ElasticsearchTableHandle unfiltered = new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty());
        assertThat(buildSearchQuery(unfiltered, diagnostics)).isEqualTo(buildSearchQuery(unfiltered));
        assertThat(diagnostics.getRenderedQueries()).isEqualTo(3);
        assertThat(diagnostics.getRemotePredicateNodes()).isEqualTo(2);
    }

    @Test
    public void testMatchAll()
            throws IOException
    {
        assertQueryBuilder(
                ImmutableMap.of(),
                """
                {"match_all":{}}""");
    }

    @Test
    public void testOneConstraint()
            throws IOException
    {
        assertQueryBuilder(
                ImmutableMap.of(AGE, Domain.singleValue(INTEGER, 1L)),
                """
                {"bool":{"filter":[{"term":{"age":1}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(SCORE, Domain.create(ValueSet.ofRanges(Range.range(DOUBLE, 65.0, false, 80.0, true)), false)),
                """
                {"bool":{"filter":[{"range":{"score":{"gt":65.0,"lte":80.0}}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(NAME, Domain.multipleValues(VARCHAR, ImmutableList.of(utf8Slice("alice"), utf8Slice("bob")))),
                """
                {"bool":{"filter":[{"terms":{"name":["alice","bob"]}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(AGE, Domain.all(INTEGER)),
                """
                {"match_all":{}}""");

        assertQueryBuilder(
                ImmutableMap.of(AGE, Domain.notNull(INTEGER)),
                """
                {"bool":{"filter":[{"exists":{"field":"age"}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(AGE, Domain.onlyNull(INTEGER)),
                """
                {"bool":{"must_not":[{"exists":{"field":"age"}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(AGE, Domain.singleValue(INTEGER, 1L, true)),
                """
                {"bool":{"filter":[{"bool":{"should":[{"term":{"age":1}},{"bool":{"must_not":[{"exists":{"field":"age"}}]}}]}}]}}""");
    }

    @Test
    public void testLargeDiscreteConstraintUsesSingleTermsQuery()
            throws IOException
    {
        List<Long> values = IntStream.range(0, 2_000)
                .mapToObj(value -> (long) value)
                .toList();
        JsonNode query = buildSearchQuery(
                TupleDomain.withColumnDomains(Map.of(AGE, Domain.multipleValues(INTEGER, values))),
                Optional.empty(),
                Map.of(),
                Map.of(),
                Map.of());

        JsonNode filter = query.path("bool").path("filter").get(0);
        assertThat(filter.has("terms")).isTrue();
        assertThat(filter.path("terms").path("age")).hasSize(2_000);
        assertThat(query.toString()).doesNotContain("\"should\"");
    }

    @Test
    public void testCompatibilityStateAndRemotePredicateComposition()
            throws IOException
    {
        ElasticsearchRemotePredicate remotePredicate = new ElasticsearchRemotePredicate.And(List.of(
                new ElasticsearchRemotePredicate.Term("status.keyword", "active"),
                new ElasticsearchRemotePredicate.Term("age", 42L)));

        JsonNode query = buildSearchQuery(
                TupleDomain.withColumnDomains(Map.of(AGE, Domain.create(ValueSet.ofRanges(Range.greaterThan(INTEGER, 18L)), false))),
                Optional.empty(),
                Map.of(),
                Map.of(),
                Map.of(),
                Optional.of(remotePredicate));

        JsonNode filter = query.path("bool").path("filter");
        assertThat(filter).hasSize(2);
        assertThat(filter.get(0).path("range").path("age").path("gt").asLong()).isEqualTo(18L);
        assertThat(filter.get(1).path("bool").path("filter")).hasSize(2);
        assertThat(query.toString()).contains("status.keyword", "active", "\"age\":42");
    }

    @Test
    public void testMultiConstraint()
            throws IOException
    {
        assertQueryBuilder(
                ImmutableMap.of(
                        AGE, Domain.singleValue(INTEGER, 1L),
                        SCORE, Domain.create(ValueSet.ofRanges(Range.range(DOUBLE, 65.0, false, 80.0, true)), false)),
                """
                {"bool":{"filter":[{"term":{"age":1}},{"range":{"score":{"gt":65.0,"lte":80.0}}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(
                        LENGTH, Domain.create(ValueSet.ofRanges(Range.range(DOUBLE, 160.0, true, 180.0, true)), false),
                        SCORE, Domain.create(ValueSet.ofRanges(
                                Range.range(DOUBLE, 65.0, false, 80.0, true),
                                Range.equal(DOUBLE, 90.0)), false)),
                """
                {"bool":{"filter":[{"range":{"length":{"gte":160.0,"lte":180.0}}},{"bool":{"should":[{"range":{"score":{"gt":65.0,"lte":80.0}}},{"term":{"score":90.0}}]}}]}}""");

        assertQueryBuilder(
                ImmutableMap.of(
                        AGE, Domain.singleValue(INTEGER, 10L),
                        SCORE, Domain.onlyNull(DOUBLE)),
                """
                {"bool":{"filter":[{"term":{"age":10}}],"must_not":[{"exists":{"field":"score"}}]}}""");
    }

    @Test
    public void testCompositeDateHistogramAndRuntimeFieldAggregation()
            throws IOException
    {
        ElasticsearchTemporalBucket bucket = new ElasticsearchTemporalBucket(
                "ts",
                List.of("ts"),
                Kind.DATE_TRUNC,
                CalendarUnit.MONTH,
                "Asia/Ho_Chi_Minh",
                Optional.of("Asia/Ho_Chi_Minh"),
                0L,
                TIMESTAMP_TZ_MILLIS);
        ElasticsearchColumnHandle bucketCol = new ElasticsearchColumnHandle(
                List.of(bucket.syntheticName()),
                TIMESTAMP_TZ_MILLIS,
                new IndexMetadata.PrimitiveType("_temporal_bucket"),
                new TemporalBucketDecoder.Descriptor(bucket, new TimestampDecoder.Descriptor("ts")),
                false,
                false,
                false);
        ElasticsearchTemporalBucket sundayBucket = new ElasticsearchTemporalBucket(
                "ts",
                List.of("ts"),
                Kind.SUNDAY_WEEK,
                CalendarUnit.WEEK,
                "+07:00",
                Optional.of("+07:00"),
                0L,
                TIMESTAMP_TZ_MILLIS);
        ElasticsearchColumnHandle sundayCol = new ElasticsearchColumnHandle(
                List.of(sundayBucket.syntheticName()),
                TIMESTAMP_TZ_MILLIS,
                new IndexMetadata.PrimitiveType("_temporal_bucket"),
                new TemporalBucketDecoder.Descriptor(sundayBucket, new TimestampDecoder.Descriptor("ts")),
                false,
                false,
                false);
        ElasticsearchColumnHandle exprCol = new ElasticsearchColumnHandle(
                List.of("__trino_expr_q"),
                BIGINT,
                new IndexMetadata.PrimitiveType("long"),
                new ExpressionDecoder.Descriptor("__trino_expr_q", "long", "emit(1L);", Map.of(), new Descriptor("__trino_expr_q")),
                false,
                false,
                false);

        JsonNode body = buildAggregationQuery(
                JSON_MAPPER.readTree("{\"match_all\":{}}"),
                List.of(bucketCol, sundayCol, exprCol),
                List.of(new ElasticsearchAggregate("agg_0", ElasticsearchAggregate.Function.COUNT_ALL, Optional.empty(), BIGINT)),
                1000,
                Optional.empty());
        JsonNode sources = body.path("aggs").path("groups").path("composite").path("sources");
        assertThat(sources).hasSize(3);
        assertThat(sources.get(0).path("g0").path("date_histogram")).isEqualTo(JSON_MAPPER.readTree(
                """
                {"field":"ts","calendar_interval":"month","time_zone":"Asia/Ho_Chi_Minh","missing_bucket":true}"""));
        assertThat(sources.get(1).path("g1").path("date_histogram")).isEqualTo(JSON_MAPPER.readTree(
                """
                {"field":"ts","calendar_interval":"week","time_zone":"+07:00","missing_bucket":true,"offset":"-1d"}"""));
        assertThat(sources.get(2).path("g2").path("terms")).isEqualTo(JSON_MAPPER.readTree(
                """
                {"field":"__trino_expr_q","missing_bucket":true}"""));

        ElasticsearchTableHandle table = new ElasticsearchTableHandle(
                SCAN,
                "default",
                "events",
                TupleDomain.all(),
                Map.of(),
                Map.of(),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of(),
                Set.of(exprCol),
                Optional.of(new ElasticsearchAggregation(List.of(exprCol), List.of())));
        JsonNode runtimeMappings = ElasticsearchQueryBuilder.runtimeMappings(table);
        assertThat(runtimeMappings.has("__trino_expr_q")).isTrue();
        assertThat(runtimeMappings.path("__trino_expr_q").path("type").asText()).isEqualTo("long");
    }

    private static void assertQueryBuilder(Map<ElasticsearchColumnHandle, Domain> domains, String expected)
            throws IOException
    {
        JsonNode actual = buildSearchQuery(TupleDomain.withColumnDomains(domains), Optional.empty(), Map.of(), Map.of(), Map.of());
        assertThat(JSON_MAPPER.readTree(actual.toString())).isEqualTo(JSON_MAPPER.readTree(expected));
    }
}
