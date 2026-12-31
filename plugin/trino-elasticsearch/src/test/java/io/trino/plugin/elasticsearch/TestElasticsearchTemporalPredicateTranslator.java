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

import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket.CalendarUnit;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket.Kind;
import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.decoders.TimestampDecoder;
import io.trino.plugin.elasticsearch.decoders.VarcharDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Bound;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Or;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Range;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Term;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.Constraint;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.Type;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.BETWEEN_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchTemporalPredicateTranslator
{
    private static final Variable TS = new Variable("ts", TIMESTAMP_MILLIS);
    private static final ElasticsearchColumnHandle TS_COLUMN = new ElasticsearchColumnHandle(
            List.of("ts"),
            TIMESTAMP_MILLIS,
            new DateTimeType(List.of()),
            new TimestampDecoder.Descriptor("ts"),
            true);
    private static final ConnectorSession UTC = TestingConnectorSession.builder().setTimeZoneKey(TimeZoneKey.UTC_KEY).build();

    @Test
    void testDateEqualsWithTimeZone()
    {
        ConnectorExpression expr = new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(
                        call(DATE, "date", atTimeZone(TS, "Asia/Ho_Chi_Minh")),
                        new Constant(LocalDate.of(2025, 1, 1).toEpochDay(), DATE)));
        ElasticsearchRemotePredicate predicate = ElasticsearchTemporalPredicateTranslator.translate(
                UTC, expr, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT).orElseThrow();
        assertThat(predicate).isEqualTo(new Range(
                "ts",
                Optional.of(new Bound(Long.toString(Instant.parse("2024-12-31T17:00:00Z").toEpochMilli()), true)),
                Optional.of(new Bound(Long.toString(Instant.parse("2025-01-01T17:00:00Z").toEpochMilli()), false)),
                Optional.of("epoch_millis")));
    }

    @Test
    void testDateTruncUnalignedConstant()
    {
        long utcMidnight = Instant.parse("2025-01-15T00:00:00Z").toEpochMilli();
        Constant tzConst = new Constant(packDateTimeWithZone(utcMidnight, TimeZoneKey.UTC_KEY), TIMESTAMP_TZ_MILLIS);
        ConnectorExpression trunc = call(TIMESTAMP_TZ_MILLIS, "date_trunc", text("day"), atTimeZone(TS, "Asia/Ho_Chi_Minh"));

        // 00:00 UTC is 07:00 +07:00, never a local midnight bucket
        ConnectorExpression eq = new Call(BOOLEAN, EQUAL_OPERATOR_FUNCTION_NAME, List.of(trunc, tzConst));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, eq, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new ElasticsearchRemotePredicate.MatchNone());

        // >= 00:00 UTC means >= next local midnight (2025-01-16 00:00 +07:00 = 2025-01-15T17:00:00Z)
        ConnectorExpression gte = new Call(BOOLEAN, GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, List.of(trunc, tzConst));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, gte, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new Range(
                        "ts",
                        Optional.of(new Bound(Long.toString(Instant.parse("2025-01-15T17:00:00Z").toEpochMilli()), true)),
                        Optional.empty(),
                        Optional.of("epoch_millis")));

        // != unaligned constant is true for every non-null row
        ConnectorExpression neq = new Call(BOOLEAN, NOT_EQUAL_OPERATOR_FUNCTION_NAME, List.of(trunc, tzConst));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, neq, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new ElasticsearchRemotePredicate.Exists("ts"));
    }

    @Test
    void testDstFallBackDayInterval()
    {
        // 2024-11-03 in America/New_York is a 25-hour day (EDT -> EST)
        ConnectorExpression expr = new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(
                        new Call(DATE, CAST_FUNCTION_NAME, List.of(atTimeZone(TS, "America/New_York"))),
                        new Constant(LocalDate.of(2024, 11, 3).toEpochDay(), DATE)));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, expr, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new Range(
                        "ts",
                        Optional.of(new Bound(Long.toString(Instant.parse("2024-11-03T04:00:00Z").toEpochMilli()), true)),
                        Optional.of(new Bound(Long.toString(Instant.parse("2024-11-04T05:00:00Z").toEpochMilli()), false)),
                        Optional.of("epoch_millis")));
    }

    @Test
    void testBetweenInAndYear()
    {
        ConnectorExpression between = new Call(
                BOOLEAN,
                BETWEEN_FUNCTION_NAME,
                List.of(
                        call(BIGINT, "year", TS),
                        new Constant(2023L, BIGINT),
                        new Constant(2024L, BIGINT)));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, between, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new ElasticsearchRemotePredicate.And(List.of(
                        new Range(
                                "ts",
                                Optional.of(new Bound(Long.toString(Instant.parse("2023-01-01T00:00:00Z").toEpochMilli()), true)),
                                Optional.empty(),
                                Optional.of("epoch_millis")),
                        new Range(
                                "ts",
                                Optional.empty(),
                                Optional.of(new Bound(Long.toString(Instant.parse("2025-01-01T00:00:00Z").toEpochMilli()), false)),
                                Optional.of("epoch_millis")))));

        ConnectorExpression in = new Call(
                BOOLEAN,
                IN_PREDICATE_FUNCTION_NAME,
                List.of(
                        call(DATE, "date", TS),
                        new Call(
                                new ArrayType(DATE),
                                ARRAY_CONSTRUCTOR_FUNCTION_NAME,
                                List.of(
                                        new Constant(LocalDate.of(2024, 1, 1).toEpochDay(), DATE),
                                        new Constant(LocalDate.of(2024, 1, 3).toEpochDay(), DATE)))));
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(UTC, in, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .containsInstanceOf(ElasticsearchRemotePredicate.Or.class);
    }

    @Test
    void testTranslateBucketDomain()
    {
        ElasticsearchTemporalBucket bucket = new ElasticsearchTemporalBucket(
                "ts",
                List.of("ts"),
                Kind.CAST_TO_DATE,
                CalendarUnit.DAY,
                "Asia/Ho_Chi_Minh",
                Optional.of("Asia/Ho_Chi_Minh"),
                0L,
                DATE);
        Domain domain = Domain.singleValue(DATE, LocalDate.of(2025, 1, 1).toEpochDay());
        assertThat(ElasticsearchTemporalPredicateTranslator.translateBucketDomain(bucket, domain, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new Range(
                        "ts",
                        Optional.of(new Bound(Long.toString(Instant.parse("2024-12-31T17:00:00Z").toEpochMilli()), true)),
                        Optional.of(new Bound(Long.toString(Instant.parse("2025-01-01T17:00:00Z").toEpochMilli()), false)),
                        Optional.of("epoch_millis")));
    }

    @Test
    void testNonUtcSessionTimeZoneShiftsBounds()
    {
        ConnectorSession plus7 = TestingConnectorSession.builder().setTimeZoneKey(TimeZoneKey.getTimeZoneKey("+07:00")).build();
        ConnectorExpression expr = new Call(
                BOOLEAN,
                EQUAL_OPERATOR_FUNCTION_NAME,
                List.of(
                        call(DATE, "date", atTimeZone(TS, "+09:00")),
                        new Constant(LocalDate.of(2025, 1, 1).toEpochDay(), DATE)));
        // 2025-01-01 00:00 +09:00 = UTC 2024-12-31T15:00:00Z; with session +07:00 -> ES raw millis 2024-12-31T22:00:00Z
        assertThat(ElasticsearchTemporalPredicateTranslator.translate(plus7, expr, TS, TS_COLUMN, ElasticsearchPredicateCompositionPolicy.DEFAULT))
                .contains(new Range(
                        "ts",
                        Optional.of(new Bound(Long.toString(Instant.parse("2024-12-31T22:00:00Z").toEpochMilli()), true)),
                        Optional.of(new Bound(Long.toString(Instant.parse("2025-01-01T22:00:00Z").toEpochMilli()), false)),
                        Optional.of("epoch_millis")));
    }

    @Test
    void testMultiVariableOrSplitsIntoNativeRangeAndTerm()
    {
        Variable category = new Variable("category", VARCHAR);
        ElasticsearchColumnHandle categoryColumn = new ElasticsearchColumnHandle(
                List.of("category"),
                VARCHAR,
                new PrimitiveType("keyword"),
                new VarcharDecoder.Descriptor("category"),
                true);
        ConnectorExpression orExpr = new Call(
                BOOLEAN,
                OR_FUNCTION_NAME,
                List.of(
                        new Call(
                                BOOLEAN,
                                EQUAL_OPERATOR_FUNCTION_NAME,
                                List.of(
                                        call(DATE, "date", atTimeZone(TS, "Asia/Ho_Chi_Minh")),
                                        new Constant(LocalDate.of(2025, 1, 1).toEpochDay(), DATE))),
                        new Call(
                                BOOLEAN,
                                EQUAL_OPERATOR_FUNCTION_NAME,
                                List.of(category, text("a")))));
        Constraint constraint = new Constraint(TupleDomain.all(), orExpr, Map.of("ts", TS_COLUMN, "category", categoryColumn));
        var plan = ElasticsearchPredicatePushdownPlanner.plan(
                UTC,
                constraint,
                FullTextPushdownMode.SAFE,
                ElasticsearchPredicateCompositionPolicy.DEFAULT,
                false,
                true);
        assertThat(plan.residualExpressions()).isEmpty();
        assertThat(plan.remotePredicate()).contains(new Or(List.of(
                new Range(
                        "ts",
                        Optional.of(new Bound(Long.toString(Instant.parse("2024-12-31T17:00:00Z").toEpochMilli()), true)),
                        Optional.of(new Bound(Long.toString(Instant.parse("2025-01-01T17:00:00Z").toEpochMilli()), false)),
                        Optional.of("epoch_millis")),
                new Term("category", "a"))));
    }

    private static ConnectorExpression atTimeZone(ConnectorExpression value, String zone)
    {
        return call(
                TIMESTAMP_TZ_MILLIS,
                "at_timezone",
                new Call(TIMESTAMP_TZ_MILLIS, CAST_FUNCTION_NAME, List.of(value)),
                text(zone));
    }

    private static Call call(Type type, String name, ConnectorExpression... args)
    {
        return new Call(type, new FunctionName(name), List.of(args));
    }

    private static Constant text(String value)
    {
        return new Constant(utf8Slice(value), VARCHAR);
    }
}
