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

import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder.Descriptor;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.connector.AggregateFunction;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.ConstraintApplicationResult;
import io.trino.spi.connector.SortItem;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.Range;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.predicate.ValueSet;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.TimestampType;
import io.trino.spi.type.TimestampWithTimeZoneType;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchRemotePredicateTranslator.withRemotePredicate;
import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.SCAN;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.SAFE;
import static io.trino.spi.expression.Constant.TRUE;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static io.trino.type.InternalTypeManager.TESTING_TYPE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runtime orchestration tests for the rule-based metadata facade.
 *
 * <p>Predicate recognition and boolean semantics are tested at the permanent planner/composer abstractions. This suite
 * intentionally does not test the retired synthetic-domain lowering design.</p>
 */
public class TestRuleBasedElasticsearchMetadata
{
    private static final ElasticsearchColumnHandle USER_ID = new ElasticsearchColumnHandle(
            List.of("UserID"),
            INTEGER,
            new IndexMetadata.PrimitiveType("integer"),
            new IntegerDecoder.Descriptor("UserID"),
            true);
    private static final ElasticsearchColumnHandle STATUS = new ElasticsearchColumnHandle(
            List.of("status"),
            VARCHAR,
            new IndexMetadata.PrimitiveType("keyword"),
            new VarcharDecoder.Descriptor("status"),
            true);

    private static ElasticsearchClient client;
    private static RuleBasedElasticsearchMetadata metadata;
    private static ConnectorSession session;

    @BeforeAll
    public static void setUpMetadata()
    {
        ElasticsearchConfig config = new ElasticsearchConfig()
                .setHosts(List.of("localhost"))
                .setFullTextPushdownMode(SAFE);
        client = new ElasticsearchClient(config, Optional.empty(), Optional.empty());
        metadata = new RuleBasedElasticsearchMetadata(TESTING_TYPE_MANAGER, client, config);
        session = TestingConnectorSession.builder()
                .setPropertyMetadata(new ElasticsearchSessionProperties(config).getSessionProperties())
                .build();
    }

    @AfterAll
    public static void closeClient()
            throws IOException
    {
        client.close();
    }

    @Test
    public void testApplyingSameExactPredicateTwiceDoesNotCreateState()
    {
        Constraint constraint = exactConstraint(10L);

        ConstraintApplicationResult<ConnectorTableHandle> first = metadata.applyFilter(session, emptyTable(), constraint)
                .orElseThrow();
        ElasticsearchTableHandle pushed = (ElasticsearchTableHandle) first.getHandle();

        assertThat(pushed.remotePredicate()).contains(new ElasticsearchRemotePredicate.Term("UserID", 10L));
        assertThat(metadata.applyFilter(session, pushed, constraint)).isEmpty();
    }

    @Test
    public void testFloatingPointQueryShapesRemainLocal()
    {
        ElasticsearchColumnHandle floating = new ElasticsearchColumnHandle(
                List.of("amount"), DOUBLE, new IndexMetadata.PrimitiveType("double"), new DoubleDecoder.Descriptor("amount"), true);
        for (SortOrder order : SortOrder.values()) {
            assertThat(metadata.applyTopN(session, emptyTable(), 1, List.of(new SortItem("amount", order)), Map.of("amount", floating))).isEmpty();
        }
        assertThat(metadata.applyAggregation(session, emptyTable(), List.of(), Map.of("amount", floating), List.of(List.of(floating)))).isEmpty();
    }

    @Test
    public void testAggregateNameDoesNotCollideWithGroupingColumn()
    {
        ElasticsearchColumnHandle key = new ElasticsearchColumnHandle(
                List.of("agg_0"), INTEGER, new IndexMetadata.PrimitiveType("integer"), new IntegerDecoder.Descriptor("agg_0"), true);
        AggregateFunction count = new AggregateFunction("count", BIGINT, List.of(), List.of(), false, Optional.empty());
        ElasticsearchTableHandle result = (ElasticsearchTableHandle) metadata.applyAggregation(
                session, emptyTable(), List.of(count), Map.of("key", key), List.of(List.of(key))).orElseThrow().getHandle();
        assertThat(result.aggregation().orElseThrow().aggregates().getFirst().outputName()).isNotEqualTo(key.name());
    }

