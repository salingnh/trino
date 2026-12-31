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
import com.google.common.hash.Hashing;
import io.trino.spi.TrinoException;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.Type;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static io.trino.spi.StandardErrorCode.TYPE_MISMATCH;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.Timestamps.MICROSECONDS_PER_MILLISECOND;
import static java.lang.Math.multiplyExact;
import static java.lang.Math.subtractExact;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

/**
 * Describes a temporal bucket projection that maps directly to an Elasticsearch composite {@code date_histogram}
 * source and can also be evaluated in Java during scan fallback.
 */
public record ElasticsearchTemporalBucket(
        String field,
        List<String> sourcePath,
        Kind kind,
        CalendarUnit unit,
        String histogramTimeZone,
        Optional<String> outputTimeZone,
        long inputShiftMillis,
        Type outputType)
{
    public enum Kind
    {
        DATE_TRUNC,
        CAST_TO_DATE,
        SUNDAY_WEEK,
    }

    public enum CalendarUnit
    {
        SECOND("second"),
        MINUTE("minute"),
        HOUR("hour"),
        DAY("day"),
        WEEK("week"),
        MONTH("month"),
        QUARTER("quarter"),
        YEAR("year");

        private final String calendarInterval;

        CalendarUnit(String calendarInterval)
        {
            this.calendarInterval = calendarInterval;
        }

        public String calendarInterval()
        {
            return calendarInterval;
        }

        public static Optional<CalendarUnit> fromSqlUnit(String unit)
        {
            return switch (unit.toLowerCase(Locale.ENGLISH)) {
                case "second" -> Optional.of(SECOND);
                case "minute" -> Optional.of(MINUTE);
                case "hour" -> Optional.of(HOUR);
                case "day" -> Optional.of(DAY);
                case "week" -> Optional.of(WEEK);
                case "month" -> Optional.of(MONTH);
                case "quarter" -> Optional.of(QUARTER);
                case "year" -> Optional.of(YEAR);
                default -> Optional.empty();
            };
        }
    }

    public ElasticsearchTemporalBucket
    {
        requireNonNull(field, "field is null");
        checkArgument(!field.isEmpty(), "field is empty");
        sourcePath = ImmutableList.copyOf(requireNonNull(sourcePath, "sourcePath is null"));
        checkArgument(!sourcePath.isEmpty(), "sourcePath is empty");
        requireNonNull(kind, "kind is null");
        requireNonNull(unit, "unit is null");
        requireNonNull(histogramTimeZone, "histogramTimeZone is null");
        requireNonNull(outputTimeZone, "outputTimeZone is null");
        requireNonNull(outputType, "outputType is null");
        checkArgument(
                outputType.equals(TIMESTAMP_MILLIS) || outputType.equals(TIMESTAMP_TZ_MILLIS) || outputType.equals(DATE),
                "Unsupported temporal bucket output type: %s",
                outputType);
        checkArgument(!outputType.equals(TIMESTAMP_TZ_MILLIS) || outputTimeZone.isPresent(), "outputTimeZone is required for TIMESTAMP WITH TIME ZONE buckets");
        ZoneId.of(histogramTimeZone);
        outputTimeZone.ifPresent(zone -> {
            TimeZoneKey.getTimeZoneKey(zone);
            ZoneId.of(zone);
        });
    }

    public Optional<String> offset()
    {
        return kind == Kind.SUNDAY_WEEK ? Optional.of("-1d") : Optional.empty();
    }

    public String syntheticName()
    {
        String key = field
                + "\0" + String.join(".", sourcePath)
                + "\0" + kind
                + "\0" + unit
                + "\0" + histogramTimeZone
                + "\0" + outputTimeZone.orElse("")
                + "\0" + inputShiftMillis
                + "\0" + outputType.getDisplayName();
        return "__trino_bucket_" + Hashing.sha256().hashString(key, UTF_8);
    }

    public long bucketMillis(long rawEpochMillis)
    {
        ZoneId zone = ZoneId.of(histogramTimeZone);
        ZonedDateTime dateTime = Instant.ofEpochMilli(rawEpochMillis).atZone(zone);
        if (kind == Kind.SUNDAY_WEEK) {
            ZonedDateTime shifted = dateTime.plusDays(1);
            ZonedDateTime monday = shifted.toLocalDate().atStartOfDay(zone).minusDays(shifted.getDayOfWeek().getValue() - 1L);
            return monday.minusDays(1).toInstant().toEpochMilli();
        }
        ZonedDateTime truncated = truncate(dateTime, unit, zone);
        return truncated.toInstant().toEpochMilli();
    }

    public void writeBucketValue(BlockBuilder builder, long bucketKeyMillis)
    {
        if (outputType.equals(TIMESTAMP_MILLIS)) {
            try {
                outputType.writeLong(builder, multiplyExact(bucketKeyMillis, MICROSECONDS_PER_MILLISECOND));
            }
            catch (ArithmeticException e) {
                throw new TrinoException(TYPE_MISMATCH, "Temporal bucket timestamp is outside Trino's supported range: " + bucketKeyMillis, e);
            }
            return;
        }
        if (outputType.equals(TIMESTAMP_TZ_MILLIS)) {
            try {
                long utcMillis = subtractExact(bucketKeyMillis, inputShiftMillis);
                outputType.writeLong(builder, packDateTimeWithZone(utcMillis, TimeZoneKey.getTimeZoneKey(outputTimeZone.orElseThrow())));
            }
            catch (ArithmeticException | IllegalArgumentException e) {
                throw new TrinoException(TYPE_MISMATCH, "Temporal bucket timestamp with time zone is outside Trino's supported range: " + bucketKeyMillis, e);
            }
            return;
        }
        ZoneId zone = ZoneId.of(histogramTimeZone);
        long epochDay = Instant.ofEpochMilli(bucketKeyMillis).atZone(zone).toLocalDate().toEpochDay();
        DATE.writeLong(builder, epochDay);
    }

    private static ZonedDateTime truncate(ZonedDateTime dateTime, CalendarUnit unit, ZoneId zone)
    {
        return switch (unit) {
            case SECOND -> dateTime.withNano(0);
            case MINUTE -> dateTime.withSecond(0).withNano(0);
            case HOUR -> dateTime.withMinute(0).withSecond(0).withNano(0);
            case DAY -> dateTime.toLocalDate().atStartOfDay(zone);
            case WEEK -> {
                ZonedDateTime start = dateTime.toLocalDate().atStartOfDay(zone);
                yield start.minusDays(start.getDayOfWeek().getValue() - 1L);
            }
            case MONTH -> dateTime.toLocalDate().withDayOfMonth(1).atStartOfDay(zone);
            case QUARTER -> dateTime.toLocalDate()
                    .withDayOfMonth(1)
                    .withMonth(((dateTime.getMonthValue() - 1) / 3) * 3 + 1)
                    .atStartOfDay(zone);
            case YEAR -> dateTime.toLocalDate().withDayOfYear(1).atStartOfDay(zone);
        };
    }
}
