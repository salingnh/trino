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

import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.decoders.BooleanDecoder;
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.APPROXIMATE_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.APPROXIMATE_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.FULL_TEXT_UNSAFE_APPROXIMATE;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_EXPRESSION;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.SAFE;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.UNSAFE;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.APPROXIMATE;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.EXACT;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.PREFILTER;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LIKE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.MODULO_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static java.util.stream.IntStream.range;
import static org.assertj.core.api.Assertions.assertThat;

public class TestElasticsearchArrayPredicateTranslator
{
    @Test
    public void testContainsPrimitiveArray()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");

        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("numbers", arrayType), new Constant(42L, INTEGER)));

        assertThat(translate(contains, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Term("Numbers", 42L));
    }

    @Test
    public void testContainsBooleanArray()
    {
        ArrayType arrayType = new ArrayType(BOOLEAN);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("Flags"),
                arrayType,
                new PrimitiveType("boolean"),
                new BooleanDecoder.Descriptor("Flags"),
                false);

        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("flags", arrayType), new Constant(true, BOOLEAN)));

        assertThat(translate(contains, Map.of("flags", column)))
                .contains(new ElasticsearchRemotePredicate.Term("Flags", true));
    }

    @Test
    public void testContainsTimestampArray()
    {
        ArrayType arrayType = new ArrayType(TIMESTAMP_MILLIS);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("Times"),
                arrayType,
                new DateTimeType(List.of("strict_date_optional_time", "epoch_millis")),
                new TimestampDecoder.Descriptor("Times"),
                false);

        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("times", arrayType), new Constant(1_000_000L, TIMESTAMP_MILLIS)));

        assertThat(translate(contains, Map.of("times", column)))
                .contains(new ElasticsearchRemotePredicate.Term("Times", "1970-01-01T00:00:01"));
    }

    @Test
    public void testContainsTextArrayUsesKeywordSubfield()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("Tags"),
                arrayType,
                new PrimitiveType("text", Optional.of("keyword")),
                new VarcharDecoder.Descriptor("Tags"),
                false);

        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("tags", arrayType), new Constant(utf8Slice("ExactValue"), VARCHAR)));

        assertThat(translate(contains, Map.of("tags", column)))
                .contains(new ElasticsearchRemotePredicate.Term("Tags.keyword", "ExactValue"));
    }

    @Test
    public void testAnalyzedTextArrayRemainsResidual()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("tags", arrayType), new Constant(utf8Slice("value"), VARCHAR)));

        assertThat(translate(contains, Map.of("tags", column))).isEmpty();
    }

    @Test
    public void testArraysOverlapUsesTerms()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(new Variable("numbers", arrayType), new Constant(integerBlock(1, 2, 3), arrayType)));

        assertThat(translate(arraysOverlap, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Terms("Numbers", List.of(1L, 2L, 3L)));
    }

    @Test
    public void testArraysOverlapWithEmptyConstantArrayRemainsResidual()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(new Variable("numbers", arrayType), new Constant(integerBlock(), arrayType)));

        assertThat(translate(arraysOverlap, Map.of("numbers", column))).isEmpty();
    }

    @Test
    public void testArraysOverlapWithNullElementRemainsResidual()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        BlockBuilder builder = INTEGER.createBlockBuilder(null, 2);
        INTEGER.writeLong(builder, 1);
        builder.appendNull();
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(new Variable("numbers", arrayType), new Constant(builder.build(), arrayType)));

        assertThat(translate(arraysOverlap, Map.of("numbers", column))).isEmpty();
    }

    @Test
    public void testAnyMatchEqualityUsesTerm()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(42L, INTEGER))));

        assertThat(translate(anyMatch, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Term("Numbers", 42L));
    }

    @Test
    public void testAnyMatchInUsesTerms()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                IN_PREDICATE_FUNCTION_NAME,
                List.of(element, new Constant(integerBlock(1, 2, 3), arrayType))));

        assertThat(translate(anyMatch, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Terms("Numbers", List.of(1L, 2L, 3L)));
    }

    @Test
    public void testAnyMatchInOverTermValueBudgetRemainsLocal()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                IN_PREDICATE_FUNCTION_NAME,
                List.of(element, new Constant(integerBlock(1, 2, 3), arrayType))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                anyMatch,
                Map.of("numbers", column),
                SAFE,
                new ElasticsearchPredicateCompositionPolicy(2, 10, 10, 4_096)).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(anyMatch);
    }

    @Test
    public void testAnyMatchRangeUsesRange()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                GREATER_THAN_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(10L, INTEGER))));

        assertThat(translate(anyMatch, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Range(
                        "Numbers",
                        Optional.of(new ElasticsearchRemotePredicate.Bound(10L, false)),
                        Optional.empty()));
    }

    @Test
    public void testAnyMatchRangeConjunctionUsesSingleRange()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(10L, INTEGER))),
                        new Call(BOOLEAN, LESS_THAN_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(20L, INTEGER))))));

        assertThat(translate(anyMatch, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Range(
                        "Numbers",
                        Optional.of(new ElasticsearchRemotePredicate.Bound(10L, false)),
                        Optional.of(new ElasticsearchRemotePredicate.Bound(20L, false))));
    }

    @Test
    public void testAnyMatchDisjunctionPreservesExistentialSemantics()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                OR_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(1L, INTEGER))),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(2L, INTEGER))))));

        assertThat(translate(anyMatch, Map.of("numbers", column)))
                .contains(new ElasticsearchRemotePredicate.Terms("Numbers", List.of(1L, 2L)));
    }

    @Test
    public void testAnyMatchContradictionIsExactlyMatchNone()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(1L, INTEGER))),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(2L, INTEGER))))));

        assertThat(translate(anyMatch, Map.of("numbers", column))).contains(new ElasticsearchRemotePredicate.MatchNone());
    }

    @Test
    public void testPartialAnyMatchAndPrefiltersInEveryFullTextMode()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(greaterThan(element, 10), moduloIsZero(element, 2))));

        for (FullTextPushdownMode mode : FullTextPushdownMode.values()) {
            ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                    anyMatch, Map.of("numbers", integerArrayColumn("Numbers")), mode).orElseThrow();
            assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(lowerRange(10), PREFILTER));
            assertThat(translation.enforcement()).contains(PREFILTER);
            assertThat(translation.reason()).isEqualTo(PREFILTER_ANY_MATCH);
            assertThat(translation.remaining()).isEmpty();
            assertThat(translation.residual()).contains(anyMatch);
        }
    }

    @Test
    public void testPartialAnyMatchOrRequiresCandidateForEveryBranch()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                OR_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 10), moduloIsZero(element, 2))),
                        new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 20), moduloIsZero(element, 3))))));

        assertPrefilter(anyMatch, integerArrayColumn("Numbers"), new ElasticsearchRemotePredicate.Or(List.of(lowerRange(10), lowerRange(20))));

        Call missingBranch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN, OR_FUNCTION_NAME, List.of(greaterThan(element, 10), moduloIsZero(element, 2))));
        assertThat(translate(missingBranch, Map.of("numbers", integerArrayColumn("Numbers")))).isEmpty();
    }

    @Test
    public void testPartialAnyMatchAndCanSkipUnrestrictedOrAndNot()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        greaterThan(element, 10),
                        new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(greaterThan(element, 20), moduloIsZero(element, 2))),
                        new Call(BOOLEAN, NOT_FUNCTION_NAME, List.of(moduloIsZero(element, 3))))));

        assertPrefilter(anyMatch, integerArrayColumn("Numbers"), lowerRange(10));

        Call negated = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN, NOT_FUNCTION_NAME, List.of(greaterThan(element, 10))));
        assertThat(translate(negated, Map.of("numbers", integerArrayColumn("Numbers"))))
                .contains(new ElasticsearchRemotePredicate.Range("Numbers", Optional.empty(), Optional.of(new ElasticsearchRemotePredicate.Bound(10L, true))));
    }

    @Test
    public void testPartialAnyMatchPreservesFusedRangeSubtree()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                                greaterThan(element, 10),
                                new Call(BOOLEAN, LESS_THAN_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(20L, INTEGER))))),
                        moduloIsZero(element, 2))));

        assertPrefilter(anyMatch, integerArrayColumn("Numbers"), new ElasticsearchRemotePredicate.Range(
                "Numbers",
                Optional.of(new ElasticsearchRemotePredicate.Bound(10L, false)),
                Optional.of(new ElasticsearchRemotePredicate.Bound(20L, false))));
    }

    @Test
    public void testPartialAnyMatchKeepsIndependentDocumentRanges()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(greaterThan(element, 10), greaterThan(element, 20), moduloIsZero(element, 2))));

        assertPrefilter(anyMatch, integerArrayColumn("Numbers"), new ElasticsearchRemotePredicate.And(List.of(lowerRange(10), lowerRange(20))));
    }

    @Test
    public void testPartialAnyMatchRejectsUnsafeFloatingPointCandidate()
    {
        ElasticsearchColumnHandle column = new ElasticsearchColumnHandle(
                List.of("Numbers"), new ArrayType(DOUBLE), new PrimitiveType("double"), new DoubleDecoder.Descriptor("Numbers"), false);
        for (double value : new double[] {0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            Call anyMatch = anyMatch("numbers", new ArrayType(DOUBLE), element -> new Call(
                    BOOLEAN,
                    AND_FUNCTION_NAME,
                    List.of(
                            new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(value, DOUBLE))),
                            new Call(BOOLEAN, new FunctionName("is_finite"), List.of(element)))));
            assertThat(translate(anyMatch, Map.of("numbers", column))).isEmpty();
        }

        Call supported = anyMatch("numbers", new ArrayType(DOUBLE), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(10.0, DOUBLE))),
                        new Call(BOOLEAN, new FunctionName("is_finite"), List.of(element)))));
        assertPrefilter(supported, column, new ElasticsearchRemotePredicate.Term("Numbers", 10.0));
    }

    @Test
    public void testPartialAnyMatchRejectsUnsafeMapping()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 10), moduloIsZero(element, 2))));
        for (ElasticsearchColumnHandle column : List.of(
                new ElasticsearchColumnHandle(List.of("Numbers"), new ArrayType(INTEGER), new PrimitiveType("integer", Optional.empty(), true, false), new IntegerDecoder.Descriptor("Numbers"), false),
                new ElasticsearchColumnHandle(List.of("Numbers"), new ArrayType(INTEGER), new PrimitiveType("integer"), new IntegerDecoder.Descriptor("Numbers"), false, true, false))) {
            assertThat(translate(anyMatch, Map.of("numbers", column))).isEmpty();
        }
    }

    @Test
    public void testPartialAnyMatchRejectsOverBudgetCandidateWithoutLosingOrBranch()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                OR_FUNCTION_NAME,
                List.of(
                        new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 10), moduloIsZero(element, 2))),
                        new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                                new Call(BOOLEAN, IN_PREDICATE_FUNCTION_NAME, List.of(element, new Constant(integerBlock(1, 2, 3), new ArrayType(INTEGER)))),
                                moduloIsZero(element, 3))))));

        for (ElasticsearchPredicateCompositionPolicy policy : List.of(
                new ElasticsearchPredicateCompositionPolicy(2, 10, 10, 4_096),
                new ElasticsearchPredicateCompositionPolicy(10, 10, 1, 4_096),
                new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 1))) {
            ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                    anyMatch, Map.of("numbers", integerArrayColumn("Numbers")), SAFE, policy).orElseThrow();
            assertThat(translation.remotePredicate()).isEmpty();
            assertThat(translation.remaining()).isEmpty();
            assertThat(translation.residual()).contains(anyMatch);
        }
    }

    @Test
    public void testPartialAnyMatchRespectsBooleanDepthBudget()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        greaterThan(element, 10),
                        new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(
                                new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 20), moduloIsZero(element, 2))),
                                new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(greaterThan(element, 30), moduloIsZero(element, 3))))))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                anyMatch,
                Map.of("numbers", integerArrayColumn("Numbers")),
                SAFE,
                new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 4_096, 1)).orElseThrow();
        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(anyMatch);
    }

    @Test
    public void testPartialAnyMatchDoesNotUseNullOrForeignVariableAsCandidate()
    {
        Call anyMatch = anyMatch("numbers", new ArrayType(INTEGER), element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        greaterThan(element, 10),
                        greaterThan(new Variable("other", INTEGER), 20),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(null, INTEGER))))));

        assertPrefilter(anyMatch, integerArrayColumn("Numbers"), lowerRange(10));
    }

    @Test
    public void testAnyMatchAnalyzedTextRemainsResidual()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call anyMatch = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("value"), VARCHAR))));

        assertThat(translate(anyMatch, Map.of("tags", column))).isEmpty();
    }

    @Test
    public void testUnsafeContainsAnalyzedTextArrayUsesApproximateMatchPhrase()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("tags", arrayType), new Constant(utf8Slice("Nguyen Van"), VARCHAR)));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                contains,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"),
                APPROXIMATE));
        assertThat(translation.enforcement()).contains(APPROXIMATE);
        assertThat(translation.reason()).isEqualTo(APPROXIMATE_ARRAY);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeArraysOverlapAnalyzedTextArrayUsesApproximateMatchPhrases()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(new Variable("tags", arrayType), new Constant(varcharBlock("Nguyen Van", "Tran Thi"), arrayType)));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                arraysOverlap,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Or(List.of(
                new ElasticsearchRemotePredicate.Enforced(new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"), APPROXIMATE),
                new ElasticsearchRemotePredicate.Enforced(new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Tran Thi"), APPROXIMATE))));
        assertThat(translation.enforcement()).contains(APPROXIMATE);
        assertThat(translation.reason()).isEqualTo(ElasticsearchPredicateTranslation.Reason.BOOLEAN_OR);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnalyzedArrayMembershipRejectsOversizedBooleanDisjunction()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        List<ConnectorExpression> values = range(0, ElasticsearchPredicateCompositionPolicy.DEFAULT.maxBooleanClauses() + 1)
                .mapToObj(index -> (ConnectorExpression) new Constant(utf8Slice("value" + index), VARCHAR))
                .toList();
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(
                        new Variable("tags", arrayType),
                        new Call(arrayType, ARRAY_CONSTRUCTOR_FUNCTION_NAME, values)));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                arraysOverlap,
                Map.of("tags", analyzedTextArrayColumn("Tags")),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(arraysOverlap);
    }

    @Test
    public void testUnsafeAnalyzedArrayLeafRespectsRequestBudget()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        List<Call> predicates = List.of(
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        EQUAL_OPERATOR_FUNCTION_NAME,
                        List.of(element, new Constant(utf8Slice("x".repeat(100)), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        LIKE_FUNCTION_NAME,
                        List.of(element, new Constant(utf8Slice("x".repeat(100)), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        LIKE_FUNCTION_NAME,
                        List.of(element, new Constant(utf8Slice("x".repeat(100) + "%"), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        new FunctionName("starts_with"),
                        List.of(element, new Constant(utf8Slice("x".repeat(100)), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        new FunctionName("regexp_like"),
                        List.of(element, new Constant(utf8Slice("x".repeat(100)), VARCHAR)))));

        for (Call predicate : predicates) {
            ElasticsearchPredicateTranslation<ConnectorExpression> translation = ElasticsearchArrayPredicateTranslator.translate(
                    TestingConnectorSession.builder().build(),
                    predicate,
                    Map.of("tags", column),
                    UNSAFE,
                    new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 64)).orElseThrow();

            assertThat(translation.remotePredicate()).isEmpty();
            assertThat(translation.remaining()).isEmpty();
            assertThat(translation.residual()).contains(predicate);
        }
    }

    @Test
    public void testUnderBudgetUnsafeAnalyzedArrayLeavesStillPush()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        List<Call> predicates = List.of(
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        EQUAL_OPERATOR_FUNCTION_NAME,
                        List.of(element, new Constant(utf8Slice("value"), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        LIKE_FUNCTION_NAME,
                        List.of(element, new Constant(utf8Slice("value%"), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        new FunctionName("starts_with"),
                        List.of(element, new Constant(utf8Slice("value"), VARCHAR)))),
                anyMatch("tags", arrayType, element -> new Call(
                        BOOLEAN,
                        new FunctionName("regexp_like"),
                        List.of(element, new Constant(utf8Slice("value"), VARCHAR)))));

        for (Call predicate : predicates) {
            ElasticsearchPredicateTranslation<ConnectorExpression> translation = ElasticsearchArrayPredicateTranslator.translate(
                    TestingConnectorSession.builder().build(),
                    predicate,
                    Map.of("tags", column),
                    UNSAFE,
                    new ElasticsearchPredicateCompositionPolicy(10, 10, 10, 4_096)).orElseThrow();

            assertThat(translation.remotePredicate()).isPresent();
            assertThat(translation.enforcement()).contains(APPROXIMATE);
            assertThat(translation.remaining()).isEmpty();
            assertThat(translation.residual()).isEmpty();
        }
    }

    @Test
    public void testUnsafeAnyMatchEqualityAndInAnalyzedTextArrayAreApproximate()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call equality = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("Nguyen Van"), VARCHAR))));
        Call in = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                IN_PREDICATE_FUNCTION_NAME,
                List.of(element, new Constant(varcharBlock("Nguyen Van", "Tran Thi"), arrayType))));

        ElasticsearchPredicateTranslation<ConnectorExpression> equalityTranslation = translateWithContract(
                equality,
                Map.of("tags", column),
                UNSAFE).orElseThrow();
        ElasticsearchPredicateTranslation<ConnectorExpression> inTranslation = translateWithContract(
                in,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(equalityTranslation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"),
                APPROXIMATE));
        assertThat(equalityTranslation.enforcement()).contains(APPROXIMATE);
        assertThat(equalityTranslation.reason()).isEqualTo(APPROXIMATE_ANY_MATCH);
        assertThat(equalityTranslation.remaining()).isEmpty();
        assertThat(equalityTranslation.residual()).isEmpty();

        assertThat(inTranslation.enforcement()).contains(APPROXIMATE);
        assertThat(inTranslation.remotePredicate()).isPresent();
        assertThat(inTranslation.remaining()).isEmpty();
        assertThat(inTranslation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchLikeAndPrefixAnalyzedTextArrayUseScalarStrategies()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call literalLike = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("Nguyen Van"), VARCHAR))));
        Call containsLike = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("%Nguyen Van%"), VARCHAR))));
        Call prefixLike = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("Nguyen%"), VARCHAR))));
        Call startsWith = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                new FunctionName("starts_with"),
                List.of(element, new Constant(utf8Slice("Nguyen"), VARCHAR))));

        assertThat(translateWithContract(literalLike, Map.of("tags", column), UNSAFE).orElseThrow().remotePredicate())
                .contains(new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"),
                        APPROXIMATE));
        assertThat(translateWithContract(containsLike, Map.of("tags", column), UNSAFE).orElseThrow().remotePredicate())
                .contains(new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"),
                        APPROXIMATE));
        assertThat(translateWithContract(prefixLike, Map.of("tags", column), UNSAFE).orElseThrow().remotePredicate())
                .contains(new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrasePrefix("Tags", "Nguyen"),
                        APPROXIMATE));
        assertThat(translateWithContract(startsWith, Map.of("tags", column), UNSAFE).orElseThrow().remotePredicate())
                .contains(new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrasePrefix("Tags", "Nguyen"),
                        APPROXIMATE));
    }

    @Test
    public void testUnsafeAnyMatchUnsupportedLikeShapeRemainsLocal()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call unsupportedLike = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("Ng% yen"), VARCHAR))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                unsupportedLike,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).contains(unsupportedLike);
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchEscapedLikeUsesScalarStrategy()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call escapedLike = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(
                        element,
                        new Constant(utf8Slice("Nguyen\\%"), VARCHAR),
                        new Constant(utf8Slice("\\"), VARCHAR))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                escapedLike,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.Regexp("Tags", "Nguyen%"),
                APPROXIMATE));
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchRegexpAnalyzedTextArrayUsesScalarClassifier()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call regexp = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                new FunctionName("regexp_like"),
                List.of(element, new Constant(utf8Slice("nguyen.*van"), VARCHAR))));
        Call nonCapturingGroup = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                new FunctionName("regexp_like"),
                List.of(element, new Constant(utf8Slice("(?:nguyen|tran)"), VARCHAR))));

        ElasticsearchPredicateTranslation<ConnectorExpression> regexpTranslation = translateWithContract(
                regexp,
                Map.of("tags", column),
                UNSAFE).orElseThrow();
        ElasticsearchPredicateTranslation<ConnectorExpression> groupTranslation = translateWithContract(
                nonCapturingGroup,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(regexpTranslation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.Regexp("Tags", ".*(nguyen[^\n]*van).*"),
                APPROXIMATE));
        assertThat(groupTranslation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.Regexp("Tags", ".*((nguyen|tran)).*"),
                APPROXIMATE));
        assertThat(regexpTranslation.remaining()).isEmpty();
        assertThat(regexpTranslation.residual()).isEmpty();
        assertThat(groupTranslation.remaining()).isEmpty();
        assertThat(groupTranslation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchUnsupportedRegexpRemainsLocal()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call unsupportedRegexp = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                new FunctionName("regexp_like"),
                List.of(element, new Constant(utf8Slice("(?=nguyen)van"), VARCHAR))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                unsupportedRegexp,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(unsupportedRegexp);
    }

    @Test
    public void testUnsafeAnyMatchAnalyzedTextOrComposesEveryElementBranch()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call anyMatch = anyMatch("tags", arrayType, element -> {
            Call equality = new Call(
                    BOOLEAN,
                    EQUAL_OPERATOR_FUNCTION_NAME,
                    List.of(element, new Constant(utf8Slice("Nguyen Van"), VARCHAR)));
            Call prefix = new Call(
                    BOOLEAN,
                    LIKE_FUNCTION_NAME,
                    List.of(element, new Constant(utf8Slice("Tran%"), VARCHAR)));
            Call regexp = new Call(
                    BOOLEAN,
                    new FunctionName("regexp_like"),
                    List.of(element, new Constant(utf8Slice("Le.*Anh"), VARCHAR)));
            return new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(equality, prefix, regexp));
        });

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                anyMatch,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Or(List.of(
                new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrase("Tags", "Nguyen Van"),
                        APPROXIMATE),
                new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrasePrefix("Tags", "Tran"),
                        APPROXIMATE),
                new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.Regexp("Tags", ".*(Le[^\n]*Anh).*"),
                        APPROXIMATE))));
        assertThat(translation.enforcement()).contains(APPROXIMATE);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchAnalyzedTextPartialOrRemainsLocal()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call partialOr = anyMatch("tags", arrayType, element -> {
            Call equality = new Call(
                    BOOLEAN,
                    EQUAL_OPERATOR_FUNCTION_NAME,
                    List.of(element, new Constant(utf8Slice("Nguyen Van"), VARCHAR)));
            Call unsupported = new Call(
                    BOOLEAN,
                    LIKE_FUNCTION_NAME,
                    List.of(element, new Constant(utf8Slice("Ng% yen"), VARCHAR)));
            return new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(equality, unsupported));
        });

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                partialOr,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(partialOr);
    }

    @Test
    public void testUnsafeAnalyzedAnyMatchAndDoesNotCrossArrayElements()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call sameElementAnd = anyMatch("tags", arrayType, element -> new Call(
                BOOLEAN,
                AND_FUNCTION_NAME,
                List.of(
                        new Call(
                                BOOLEAN,
                                LIKE_FUNCTION_NAME,
                                List.of(element, new Constant(utf8Slice("Nguyen%"), VARCHAR))),
                        new Call(
                                BOOLEAN,
                                LIKE_FUNCTION_NAME,
                                List.of(element, new Constant(utf8Slice("%Van%"), VARCHAR))))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                sameElementAnd,
                Map.of("tags", column),
                UNSAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.remaining()).contains(sameElementAnd);
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testUnsafeAnyMatchFullTextPredicatesMustUseLambdaElement()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Variable outerVariable = new Variable("outer", VARCHAR);
        List<Call> predicates = List.of(
                anyMatch("tags", arrayType, _ -> new Call(
                        BOOLEAN,
                        LIKE_FUNCTION_NAME,
                        List.of(outerVariable, new Constant(utf8Slice("Nguyen%"), VARCHAR)))),
                anyMatch("tags", arrayType, _ -> new Call(
                        BOOLEAN,
                        new FunctionName("starts_with"),
                        List.of(outerVariable, new Constant(utf8Slice("Nguyen"), VARCHAR)))),
                anyMatch("tags", arrayType, _ -> new Call(
                        BOOLEAN,
                        new FunctionName("regexp_like"),
                        List.of(outerVariable, new Constant(utf8Slice("Nguyen"), VARCHAR)))));

        for (Call predicate : predicates) {
            ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                    predicate,
                    Map.of("tags", column),
                    UNSAFE).orElseThrow();

            assertThat(translation.remotePredicate()).isEmpty();
            assertThat(translation.remaining()).contains(predicate);
            assertThat(translation.residual()).isEmpty();
        }
    }

    @Test
    public void testAnyMatchInWithNullConstantPreservesTrueSet()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        BlockBuilder builder = INTEGER.createBlockBuilder(null, 2);
        INTEGER.writeLong(builder, 1);
        builder.appendNull();
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                IN_PREDICATE_FUNCTION_NAME,
                List.of(element, new Constant(builder.build(), arrayType))));

        assertThat(translate(anyMatch, Map.of("numbers", column))).contains(new ElasticsearchRemotePredicate.Term("Numbers", 1L));
    }

    @Test
    public void testExactArrayTranslationReportsExactEnforcement()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("numbers", arrayType), new Constant(42L, INTEGER)));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                contains,
                Map.of("numbers", column),
                SAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Term("Numbers", 42L));
        assertThat(translation.enforcement()).contains(EXACT);
        assertThat(translation.reason()).isEqualTo(EXACT_ARRAY);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testExactAnyMatchTranslationReportsExactEnforcement()
    {
        ArrayType arrayType = new ArrayType(INTEGER);
        ElasticsearchColumnHandle column = integerArrayColumn("Numbers");
        Call anyMatch = anyMatch("numbers", arrayType, element -> new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(42L, INTEGER))));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                anyMatch,
                Map.of("numbers", column),
                SAFE).orElseThrow();

        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Term("Numbers", 42L));
        assertThat(translation.enforcement()).contains(EXACT);
        assertThat(translation.reason()).isEqualTo(EXACT_ANY_MATCH);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    @Test
    public void testAnalyzedArrayTranslationRemainsLocalOutsideUnsafe()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle column = analyzedTextArrayColumn("Tags");
        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("tags", arrayType), new Constant(utf8Slice("value"), VARCHAR)));

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(
                contains,
                Map.of("tags", column),
                SAFE).orElseThrow();

        assertThat(translation.remotePredicate()).isEmpty();
        assertThat(translation.enforcement()).isEmpty();
        assertThat(translation.remaining()).contains(contains);
        assertThat(translation.residual()).isEmpty();
        assertThat(translation.reason()).isEqualTo(UNSUPPORTED_EXPRESSION);
    }

    @Test
    public void testApproximateArrayTranslationIsRepresentableWithoutExactStrengthening()
    {
        ElasticsearchRemotePredicate approximatePredicate = new ElasticsearchRemotePredicate.Enforced(
                new ElasticsearchRemotePredicate.MatchPhrase("Tags", "value"),
                ElasticsearchRemotePredicate.Enforcement.APPROXIMATE);

        ElasticsearchPredicateTranslation<ConnectorExpression> translation = ElasticsearchPredicateTranslation.approximate(
                approximatePredicate,
                FULL_TEXT_UNSAFE_APPROXIMATE);

        assertThat(translation.enforcement()).contains(ElasticsearchRemotePredicate.Enforcement.APPROXIMATE);
        assertThat(translation.remotePredicate()).contains(approximatePredicate);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).isEmpty();
    }

    private static void assertPrefilter(Call source, ElasticsearchColumnHandle column, ElasticsearchRemotePredicate candidate)
    {
        ElasticsearchPredicateTranslation<ConnectorExpression> translation = translateWithContract(source, Map.of("numbers", column), SAFE).orElseThrow();
        assertThat(translation.remotePredicate()).contains(new ElasticsearchRemotePredicate.Enforced(candidate, PREFILTER));
        assertThat(translation.enforcement()).contains(PREFILTER);
        assertThat(translation.reason()).isEqualTo(PREFILTER_ANY_MATCH);
        assertThat(translation.remaining()).isEmpty();
        assertThat(translation.residual()).contains(source);
    }

    private static Call greaterThan(Variable element, long value)
    {
        return new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(element, new Constant(value, INTEGER)));
    }

    private static Call moduloIsZero(Variable element, long divisor)
    {
        return new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(
                new Call(INTEGER, MODULO_FUNCTION_NAME, List.of(element, new Constant(divisor, INTEGER))),
                new Constant(0L, INTEGER)));
    }

    private static ElasticsearchRemotePredicate.Range lowerRange(long value)
    {
        return new ElasticsearchRemotePredicate.Range("Numbers", Optional.of(new ElasticsearchRemotePredicate.Bound(value, false)), Optional.empty());
    }

    private static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateWithContract(
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode)
    {
        return translateWithContract(expression, assignments, fullTextMode, ElasticsearchPredicateCompositionPolicy.DEFAULT);
    }

    private static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateWithContract(
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        return ElasticsearchArrayPredicateTranslator.translate(
                TestingConnectorSession.builder().build(),
                expression,
                assignments,
                fullTextMode,
                policy);
    }

    private static Optional<ElasticsearchRemotePredicate> translate(
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments)
    {
        return translateWithContract(expression, assignments, SAFE)
                .flatMap(ElasticsearchPredicateTranslation::remotePredicate);
    }

    private static Call anyMatch(String arrayName, ArrayType arrayType, Function<Variable, ConnectorExpression> body)
    {
        Variable element = new Variable("element", arrayType.getElementType());
        Lambda lambda = new Lambda(
                new FunctionType(List.of(arrayType.getElementType()), BOOLEAN),
                List.of(element),
                body.apply(element));
        return new Call(
                BOOLEAN,
                new FunctionName("any_match"),
                List.of(new Variable(arrayName, arrayType), lambda));
    }

    private static ElasticsearchColumnHandle integerArrayColumn(String remoteName)
    {
        return new ElasticsearchColumnHandle(
                List.of(remoteName),
                new ArrayType(INTEGER),
                new PrimitiveType("integer"),
                new IntegerDecoder.Descriptor(remoteName),
                false);
    }

    private static ElasticsearchColumnHandle analyzedTextArrayColumn(String remoteName)
    {
        return new ElasticsearchColumnHandle(
                List.of(remoteName),
                new ArrayType(VARCHAR),
                new PrimitiveType("text"),
                new VarcharDecoder.Descriptor(remoteName),
                false);
    }

    private static Block integerBlock(long... values)
    {
        BlockBuilder builder = INTEGER.createBlockBuilder(null, values.length);
        for (long value : values) {
            INTEGER.writeLong(builder, value);
        }
        return builder.build();
    }

    private static Block varcharBlock(String... values)
    {
        BlockBuilder builder = VARCHAR.createBlockBuilder(null, values.length);
        for (String value : values) {
            VARCHAR.writeSlice(builder, utf8Slice(value));
        }
        return builder.build();
    }

    @Test
    public void testInferredPrimitiveArrayRespectsPushdownMode()
    {
        ArrayType arrayType = new ArrayType(VARCHAR);
        ElasticsearchColumnHandle inferredColumn = new ElasticsearchColumnHandle(
                List.of("addresses"),
                arrayType,
                new PrimitiveType("text", Optional.of("keyword")),
                new VarcharDecoder.Descriptor("addresses"),
                false,
                false,
                true,
                true);
        Map<String, ColumnHandle> assignments = Map.of("addresses", inferredColumn);

        Call contains = new Call(
                BOOLEAN,
                new FunctionName("contains"),
                List.of(new Variable("addresses", arrayType), new Constant(utf8Slice("Việt Nam"), VARCHAR)));
        Call arraysOverlap = new Call(
                BOOLEAN,
                new FunctionName("arrays_overlap"),
                List.of(new Variable("addresses", arrayType), new Constant(varcharBlock("Việt Nam", "Hà Nội"), arrayType)));
        Call anyMatch = anyMatch("addresses", arrayType, element -> new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(element, new Constant(utf8Slice("Việt Nam"), VARCHAR))));

        for (Call expression : List.of(contains, arraysOverlap, anyMatch)) {
            var disabled = ElasticsearchArrayPredicateTranslator.translate(
                            TestingConnectorSession.builder().build(),
                            expression,
                            assignments,
                            SAFE,
                            ElasticsearchPredicateCompositionPolicy.DEFAULT,
                            false,
                            InferredArrayPushdownMode.DISABLED)
                    .orElseThrow();
            assertThat(disabled.remotePredicate()).isEmpty();
            assertThat(disabled.remaining()).contains(expression);

            var prefilter = ElasticsearchArrayPredicateTranslator.translate(
                            TestingConnectorSession.builder().build(),
                            expression,
                            assignments,
                            SAFE,
                            ElasticsearchPredicateCompositionPolicy.DEFAULT,
                            false,
                            InferredArrayPushdownMode.PREFILTER)
                    .orElseThrow();
            assertThat(prefilter.enforcement()).contains(PREFILTER);
            assertThat(prefilter.residual()).contains(expression);
            assertThat(prefilter.reason()).isEqualTo(expression == anyMatch ? PREFILTER_ANY_MATCH : PREFILTER_ARRAY);

            var exact = ElasticsearchArrayPredicateTranslator.translate(
                            TestingConnectorSession.builder().build(),
                            expression,
                            assignments,
                            SAFE,
                            ElasticsearchPredicateCompositionPolicy.DEFAULT,
                            false,
                            InferredArrayPushdownMode.EXACT)
                    .orElseThrow();
            assertThat(exact.enforcement()).contains(EXACT);
            assertThat(exact.residual()).isEmpty();
            assertThat(exact.reason()).isEqualTo(expression == anyMatch ? EXACT_ANY_MATCH : EXACT_ARRAY);
        }
    }
}
