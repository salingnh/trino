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
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.Type;
import io.trino.testing.TestingConnectorSession;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.DateTimeEncoding.unpackMillisUtc;
import static io.trino.spi.type.DateTimeEncoding.unpackZoneKey;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchTemporalBucketTranslator
{
    private static final Variable TS = new Variable("ts", TIMESTAMP_MILLIS);
    private static final ElasticsearchColumnHandle TS_COLUMN = new ElasticsearchColumnHandle(
            List.of("ts"),
            TIMESTAMP_MILLIS,
            new DateTimeType(List.of()),
            new TimestampDecoder.Descriptor("ts"),
            true);
    private static final Map<String, ColumnHandle> ASSIGNMENTS = Map.of("ts", TS_COLUMN);

    @Test
    void testDateTruncAllUnitsWithAndWithoutTimeZone()
    {
        ConnectorSession session = session("UTC");
        for (CalendarUnit unit : CalendarUnit.values()) {
            ConnectorExpression plain = call(TIMESTAMP_MILLIS, "date_trunc", text(unit.calendarInterval()), TS);
            ElasticsearchTemporalBucket bucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, plain, ASSIGNMENTS).orElseThrow();
            assertThat(bucket.kind()).isEqualTo(Kind.DATE_TRUNC);
            assertThat(bucket.unit()).isEqualTo(unit);
            assertThat(bucket.histogramTimeZone()).isEqualTo("UTC");
            assertThat(bucket.outputTimeZone()).isEmpty();
            assertThat(bucket.outputType()).isEqualTo(TIMESTAMP_MILLIS);
            assertThat(bucket.inputShiftMillis()).isZero();
            assertThat(bucket.offset()).isEmpty();

            ConnectorExpression zoned = call(TIMESTAMP_TZ_MILLIS, "date_trunc", text(unit.calendarInterval()), atTimeZone(TS, "Asia/Ho_Chi_Minh"));
            ElasticsearchTemporalBucket zonedBucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, zoned, ASSIGNMENTS).orElseThrow();
            assertThat(zonedBucket.kind()).isEqualTo(Kind.DATE_TRUNC);
            assertThat(zonedBucket.unit()).isEqualTo(unit);
            assertThat(zonedBucket.histogramTimeZone()).isEqualTo("Asia/Ho_Chi_Minh");
            assertThat(zonedBucket.outputTimeZone()).contains("Asia/Ho_Chi_Minh");
            assertThat(zonedBucket.outputType()).isEqualTo(TIMESTAMP_TZ_MILLIS);
            assertThat(zonedBucket.inputShiftMillis()).isZero();
        }
    }

    @Test
    void testDateAndCastToDate()
    {
        ConnectorSession session = session("UTC");
        for (ConnectorExpression expr : List.of(
                call(DATE, "date", TS),
                new Call(DATE, CAST_FUNCTION_NAME, List.of(TS)))) {
            ElasticsearchTemporalBucket bucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, expr, ASSIGNMENTS).orElseThrow();
            assertThat(bucket.kind()).isEqualTo(Kind.CAST_TO_DATE);
            assertThat(bucket.unit()).isEqualTo(CalendarUnit.DAY);
            assertThat(bucket.histogramTimeZone()).isEqualTo("UTC");
            assertThat(bucket.outputType()).isEqualTo(DATE);
        }

        for (ConnectorExpression expr : List.of(
                call(DATE, "date", atTimeZone(TS, "Asia/Ho_Chi_Minh")),
                new Call(DATE, CAST_FUNCTION_NAME, List.of(atTimeZone(TS, "Asia/Ho_Chi_Minh"))))) {
            ElasticsearchTemporalBucket bucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, expr, ASSIGNMENTS).orElseThrow();
            assertThat(bucket.kind()).isEqualTo(Kind.CAST_TO_DATE);
            assertThat(bucket.unit()).isEqualTo(CalendarUnit.DAY);
            assertThat(bucket.histogramTimeZone()).isEqualTo("Asia/Ho_Chi_Minh");
            assertThat(bucket.outputTimeZone()).contains("Asia/Ho_Chi_Minh");
            assertThat(bucket.outputType()).isEqualTo(DATE);
        }
    }

    @Test
    void testSundayStartWeekRequiresFixedOffsetForNativeHistogram()
    {
        ConnectorSession session = session("UTC");
        ConnectorExpression fixedUtc = sundayWeek(atTimeZone(TS, "UTC"), TIMESTAMP_TZ_MILLIS);
        ElasticsearchTemporalBucket utcBucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, fixedUtc, ASSIGNMENTS).orElseThrow();
        assertThat(utcBucket.kind()).isEqualTo(Kind.SUNDAY_WEEK);
        assertThat(utcBucket.unit()).isEqualTo(CalendarUnit.WEEK);
        assertThat(utcBucket.offset()).contains("-1d");

        ConnectorExpression fixedPlus7 = sundayWeek(atTimeZone(TS, "+07:00"), TIMESTAMP_TZ_MILLIS);
        ElasticsearchTemporalBucket plus7Bucket = ElasticsearchTemporalBucketTranslator.matchBucket(session, fixedPlus7, ASSIGNMENTS).orElseThrow();
        assertThat(plus7Bucket.histogramTimeZone()).isEqualTo("+07:00");
        assertThat(plus7Bucket.offset()).contains("-1d");

        // Non-fixed-offset zones decline Tier 1 so Tier 2 runtime field handles historical/DST transitions exactly
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, sundayWeek(atTimeZone(TS, "Asia/Ho_Chi_Minh"), TIMESTAMP_TZ_MILLIS), ASSIGNMENTS)).isEmpty();
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, sundayWeek(atTimeZone(TS, "America/New_York"), TIMESTAMP_TZ_MILLIS), ASSIGNMENTS)).isEmpty();

        // Plain Sunday week on TIMESTAMP(3) is always UTC (fixed offset)
        ElasticsearchTemporalBucket plain = ElasticsearchTemporalBucketTranslator.matchBucket(session, sundayWeek(TS, TIMESTAMP_MILLIS), ASSIGNMENTS).orElseThrow();
        assertThat(plain.histogramTimeZone()).isEqualTo("UTC");
        assertThat(plain.offset()).contains("-1d");
    }

    @Test
    void testNonUtcFixedOffsetSessionShift()
    {
        ConnectorSession plus7Session = session("+07:00");
        ConnectorExpression expr = call(TIMESTAMP_TZ_MILLIS, "date_trunc", text("day"), atTimeZone(TS, "+09:00"));
        ElasticsearchTemporalBucket bucket = ElasticsearchTemporalBucketTranslator.matchBucket(plus7Session, expr, ASSIGNMENTS).orElseThrow();
        assertThat(bucket.histogramTimeZone()).isEqualTo("+02:00");
        assertThat(bucket.outputTimeZone()).contains("+09:00");
        assertThat(bucket.inputShiftMillis()).isEqualTo(7L * 3600L * 1000L);

        // Verify exact bucket value for raw ES timestamp 2025-01-01T00:30:00Z (= SQL literal 2025-01-01 00:30:00)
        // With session +07:00 -> UTC 2024-12-31T17:30:00Z -> AT TIME ZONE +09:00 = 2025-01-01 02:30:00+09:00
        // Truncated to day = 2025-01-01 00:00:00+09:00 = UTC 2024-12-31T15:00:00Z
        long rawMillis = Instant.parse("2025-01-01T00:30:00Z").toEpochMilli();
        long keyMillis = bucket.bucketMillis(rawMillis);
        var builder = TIMESTAMP_TZ_MILLIS.createBlockBuilder(null, 1);
        bucket.writeBucketValue(builder, keyMillis);
        long packed = TIMESTAMP_TZ_MILLIS.getLong(builder.build(), 0);
        assertThat(unpackMillisUtc(packed)).isEqualTo(Instant.parse("2024-12-31T15:00:00Z").toEpochMilli());
        assertThat(unpackZoneKey(packed)).isEqualTo(TimeZoneKey.getTimeZoneKey("+09:00"));

        // Non-fixed session TZ declines Tier 1 for AT TIME ZONE
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session("America/New_York"), expr, ASSIGNMENTS)).isEmpty();
        // Plain date_trunc without AT TIME ZONE is unaffected by session TZ
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session("America/New_York"), call(TIMESTAMP_MILLIS, "date_trunc", text("day"), TS), ASSIGNMENTS)).isPresent();
    }

    @Test
    void testDateBucketDecodingAcrossMidnightBoundary()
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
        long keyMillis = Instant.parse("2024-12-31T17:00:00Z").toEpochMilli();
        var builder = DATE.createBlockBuilder(null, 1);
        bucket.writeBucketValue(builder, keyMillis);
        long epochDay = DATE.getLong(builder.build(), 0);
        assertThat(LocalDate.ofEpochDay(epochDay)).isEqualTo(LocalDate.of(2025, 1, 1));
        assertThat(Instant.ofEpochMilli(keyMillis).atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDate()).isEqualTo(LocalDate.of(2025, 1, 1));
    }

    @Test
    void testRejectsInvalidZonesAndIneligibleColumns()
    {
        ConnectorSession session = session("UTC");
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(
                session,
                call(DATE, "date", atTimeZone(TS, "Invalid/Zone")),
                ASSIGNMENTS)).isEmpty();
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(
                session,
                call(DATE, "date", call(TIMESTAMP_TZ_MILLIS, "at_timezone", new Call(TIMESTAMP_TZ_MILLIS, CAST_FUNCTION_NAME, List.of(TS)), new Constant(null, VARCHAR))),
                ASSIGNMENTS)).isEmpty();
        // Nested invalid inner zone must also be rejected
        ConnectorExpression nestedInvalid = call(TIMESTAMP_TZ_MILLIS, "at_timezone", atTimeZone(TS, "Invalid/Inner"), text("Asia/Ho_Chi_Minh"));
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, call(DATE, "date", nestedInvalid), ASSIGNMENTS)).isEmpty();

        ElasticsearchColumnHandle nonAgg = new ElasticsearchColumnHandle(
                List.of("ts"),
                TIMESTAMP_MILLIS,
                new DateTimeType(List.of(), false, false),
                new TimestampDecoder.Descriptor("ts"),
                true);
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, call(DATE, "date", TS), Map.of("ts", nonAgg))).isEmpty();

        ElasticsearchColumnHandle text = new ElasticsearchColumnHandle(
                List.of("ts"),
                VARCHAR,
                new PrimitiveType("keyword"),
                new VarcharDecoder.Descriptor("ts"),
                true);
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, call(DATE, "date", TS), Map.of("ts", text))).isEmpty();

        ElasticsearchColumnHandle array = new ElasticsearchColumnHandle(
                List.of("ts"),
                new ArrayType(TIMESTAMP_MILLIS),
                new DateTimeType(List.of()),
                new TimestampDecoder.Descriptor("ts"),
                true);
        assertThat(ElasticsearchTemporalBucketTranslator.matchBucket(session, call(DATE, "date", TS), Map.of("ts", array))).isEmpty();
    }

    @Test
    void testTimestampTzBucketValueMatchesPackedInstant()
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
        long keyMillis = Instant.parse("2024-12-31T17:00:00Z").toEpochMilli();
        var builder = TIMESTAMP_TZ_MILLIS.createBlockBuilder(null, 1);
        bucket.writeBucketValue(builder, keyMillis);
        long actual = TIMESTAMP_TZ_MILLIS.getLong(builder.build(), 0);
        assertThat(actual).isEqualTo(packDateTimeWithZone(keyMillis, TimeZoneKey.getTimeZoneKey("Asia/Ho_Chi_Minh")));
    }

    private static ConnectorSession session(String zoneId)
    {
        return TestingConnectorSession.builder()
                .setTimeZoneKey(TimeZoneKey.getTimeZoneKey(zoneId))
                .build();
    }

    private static ConnectorExpression atTimeZone(ConnectorExpression value, String zone)
    {
        return call(
                TIMESTAMP_TZ_MILLIS,
                "at_timezone",
                new Call(TIMESTAMP_TZ_MILLIS, CAST_FUNCTION_NAME, List.of(value)),
                text(zone));
    }

    private static ConnectorExpression sundayWeek(ConnectorExpression value, Type type)
    {
        return call(
                type,
                "date_add",
                text("day"),
                new Constant(-1L, BIGINT),
                call(
                        type,
                        "date_trunc",
                        text("week"),
                        call(type, "date_add", text("day"), new Constant(1L, BIGINT), value)));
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
