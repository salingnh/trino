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

import io.airlift.slice.Slice;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucket.Kind;
import io.trino.plugin.elasticsearch.ElasticsearchTemporalBucketTranslator.ExtractedTimestamp;
import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Bound;
import io.trino.spi.block.Block;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.Range;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.BETWEEN_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IS_NULL_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DateTimeEncoding.unpackMillisUtc;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.Timestamps.MICROSECONDS_PER_MILLISECOND;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.TypeUtils.readNativeValue;
import static java.lang.Math.addExact;

/**
 * Rewrites monotonic temporal filter expressions such as {@code date(ts AT TIME ZONE tz) = DATE '...'},
 * {@code date_trunc(unit, ts [AT TIME ZONE tz]) = ...}, Sunday-start week buckets, and {@code year(ts [AT TIME ZONE tz])}
 * into exact native Elasticsearch {@code range} queries using {@code format: "epoch_millis"}.
 */
final class ElasticsearchTemporalPredicateTranslator
{
    private static final String EPOCH_MILLIS = "epoch_millis";

    private ElasticsearchTemporalPredicateTranslator() {}

    private enum Unit
    {
        MILLISECOND,
        SECOND,
        MINUTE,
        HOUR,
        DAY,
        WEEK,
        MONTH,
        QUARTER,
        YEAR;

        static Optional<Unit> fromSql(String text)
        {
            return switch (text.toLowerCase(Locale.ENGLISH)) {
                case "millisecond" -> Optional.of(MILLISECOND);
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

        static Unit fromCalendarUnit(ElasticsearchTemporalBucket.CalendarUnit unit)
        {
            return Unit.valueOf(unit.name());
        }
    }

    private record BucketSpec(Kind kind, Unit unit, ExtractedTimestamp input, boolean yearExtract)
    {
        ZoneId reportZone()
        {
            return input.hasTimeZoneCast()
                    ? ZoneId.of(input.reportTimeZone().orElseThrow())
                    : ZoneOffset.UTC;
        }
    }

    static Optional<ElasticsearchRemotePredicate> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Variable variable,
            ElasticsearchColumnHandle column,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (!column.type().equals(TIMESTAMP_MILLIS)
                || !column.supportsPredicates()
                || !(column.elasticsearchType() instanceof DateTimeType)) {
            return Optional.empty();
        }
        return translateExpression(session, expression, Map.of(variable.getName(), column), policy, 0, new NodeBudget());
    }

    static Optional<ElasticsearchRemotePredicate> translateBucketDomain(
            ElasticsearchTemporalBucket bucket,
            Domain domain,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (domain.isAll()) {
            return Optional.empty();
        }
        String field = bucket.field();
        ElasticsearchRemotePredicate exists = new ElasticsearchRemotePredicate.Exists(field);
        ElasticsearchRemotePredicate missing = new ElasticsearchRemotePredicate.Not(exists);
        if (domain.getValues().isNone()) {
            return Optional.of(domain.isNullAllowed() ? missing : new ElasticsearchRemotePredicate.MatchNone());
        }
        if (domain.getValues().isAll()) {
            return Optional.of(exists);
        }
        List<Range> ranges = domain.getValues().getRanges().getOrderedRanges();
        if (ranges.size() > policy.maxBooleanClauses()) {
            return Optional.empty();
        }
        ZoneId zone = ZoneId.of(bucket.histogramTimeZone());
        Unit unit = Unit.fromCalendarUnit(bucket.unit());
        List<ElasticsearchRemotePredicate> alternatives = new ArrayList<>();
        for (Range range : ranges) {
            Optional<ElasticsearchRemotePredicate> translated = translateDomainRange(field, bucket, zone, unit, range);
            if (translated.isEmpty()) {
                return Optional.empty();
            }
            alternatives.add(translated.orElseThrow());
        }
        if (domain.isNullAllowed()) {
            alternatives.add(missing);
        }
        return ElasticsearchRemotePredicateNormalizer.or(alternatives);
    }

