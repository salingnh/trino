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

import com.fasterxml.jackson.databind.json.JsonMapper;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.decoders.ArrayDecoder;
import io.trino.plugin.elasticsearch.decoders.RowDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.connector.Constraint;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FieldDereference;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.RowType;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.airlift.json.JsonCodec.jsonCodec;
import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.FullTextPushdownMode.SAFE;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.EXACT;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.PREFILTER;
import static io.trino.spi.expression.Constant.TRUE;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IS_NULL_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.RowType.field;
import static io.trino.spi.type.RowType.rowType;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchObjectArrayPredicateTranslator
{
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RowType ROW = rowType(field("Name", VARCHAR), field("City", VARCHAR));
    private static final ArrayType ARRAY = new ArrayType(ROW);
    private static final Variable ELEMENT = new Variable("u", ROW);
    private static final FieldDereference NAME = new FieldDereference(VARCHAR, ELEMENT, 0);
    private static final FieldDereference CITY = new FieldDereference(VARCHAR, ELEMENT, 1);
    private static final Call BINH = new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(NAME, new Constant(utf8Slice("Bình"), VARCHAR)));
    private static final Call HUE = new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(CITY, new Constant(utf8Slice("Huế"), VARCHAR)));
    private static final Call CITY_NULL = new Call(BOOLEAN, IS_NULL_FUNCTION_NAME, List.of(CITY));
    private static final Call CITY_PRESENT = new Call(BOOLEAN, NOT_FUNCTION_NAME, List.of(CITY_NULL));

    @Test
    void testNestedAndKeepsBothConditionsInOneQuery()
            throws Exception
    {
        Call filter = anyMatch(new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(BINH, HUE)));
        var translation = translate(filter, true, false);
        assertThat(translation.enforcement()).contains(EXACT);
        assertThat(translation.residual()).isEmpty();
        assertThat(translation.remaining()).isEmpty();

        ElasticsearchRemotePredicate predicate = translation.remotePredicate().orElseThrow();
        var codec = jsonCodec(ElasticsearchRemotePredicate.class);
        assertThat(codec.fromJson(codec.toJson(predicate))).isEqualTo(predicate);
        assertThat(ElasticsearchRemotePredicateQueryBuilder.build(predicate)).isEqualTo(JSON.readTree(
                """
                {"nested":{"path":"Users","score_mode":"none","query":{"bool":{"filter":[
                    {"term":{"Users.Name":"Bình"}},
                    {"term":{"Users.City":"Huế"}}
                ]}}}}
                """));
    }

    @Test
    void testObjectAndIsOnlyPrefilterAndSimpleOrIsExact()
    {
        Call and = anyMatch(new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(BINH, HUE)));
        assertThat(translate(and, false, true).enforcement()).contains(PREFILTER);
        assertThat(translate(and, false, true).residual()).contains(and);
        assertThat(translate(and, false, true).remotePredicate().orElseThrow())
                .isInstanceOfSatisfying(ElasticsearchRemotePredicate.Enforced.class, enforced ->
                        assertThat(enforced.predicate()).isInstanceOf(ElasticsearchRemotePredicate.And.class));

        Call or = anyMatch(new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(BINH, HUE)));
        for (boolean nested : List.of(false, true)) {
            var translation = translate(or, nested, false);
            assertThat(translation.enforcement()).contains(EXACT);
            var query = ElasticsearchRemotePredicateQueryBuilder.build(translation.remotePredicate().orElseThrow());
            assertThat(query.at(nested ? "/nested/query/bool/minimum_should_match" : "/bool/minimum_should_match").asInt()).isEqualTo(1);
        }

        Call mixedOr = anyMatch(new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(BINH, HUE)), CITY_PRESENT)));
        assertThat(translate(mixedOr, false, false).residual()).contains(mixedOr);
        assertThat(translate(mixedOr, true, false).enforcement()).contains(EXACT);
    }

    @Test
    void testNullFilterNeedsAVisibleNestedElement()
    {
        Call guardedNull = anyMatch(new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(BINH, CITY_NULL)));
        var nested = translate(guardedNull, true, false);
        assertThat(nested.enforcement()).contains(EXACT);
        assertThat(ElasticsearchRemotePredicateQueryBuilder.build(nested.remotePredicate().orElseThrow())
                .at("/nested/query/bool/filter/1/bool/must_not/0/exists/field").asText()).isEqualTo("Users.City");
        var object = translate(guardedNull, false, false);
        assertThat(object.residual()).contains(guardedNull);
        assertThat(ElasticsearchRemotePredicateQueryBuilder.build(object.remotePredicate().orElseThrow())
                .at("/term/Users.Name").asText()).isEqualTo("Bình");

        for (Call filter : List.of(anyMatch(CITY_NULL), anyMatch(new Call(BOOLEAN, OR_FUNCTION_NAME, List.of(BINH, CITY_NULL))))) {
            for (boolean nestedMapping : List.of(false, true)) {
                assertThat(translate(filter, nestedMapping, false).remotePredicate()).isEmpty();
                assertThat(translate(filter, nestedMapping, false).residual()).contains(filter);
                var scripted = translate(filter, nestedMapping, true);
                assertThat(scripted.enforcement()).contains(PREFILTER);
                assertThat(scripted.residual()).contains(filter);
                assertThat(scripted.remotePredicate().orElseThrow()).isInstanceOfSatisfying(ElasticsearchRemotePredicate.Enforced.class, enforced ->
                        assertThat(enforced.predicate()).isInstanceOfSatisfying(ElasticsearchRemotePredicate.SourceScript.class, source -> {
                            assertThat(source.parameters()).containsValue(ElasticsearchRemotePredicate.Value.of("City"));
                            assertThat(source.source()).contains("== null").doesNotContain("City", "Bình");
                        }));
            }
        }
    }

    @Test
    void testIsNotNullUsesExistsWithinTheCorrectScope()
    {
        for (boolean nested : List.of(false, true)) {
            var translation = translate(anyMatch(CITY_PRESENT), nested, false);
            assertThat(translation.enforcement()).contains(EXACT);
            assertThat(ElasticsearchRemotePredicateQueryBuilder.build(translation.remotePredicate().orElseThrow())
                    .at(nested ? "/nested/query/exists/field" : "/exists/field").asText()).isEqualTo("Users.City");
        }
    }

    @Test
    void testSeparateAnyMatchCallsKeepSeparateNestedScopes()
    {
        Call filter = new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(anyMatch(BINH), anyMatch(HUE)));
        var plan = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                new Constraint(TupleDomain.all(), filter, Map.of("users", column(true))),
                SAFE);
        assertThat(plan.remainingConstraint().getExpression()).isEqualTo(TRUE);
        assertThat(plan.residualExpressions()).isEmpty();
        var query = ElasticsearchRemotePredicateQueryBuilder.build(plan.remotePredicate().orElseThrow());
        assertThat(query.at("/bool/filter/0/nested/query/term/Users.Name").asText()).isEqualTo("Bình");
        assertThat(query.at("/bool/filter/1/nested/query/term/Users.City").asText()).isEqualTo("Huế");
    }

    @Test
    void testInferredObjectArrayRespectsPushdownMode()
    {
        Call filter = anyMatch(new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(BINH, HUE)));
        ElasticsearchColumnHandle inferredNested = column(true, true);

        var disabled = translate(filter, inferredNested, false, InferredArrayPushdownMode.DISABLED);
        assertThat(disabled.remotePredicate()).isEmpty();
        assertThat(disabled.remaining()).contains(filter);

        var prefilter = translate(filter, inferredNested, false, InferredArrayPushdownMode.PREFILTER);
        assertThat(prefilter.enforcement()).contains(PREFILTER);
        assertThat(prefilter.residual()).contains(filter);
        assertThat(prefilter.remotePredicate().orElseThrow()).isInstanceOf(ElasticsearchRemotePredicate.Enforced.class);

        var exact = translate(filter, inferredNested, false, InferredArrayPushdownMode.EXACT);
        assertThat(exact.enforcement()).contains(EXACT);
        assertThat(exact.residual()).isEmpty();
        assertThat(exact.remotePredicate().orElseThrow()).isInstanceOf(ElasticsearchRemotePredicate.Nested.class);

        // A non-nested object array with a multi-field AND must remain PREFILTER even in EXACT mode.
        ElasticsearchColumnHandle inferredObject = column(false, true);
        var objectExact = translate(filter, inferredObject, false, InferredArrayPushdownMode.EXACT);
        assertThat(objectExact.enforcement()).contains(PREFILTER);
        assertThat(objectExact.residual()).contains(filter);
    }

    @Test
    void testNativeRangeInBetweenAndMultiTypeObjectArrays()
            throws Exception
    {
        RowType typedRow = rowType(
                field("Name", VARCHAR),
                field("Age", BIGINT),
                field("Score", DOUBLE),
                field("Active", BOOLEAN),
                field("CreatedAt", TIMESTAMP_MILLIS));
        ArrayType typedArray = new ArrayType(typedRow);
        Variable item = new Variable("m", typedRow);
        FieldDereference name = new FieldDereference(VARCHAR, item, 0);
        FieldDereference age = new FieldDereference(BIGINT, item, 1);
        FieldDereference score = new FieldDereference(DOUBLE, item, 2);
        FieldDereference active = new FieldDereference(BOOLEAN, item, 3);
        FieldDereference createdAt = new FieldDereference(TIMESTAMP_MILLIS, item, 4);
        IndexMetadata.ObjectType typedMapping = new IndexMetadata.ObjectType(
                List.of(
                        new IndexMetadata.Field(false, false, "Name", new IndexMetadata.PrimitiveType("keyword")),
                        new IndexMetadata.Field(false, false, "Age", new IndexMetadata.PrimitiveType("long")),
                        new IndexMetadata.Field(false, false, "Score", new IndexMetadata.PrimitiveType("double")),
                        new IndexMetadata.Field(false, false, "Active", new IndexMetadata.PrimitiveType("boolean")),
                        new IndexMetadata.Field(false, false, "CreatedAt", new IndexMetadata.DateTimeType(List.of()))),
                Optional.of(new IndexMetadata.ObjectArrayMapping(true, Set.of("Name", "Age", "Score", "Active", "CreatedAt"), false)));
        ElasticsearchColumnHandle nestedColumn = new ElasticsearchColumnHandle(
                List.of("Items"),
                typedArray,
                typedMapping,
                new ArrayDecoder.Descriptor(new RowDecoder.Descriptor("Items", List.of())),
                false,
                false,
                false,
                false);

        Lambda rangeLambda = new Lambda(
                new FunctionType(List.of(typedRow), BOOLEAN),
                List.of(item),
                new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                        new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(age, new Constant(18L, BIGINT))),
                        new Call(BOOLEAN, LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, List.of(age, new Constant(65L, BIGINT))),
                        new Call(BOOLEAN, new FunctionName("$between"), List.of(name, new Constant(utf8Slice("2000-01-01"), VARCHAR), new Constant(utf8Slice("2025-12-31"), VARCHAR))),
                        new Call(BOOLEAN, IN_PREDICATE_FUNCTION_NAME, List.of(score, new Call(new ArrayType(DOUBLE), ARRAY_CONSTRUCTOR_FUNCTION_NAME, List.of(new Constant(1.5, DOUBLE), new Constant(2.5, DOUBLE))))),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(active, new Constant(true, BOOLEAN))),
                        new Call(BOOLEAN, GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, List.of(createdAt, new Constant(946_684_800_000_000L, TIMESTAMP_MILLIS))))));
        Call filter = new Call(BOOLEAN, new FunctionName("any_match"), List.of(new Variable("items", typedArray), rangeLambda));
        var result = ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        filter,
                        Map.of("items", nestedColumn),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        false,
                        true,
                        InferredArrayPushdownMode.PREFILTER)
                .orElseThrow();
        assertThat(result.enforcement()).contains(EXACT);
        assertThat(result.residual()).isEmpty();
        var query = ElasticsearchRemotePredicateQueryBuilder.build(result.remotePredicate().orElseThrow());
        assertThat(query.at("/nested/query/bool/filter/0/range/Items.Age/gt").asLong()).isEqualTo(18L);
        assertThat(query.at("/nested/query/bool/filter/1/range/Items.Age/lte").asLong()).isEqualTo(65L);
        assertThat(query.at("/nested/query/bool/filter/2/range/Items.Name/gte").asText()).isEqualTo("2000-01-01");
        assertThat(query.at("/nested/query/bool/filter/2/range/Items.Name/lte").asText()).isEqualTo("2025-12-31");
        assertThat(query.at("/nested/query/bool/filter/3/terms/Items.Score")).hasSize(2);
        assertThat(query.at("/nested/query/bool/filter/4/term/Items.Active").asBoolean()).isTrue();
        assertThat(query.at("/nested/query/bool/filter/5/range/Items.CreatedAt/gte").asText()).isEqualTo("2000-01-01T00:00:00");

        // Unsafe IEEE-754 signed zero / NaN must not become native Term/Range predicates.
        Call unsafeZero = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("items", typedArray),
                new Lambda(
                        new FunctionType(List.of(typedRow), BOOLEAN),
                        List.of(item),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(score, new Constant(0.0, DOUBLE))))));
        var zeroResult = ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        unsafeZero,
                        Map.of("items", nestedColumn),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        false,
                        false,
                        InferredArrayPushdownMode.PREFILTER)
                .orElseThrow();
        assertThat(zeroResult.remotePredicate()).isEmpty();
    }

    @Test
    void testNestedCastTryCastAndDatePushdown()
            throws Exception
    {
        RowType eavRow = rowType(field("type", VARCHAR), field("value", VARCHAR));
        ArrayType eavArray = new ArrayType(eavRow);
        Variable m = new Variable("m", eavRow);
        FieldDereference typeField = new FieldDereference(VARCHAR, m, 0);
        FieldDereference valueField = new FieldDereference(VARCHAR, m, 1);
        ElasticsearchColumnHandle nestedInferred = new ElasticsearchColumnHandle(
                List.of("metadata"),
                eavArray,
                new IndexMetadata.ObjectType(
                        List.of(
                                new IndexMetadata.Field(false, false, "type", new IndexMetadata.PrimitiveType("keyword")),
                                new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("keyword"))),
                        Optional.of(new IndexMetadata.ObjectArrayMapping(true, Set.of("type", "value"), true))),
                new ArrayDecoder.Descriptor(new RowDecoder.Descriptor("metadata", List.of())),
                false,
                false,
                false,
                true);

        // Q2a: type = 'recommend_status' AND CAST(value AS BIGINT) > 80 -> PREFILTER with Or(Term, NotExists) + ScalarScript
        Call typeMatch = new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(typeField, new Constant(utf8Slice("recommend_status"), VARCHAR)));
        Call castGt80 = new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(
                new Call(BIGINT, CAST_FUNCTION_NAME, List.of(valueField)),
                new Constant(80L, BIGINT)));
        Call q2a = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(typeMatch, castGt80)))));

        var q2aResult = translateWithScalarScript(q2a, nestedInferred, InferredArrayPushdownMode.EXACT);
        assertThat(q2aResult.enforcement()).contains(PREFILTER);
        assertThat(q2aResult.residual()).contains(q2a);
        var q2aQuery = ElasticsearchRemotePredicateQueryBuilder.build(q2aResult.remotePredicate().orElseThrow());
        assertThat(q2aQuery.at("/nested/path").asText()).isEqualTo("metadata");
        assertThat(q2aQuery.at("/nested/query/bool/filter/0/bool/should/0/term/metadata.type").asText()).isEqualTo("recommend_status");
        assertThat(q2aQuery.at("/nested/query/bool/filter/0/bool/should/1/bool/must_not/0/exists/field").asText()).isEqualTo("metadata.type");
        assertThat(q2aQuery.at("/nested/query/bool/filter/1/script/script/source").asText()).contains("sqlExtendedCast(");

        // Reversed order: CAST(value AS BIGINT) > 80 AND type = 'recommend_status' -> single ScalarScript preserving left-to-right errors.
        Call q2aReversed = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(castGt80, typeMatch)))));
        var q2aRevResult = translateWithScalarScript(q2aReversed, nestedInferred, InferredArrayPushdownMode.EXACT);
        assertThat(q2aRevResult.enforcement()).contains(PREFILTER);
        var q2aRevQuery = ElasticsearchRemotePredicateQueryBuilder.build(q2aRevResult.remotePredicate().orElseThrow());
        assertThat(q2aRevQuery.at("/nested/query/script/script/params/field_x0").asText()).isEqualTo("metadata.value");
        assertThat(q2aRevQuery.at("/nested/query/script/script/params/field_x1").asText()).isEqualTo("metadata.type");

        // Q2b: TRY_CAST(value AS BIGINT) > 80 -> EXACT under EXACT mode, PREFILTER under PREFILTER mode, unsupported under DISABLED.
        Call tryCastGt80 = new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(
                new Call(BIGINT, new FunctionName("$try_cast"), List.of(valueField)),
                new Constant(80L, BIGINT)));
        Call q2b = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(typeMatch, tryCastGt80)))));

        var q2bPrefilter = translateWithScalarScript(q2b, nestedInferred, InferredArrayPushdownMode.PREFILTER);
        assertThat(q2bPrefilter.enforcement()).contains(PREFILTER);
        assertThat(q2bPrefilter.residual()).contains(q2b);
        var q2bExact = translateWithScalarScript(q2b, nestedInferred, InferredArrayPushdownMode.EXACT);
        assertThat(q2bExact.enforcement()).contains(EXACT);
        assertThat(q2bExact.residual()).isEmpty();
        var q2bQuery = ElasticsearchRemotePredicateQueryBuilder.build(q2bExact.remotePredicate().orElseThrow());
        assertThat(q2bQuery.at("/nested/query/bool/filter/0/term/metadata.type").asText()).isEqualTo("recommend_status");
        assertThat(q2bQuery.at("/nested/query/bool/filter/1/script/script/source").asText()).contains("sqlExtendedCast(");
        assertThat(translateWithScalarScript(q2b, nestedInferred, InferredArrayPushdownMode.DISABLED).remotePredicate()).isEmpty();

        // ScalarScript disabled: script expression is not pushed down.
        var noScriptResult = ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        q2b,
                        Map.of("metadata", nestedInferred),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        false,
                        false,
                        InferredArrayPushdownMode.EXACT)
                .orElseThrow();
        assertThat(noScriptResult.remotePredicate()).isEmpty();
        assertThat(noScriptResult.remaining()).contains(q2b);

        // Q3: CAST(value AS DATE) >= DATE '2000-01-01' and TRY_CAST(... AS DATE)
        Call dateCastGte = new Call(BOOLEAN, GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, List.of(
                new Call(DATE, CAST_FUNCTION_NAME, List.of(valueField)),
                new Constant(10957L, DATE)));
        Call q3 = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(typeMatch, dateCastGte)))));
        var q3Result = translateWithScalarScript(q3, nestedInferred, InferredArrayPushdownMode.EXACT);
        assertThat(q3Result.enforcement()).contains(PREFILTER);
        assertThat(ElasticsearchRemotePredicateQueryBuilder.build(q3Result.remotePredicate().orElseThrow())
                .at("/nested/query/bool/filter/1/script/script/source").asText()).contains("sqlDateCast(");

        // Null-row safety: standalone COALESCE(TRY_CAST(value AS BIGINT), 100) > 80 matches null rows -> blocked on nested.
        Call coalesceNullRow = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, GREATER_THAN_OPERATOR_FUNCTION_NAME, List.of(
                        new Call(BIGINT, new FunctionName("$coalesce"), List.of(
                                new Call(BIGINT, new FunctionName("$try_cast"), List.of(valueField)),
                                new Constant(100L, BIGINT))),
                        new Constant(80L, BIGINT))))));
        assertThat(translateWithScalarScript(coalesceNullRow, nestedInferred, InferredArrayPushdownMode.EXACT).remotePredicate()).isEmpty();

        // Guarded with typeMatch -> does not match null row -> EXACT pushdown allowed.
        Call guardedCoalesce = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                        typeMatch,
                        ((Lambda) coalesceNullRow.getArguments().get(1)).getBody())))));
        assertThat(translateWithScalarScript(guardedCoalesce, nestedInferred, InferredArrayPushdownMode.EXACT).enforcement()).contains(EXACT);

        // Non-nested object array must never use ScalarScript on flattened doc_values.
        ElasticsearchColumnHandle objectInferred = new ElasticsearchColumnHandle(
                List.of("flat_meta"),
                eavArray,
                new IndexMetadata.ObjectType(
                        List.of(
                                new IndexMetadata.Field(false, false, "type", new IndexMetadata.PrimitiveType("keyword")),
                                new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("keyword"))),
                        Optional.of(new IndexMetadata.ObjectArrayMapping(false, Set.of("type", "value"), true))),
                new ArrayDecoder.Descriptor(new RowDecoder.Descriptor("flat_meta", List.of())),
                false,
                false,
                true,
                true);
        var flatQ2b = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("flat_meta", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(typeMatch, tryCastGt80)))));
        var flatResult = ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        flatQ2b,
                        Map.of("flat_meta", objectInferred),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        false,
                        true,
                        InferredArrayPushdownMode.EXACT)
                .orElseThrow();
        assertThat(flatResult.remotePredicate()).isEmpty();
        assertThat(flatResult.remaining()).contains(flatQ2b);

        // Q4b: planner combines 3 nested any_match branches (TRY_CAST + 2 exact terms) cleanly in EXACT mode.
        Call addressMatch = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(typeField, new Constant(utf8Slice("addresses"), VARCHAR))),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(valueField, new Constant(utf8Slice("Việt Nam"), VARCHAR))))))));
        Call genderMatch = new Call(BOOLEAN, new FunctionName("any_match"), List.of(
                new Variable("metadata", eavArray),
                new Lambda(new FunctionType(List.of(eavRow), BOOLEAN), List.of(m), new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(typeField, new Constant(utf8Slice("gender"), VARCHAR))),
                        new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(valueField, new Constant(utf8Slice("male"), VARCHAR))))))));
        Call q4b = new Call(BOOLEAN, AND_FUNCTION_NAME, List.of(q2b, addressMatch, genderMatch));
        var q4bPlan = ElasticsearchPredicatePushdownPlanner.plan(
                TestingConnectorSession.builder().build(),
                new Constraint(TupleDomain.all(), q4b, Map.of("metadata", nestedInferred)),
                SAFE,
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                false,
                true,
                InferredArrayPushdownMode.EXACT);
        assertThat(q4bPlan.residualExpressions()).isEmpty();
        assertThat(q4bPlan.remainingConstraint().getExpression()).isEqualTo(TRUE);
        var q4bQuery = ElasticsearchRemotePredicateQueryBuilder.build(q4bPlan.remotePredicate().orElseThrow());
        assertThat(q4bQuery.at("/bool/filter")).hasSize(3);
        assertThat(q4bQuery.at("/bool/filter/0/nested/query/bool/filter/1/script/script/source").asText()).contains("sqlExtendedCast(");
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateWithScalarScript(
            Call call,
            ElasticsearchColumnHandle column,
            InferredArrayPushdownMode inferredMode)
    {
        Variable target = (Variable) call.getArguments().getFirst();
        return ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        call,
                        Map.of(target.getName(), column),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        false,
                        true,
                        inferredMode)
                .orElseThrow();
    }

    private static Call anyMatch(ConnectorExpression body)
    {
        Lambda lambda = new Lambda(new FunctionType(List.of(ROW), BOOLEAN), List.of(ELEMENT), body);
        return new Call(BOOLEAN, new FunctionName("any_match"), List.of(new Variable("users", ARRAY), lambda));
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translate(Call call, boolean nested, boolean scripts)
    {
        return translate(call, column(nested), scripts, InferredArrayPushdownMode.PREFILTER);
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translate(
            Call call,
            ElasticsearchColumnHandle column,
            boolean scripts,
            InferredArrayPushdownMode inferredMode)
    {
        return ElasticsearchArrayPredicateTranslator.translate(
                        TestingConnectorSession.builder().build(),
                        call,
                        Map.of("users", column),
                        SAFE,
                        ElasticsearchPredicateCompositionPolicy.DEFAULT,
                        scripts,
                        inferredMode)
                .orElseThrow();
    }

    private static ElasticsearchColumnHandle column(boolean nested)
    {
        return column(nested, false);
    }

    private static ElasticsearchColumnHandle column(boolean nested, boolean inferred)
    {
        IndexMetadata.ObjectType mapping = new IndexMetadata.ObjectType(
                List.of(new IndexMetadata.Field(false, false, "Name", new IndexMetadata.PrimitiveType("keyword")),
                        new IndexMetadata.Field(false, false, "City", new IndexMetadata.PrimitiveType("keyword"))),
                Optional.of(new IndexMetadata.ObjectArrayMapping(nested, Set.of("Name", "City"), inferred)));
        return new ElasticsearchColumnHandle(
                List.of("Users"),
                ARRAY,
                mapping,
                new ArrayDecoder.Descriptor(new RowDecoder.Descriptor("Users", List.of())),
                false,
                false,
                !nested,
                inferred);
    }
}
