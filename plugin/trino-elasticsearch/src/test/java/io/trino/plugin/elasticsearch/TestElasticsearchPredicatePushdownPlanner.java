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
import io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.decoders.ArrayDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.Constraint;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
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
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.SAFE;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.UNSAFE;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.APPROXIMATE;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.EXACT;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.PREFILTER;
import static io.trino.spi.expression.Constant.TRUE;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LIKE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

public class TestElasticsearchPredicatePushdownPlanner
{
    private static final ElasticsearchColumnHandle USER_ID = new ElasticsearchColumnHandle(
            ImmutableList.of("UserID"),
            INTEGER,
            new PrimitiveType("integer"),
            new IntegerDecoder.Descriptor("UserID"),
            true);

    @Test
    public void testExactDiscreteDomainMovesDirectlyToIr()
    {
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(USER_ID, Domain.multipleValues(INTEGER, List.of(1L, 2L, 3L)))),
                TRUE,
                Map.of());

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE);

        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.residualFilter().isAll()).isTrue();
        ElasticsearchRemotePredicate predicate = result.remotePredicate().orElseThrow();
        assertThat(predicate).isEqualTo(new ElasticsearchRemotePredicate.Terms("UserID", List.of(1L, 2L, 3L)));
        assertThat(predicate.enforcement()).isEqualTo(EXACT);
        assertThat(result.decisions()).hasSize(2);
        assertThat(result.decisions().get(0).reason()).isEqualTo(Reason.EXACT_DOMAIN);
        assertThat(result.decisions().get(1).reason()).isEqualTo(Reason.NOOP);
    }

    @Test
    public void testExactDiscreteDomainOverTermValueBudgetRemainsLocal()
    {
        Domain domain = Domain.multipleValues(INTEGER, List.of(1L, 2L, 3L));
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(USER_ID, domain)),
                TRUE,
                Map.of());
        ElasticsearchPredicateCompositionPolicy policy = new ElasticsearchPredicateCompositionPolicy(2, 10, 10, 4_096);

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE,
                policy);

        assertThat(result.remotePredicate()).isEmpty();
        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.residualFilter()).isEqualTo(TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(USER_ID, domain)));
    }

    @Test
    public void testNestedExactDomainsOverGlobalLeafBudgetRemainLocal()
    {
        ElasticsearchColumnHandle second = integerColumn("UserID2");
        ElasticsearchColumnHandle third = integerColumn("UserID3");
        ElasticsearchColumnHandle fourth = integerColumn("UserID4");
        ElasticsearchColumnHandle fifth = integerColumn("UserID5");
        Map<ColumnHandle, Domain> domains = Map.of(
                USER_ID, Domain.singleValue(INTEGER, 1L),
                second, Domain.singleValue(INTEGER, 2L),
                third, Domain.singleValue(INTEGER, 3L),
                fourth, Domain.singleValue(INTEGER, 4L),
                fifth, Domain.singleValue(INTEGER, 5L));
        Constraint constraint = new Constraint(TupleDomain.withColumnDomains(domains), TRUE, Map.of());

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE,
                new ElasticsearchPredicateCompositionPolicy(100, 10, 4, 4_096));

        assertThat(result.remotePredicate()).isEmpty();
        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.residualFilter()).isEqualTo(TupleDomain.withColumnDomains(domains));
    }

    @Test
    public void testAlternatingBooleanExpressionOverDepthBudgetRemainsLocal()
    {
        ConnectorExpression expression = like("value", "Alpha%");
        for (int index = 0; index < 3; index++) {
            String functionName = index % 2 == 0 ? OR_FUNCTION_NAME.getName() : AND_FUNCTION_NAME.getName();
            expression = new Call(
                    BOOLEAN,
                    new FunctionName(functionName),
                    List.of(expression, like("value", "Prefix" + index + "%")));
        }

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(keywordColumn(), (Call) expression),
                SAFE,
                new ElasticsearchPredicateCompositionPolicy(100, 10, 100, 4_096, 2));

        assertThat(result.remotePredicate()).isEmpty();
        assertThat(result.residualExpressions()).containsExactly(expression);
    }

    @Test
    public void testExactRangeMovesDirectlyToIr()
    {
        Domain domain = Domain.create(
                ValueSet.ofRanges(Range.range(INTEGER, 10L, true, 20L, false)),
                false);
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(USER_ID, domain)),
                TRUE,
                Map.of());

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE);

        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Range(
                "UserID",
                Optional.of(new ElasticsearchRemotePredicate.Bound(10L, true)),
                Optional.of(new ElasticsearchRemotePredicate.Bound(20L, false))));
    }

    @Test
    public void testExactLikePrefixMovesDirectlyToIr()
    {
        ElasticsearchColumnHandle column = keywordColumn();
        Constraint constraint = expressionConstraint(column, like("value", "Alpha%"));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE);

        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualExpressions()).isEmpty();
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Prefix("value", "Alpha"));
    }

    @Test
    public void testStartsWithMovesDirectlyToIr()
    {
        ElasticsearchColumnHandle column = keywordColumn();
        Call startsWith = new Call(
                BOOLEAN,
                new FunctionName("starts_with"),
                ImmutableList.of(
                        new Variable("value", VARCHAR),
                        new Constant(utf8Slice("AbC"), VARCHAR)));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(column, startsWith),
                SAFE);

        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Prefix("value", "AbC"));
    }

    @Test
    public void testSubstringPrefixMovesDirectlyToIr()
    {
        ElasticsearchColumnHandle column = keywordColumn();
        Call substring = new Call(
                VARCHAR,
                new FunctionName("substring"),
                ImmutableList.of(
                        new Variable("value", VARCHAR),
                        new Constant(1L, BIGINT),
                        new Constant(3L, BIGINT)));
        Call equals = new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                ImmutableList.of(
                        substring,
                        new Constant(utf8Slice("AbC"), VARCHAR)));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(column, equals),
                SAFE);

        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Prefix("value", "AbC"));
    }

    @Test
    public void testAnyMatchUsesDedicatedDiagnosticReason()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                ImmutableList.of("Numbers"),
                arrayType,
                new PrimitiveType("integer"),
                new IntegerDecoder.Descriptor("Numbers"),
                false);
        Variable element = new Variable("element", INTEGER);
        Lambda lambda = new Lambda(
                new FunctionType(List.of(INTEGER), BOOLEAN),
                List.of(element),
                new Call(
                        BOOLEAN,
                        EQUAL_OPERATOR_FUNCTION_NAME,
                        List.of(element, new Constant(42L, INTEGER))));
        Call anyMatch = new Call(
                BOOLEAN,
                new FunctionName("any_match"),
                List.of(new Variable("numbers", arrayType), lambda));
        Constraint constraint = new Constraint(
                TupleDomain.all(),
                anyMatch,
                Map.of("numbers", column));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE);

        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Term("Numbers", 42L));
        assertThat(result.decisions()).singleElement()
                .satisfies(decision -> assertThat(decision.reason()).isEqualTo(Reason.EXACT_ANY_MATCH));
    }

    @Test
    public void testSafeAnalyzedDiscreteDomainIsPlannerOwnedResidual()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Domain domain = Domain.singleValue(VARCHAR, utf8Slice("Alpha Beta"));
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, domain)),
                TRUE,
                Map.of());

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                SAFE);

        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.residualFilter())
                .isEqualTo(TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, domain)));
        assertThat(result.remotePredicate()).isEmpty();
        assertThat(result.decisions()).hasSize(2);
        assertThat(result.decisions().get(0).reason()).isEqualTo(Reason.FULL_TEXT_SAFE_UNPROVEN);
        assertThat(result.decisions().get(1).reason()).isEqualTo(Reason.NOOP);
    }

    @Test
    public void testSafeAnalyzedLikeIsPlannerOwnedResidual()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Call expression = like("value", "%Alpha%");

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(column, expression),
                SAFE);

        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualExpressions()).containsExactly(expression);
        assertThat(result.remotePredicate()).isEmpty();
    }

    @Test
    public void testSafeKeywordRegexpUsesLosslessCandidateAndResidual()
    {
        ElasticsearchColumnHandle column = keywordColumn();
        Call regexp = new Call(
                BOOLEAN,
                new FunctionName("regexp_like"),
                ImmutableList.of(
                        new Variable("value", VARCHAR),
                        new Constant(utf8Slice("foo"), VARCHAR)));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(column, regexp),
                SAFE);

        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualExpressions()).containsExactly(regexp);
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.Regexp("value", ".*(foo).*"),
                PREFILTER));
        assertThat(result.decisions()).singleElement()
                .satisfies(decision -> {
                    assertThat(decision.reason()).isEqualTo(Reason.FULL_TEXT_SAFE_PREFILTER);
                    assertThat(decision.enforcement()).contains(PREFILTER);
                    assertThat(decision.residualPresent()).isTrue();
                });
    }

    @Test
    public void testSafeKeywordRegexpEndAnchorKeepsTerminalNewlineCandidates()
    {
        ElasticsearchColumnHandle column = keywordColumn();
        Call regexp = new Call(BOOLEAN, new FunctionName("regexp_like"), ImmutableList.of(new Variable("value", VARCHAR), new Constant(utf8Slice("^foo$"), VARCHAR)));
        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(), expressionConstraint(column, regexp), SAFE);
        assertThat(result.residualExpressions()).containsExactly(regexp);
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.Regexp("value", "(foo)(\n)?"), PREFILTER));
    }

    @Test
    public void testWholeAnalyzedArrayDomainRemainsLocal()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("names"),
                arrayType,
                new PrimitiveType("text"),
                new ArrayDecoder.Descriptor(new VarcharDecoder.Descriptor("names")),
                false);
        BlockBuilder values = VARCHAR.createBlockBuilder(null, 1);
        VARCHAR.writeSlice(values, utf8Slice("Nguyen Van"));
        Constraint constraint = new Constraint(TupleDomain.withColumnDomains(
                Map.<ColumnHandle, Domain>of(column, Domain.singleValue(arrayType, values.build()))));

        for (FullTextPushdownMode mode : FullTextPushdownMode.values()) {
            ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                    TestingConnectorSession.builder().build(), constraint, mode);

            assertThat(result.remotePredicate()).isEmpty();
            assertThat(result.remainingConstraint().getSummary()).isEqualTo(constraint.getSummary());
            assertThat(result.residualFilter().isAll()).isTrue();
        }
    }

    @Test
    public void testUnsafeAnalyzedStartsWithRemovesSyntheticRange()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Call expression = new Call(
                BOOLEAN,
                new FunctionName("starts_with"),
                List.of(new Variable("value", VARCHAR), new Constant(utf8Slice("nguyen"), VARCHAR)));
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(
                        column, ElasticsearchPredicatePushdownPlanner.createLikePrefixDomain(VARCHAR, utf8Slice("nguyen")).orElseThrow())),
                expression,
                Map.of("value", column));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(), constraint, UNSAFE);

        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualFilter().isAll()).isTrue();
        assertThat(result.residualExpressions()).isEmpty();
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrasePrefix("value", "nguyen"), APPROXIMATE));

        ElasticsearchPredicatePushdownPlanner.Result rejected = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                UNSAFE,
                new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 1));
        assertThat(rejected.remotePredicate()).isEmpty();
        assertThat(rejected.residualExpressions()).containsExactly(expression);
    }

    @Test
    public void testAnalyzedStartsWithPreservesIndependentRangesAndSafeModes()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Call expression = new Call(
                BOOLEAN,
                new FunctionName("starts_with"),
                List.of(new Variable("value", VARCHAR), new Constant(utf8Slice("nguyen"), VARCHAR)));
        Domain syntheticDomain = ElasticsearchPredicatePushdownPlanner.createLikePrefixDomain(VARCHAR, utf8Slice("nguyen")).orElseThrow();
        Domain narrowerDomain = Domain.create(ValueSet.ofRanges(
                Range.range(VARCHAR, utf8Slice("nguyen a"), true, utf8Slice("nguyen z"), false)), false);

        for (FullTextPushdownMode mode : FullTextPushdownMode.values()) {
            for (Domain domain : List.of(syntheticDomain, narrowerDomain)) {
                if (mode == UNSAFE && domain.equals(syntheticDomain)) {
                    continue;
                }
                Constraint constraint = new Constraint(
                        TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, domain)),
                        expression,
                        Map.of("value", column));

                ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                        TestingConnectorSession.builder().build(), constraint, mode);

                assertThat(result.remainingConstraint().getSummary()).isEqualTo(constraint.getSummary());
                if (mode != UNSAFE) {
                    assertThat(result.remotePredicate()).isEmpty();
                    assertThat(result.residualExpressions()).containsExactly(expression);
                }
            }
        }

        Call conjunction = new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(expression, like("value", "%van%")));
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, syntheticDomain)),
                conjunction,
                Map.of("value", column));
        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(), constraint, UNSAFE);
        assertThat(result.remainingConstraint().getSummary()).isEqualTo(constraint.getSummary());
    }

    @Test
    public void testUnsafeAnalyzedPrefixLikeRemovesSyntheticRange()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Domain syntheticDomain = ElasticsearchPredicatePushdownPlanner.createLikePrefixDomain(VARCHAR, utf8Slice("Alpha"))
                .orElseThrow();
        Constraint constraint = new Constraint(
                TupleDomain.withColumnDomains(Map.<ColumnHandle, Domain>of(column, syntheticDomain)),
                like("value", "Alpha%"),
                Map.of("value", column));

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                constraint,
                UNSAFE);

        assertThat(result.remainingConstraint().getSummary().isAll()).isTrue();
        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualFilter().isAll()).isTrue();
        assertThat(result.residualExpressions()).isEmpty();
        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrasePrefix("value", "Alpha"),
                APPROXIMATE));
    }

    @Test
    public void testOversizedUnsafeAnalyzedFullTextLeavesRemainLocal()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        ElasticsearchPredicateCompositionPolicy policy = new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 128);

        List<Call> expressions = List.of(
                like("value", "x".repeat(100)),
                new Call(
                        BOOLEAN,
                        new FunctionName("starts_with"),
                        List.of(new Variable("value", VARCHAR), new Constant(utf8Slice("x".repeat(100)), VARCHAR))),
                new Call(
                        BOOLEAN,
                        new FunctionName("regexp_like"),
                        List.of(new Variable("value", VARCHAR), new Constant(utf8Slice("x".repeat(100)), VARCHAR))));

        for (Call expression : expressions) {
            ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                    TestingConnectorSession.builder().build(),
                    expressionConstraint(column, expression),
                    UNSAFE,
                    policy);

            assertThat(result.remotePredicate()).isEmpty();
            assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
            assertThat(result.residualExpressions()).containsExactly(expression);
        }
    }

    @Test
    public void testUnderBudgetUnsafeAnalyzedFullTextLeafStillPushes()
    {
        ElasticsearchColumnHandle column = analyzedTextColumn();
        Call expression = like("value", "Alpha%");

        ElasticsearchPredicatePushdownPlanner.Result result = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                expressionConstraint(column, expression),
                UNSAFE,
                new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 4_096));

        assertThat(result.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrasePrefix("value", "Alpha"),
                APPROXIMATE));
        assertThat(result.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(result.residualExpressions()).isEmpty();
    }

    private static Constraint expressionConstraint(ElasticsearchColumnHandle column, Call expression)
    {
        return new Constraint(
                TupleDomain.all(),
                expression,
                Map.of("value", column));
    }

    private static Call like(String variableName, String pattern)
    {
        return new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                ImmutableList.of(
                        new Variable(variableName, VARCHAR),
                        new Constant(utf8Slice(pattern), VARCHAR)));
    }

    private static ElasticsearchColumnHandle keywordColumn()
    {
        return new ElasticsearchColumnHandle(
                ImmutableList.of("value"),
                VARCHAR,
                new PrimitiveType("keyword"),
                new VarcharDecoder.Descriptor("value"),
                true);
    }

    private static ElasticsearchColumnHandle integerColumn(String field)
    {
        return new ElasticsearchColumnHandle(
                ImmutableList.of(field),
                INTEGER,
                new PrimitiveType("integer"),
                new IntegerDecoder.Descriptor(field),
                true);
    }

    private static ElasticsearchColumnHandle analyzedTextColumn()
    {
        return new ElasticsearchColumnHandle(
                ImmutableList.of("value"),
                VARCHAR,
                new PrimitiveType("text"),
                new VarcharDecoder.Descriptor("value"),
                false);
    }
}