    private static Optional<ElasticsearchRemotePredicate> translateDomainRange(
            String field,
            ElasticsearchTemporalBucket bucket,
            ZoneId zone,
            Unit unit,
            Range range)
    {
        OptionalLong lowEs = OptionalLong.empty();
        OptionalLong highEs = OptionalLong.empty();

        try {
            if (!range.isLowUnbounded()) {
                OptionalLong cMillis = domainValueToKeyMillis(bucket, zone, range.getLowBoundedValue());
                if (cMillis.isEmpty()) {
                    return Optional.empty();
                }
                Optional<BucketInterval> interval = computeInterval(zone, bucket.kind(), unit, cMillis.orElseThrow());
                if (interval.isEmpty()) {
                    return Optional.empty();
                }
                BucketInterval b = interval.orElseThrow();
                boolean aligned = bucket.kind() == Kind.CAST_TO_DATE || b.floorMillis() == cMillis.orElseThrow();
                lowEs = OptionalLong.of(range.isLowInclusive() && aligned ? b.floorMillis() : b.nextMillis());
            }
            if (!range.isHighUnbounded()) {
                OptionalLong cMillis = domainValueToKeyMillis(bucket, zone, range.getHighBoundedValue());
                if (cMillis.isEmpty()) {
                    return Optional.empty();
                }
                Optional<BucketInterval> interval = computeInterval(zone, bucket.kind(), unit, cMillis.orElseThrow());
                if (interval.isEmpty()) {
                    return Optional.empty();
                }
                BucketInterval b = interval.orElseThrow();
                boolean aligned = bucket.kind() == Kind.CAST_TO_DATE || b.floorMillis() == cMillis.orElseThrow();
                highEs = OptionalLong.of(!range.isHighInclusive() && aligned ? b.floorMillis() : b.nextMillis());
            }
        }
        catch (ArithmeticException | IllegalArgumentException e) {
            return Optional.empty();
        }

        if (lowEs.isPresent() && highEs.isPresent() && lowEs.orElseThrow() >= highEs.orElseThrow()) {
            return Optional.of(new ElasticsearchRemotePredicate.MatchNone());
        }
        return Optional.of(buildRange(field, lowEs, highEs));
    }

    private static OptionalLong domainValueToKeyMillis(ElasticsearchTemporalBucket bucket, ZoneId zone, Object value)
    {
        Type type = bucket.outputType();
        if (type.equals(DATE)) {
            long epochDay = (Long) value;
            return OptionalLong.of(LocalDate.ofEpochDay(epochDay).atStartOfDay(zone).toInstant().toEpochMilli());
        }
        if (type.equals(TIMESTAMP_TZ_MILLIS)) {
            long utcMillis = unpackMillisUtc((Long) value);
            return OptionalLong.of(addExact(utcMillis, bucket.inputShiftMillis()));
        }
        if (type.equals(TIMESTAMP_MILLIS)) {
            long micros = (Long) value;
            if (micros % MICROSECONDS_PER_MILLISECOND != 0) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(micros / MICROSECONDS_PER_MILLISECOND);
        }
        return OptionalLong.empty();
    }