    @Test
    public void testIntegralAverageAndFallbackPolicy()
    {
        for (var type : List.of(TINYINT, SMALLINT, INTEGER, BIGINT)) {
            ElasticsearchColumnHandle value = new ElasticsearchColumnHandle(
                    List.of("value"), type, new IndexMetadata.PrimitiveType("long"), new IntegerDecoder.Descriptor("value"), true);
            AggregateFunction avg = new AggregateFunction("avg", DOUBLE, List.of(new Variable("v", type)), List.of(), false, Optional.empty());
            for (List<ColumnHandle> grouping : List.of(List.<ColumnHandle>of(), List.<ColumnHandle>of(USER_ID))) {
                ElasticsearchTableHandle result = (ElasticsearchTableHandle) metadata.applyAggregation(
                        session, emptyTable(), List.of(avg), Map.of("v", value), List.of(grouping)).orElseThrow().getHandle();
                assertThat(result.aggregation().orElseThrow().aggregates().getFirst().function()).isEqualTo(ElasticsearchAggregate.Function.AVG);
                assertThat(result.aggregation().orElseThrow().aggregates().getFirst().outputType()).isEqualTo(DOUBLE);
            }
            AggregateFunction sum = new AggregateFunction("sum", BIGINT, avg.getArguments(), List.of(), false, Optional.empty());
            assertThat(metadata.applyAggregation(session, emptyTable(), List.of(sum), Map.of("v", value), List.of(List.of()))).isEmpty();
            AggregateFunction distinct = new AggregateFunction("avg", DOUBLE, avg.getArguments(), List.of(), true, Optional.empty());
            assertThat(metadata.applyAggregation(session, emptyTable(), List.of(distinct), Map.of("v", value), List.of(List.of()))).isEmpty();
            ElasticsearchColumnHandle unsafe = new ElasticsearchColumnHandle(value.path(), type, value.elasticsearchType(), value.decoderDescriptor(), true, false);
            assertThat(metadata.applyAggregation(session, emptyTable(), List.of(avg), Map.of("v", unsafe), List.of(List.of()))).isEmpty();
        }
    }

    @Test
    public void testAggregationSwitchDisablesIntegerAverage()
    {
        var disabled = TestingConnectorSession.builder()
                .setPropertyMetadata(new ElasticsearchSessionProperties(new ElasticsearchConfig()).getSessionProperties())
                .setPropertyValues(Map.of("aggregation_pushdown_enabled", false)).build();
        var avg = new AggregateFunction("avg", DOUBLE, List.of(new Variable("v", INTEGER)), List.of(), false, Optional.empty());
        assertThat(metadata.applyAggregation(disabled, emptyTable(), List.of(avg), Map.of("v", USER_ID), List.of(List.of()))).isEmpty();
    }

    @Test
    public void testTopNRejectsRoundedDocValues()
    {
        ElasticsearchColumnHandle rounded = new ElasticsearchColumnHandle(
                List.of("amount"), DOUBLE, new IndexMetadata.ScaledFloatType(10), new DoubleDecoder.Descriptor("amount"), false);
        for (SortOrder order : SortOrder.values()) {
            assertThat(metadata.applyTopN(session, emptyTable(), 1, List.of(new SortItem("amount", order)), Map.of("amount", rounded))).isEmpty();
        }
    }

    @Test
    public void testTopNPreservesPredicateAndDoesNotReorderLimitedRelation()
    {
        ElasticsearchTableHandle input = withRemotePredicate(emptyTable(), Optional.of(new ElasticsearchRemotePredicate.Term("UserID", 10L)));
        List<SortItem> sort = List.of(new SortItem("id", SortOrder.ASC_NULLS_LAST));
        ElasticsearchTableHandle topN = (ElasticsearchTableHandle) metadata.applyTopN(session, input, 5, sort, Map.of("id", USER_ID)).orElseThrow().getHandle();
        assertThat(topN.remotePredicate()).isEqualTo(input.remotePredicate());
        assertThat(topN.limit().orElseThrow()).isEqualTo(5);
        assertThat(metadata.applyTopN(session, input.withTopN(3, List.of()), 5, sort, Map.of("id", USER_ID))).isEmpty();
        assertThat(metadata.applyTopN(session, topN, 10, sort, Map.of("id", USER_ID))).isEmpty();
        assertThat(metadata.applyFilter(session, topN, exactConstraint(20L))).isEmpty();
        ElasticsearchTableHandle limited = (ElasticsearchTableHandle) metadata.applyLimit(session, topN, 2).orElseThrow().getHandle();
        assertThat(limited.remotePredicate()).isEqualTo(input.remotePredicate());
        assertThat(limited.sortOrder()).isEqualTo(topN.sortOrder());
    }

    @Test
    public void testSameRemotePredicateIsNotAppended()
    {
        ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.Term("UserID", 10L);
        ElasticsearchTableHandle input = withRemotePredicate(emptyTable(), Optional.of(predicate));

        assertThat(metadata.applyFilter(session, input, exactConstraint(10L))).isEmpty();
        assertThat(input.remotePredicate()).contains(predicate);
    }

