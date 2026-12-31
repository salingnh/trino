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
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder.Descriptor;
import io.trino.plugin.elasticsearch.decoders.VarbinaryDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.FunctionType;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.TimestampWithTimeZoneType;
import io.trino.spi.type.Type;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.EXACT;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.PREFILTER;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MICROS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchExpressionScriptTranslator
{
    @Test
    void testFloatingArithmeticAndParameterizedBits()
    {
        for (Type type : List.of(REAL, DOUBLE)) {
            Constant zero = type.equals(REAL) ? new Constant(0L, REAL) : new Constant(0.0, DOUBLE);
            Constant nan = type.equals(REAL) ? new Constant((long) Float.floatToRawIntBits(Float.NaN), REAL) : new Constant(Double.NaN, DOUBLE);
            Call source = anyMatch(type, value -> call(BOOLEAN, "$equal", call(type, "$divide", value, zero), nan));
            var translated = translate(source).orElseThrow();
            assertThat(translated.enforcement()).contains(EXACT);
            assertThat(script(translated).source()).contains("sqlArithmetic(", "sqlCompare(");
            assertThat(script(translated).parameters().values()).allMatch(value -> value.type() != ElasticsearchRemotePredicate.ValueType.DOUBLE);
        }
    }

    @Test
    void testNullProofForCoalesceNullifAndCase()
    {
        var safe = translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$greater_than",
                call(INTEGER, "$coalesce", value, number(0)),
                number(10)))).orElseThrow();
        assertThat(safe.enforcement()).contains(EXACT);
        assertThat(translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$greater_than",
                call(INTEGER, "$coalesce", value, number(100)),
                number(10))))).isEmpty();
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$is_null", value)))).isEmpty();
        var nullif = translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(INTEGER, "$nullif", value, number(0)), number(1)))).orElseThrow();
        assertThat(nullif.enforcement()).contains(EXACT);
        var searched = translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$case",
                call(BOOLEAN, "$is_null", value),
                Constant.FALSE,
                call(BOOLEAN, "$greater_than", value, number(10))))).orElseThrow();
        assertThat(searched.enforcement()).contains(EXACT);
        assertThat(script(searched).source()).contains("Boolean.TRUE.equals(");
        // A FALSE conjunct cannot prove away an independently failing expression on an unindexed NULL element.
        assertThat(translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$and",
                call(BOOLEAN, "$not", call(BOOLEAN, "$is_null", value)),
                call(BOOLEAN, "$equal", call(INTEGER, "$divide", call(INTEGER, "$coalesce", value, number(1)), number(0)), number(1)))))).isEmpty();
        assertThat(translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$case",
                call(BOOLEAN, "$is_null", value),
                Constant.TRUE,
                call(BOOLEAN, "$greater_than", value, number(10)))))).isEmpty();
    }

    @Test
    void testErrorsAndTryCast()
    {
        Call abs = anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(INTEGER, "abs", value), number(10)));
        var result = translate(abs).orElseThrow();
        assertThat(result.enforcement()).contains(PREFILTER);
        assertThat(result.residual()).contains(abs);
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(TINYINT, "$try_cast", value), new Constant(10L, TINYINT))))
                .orElseThrow().enforcement()).contains(EXACT);
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$is_null", call(TINYINT, "$try_cast", value))))).isEmpty();
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(TINYINT, "$cast", value), new Constant(10L, TINYINT))))
                .orElseThrow().enforcement()).contains(PREFILTER);
        assertThat(translate(anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$or",
                call(BOOLEAN, "$equal", call(INTEGER, "$coalesce", value, number(0)), number(12)),
                call(BOOLEAN, "$equal", call(INTEGER, "mod", value, number(2)), number(0)))))
                .orElseThrow().enforcement()).contains(EXACT);
    }

    @Test
    void testStringUnicodeAndCaseConversionPolicy()
    {
        var length = translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$greater_than", call(BIGINT, "length", value), new Constant(1L, BIGINT)))).orElseThrow();
        assertThat(length.enforcement()).contains(EXACT);
        var lower = translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$equal", call(VARCHAR, "lower", value), text("abc")))).orElseThrow();
        assertThat(lower.enforcement()).contains(PREFILTER);
        assertThat(script(lower).source()).contains("Unicode case conversion requires Trino", "codePointCount", "codePointAt");
        assertThat(translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$like", value, text("a_😀%")))).orElseThrow().enforcement()).contains(EXACT);
    }

    @Test
    void testDecimalArithmeticAndCast()
    {
        Type decimal = createDecimalType(12, 2);
        Call source = anyMatch(INTEGER, value -> call(
                BOOLEAN,
                "$greater_than",
                call(decimal, "$add", call(decimal, "$cast", value), new Constant(125L, decimal)),
                new Constant(1000L, decimal)));
        var translated = translate(source).orElseThrow();
        assertThat(translated.enforcement()).contains(PREFILTER);
        assertThat(script(translated).source()).contains("sqlDecimalCheck", "RoundingMode.HALF_UP");
    }

    @Test
    void testTemporalNullProofChecksEveryArgument()
    {
        Constant epoch = new Constant(0L, TIMESTAMP_MILLIS);
        Call reverseDiff = anyMatch(TIMESTAMP_MILLIS, value -> call(BOOLEAN, "$less_than_or_equal", call(BIGINT, "date_diff", text("day"), epoch, value), new Constant(0L, BIGINT)));
        assertThat(translate(reverseDiff).orElseThrow().enforcement()).contains(PREFILTER);
        Call failingAmount = anyMatch(TIMESTAMP_MILLIS, value -> call(
                BOOLEAN,
                "$less_than",
                call(TIMESTAMP_MILLIS,
                        "date_add",
                        text("day"),
                        call(BIGINT, "$add", call(BIGINT, "$coalesce", call(BIGINT, "year", value), new Constant(Long.MAX_VALUE, BIGINT)), new Constant(1L, BIGINT)),
                        value),
                epoch));
        assertThat(translate(failingAmount)).isEmpty();
    }

    @Test
    void testUnknownFunctionsCapturedVariablesAndBudget()
    {
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$equal", new Variable("captured", INTEGER), value)))).isEmpty();
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(INTEGER, "unregistered", value), number(0))))).isEmpty();
        Call source = anyMatch(VARCHAR, value -> call(BOOLEAN, "$greater_than", call(BIGINT, "length", value), new Constant(1L, BIGINT)));
        var result = ElasticsearchExpressionScriptTranslator.translate(source, (Lambda) source.getArguments().get(1), column(VARCHAR), new ElasticsearchPredicateCompositionPolicy(100, 10, 100, 100));
        assertThat(result.orElseThrow().remotePredicate()).isEmpty();
        assertThat(result.orElseThrow().residual()).contains(source);
    }

    @Test
    void testTranscendentalAndBitwiseSignatures()
    {
        for (String name : ElasticsearchFunctionRegistry.TRANSCENDENTAL) {
            Call source = anyMatch(DOUBLE, value -> {
                ConnectorExpression[] arguments = name.equals("log") || name.equals("atan2") ? new ConnectorExpression[] {value, new Constant(2.0, DOUBLE)} : new ConnectorExpression[] {value};
                return call(BOOLEAN, "$greater_than", call(DOUBLE, name, arguments), new Constant(0.0, DOUBLE));
            });
            assertThat(translate(source).orElseThrow().enforcement()).as(name).contains(EXACT);
        }
        assertThat(translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(INTEGER, "sin", value), number(0))))).isEmpty();
        for (String name : ElasticsearchFunctionRegistry.BITWISE) {
            Call source = anyMatch(BIGINT, value -> {
                ConnectorExpression[] arguments = name.equals("bitwise_not") ? new ConnectorExpression[] {value}
                        : new ConnectorExpression[] {value, new Constant(3L, name.contains("shift") ? INTEGER : BIGINT)};
                return call(BOOLEAN, "$greater_than", call(BIGINT, name, arguments), new Constant(0L, BIGINT));
            });
            assertThat(translate(source).orElseThrow().enforcement()).as(name).contains(name.equals("bit_count") ? PREFILTER : EXACT);
        }
    }

    @Test
    void testLazyTryAndEquivalenceGuards()
    {
        var result = translate(anyMatch(INTEGER, value -> call(BOOLEAN, "$greater_than", call(INTEGER, "$try", call(INTEGER, "$divide", number(10), value)), number(1)))).orElseThrow();
        assertThat(result.enforcement()).contains(EXACT);
        assertThat(script(result).source()).contains("def sqlLazy0(Map params, def x)", "catch (ArithmeticException e) { return null; }");
        assertThat(translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$equal", call(VARCHAR, "$try", call(VARCHAR, "lower", value)), text("a"))))).isEmpty();
        var cast = translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$greater_than", call(BIGINT, "$try_cast", value), new Constant(1L, BIGINT)))).orElseThrow();
        assertThat(cast.enforcement()).contains(EXACT);
    }

    @Test
    void testBinaryIntermediateValuesAndNullProof()
    {
        var encoded = call(VARCHAR, "to_hex", call(VARBINARY, "to_utf8", new Variable("x", VARCHAR)));
        var source = anyMatch(VARCHAR, _ -> call(BOOLEAN, "$equal", encoded, text("616263")));
        assertThat(translate(source).orElseThrow().enforcement()).contains(PREFILTER);
        assertThat(translate(anyMatch(VARCHAR, value -> call(BOOLEAN, "$is_null", call(VARBINARY, "from_hex", value))))).isEmpty();
    }

    @Test
    void testBinarySourcePredicateRetainsResidual()
    {
        Variable value = new Variable("value", VARBINARY);
        var column = new ElasticsearchColumnHandle(List.of("Payload"), VARBINARY, new PrimitiveType("binary"), new VarbinaryDecoder.Descriptor("Payload"), false);
        var expression = call(BOOLEAN, "$greater_than", call(BIGINT, "length", value), new Constant(1L, BIGINT));
        var translated = ElasticsearchExpressionScriptTranslator.translateBinarySource(expression, value, column, ElasticsearchPredicateCompositionPolicy.DEFAULT).orElseThrow();
        assertThat(translated.enforcement()).contains(PREFILTER);
        assertThat(translated.residual()).contains(expression);
        assertThat(translated.remotePredicate()).isPresent();
        assertThat(ElasticsearchExpressionScriptTranslator.translateBinarySource(
                expression,
                value,
                new ElasticsearchColumnHandle(List.of("Payload"), VARBINARY, new PrimitiveType("keyword"), new VarbinaryDecoder.Descriptor("Payload"), false),
                ElasticsearchPredicateCompositionPolicy.DEFAULT)).isEmpty();
    }

    @Test
    void testDateParseAcceptsBuiltinMillisecondPrecisionAndMicroseconds()
    {
        for (Type type : List.of(TIMESTAMP_MILLIS, TIMESTAMP_MICROS)) {
            var translated = translate(anyMatch(VARCHAR, value -> call(
                    BOOLEAN,
                    "$greater_than",
                    call(type, "date_parse", value, text("%Y-%m-%d")),
                    new Constant(0L, type)))).orElseThrow();
            assertThat(translated.enforcement()).contains(PREFILTER);
            assertThat(script(translated).source()).contains("sqlTemporalFormat(");
        }
    }

    @Test
    void testDateCastSupportsPrefilterForVarcharToDate()
    {
        for (String name : List.of("$cast", "$try_cast")) {
            var translated = translate(anyMatch(VARCHAR, value -> call(
                    BOOLEAN,
                    "$greater_than_or_equal",
                    call(DATE, name, value),
                    new Constant(10957L, DATE)))).orElseThrow();
            assertThat(translated.enforcement()).contains(PREFILTER);
            assertThat(script(translated).source()).contains("sqlDateCast(");
        }
    }

    @Test
    void testComputedProjectionRequiresNonThrowingTypedExpressions()
    {
        Variable value = new Variable("value", DOUBLE);
        var column = new ElasticsearchColumnHandle(List.of("Value"), DOUBLE, new PrimitiveType("double"), new DoubleDecoder.Descriptor("Value"), true);
        var projection = ElasticsearchExpressionScriptTranslator.translateProjection(call(DOUBLE, "sin", value), Map.of(value, column), ElasticsearchPredicateCompositionPolicy.DEFAULT).orElseThrow();
        assertThat(projection.runtimeType()).isEqualTo("double");
        assertThat(projection.source()).contains("emit(result)", "sqlTranscendental(");
        assertThat(ElasticsearchExpressionScriptTranslator.translateProjection(call(DOUBLE, "unregistered", value), Map.of(value, column), ElasticsearchPredicateCompositionPolicy.DEFAULT)).isEmpty();
    }

    @Test
    void testTemporalComponentsAtTimeZoneAndDateCastProjections()
    {
        Variable ts = new Variable("ts", TIMESTAMP_MILLIS);
        var tsColumn = new ElasticsearchColumnHandle(
                List.of("ts"),
                TIMESTAMP_MILLIS,
                new DateTimeType(List.of()),
                new Descriptor("ts"),
                true);
        var tz = TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
        var utc = TimeZoneKey.UTC_KEY;
        ConnectorExpression zoned = call(tz, "at_timezone", call(tz, "$cast", ts), text("Asia/Ho_Chi_Minh"));

        // quarter(ts AT TIME ZONE 'Asia/Ho_Chi_Minh')
        var quarter = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(BIGINT, "quarter", zoned),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(quarter.runtimeType()).isEqualTo("long");
        assertThat(quarter.source()).contains("sqlToTimestampTz(", "sqlAtTimeZone(", "sqlTemporal(", ", 10, 0, 1)");

        // week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh')
        var week = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(BIGINT, "week", zoned),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(week.runtimeType()).isEqualTo("long");
        assertThat(week.source()).contains(", 11, 0, 1)");

        // mod(day_of_week(ts AT TIME ZONE 'Asia/Ho_Chi_Minh'), 7) + 1
        var sundayDow = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(BIGINT, "$add", call(BIGINT, "mod", call(BIGINT, "day_of_week", zoned), new Constant(7L, BIGINT)), new Constant(1L, BIGINT)),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(sundayDow.runtimeType()).isEqualTo("long");

        // CAST(ts AS DATE) and date(ts AT TIME ZONE 'Asia/Ho_Chi_Minh')
        var dateCast = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(DATE, "$cast", ts),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(dateCast.runtimeType()).isEqualTo("long");
        assertThat(dateCast.source()).contains("sqlTimestampToDate(");

        var zonedDate = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(DATE, "date", zoned),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(zonedDate.runtimeType()).isEqualTo("long");
        assertThat(zonedDate.source()).contains("sqlTimestampTzToDate(");

        // Sunday-start week on non-fixed-offset zone emits UTC epochMillis and preserves constantZone
        var sundayWeek = ElasticsearchExpressionScriptTranslator.translateProjection(
                call(tz, "date_add", text("day"), new Constant(-1L, BIGINT), call(tz, "date_trunc", text("week"), call(tz, "date_add", text("day"), new Constant(1L, BIGINT), zoned))),
                Map.of(ts, tsColumn),
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                utc).orElseThrow();
        assertThat(sundayWeek.runtimeType()).isEqualTo("long");
        assertThat(sundayWeek.constantZone()).contains("Asia/Ho_Chi_Minh");
        assertThat(sundayWeek.source())
                .contains("sqlFloorDiv(")
                .doesNotContain("Math.floorDiv")
                .contains("emit(((List) result).get(0))");
    }

    private static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(Call source)
    {
        Lambda lambda = (Lambda) source.getArguments().get(1);
        return ElasticsearchExpressionScriptTranslator.translate(source, lambda, column(lambda.getArguments().getFirst().getType()), ElasticsearchPredicateCompositionPolicy.DEFAULT);
    }

    private static ElasticsearchRemotePredicate.ArrayScript script(ElasticsearchPredicateTranslation<ConnectorExpression> result)
    {
        var predicate = result.remotePredicate().orElseThrow();
        if (predicate instanceof ElasticsearchRemotePredicate.Enforced enforced) {
            predicate = enforced.predicate();
        }
        return (ElasticsearchRemotePredicate.ArrayScript) predicate;
    }

    private static Call anyMatch(Type type, Function<Variable, ConnectorExpression> expression)
    {
        Variable value = new Variable("x", type);
        return call(
                BOOLEAN,
                "any_match",
                new Variable("values", new ArrayType(type)),
                new Lambda(new FunctionType(List.of(type), BOOLEAN), List.of(value), expression.apply(value)));
    }

    private static ElasticsearchColumnHandle column(Type type)
    {
        String mapping = Map.of(INTEGER, "integer", BIGINT, "long", TINYINT, "byte", REAL, "float", DOUBLE, "double", VARCHAR, "keyword", BOOLEAN, "boolean", TIMESTAMP_MILLIS, "date").get(type);
        return new ElasticsearchColumnHandle(List.of("Values"), new ArrayType(type), type.equals(TIMESTAMP_MILLIS) ? new DateTimeType(List.of()) : new PrimitiveType(mapping), new IntegerDecoder.Descriptor("Values"), false);
    }

    private static Call call(Type type, String name, ConnectorExpression... arguments)
    {
        return new Call(type, new FunctionName(name), List.of(arguments));
    }

    private static Constant number(long value)
    {
        return new Constant(value, INTEGER);
    }

    private static Constant text(String value)
    {
        return new Constant(utf8Slice(value), VARCHAR);
    }
}