    private static Optional<ElasticsearchRemotePredicate> translateExpression(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            ElasticsearchPredicateCompositionPolicy policy,
            int depth,
            NodeBudget budget)
    {
        if (!(expression instanceof Call call) || call.getFunctionName().getCatalogSchema().isPresent() || !budget.admit(depth, policy)) {
            return Optional.empty();
        }
        FunctionName name = call.getFunctionName();
        List<ConnectorExpression> arguments = call.getArguments();

        if ((AND_FUNCTION_NAME.equals(name) || OR_FUNCTION_NAME.equals(name)) && !arguments.isEmpty() && arguments.size() <= policy.maxBooleanClauses()) {
            List<ElasticsearchRemotePredicate> children = new ArrayList<>();
            for (ConnectorExpression argument : arguments) {
                Optional<ElasticsearchRemotePredicate> child = translateExpression(session, argument, assignments, policy, depth + 1, budget);
                if (child.isEmpty()) {
                    return Optional.empty();
                }
                children.add(child.orElseThrow());
            }
            return AND_FUNCTION_NAME.equals(name)
                    ? ElasticsearchRemotePredicateNormalizer.and(children)
                    : ElasticsearchRemotePredicateNormalizer.or(children);
        }

        if (IS_NULL_FUNCTION_NAME.equals(name) && arguments.size() == 1) {
            return matchBucketSpec(session, arguments.getFirst(), assignments)
                    .map(spec -> new ElasticsearchRemotePredicate.Not(new ElasticsearchRemotePredicate.Exists(spec.input().column().predicateName())));
        }

        if (NOT_FUNCTION_NAME.equals(name) && arguments.size() == 1
                && arguments.getFirst() instanceof Call inner
                && IS_NULL_FUNCTION_NAME.equals(inner.getFunctionName())
                && inner.getArguments().size() == 1) {
            return matchBucketSpec(session, inner.getArguments().getFirst(), assignments)
                    .map(spec -> new ElasticsearchRemotePredicate.Exists(spec.input().column().predicateName()));
        }

        if (BETWEEN_FUNCTION_NAME.equals(name) && arguments.size() == 3) {
            Optional<BucketSpec> spec = matchBucketSpec(session, arguments.get(0), assignments);
            if (spec.isEmpty() || !(arguments.get(1) instanceof Constant low) || !(arguments.get(2) instanceof Constant high)) {
                return Optional.empty();
            }
            Optional<ElasticsearchRemotePredicate> lower = translateComparison(session, spec.orElseThrow(), GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, low, false);
            Optional<ElasticsearchRemotePredicate> upper = translateComparison(session, spec.orElseThrow(), LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME, high, false);
            if (lower.isEmpty() || upper.isEmpty()) {
                return Optional.empty();
            }
            return ElasticsearchRemotePredicateNormalizer.and(List.of(lower.orElseThrow(), upper.orElseThrow()));
        }

        if (IN_PREDICATE_FUNCTION_NAME.equals(name) && arguments.size() == 2) {
            Optional<BucketSpec> spec = matchBucketSpec(session, arguments.get(0), assignments);
            if (spec.isEmpty()) {
                return Optional.empty();
            }
            return translateIn(session, spec.orElseThrow(), arguments.get(1), policy);
        }

        if (arguments.size() == 2 && isSupportedComparison(name)) {
            Optional<BucketSpec> leftSpec = matchBucketSpec(session, arguments.get(0), assignments);
            if (leftSpec.isPresent() && arguments.get(1) instanceof Constant constant) {
                return translateComparison(session, leftSpec.orElseThrow(), name, constant, false);
            }
            Optional<BucketSpec> rightSpec = matchBucketSpec(session, arguments.get(1), assignments);
            if (rightSpec.isPresent() && arguments.get(0) instanceof Constant constant) {
                return translateComparison(session, rightSpec.orElseThrow(), name, constant, true);
            }
        }

        return Optional.empty();
    }