    @Test
    public void testRepeatedApplyFilterReachesFixedPoint()
    {
        ElasticsearchTableHandle first = (ElasticsearchTableHandle) metadata.applyFilter(session, emptyTable(), exactConstraint(10L))
                .orElseThrow()
                .getHandle();
        ElasticsearchTableHandle second = (ElasticsearchTableHandle) metadata.applyFilter(session, first, exactConstraint(20L))
                .orElseThrow()
                .getHandle();

        assertThat(second.remotePredicate()).contains(new ElasticsearchRemotePredicate.And(List.of(
                new ElasticsearchRemotePredicate.Term("UserID", 10L),
                new ElasticsearchRemotePredicate.Term("UserID", 20L))));
        assertThat(metadata.applyFilter(session, second, exactConstraint(10L))).isEmpty();
        assertThat(metadata.applyFilter(session, second, exactConstraint(20L))).isEmpty();
    }

    @Test
    public void testArrayPrefilterPreservesResidualAndReachesFixedPoint()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("Numbers"), arrayType, new IndexMetadata.PrimitiveType("integer"), new IntegerDecoder.Descriptor("Numbers"), false);
        Variable element = new Variable("element", INTEGER);
        Call body = new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(10L, INTEGER))),
                new Call(BOOLEAN, new FunctionName("unsupported_predicate"), List.of(element))));
        Call expression = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("numbers", arrayType), new Lambda(new FunctionType(List.of(INTEGER), BOOLEAN), List.of(element), body)));
        Constraint constraint = new Constraint(TupleDomain.all(), expression, Map.of("numbers", column));

        ConstraintApplicationResult<ConnectorTableHandle> result = metadata.applyFilter(session, emptyTable(), constraint).orElseThrow();
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) result.getHandle();

        assertThat(result.getRemainingExpression()).contains(expression);
        assertThat(result.getRemainingFilter().isAll()).isTrue();
        assertThat(handle.remotePredicate()).isPresent();
        assertThat(handle.remotePredicate().orElseThrow().isExact()).isFalse();
        assertThat(metadata.applyFilter(session, handle, constraint)).isEmpty();
        assertThat(metadata.getTableStatistics(session, handle).getRowCount().isUnknown()).isTrue();
    }

    @Test
    public void testRepeatedApplyFilterPreservesIndependentDocumentScopeRanges()
    {
        ElasticsearchTableHandle lower = (ElasticsearchTableHandle) metadata.applyFilter(
                        session,
                        emptyTable(),
                        rangeConstraint(Range.greaterThan(INTEGER, 10L)))
                .orElseThrow()
                .getHandle();
        ElasticsearchTableHandle bounded = (ElasticsearchTableHandle) metadata.applyFilter(
                        session,
                        lower,
                        rangeConstraint(Range.lessThan(INTEGER, 20L)))
                .orElseThrow()
                .getHandle();

        assertThat(bounded.remotePredicate()).contains(new ElasticsearchRemotePredicate.And(List.of(
                new ElasticsearchRemotePredicate.Range(
                        "UserID",
                        Optional.of(new ElasticsearchRemotePredicate.Bound(10L, false)),
                        Optional.empty()),
                new ElasticsearchRemotePredicate.Range(
                        "UserID",
                        Optional.empty(),
                        Optional.of(new ElasticsearchRemotePredicate.Bound(20L, false))))));
    }

    @Test
    public void testSafeAnalyzedDomainCannotBypassPlannerThroughLegacyMetadata()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Domain domain = Domain.singleValue(VARCHAR, utf8Slice("fatal error"));
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, domain)),
                TRUE,
                Map.of());

        assertThat(metadata.applyFilter(session, emptyTable(), constraint)).isEmpty();
    }

    @Test
    public void testOverBudgetExactDomainIsNotErasedByLegacyCanonicalization()
    {
        List<Range> ranges = IntStream.range(0, 1_001)
                .mapToObj(value -> Range.range(INTEGER, value * 3L, true, value * 3L + 1, true))
                .toList();
        Domain domain = Domain.create(ValueSet.ofRanges(ranges), false);
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.of(
                        USER_ID, domain,
                        STATUS, Domain.singleValue(VARCHAR, utf8Slice("active")))),
                TRUE,
                Map.of());

        ConstraintApplicationResult<ConnectorTableHandle> result = metadata.applyFilter(session, emptyTable(), constraint)
                .orElseThrow();
        ElasticsearchTableHandle handle = (ElasticsearchTableHandle) result.getHandle();

        assertThat(handle.constraint().isAll()).isTrue();
        assertThat(handle.remotePredicate()).contains(new ElasticsearchRemotePredicate.Term("status", "active"));
        assertThat(result.getRemainingFilter().getDomains().orElseThrow()).containsEntry(USER_ID, domain);
    }

    @Test
    public void testOverBudgetFinalRemoteCompositionRemainsLocal()
    {
        ElasticsearchRemotePredicate existing = new ElasticsearchRemotePredicate.MatchPhrase("message", "x".repeat(1_100_000));
        ElasticsearchTableHandle input = withRemotePredicate(emptyTable(), Optional.of(existing));

        assertThat(metadata.applyFilter(session, input, exactConstraint(10L))).isEmpty();
        assertThat(input.remotePredicate()).contains(existing);
    }

    @Test
    public void testTemporalBucketProjectionAggregationAndTopNPolicy()
    {
        ElasticsearchColumnHandle ts = new ElasticsearchColumnHandle(
                List.of("ts"),
                TimestampType.TIMESTAMP_MILLIS,
                new IndexMetadata.DateTimeType(List.of()),
                new Descriptor("ts"),
                true);
        Variable tsVar = new Variable("ts", TimestampType.TIMESTAMP_MILLIS);
        Call trunc = new Call(
                TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS,
                new FunctionName("date_trunc"),
                List.of(
                        new Constant(utf8Slice("month"), VARCHAR),
                        new Call(
                                TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS,
                                new FunctionName("at_timezone"),
                                List.of(
                                        new Call(TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS, new FunctionName("$cast"), List.of(tsVar)),
                                        new Constant(utf8Slice("Asia/Ho_Chi_Minh"), VARCHAR)))));

        // applyProjection pushes the temporal bucket as a synthetic column
        var projected = metadata.applyProjection(session, emptyTable(), List.of(trunc), Map.of("ts", ts)).orElseThrow();
        assertThat(projected.getProjections()).singleElement().isInstanceOf(Variable.class);
        ElasticsearchColumnHandle bucketColumn = (ElasticsearchColumnHandle) projected.getAssignments().getFirst().getColumn();
        Variable bucketVar = (Variable) projected.getProjections().getFirst();
        ElasticsearchTableHandle projectedTable = (ElasticsearchTableHandle) projected.getHandle();

        // Fixed-point: re-running applyProjection on the projected Variable is a no-op
        assertThat(metadata.applyProjection(session, projectedTable, List.of(bucketVar), Map.of(bucketVar.getName(), bucketColumn))).isEmpty();

        // applyTopN rejects synthetic bucket column
        assertThat(metadata.applyTopN(session, projectedTable, 5, List.of(new SortItem(bucketVar.getName(), SortOrder.ASC_NULLS_LAST)), Map.of(bucketVar.getName(), bucketColumn))).isEmpty();

        // applyAggregation accepts synthetic bucket column
        AggregateFunction count = new AggregateFunction("count", BIGINT, List.of(), List.of(), false, Optional.empty());
        var aggregated = metadata.applyAggregation(session, projectedTable, List.of(count), Map.of(bucketVar.getName(), bucketColumn), List.of(List.of(bucketColumn))).orElseThrow();
        ElasticsearchTableHandle aggregatedTable = (ElasticsearchTableHandle) aggregated.getHandle();
        assertThat(aggregatedTable.aggregation().orElseThrow().groupingColumns()).containsExactly(bucketColumn);

        // Disabled aggregation_pushdown_enabled blocks aggregation pushdown
        var aggDisabled = TestingConnectorSession.builder()
                .setPropertyMetadata(new ElasticsearchSessionProperties(new ElasticsearchConfig()).getSessionProperties())
                .setPropertyValues(Map.of("aggregation_pushdown_enabled", false))
                .build();
        assertThat(metadata.applyAggregation(aggDisabled, projectedTable, List.of(count), Map.of(bucketVar.getName(), bucketColumn), List.of(List.of(bucketColumn)))).isEmpty();
    }

    @Test
    public void testOverBudgetFinalLeafCompositionRemainsLocal()
    {
        ElasticsearchRemotePredicate existing = new ElasticsearchRemotePredicate.Or(IntStream.range(0, 1_000)
                .mapToObj(value -> (ElasticsearchRemotePredicate) new ElasticsearchRemotePredicate.Term("status", value))
                .toList());
        ElasticsearchTableHandle input = withRemotePredicate(emptyTable(), Optional.of(existing));

        assertThat(metadata.applyFilter(session, input, exactConstraint(10L))).isEmpty();
        assertThat(input.remotePredicate()).contains(existing);
    }

    private static Constraint exactConstraint(long value)
    {
        return new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(USER_ID, Domain.singleValue(INTEGER, value))),
                TRUE,
                Map.of());
    }

    private static Constraint rangeConstraint(Range range)
    {
        return new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(
                        USER_ID, Domain.create(ValueSet.ofRanges(range), false))),
                TRUE,
                Map.of());
    }

    private static ElasticsearchTableHandle emptyTable()
    {
        return new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty());
    }

    private static ElasticsearchColumnHandle analyzedTextColumn()
    {
        return new ElasticsearchColumnHandle(
                List.of("value"),
                VARCHAR,
                new IndexMetadata.PrimitiveType("text"),
                new VarcharDecoder.Descriptor("value"),
                false);
    }
}