    private static Optional<ElasticsearchRemotePredicate> translateIn(
            ConnectorSession session,
            BucketSpec spec,
            ConnectorExpression candidates,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        List<Constant> constants = new ArrayList<>();
        if (candidates instanceof Call array && ARRAY_CONSTRUCTOR_FUNCTION_NAME.equals(array.getFunctionName())) {
            if (array.getArguments().isEmpty() || array.getArguments().size() > policy.maxTermsValues()) {
                return Optional.empty();
            }
            for (ConnectorExpression arg : array.getArguments()) {
                if (!(arg instanceof Constant constant) || constant.getValue() == null) {
                    return Optional.empty();
                }
                constants.add(constant);
            }
        }
        else if (candidates instanceof Constant arrayConst
                && arrayConst.getType() instanceof ArrayType arrayType
                && arrayConst.getValue() instanceof Block block) {
            if (block.getPositionCount() == 0 || block.getPositionCount() > policy.maxTermsValues()) {
                return Optional.empty();
            }
            Type elementType = arrayType.getElementType();
            for (int i = 0; i < block.getPositionCount(); i++) {
                if (block.isNull(i)) {
                    return Optional.empty();
                }
                constants.add(new Constant(readNativeValue(elementType, block, i), elementType));
            }
        }
        else {
            return Optional.empty();
        }
        List<ElasticsearchRemotePredicate> alternatives = new ArrayList<>(constants.size());
        for (Constant constant : constants) {
            Optional<ElasticsearchRemotePredicate> eq = translateComparison(session, spec, EQUAL_OPERATOR_FUNCTION_NAME, constant, false);
            if (eq.isEmpty()) {
                return Optional.empty();
            }
            alternatives.add(eq.orElseThrow());
        }
        return ElasticsearchRemotePredicateNormalizer.or(alternatives);
    }

    private static Optional<ElasticsearchRemotePredicate> translateComparison(
            ConnectorSession session,
            BucketSpec spec,
            FunctionName rawOperator,
            Constant constant,
            boolean reversed)
    {
        if (constant.getValue() == null) {
            return Optional.empty();
        }
        FunctionName operator = reversed ? flipOperator(rawOperator) : rawOperator;
        ZoneId reportZone = spec.reportZone();
        OptionalLong cMillisOpt = constantToUtcMillis(spec, reportZone, constant);
        if (cMillisOpt.isEmpty()) {
            return Optional.empty();
        }
        long cMillis = cMillisOpt.orElseThrow();
        Optional<BucketInterval> intervalOpt = computeInterval(reportZone, spec.kind(), spec.unit(), cMillis);
        if (intervalOpt.isEmpty()) {
            return Optional.empty();
        }
        BucketInterval interval = intervalOpt.orElseThrow();
        boolean aligned = spec.kind() == Kind.CAST_TO_DATE || spec.yearExtract() || interval.floorMillis() == cMillis;
        String field = spec.input().column().predicateName();

        if (EQUAL_OPERATOR_FUNCTION_NAME.equals(operator)) {
            if (!aligned) {
                return Optional.of(new ElasticsearchRemotePredicate.MatchNone());
            }
            return rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.of(interval.floorMillis()), OptionalLong.of(interval.nextMillis()));
        }
        if (NOT_EQUAL_OPERATOR_FUNCTION_NAME.equals(operator)) {
            if (!aligned) {
                return Optional.of(new ElasticsearchRemotePredicate.Exists(field));
            }
            Optional<ElasticsearchRemotePredicate> lower = rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.empty(), OptionalLong.of(interval.floorMillis()));
            Optional<ElasticsearchRemotePredicate> upper = rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.of(interval.nextMillis()), OptionalLong.empty());
            if (lower.isEmpty() || upper.isEmpty()) {
                return Optional.empty();
            }
            return ElasticsearchRemotePredicateNormalizer.or(List.of(lower.orElseThrow(), upper.orElseThrow()));
        }
        if (GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(operator)) {
            long lowerUtc = aligned ? interval.floorMillis() : interval.nextMillis();
            return rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.of(lowerUtc), OptionalLong.empty());
        }
        if (GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(operator)) {
            return rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.of(interval.nextMillis()), OptionalLong.empty());
        }
        if (LESS_THAN_OPERATOR_FUNCTION_NAME.equals(operator)) {
            long upperUtc = aligned ? interval.floorMillis() : interval.nextMillis();
            return rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.empty(), OptionalLong.of(upperUtc));
        }
        if (LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(operator)) {
            return rangeFromUtc(session, spec.input().hasTimeZoneCast(), field, OptionalLong.empty(), OptionalLong.of(interval.nextMillis()));
        }
        return Optional.empty();
    }

    private static Optional<ElasticsearchRemotePredicate> rangeFromUtc(
            ConnectorSession session,
            boolean hasTimeZoneCast,
            String field,
            OptionalLong lowUtc,
            OptionalLong highUtc)
    {
        OptionalLong lowEs = OptionalLong.empty();
        OptionalLong highEs = OptionalLong.empty();
        if (lowUtc.isPresent()) {
            OptionalLong converted = convertUtcToEsMillis(lowUtc.orElseThrow(), session, hasTimeZoneCast);
            if (converted.isEmpty()) {
                return Optional.empty();
            }
            lowEs = converted;
        }
        if (highUtc.isPresent()) {
            OptionalLong converted = convertUtcToEsMillis(highUtc.orElseThrow(), session, hasTimeZoneCast);
            if (converted.isEmpty()) {
                return Optional.empty();
            }
            highEs = converted;
        }
        return Optional.of(buildRange(field, lowEs, highEs));
    }

    private static ElasticsearchRemotePredicate buildRange(String field, OptionalLong lowEs, OptionalLong highEs)
    {
        Optional<Bound> lower = lowEs.isPresent()
                ? Optional.of(new Bound(Long.toString(lowEs.orElseThrow()), true))
                : Optional.empty();
        Optional<Bound> upper = highEs.isPresent()
                ? Optional.of(new Bound(Long.toString(highEs.orElseThrow()), false))
                : Optional.empty();
        return new ElasticsearchRemotePredicate.Range(field, lower, upper, Optional.of(EPOCH_MILLIS));
    }

    private static OptionalLong convertUtcToEsMillis(long utcMillis, ConnectorSession session, boolean hasTimeZoneCast)
    {
        if (!hasTimeZoneCast) {
            return OptionalLong.of(utcMillis);
        }
        ZoneId sessionZone = session.getTimeZoneKey().getZoneId();
        ZoneRules rules = sessionZone.getRules();
        if (rules.isFixedOffset()) {
            try {
                long offsetMillis = rules.getOffset(Instant.EPOCH).getTotalSeconds() * 1000L;
                return OptionalLong.of(addExact(utcMillis, offsetMillis));
            }
            catch (ArithmeticException e) {
                return OptionalLong.empty();
            }
        }
        Instant instant = Instant.ofEpochMilli(utcMillis);
        if (!isInjectiveAt(rules, instant)) {
            return OptionalLong.empty();
        }
        try {
            LocalDateTime local = LocalDateTime.ofInstant(instant, sessionZone);
            long esMillis = local.toInstant(ZoneOffset.UTC).toEpochMilli();
            long roundTrip = local.atZone(sessionZone).toInstant().toEpochMilli();
            if (roundTrip != utcMillis) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(esMillis);
        }
        catch (ArithmeticException e) {
            return OptionalLong.empty();
        }
    }

    private static boolean isInjectiveAt(ZoneRules rules, Instant instant)
    {
        if (instant.isBefore(Instant.EPOCH)) {
            return false;
        }
        ZoneOffsetTransition previous = rules.previousTransition(instant.plusNanos(1));
        if (previous != null && instant.isBefore(previous.getInstant().plus(previous.getDuration().abs()))) {
            return false;
        }
        ZoneOffsetTransition next = rules.nextTransition(instant);
        return next == null || !next.isOverlap() || instant.isBefore(next.getInstant().plus(next.getDuration()));
    }

    private static OptionalLong constantToUtcMillis(BucketSpec spec, ZoneId reportZone, Constant constant)
    {
        Type type = constant.getType();
        Object value = constant.getValue();
        try {
            if (spec.kind() == Kind.CAST_TO_DATE) {
                if (!type.equals(DATE)) {
                    return OptionalLong.empty();
                }
                return OptionalLong.of(LocalDate.ofEpochDay((Long) value).atStartOfDay(reportZone).toInstant().toEpochMilli());
            }
            if (spec.yearExtract()) {
                if (!isIntegral(type) || !(value instanceof Number number)) {
                    return OptionalLong.empty();
                }
                long year = number.longValue();
                if (year < 1 || year > 9998) {
                    return OptionalLong.empty();
                }
                return OptionalLong.of(LocalDate.of((int) year, 1, 1).atStartOfDay(reportZone).toInstant().toEpochMilli());
            }
            if (spec.input().hasTimeZoneCast()) {
                if (!type.equals(TIMESTAMP_TZ_MILLIS)) {
                    return OptionalLong.empty();
                }
                return OptionalLong.of(unpackMillisUtc((Long) value));
            }
            if (!type.equals(TIMESTAMP_MILLIS)) {
                return OptionalLong.empty();
            }
            long micros = (Long) value;
            if (micros % MICROSECONDS_PER_MILLISECOND != 0) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(micros / MICROSECONDS_PER_MILLISECOND);
        }
        catch (ArithmeticException | IllegalArgumentException e) {
            return OptionalLong.empty();
        }
    }

    private record BucketInterval(long floorMillis, long nextMillis) {}

    private static Optional<BucketInterval> computeInterval(ZoneId zone, Kind kind, Unit unit, long millis)
    {
        try {
            if (unit == Unit.MILLISECOND && kind == Kind.DATE_TRUNC) {
                return Optional.of(new BucketInterval(millis, addExact(millis, 1L)));
            }
            long floorMillis = roundFloor(zone, kind, unit, millis);
            long nextMillis = advanceOne(zone, kind, unit, floorMillis);
            if (nextMillis <= floorMillis
                    || roundFloor(zone, kind, unit, nextMillis) != nextMillis
                    || roundFloor(zone, kind, unit, nextMillis - 1L) != floorMillis) {
                return Optional.empty();
            }
            return Optional.of(new BucketInterval(floorMillis, nextMillis));
        }
        catch (ArithmeticException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static long roundFloor(ZoneId zone, Kind kind, Unit unit, long millis)
    {
        ZonedDateTime dateTime = Instant.ofEpochMilli(millis).atZone(zone);
        if (kind == Kind.SUNDAY_WEEK) {
            ZonedDateTime shifted = dateTime.plusDays(1);
            ZonedDateTime monday = shifted.toLocalDate().atStartOfDay(zone).minusDays(shifted.getDayOfWeek().getValue() - 1L);
            return monday.minusDays(1).toInstant().toEpochMilli();
        }
        ZonedDateTime truncated = switch (unit) {
            case MILLISECOND -> dateTime;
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
        return truncated.toInstant().toEpochMilli();
    }

    private static long advanceOne(ZoneId zone, Kind kind, Unit unit, long floorMillis)
    {
        ZonedDateTime dateTime = Instant.ofEpochMilli(floorMillis).atZone(zone);
        if (kind == Kind.SUNDAY_WEEK) {
            return dateTime.plusDays(1).plusWeeks(1).minusDays(1).toInstant().toEpochMilli();
        }
        ZonedDateTime next = switch (unit) {
            case MILLISECOND -> dateTime.plusNanos(1_000_000L);
            case SECOND -> dateTime.plusSeconds(1);
            case MINUTE -> dateTime.plusMinutes(1);
            case HOUR -> dateTime.plusHours(1);
            case DAY -> dateTime.plusDays(1);
            case WEEK -> dateTime.plusWeeks(1);
            case MONTH -> dateTime.plusMonths(1);
            case QUARTER -> dateTime.plusMonths(3);
            case YEAR -> dateTime.plusYears(1);
        };
        return next.toInstant().toEpochMilli();
    }

    private static Optional<BucketSpec> matchBucketSpec(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments)
    {
        if (!(expression instanceof Call call) || call.getFunctionName().getCatalogSchema().isPresent()) {
            return Optional.empty();
        }
        String name = call.getFunctionName().getName();
        List<ConnectorExpression> arguments = call.getArguments();

        if ((name.equals("date") || CAST_FUNCTION_NAME.equals(call.getFunctionName()))
                && arguments.size() == 1
                && call.getType().equals(DATE)) {
            return ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, arguments.getFirst(), assignments, true)
                    .map(input -> new BucketSpec(Kind.CAST_TO_DATE, Unit.DAY, input, false));
        }

        if (name.equals("year") && arguments.size() == 1 && call.getType().equals(BIGINT)) {
            return ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, arguments.getFirst(), assignments, true)
                    .map(input -> new BucketSpec(Kind.DATE_TRUNC, Unit.YEAR, input, true));
        }

        if (name.equals("date_trunc")
                && arguments.size() == 2
                && arguments.getFirst() instanceof Constant unitConst
                && unitConst.getType() instanceof VarcharType
                && unitConst.getValue() instanceof Slice slice) {
            Optional<Unit> unit = Unit.fromSql(slice.toStringUtf8());
            if (unit.isEmpty()) {
                return Optional.empty();
            }
            return ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, arguments.get(1), assignments, true)
                    .filter(input -> call.getType().equals(input.hasTimeZoneCast() ? TIMESTAMP_TZ_MILLIS : TIMESTAMP_MILLIS))
                    .map(input -> new BucketSpec(Kind.DATE_TRUNC, unit.orElseThrow(), input, false));
        }

        if (ElasticsearchTemporalBucketTranslator.isDayAdd(call, -1L)
                && arguments.get(2) instanceof Call truncCall
                && truncCall.getFunctionName().getCatalogSchema().isEmpty()
                && truncCall.getFunctionName().getName().equals("date_trunc")
                && truncCall.getArguments().size() == 2
                && ElasticsearchTemporalBucketTranslator.sqlUnitConstant(truncCall.getArguments().getFirst())
                .filter(ElasticsearchTemporalBucket.CalendarUnit.WEEK::equals).isPresent()
                && truncCall.getArguments().get(1) instanceof Call innerAdd
                && ElasticsearchTemporalBucketTranslator.isDayAdd(innerAdd, 1L)) {
            return ElasticsearchTemporalBucketTranslator.extractTimestampInput(session, innerAdd.getArguments().get(2), assignments, true)
                    .filter(input -> call.getType().equals(input.hasTimeZoneCast() ? TIMESTAMP_TZ_MILLIS : TIMESTAMP_MILLIS))
                    .map(input -> new BucketSpec(Kind.SUNDAY_WEEK, Unit.WEEK, input, false));
        }

        return Optional.empty();
    }

    private static boolean isSupportedComparison(FunctionName name)
    {
        return EQUAL_OPERATOR_FUNCTION_NAME.equals(name)
                || NOT_EQUAL_OPERATOR_FUNCTION_NAME.equals(name)
                || LESS_THAN_OPERATOR_FUNCTION_NAME.equals(name)
                || LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(name)
                || GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(name)
                || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(name);
    }

    private static FunctionName flipOperator(FunctionName name)
    {
        if (LESS_THAN_OPERATOR_FUNCTION_NAME.equals(name)) {
            return GREATER_THAN_OPERATOR_FUNCTION_NAME;
        }
        if (LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(name)) {
            return GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
        }
        if (GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(name)) {
            return LESS_THAN_OPERATOR_FUNCTION_NAME;
        }
        if (GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(name)) {
            return LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
        }
        return name;
    }

    private static boolean isIntegral(Type type)
    {
        return type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER) || type.equals(BIGINT);
    }

    private static final class NodeBudget
    {
        private int nodes;

        private boolean admit(int depth, ElasticsearchPredicateCompositionPolicy policy)
        {
            return++nodes <= policy.maxBooleanClauses() && depth <= policy.maxBooleanDepth();
        }
    }
}
