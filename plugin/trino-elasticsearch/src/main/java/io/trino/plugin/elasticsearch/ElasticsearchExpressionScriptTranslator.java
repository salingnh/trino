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
import io.airlift.slice.SliceUtf8;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.block.Block;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.Decimals;
import io.trino.spi.type.Int128;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.TimeZoneNotSupportedException;
import io.trino.spi.type.TimestampType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ARRAY_SCRIPT;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_SCALAR_SCRIPT;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ARRAY_SCRIPT;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_SCALAR_SCRIPT;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateTimeEncoding.unpackMillisUtc;
import static io.trino.spi.type.DateTimeEncoding.unpackZoneKey;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MICROS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.TypeUtils.readNativeValue;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

/**
 * Shared scalar and array expression compiler with SQL nullable values and three-valued booleans.
 * Array translation separately proves that skipping unindexed NULL elements cannot lose TRUE or suppress an error;
 * unknown array proofs stay local. Scalar translation evaluates NULL directly. Fallible operations admit errors and
 * retain the whole SQL expression.
 */
final class ElasticsearchExpressionScriptTranslator
{
    private static final String HELPERS = ElasticsearchScriptFunctions.SOURCE;
    private static final int MAX_NODES = 128;
    private static final int MAX_SCRIPT_BYTES = 60_000;

    private ElasticsearchExpressionScriptTranslator() {}

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(Call source, Lambda lambda, ElasticsearchColumnHandle column, ElasticsearchPredicateCompositionPolicy policy)
    {
        return translate(source, lambda, column, policy, TimeZoneKey.UTC_KEY);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(Call source, Lambda lambda, ElasticsearchColumnHandle column, ElasticsearchPredicateCompositionPolicy policy, TimeZoneKey sessionTimeZone)
    {
        if (!(column.type() instanceof ArrayType array)) {
            return Optional.empty();
        }
        return translate(source, lambda.getBody(), lambda.getArguments().getFirst(), column, array.getElementType(), policy, true, sessionTimeZone);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateScalar(
            ConnectorExpression source,
            Variable variable,
            ElasticsearchColumnHandle column,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        return translateScalar(source, variable, column, policy, TimeZoneKey.UTC_KEY);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateScalar(
            ConnectorExpression source,
            Variable variable,
            ElasticsearchColumnHandle column,
            ElasticsearchPredicateCompositionPolicy policy,
            TimeZoneKey sessionTimeZone)
    {
        return translate(source, source, variable, column, column.type(), policy, false, sessionTimeZone);
    }

    record Projection(String source, Map<String, ElasticsearchRemotePredicate.Value> parameters, String runtimeType, Type type, Optional<String> constantZone)
    {
        Projection(String source, Map<String, ElasticsearchRemotePredicate.Value> parameters, String runtimeType, Type type)
        {
            this(source, parameters, runtimeType, type, Optional.empty());
        }

        Projection
        {
            parameters = Map.copyOf(parameters);
            requireNonNull(constantZone, "constantZone is null");
        }
    }

    static Optional<Projection> translateProjection(ConnectorExpression expression, Map<Variable, ElasticsearchColumnHandle> columns, ElasticsearchPredicateCompositionPolicy policy)
    {
        return translateProjection(expression, columns, policy, TimeZoneKey.UTC_KEY);
    }

    static Optional<Projection> translateProjection(
            ConnectorExpression expression,
            Map<Variable, ElasticsearchColumnHandle> columns,
            ElasticsearchPredicateCompositionPolicy policy,
            TimeZoneKey sessionTimeZone)
    {
        if (columns.isEmpty() || columns.entrySet().stream().anyMatch(entry -> !entry.getKey().getType().equals(entry.getValue().type()) || !entry.getValue().sourceValueSemanticsExact() || !eligible(entry.getValue().type(), entry.getValue()))) {
            return Optional.empty();
        }
        try {
            Map<Variable, String> bindings = new LinkedHashMap<>();
            columns.keySet().forEach(variable -> bindings.put(variable, "x" + bindings.size()));
            Compiler compiler = new Compiler(bindings, policy, sessionTimeZone);
            Compiled value = compiler.compile(expression, 0);
            if (value.fallible()) {
                return Optional.empty();
            }
            String runtimeType;
            String emitExpression = "result";
            Optional<String> constantZone = Optional.empty();
            if (integral(value.type()) || value.type().equals(DATE) || value.type().equals(TIMESTAMP_MILLIS)) {
                runtimeType = "long";
            }
            else if (value.type().equals(TIMESTAMP_TZ_MILLIS) && value.constantZone().isPresent()) {
                runtimeType = "long";
                emitExpression = "((List) result).get(0)";
                constantZone = value.constantZone();
            }
            else if (value.type().equals(REAL) || value.type().equals(DOUBLE)) {
                runtimeType = "double";
            }
            else if (value.type().equals(BOOLEAN)) {
                runtimeType = "boolean";
            }
            else if (value.type() instanceof VarcharType) {
                runtimeType = "keyword";
            }
            else {
                return Optional.empty();
            }
            String binding = scalarBindings(compiler, columns);
            String script = compiler.helpers() + scalarChecks(compiler, columns) + binding + "def result = " + value.code() + "; if (result != null) emit(" + emitExpression + ");";
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || script.getBytes(UTF_8).length + compiler.parameters.toString().getBytes(UTF_8).length > policy.maxQueryBytes() || compiler.parameters.size() > policy.maxTermsValues()) {
                return Optional.empty();
            }
            return Optional.of(new Projection(script, compiler.parameters, runtimeType, value.type(), constantZone));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateScalars(
            ConnectorExpression source,
            Map<Variable, ElasticsearchColumnHandle> columns,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        return translateScalars(source, columns, policy, TimeZoneKey.UTC_KEY);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateScalars(
            ConnectorExpression source,
            Map<Variable, ElasticsearchColumnHandle> columns,
            ElasticsearchPredicateCompositionPolicy policy,
            TimeZoneKey sessionTimeZone)
    {
        return translateScalars(source, columns, policy, sessionTimeZone, false);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateScalars(
            ConnectorExpression source,
            Map<Variable, ElasticsearchColumnHandle> columns,
            ElasticsearchPredicateCompositionPolicy policy,
            TimeZoneKey sessionTimeZone,
            boolean splitNonFallibleBoolean)
    {
        if (columns.isEmpty() || columns.entrySet().stream().anyMatch(entry -> !entry.getKey().getType().equals(entry.getValue().type()) || !entry.getValue().sourceValueSemanticsExact() || !eligible(entry.getValue().type(), entry.getValue()))) {
            return Optional.empty();
        }
        try {
            Map<Variable, String> bindings = new LinkedHashMap<>();
            columns.keySet().forEach(variable -> bindings.put(variable, "x" + bindings.size()));
            Compiler compiler = new Compiler(bindings, policy, sessionTimeZone);
            Compiled body = compiler.compile(source, 0);
            if (!body.type().equals(BOOLEAN)) {
                return Optional.empty();
            }
            if (splitNonFallibleBoolean
                    && !body.fallible()
                    && source instanceof Call call
                    && call.getFunctionName().getCatalogSchema().isEmpty()
                    && (call.getFunctionName().getName().equals("$and") || call.getFunctionName().getName().equals("$or"))) {
                return Optional.empty();
            }
            String binding = scalarBindings(compiler, columns);
            String script = compiler.helpers() + scalarChecks(compiler, columns) + "try { " + binding + "return Boolean.TRUE.equals(" + body.code() + "); } catch (ArithmeticException e) { return true; } catch (IllegalArgumentException e) { return true; } catch (DateTimeException e) { return true; }";
            List<String> fields = columns.values().stream().map(ElasticsearchColumnHandle::remoteName).distinct().toList();
            compiler.parameters.put("field", ElasticsearchRemotePredicate.Value.of(fields.getFirst()));
            var predicate = new ElasticsearchRemotePredicate.ScalarScript(fields.getFirst(), script, compiler.parameters, fields);
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return Optional.of(ElasticsearchPredicateTranslation.residual(source, ElasticsearchPredicateTranslation.Reason.SCRIPT_RESOURCE_LIMIT));
            }
            if (body.fallible() || columns.values().stream().anyMatch(column -> column.type().equals(TIMESTAMP_MILLIS))) {
                return Optional.of(ElasticsearchPredicateTranslation.prefilter(predicate, source, PREFILTER_SCALAR_SCRIPT));
            }
            return Optional.of(ElasticsearchPredicateTranslation.exact(predicate, EXACT_SCALAR_SCRIPT));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    record NestedField(String remoteName, Type type, IndexMetadata.Type elasticsearchType)
    {
        NestedField
        {
            requireNonNull(remoteName, "remoteName is null");
            requireNonNull(type, "type is null");
            requireNonNull(elasticsearchType, "elasticsearchType is null");
        }
    }

    record NestedScriptTranslation(ElasticsearchRemotePredicate.ScalarScript predicate, boolean fallible, boolean matchesNullRow)
    {
        NestedScriptTranslation
        {
            requireNonNull(predicate, "predicate is null");
        }
    }

    static Optional<NestedScriptTranslation> translateNested(
            ConnectorExpression expression,
            Map<Variable, NestedField> fields,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean inferredSafe)
    {
        if (fields.isEmpty() || fields.entrySet().stream().anyMatch(entry ->
                !entry.getKey().getType().equals(entry.getValue().type())
                        || !isEligibleType(entry.getValue().type(), entry.getValue().elasticsearchType()))) {
            return Optional.empty();
        }
        try {
            Map<Variable, String> bindings = new LinkedHashMap<>();
            Map<Variable, String> remoteNames = new LinkedHashMap<>();
            fields.forEach((variable, field) -> {
                bindings.put(variable, "x" + bindings.size());
                remoteNames.put(variable, field.remoteName());
            });
            Compiler compiler = new Compiler(bindings, policy);
            Compiled body = compiler.compile(expression, 0);
            if (!body.type().equals(BOOLEAN)) {
                return Optional.empty();
            }
            String checks = fieldChecks(compiler, remoteNames);
            String binding = fieldBindings(compiler, remoteNames);
            boolean temporalMillis = fields.values().stream().anyMatch(field -> field.type().equals(TIMESTAMP_MILLIS));
            boolean fallible = body.fallible() || temporalMillis;
            String catchBlock = "} catch (ArithmeticException e) { return true; } catch (IllegalArgumentException e) { return true; } catch (DateTimeException e) { return true; }";
            String script = (inferredSafe || fallible)
                    ? compiler.helpers() + "try { " + checks + binding + "return Boolean.TRUE.equals(" + body.code() + "); " + catchBlock
                    : compiler.helpers() + checks + "try { " + binding + "return Boolean.TRUE.equals(" + body.code() + "); " + catchBlock;
            List<String> inputFields = fields.values().stream().map(NestedField::remoteName).distinct().toList();
            compiler.parameters.put("field", ElasticsearchRemotePredicate.Value.of(inputFields.getFirst()));
            var predicate = new ElasticsearchRemotePredicate.ScalarScript(inputFields.getFirst(), script, compiler.parameters, inputFields);
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return Optional.empty();
            }
            boolean matchesNullRow = !body.onNull().known() || Boolean.TRUE.equals(body.onNull().value());
            return Optional.of(new NestedScriptTranslation(predicate, fallible, matchesNullRow));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    private static String scalarBindings(Compiler compiler, Map<Variable, ElasticsearchColumnHandle> columns)
    {
        Map<Variable, String> remoteNames = new LinkedHashMap<>();
        columns.forEach((variable, column) -> remoteNames.put(variable, column.remoteName()));
        return fieldBindings(compiler, remoteNames);
    }

    private static String fieldBindings(Compiler compiler, Map<Variable, String> remoteNames)
    {
        StringBuilder binding = new StringBuilder();
        for (var entry : remoteNames.entrySet()) {
            String variable = compiler.bindings.get(entry.getKey());
            String parameter = "field_" + variable;
            compiler.parameters.put(parameter, ElasticsearchRemotePredicate.Value.of(entry.getValue()));
            String value = "doc[params." + parameter + "].value";
            if (entry.getKey().getType().equals(TIMESTAMP_MILLIS)) {
                value = "sqlTimestampCheck(" + value + ".toInstant().toEpochMilli())";
            }
            else if (entry.getKey().getType().equals(REAL)) {
                value = "(float) " + value;
            }
            binding.append("def ").append(variable).append(" = null; if (doc.containsKey(params.").append(parameter).append(") && doc[params.").append(parameter).append("].size() == 1) ").append(variable).append(" = ").append(value).append(";\n");
        }
        return binding.toString();
    }

    private static String scalarChecks(Compiler compiler, Map<Variable, ElasticsearchColumnHandle> columns)
    {
        Map<Variable, String> remoteNames = new LinkedHashMap<>();
        columns.forEach((variable, column) -> remoteNames.put(variable, column.remoteName()));
        return fieldChecks(compiler, remoteNames);
    }

    private static String fieldChecks(Compiler compiler, Map<Variable, String> remoteNames)
    {
        StringBuilder checks = new StringBuilder();
        for (Variable variable : remoteNames.keySet()) {
            String parameter = "field_" + compiler.bindings.get(variable);
            checks.append("if (doc.containsKey(params.").append(parameter).append(") && doc[params.").append(parameter).append("].size() > 1) throw new IllegalArgumentException('Expected a scalar SQL field');\n");
        }
        return checks.toString();
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateBinarySource(
            ConnectorExpression source,
            Variable variable,
            ElasticsearchColumnHandle column,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (!column.type().equals(VARBINARY) || !column.sourceValueSemanticsExact() || !(column.elasticsearchType() instanceof PrimitiveType mapping) || !mapping.name().equals("binary")) {
            return Optional.empty();
        }
        try {
            Compiler compiler = new Compiler(variable, policy);
            Compiled body = compiler.compile(source, 0);
            if (!body.type().equals(BOOLEAN)) {
                return Optional.empty();
            }
            compiler.families.add(ElasticsearchFunctionRegistry.Family.BINARY);
            compiler.parameters.put("field", ElasticsearchRemotePredicate.Value.of(column.remoteName()));
            compiler.parameters.put("pathLength", ElasticsearchRemotePredicate.Value.of(column.path().size()));
            for (int i = 0; i < column.path().size(); i++) {
                compiler.parameters.put("path" + i, ElasticsearchRemotePredicate.Value.of(column.path().get(i)));
            }
            String binding = "def value = params._source; for (int i = 0; i < params.pathLength; i++) { if (value == null) break; if (!(value instanceof Map)) throw new IllegalArgumentException('Invalid source field path'); "
                    + "Map parent = (Map) value; String key = (String) params.get('path' + i); value = parent.get(key); if (value == null) { if (parent.size() > 1024) throw new IllegalArgumentException('Source lookup resource guard'); Map dotted = new HashMap(); "
                    + "String prefix = key + '.'; for (def entry : parent.entrySet()) { if (((String) entry.getKey()).startsWith(prefix)) dotted.put(((String) entry.getKey()).substring(prefix.length()), entry.getValue()); } if (!dotted.isEmpty()) value = dotted; } } "
                    + "if (value != null && !(value instanceof String)) throw new IllegalArgumentException('Invalid binary source value'); def x = sqlBinary(value, 3); ";
            String script = compiler.helpers() + "try { " + binding + "emit(Boolean.TRUE.equals(" + body.code() + ")); } catch (ArithmeticException e) { emit(true); } catch (IllegalArgumentException e) { emit(true); } catch (DateTimeException e) { emit(true); }";
            var predicate = new ElasticsearchRemotePredicate.SourceScript(column.remoteName(), script, compiler.parameters, false);
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return Optional.of(ElasticsearchPredicateTranslation.residual(source, ElasticsearchPredicateTranslation.Reason.SCRIPT_RESOURCE_LIMIT));
            }
            return Optional.of(ElasticsearchPredicateTranslation.prefilter(predicate, source, PREFILTER_SCALAR_SCRIPT));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translateTextSource(
            ConnectorExpression source,
            ConnectorExpression expression,
            Variable variable,
            ElasticsearchColumnHandle column,
            boolean array,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        try {
            Compiler compiler = new Compiler(variable, policy, true);
            Compiled body = compiler.compile(expression, 0);
            if (!body.type().equals(BOOLEAN)) {
                return Optional.empty();
            }
            // Fallible expressions retain SQL residuals. Their candidate must therefore use the exact case policy.
            if (body.fallible()) {
                compiler = new Compiler(variable, policy);
                body = compiler.compile(expression, 0);
            }
            compiler.parameters.put("field", ElasticsearchRemotePredicate.Value.of(column.remoteName()));
            compiler.parameters.put("pathLength", ElasticsearchRemotePredicate.Value.of(column.path().size()));
            for (int index = 0; index < column.path().size(); index++) {
                compiler.parameters.put("path" + index, ElasticsearchRemotePredicate.Value.of(column.path().get(index)));
            }
            String helpers = compiler.helpers() + "\ndef sourceText(def value) { if (value == null) return null; "
                    + "if (value instanceof String || value instanceof Number) return value.toString(); "
                    + "throw new IllegalArgumentException('Expected a string or numeric source value'); }\n"
                    + "def sourceCase(def value, boolean upper) { if (value == null) return null; "
                    + "return upper ? ((String)value).toUpperCase(Locale.ROOT) : ((String)value).toLowerCase(Locale.ROOT); }\n";
            String binding = "def value = params._source;\nfor (int i = 0; i < params.pathLength; i++) { "
                    + "if (value == null) break; if (!(value instanceof Map)) throw new IllegalArgumentException('Invalid source field path'); "
                    + "value = value.get(params.get('path' + i)); }\n";
            String errors = "} catch (ArithmeticException e) { emit(true); return; } catch (IllegalArgumentException e) { emit(true); return; } catch (DateTimeException e) { emit(true); return; }\n";
            String script;
            if (array) {
                script = helpers + binding + "if (value == null) { emit(false); return; }\n"
                        + "def values = value instanceof List ? value : [value];\nfor (def item : values) {\ndef x = sourceText(item);\ntry {\n"
                        + "if (Boolean.TRUE.equals(" + body.code() + ")) { emit(true); return; }\n" + errors + "}\nemit(false);\n";
            }
            else {
                script = helpers + binding + "def x = sourceText(value);\ntry {\nemit(Boolean.TRUE.equals(" + body.code() + "));\n" + errors;
            }
            ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.SourceScript(column.remoteName(), script, compiler.parameters, array);
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return Optional.of(ElasticsearchPredicateTranslation.residual(source, ElasticsearchPredicateTranslation.Reason.SCRIPT_RESOURCE_LIMIT));
            }
            if (body.fallible()) {
                return Optional.of(ElasticsearchPredicateTranslation.prefilter(predicate, source, array ? PREFILTER_ARRAY_SCRIPT : PREFILTER_SCALAR_SCRIPT));
            }
            if (compiler.sourceCaseUsed) {
                return Optional.of(ElasticsearchPredicateTranslation.approximate(predicate, ElasticsearchPredicateTranslation.Reason.FULL_TEXT_UNSAFE_APPROXIMATE));
            }
            return Optional.of(ElasticsearchPredicateTranslation.exact(predicate, array ? EXACT_ARRAY_SCRIPT : EXACT_SCALAR_SCRIPT));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    private static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorExpression source,
            ConnectorExpression expression,
            Variable variable,
            ElasticsearchColumnHandle column,
            Type type,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean array,
            TimeZoneKey sessionTimeZone)
    {
        if (!column.sourceValueSemanticsExact() || !eligible(type, column)) {
            return Optional.empty();
        }
        try {
            Compiler compiler = new Compiler(new LinkedHashMap<>(Map.of(variable, "x")), policy, sessionTimeZone);
            Compiled body = compiler.compile(expression, 0);
            if (!body.type().equals(BOOLEAN) || (array && (!body.onNull().known() || Boolean.TRUE.equals(body.onNull().value())))) {
                return Optional.empty();
            }
            compiler.parameters.put("field", ElasticsearchRemotePredicate.Value.of(column.remoteName()));
            String binding;
            if (type.equals(TIMESTAMP_MILLIS)) {
                binding = "sqlTimestampCheck(value.toInstant().toEpochMilli())";
            }
            else if (type.equals(REAL)) {
                binding = "(float) value";
            }
            else if (type.equals(DOUBLE)) {
                binding = "(double) value";
            }
            else {
                binding = "value";
            }
            String errors = "} catch (ArithmeticException e) { return true; } catch (IllegalArgumentException e) { return true; }"
                    + " catch (DateTimeException e) { return true; }\n";
            String script;
            ElasticsearchRemotePredicate predicate;
            if (array) {
                script = compiler.helpers() + "\nif (!doc.containsKey(params.field)) return false;\nfor (def value : doc[params.field]) {\ntry {\n"
                        + "def x = " + binding + ";\nif (Boolean.TRUE.equals(" + body.code() + ")) return true;\n"
                        + errors + "}\nreturn false;\n";
                predicate = new ElasticsearchRemotePredicate.ArrayScript(column.remoteName(), script, compiler.parameters);
            }
            else {
                // Unlike an existential array, a missing scalar field is SQL NULL and must evaluate the body.
                // Never pick an arbitrary value from malformed multi-valued data declared as a scalar column.
                script = compiler.helpers() + "\nif (doc.containsKey(params.field) && doc[params.field].size() > 1) "
                        + "throw new IllegalArgumentException('Expected a scalar SQL field');\ntry {\ndef x = null;\n"
                        + "if (doc.containsKey(params.field) && doc[params.field].size() == 1) { def value = doc[params.field].value; x = " + binding + "; }\n"
                        + "return Boolean.TRUE.equals(" + body.code() + ");\n" + errors;
                predicate = new ElasticsearchRemotePredicate.ScalarScript(column.remoteName(), script, compiler.parameters);
            }
            if (script.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return Optional.of(ElasticsearchPredicateTranslation.residual(source, ElasticsearchPredicateTranslation.Reason.SCRIPT_RESOURCE_LIMIT));
            }
            if (body.fallible() || type.equals(TIMESTAMP_MILLIS)) {
                return Optional.of(ElasticsearchPredicateTranslation.prefilter(predicate, source, array ? PREFILTER_ARRAY_SCRIPT : PREFILTER_SCALAR_SCRIPT));
            }
            return Optional.of(ElasticsearchPredicateTranslation.exact(predicate, array ? EXACT_ARRAY_SCRIPT : EXACT_SCALAR_SCRIPT));
        }
        catch (UnsupportedExpression _) {
            return Optional.empty();
        }
    }

    private static boolean eligible(Type type, ElasticsearchColumnHandle column)
    {
        return isEligibleType(type, column.elasticsearchType());
    }

    static boolean isEligibleType(Type type, IndexMetadata.Type elasticsearchType)
    {
        if (type.equals(TIMESTAMP_MILLIS)) {
            return elasticsearchType instanceof DateTimeType mapping && mapping.aggregatable();
        }
        if (!(elasticsearchType instanceof PrimitiveType mapping) || !mapping.aggregatable()) {
            return false;
        }
        return (type.equals(TINYINT) && mapping.name().equals("byte"))
                || (type.equals(SMALLINT) && mapping.name().equals("short"))
                || (type.equals(INTEGER) && mapping.name().equals("integer"))
                || (type.equals(BIGINT) && mapping.name().equals("long"))
                || (type.equals(REAL) && mapping.name().equals("float"))
                || (type.equals(DOUBLE) && mapping.name().equals("double"))
                || (type instanceof VarcharType && mapping.name().equals("keyword"))
                || (type.equals(BOOLEAN) && mapping.name().equals("boolean"));
    }

    private record Known(boolean known, Object value)
    {
        static Known of(Object value)
        {
            return new Known(true, value);
        }

        static Known unknown()
        {
            return new Known(false, null);
        }
    }

    private record Compiled(String code, Type type, boolean dependent, boolean fallible, Known onNull, Optional<String> constantZone)
    {
        Compiled(String code, Type type, boolean dependent, boolean fallible, Known onNull)
        {
            this(code, type, dependent, fallible, onNull, Optional.empty());
        }
    }

    private static final class UnsupportedExpression
            extends RuntimeException {}

    private static final class Compiler
    {
        private final Map<Variable, String> bindings;
        private final ElasticsearchPredicateCompositionPolicy policy;
        private final TimeZoneKey sessionTimeZone;
        private final Map<String, ElasticsearchRemotePredicate.Value> parameters = new LinkedHashMap<>();
        private int nodes;
        private int guardedOperations;
        private final List<String> functions = new ArrayList<>();
        private final Set<ElasticsearchFunctionRegistry.Family> families = EnumSet.noneOf(ElasticsearchFunctionRegistry.Family.class);
        private final Map<Variable, Compiled> locals = new LinkedHashMap<>();
        private final boolean sourceCaseEnabled;
        private boolean sourceCaseUsed;

        private Compiler(Variable element, ElasticsearchPredicateCompositionPolicy policy)
        {
            this(element, policy, false);
        }

        private Compiler(Variable element, ElasticsearchPredicateCompositionPolicy policy, boolean sourceCaseEnabled)
        {
            this.bindings = new LinkedHashMap<>(Map.of(element, "x"));
            this.policy = policy;
            this.sessionTimeZone = TimeZoneKey.UTC_KEY;
            this.sourceCaseEnabled = sourceCaseEnabled;
        }

        private Compiler(Map<Variable, String> bindings, ElasticsearchPredicateCompositionPolicy policy)
        {
            this(bindings, policy, TimeZoneKey.UTC_KEY);
        }

        private Compiler(Map<Variable, String> bindings, ElasticsearchPredicateCompositionPolicy policy, TimeZoneKey sessionTimeZone)
        {
            this.bindings = new LinkedHashMap<>(bindings);
            this.policy = policy;
            this.sessionTimeZone = requireNonNull(sessionTimeZone, "sessionTimeZone is null");
            this.sourceCaseEnabled = false;
        }

        private String helpers()
        {
            return HELPERS + ElasticsearchScriptFunctions.extensions(families) + String.join("\n", functions);
        }

        private String lazyFunction(String body, boolean suppressErrors)
        {
            return lazyFunction(body, suppressErrors, "", "");
        }

        private String lazyFunction(String body, boolean suppressErrors, String extraDeclaration, String extraArgument)
        {
            String name = "sqlLazy" + functions.size();
            String declarations = String.join("", bindings.values().stream().map(variable -> ", def " + variable).toList());
            String arguments = String.join("", bindings.values().stream().map(variable -> ", " + variable).toList());
            String source = "def " + name + "(Map params" + declarations + extraDeclaration + ") { ";
            if (suppressErrors) {
                source += "try { return " + body + "; } catch (ArithmeticException e) { return null; } catch (IllegalArgumentException e) { return null; } catch (DateTimeException e) { return null; }";
            }
            else {
                source += body;
            }
            functions.add(source + " }\n");
            return name + "(params" + arguments + extraArgument + ")";
        }

        private String booleanBody(List<String> arguments, boolean and)
        {
            StringBuilder body = new StringBuilder("boolean unknown = false; def current; ");
            for (String argument : arguments) {
                body.append("current = ").append(argument).append("; if (Boolean.").append(and ? "FALSE" : "TRUE").append(".equals(current)) return ").append(!and).append("; if (current == null) unknown = true; ");
            }
            return body.append("if (unknown) return null; return ").append(and).append(";").toString();
        }

        private Compiled compile(ConnectorExpression expression, int depth)
        {
            Compiled result = compileExpression(expression, depth);
            if (result.code().length() > MAX_SCRIPT_BYTES) {
                throw new UnsupportedExpression();
            }
            return result;
        }

        private Compiled compileExpression(ConnectorExpression expression, int depth)
        {
            if (++nodes > Math.min(MAX_NODES, policy.maxBooleanClauses()) || depth > policy.maxBooleanDepth()) {
                throw new UnsupportedExpression();
            }
            if (expression instanceof Variable variable && locals.containsKey(variable)) {
                return locals.get(variable);
            }
            if (expression instanceof Variable variable && bindings.containsKey(variable)) {
                return new Compiled(bindings.get(variable), variable.getType(), true, false, Known.of(null));
            }
            if (expression instanceof Constant constant) {
                return constant(constant);
            }
            if (!(expression instanceof Call call) || call.getFunctionName().getCatalogSchema().isPresent()) {
                throw new UnsupportedExpression();
            }
            String name = call.getFunctionName().getName();
            if (name.equals("$let") && call.getArguments().size() == 2 && call.getArguments().get(1) instanceof Lambda lambda && lambda.getArguments().size() == 1 && lambda.getArguments().getFirst().getType().equals(call.getArguments().getFirst().getType())) {
                Compiled value = compile(call.getArguments().getFirst(), depth + 1);
                Variable argument = lambda.getArguments().getFirst();
                String localName = "local" + nodes;
                String oldBinding = bindings.put(argument, localName);
                Compiled oldLocal = locals.put(argument, new Compiled(localName, value.type(), value.dependent(), false, value.onNull()));
                Compiled body = compile(lambda.getBody(), depth + 1);
                if (oldBinding == null) {
                    bindings.remove(argument);
                }
                else {
                    bindings.put(argument, oldBinding);
                }
                if (oldLocal == null) {
                    locals.remove(argument);
                }
                else {
                    locals.put(argument, oldLocal);
                }
                if (!body.type().equals(call.getType())) {
                    throw new UnsupportedExpression();
                }
                String code = lazyFunction("return " + body.code() + ";", false, ", def " + localName, ", " + value.code());
                return new Compiled(code, body.type(), value.dependent() || body.dependent(), value.fallible() || body.fallible(), body.onNull());
            }
            if (name.equals("$try") && call.getArguments().size() == 1 && call.getArguments().getFirst().getType().equals(call.getType())) {
                int guards = guardedOperations;
                Compiled value = compile(call.getArguments().getFirst(), depth + 1);
                if (guards != guardedOperations) {
                    // A resource or equivalence guard is not a SQL error and must never be swallowed by TRY.
                    throw new UnsupportedExpression();
                }
                return new Compiled(lazyFunction(value.code(), true), value.type(), value.dependent(), false, value.onNull());
            }
            if (name.equals("$in")) {
                return membership(call, depth);
            }
            if (name.equals("$like")) {
                return like(call, depth);
            }
            List<Compiled> arguments = new ArrayList<>();
            for (ConnectorExpression argument : call.getArguments()) {
                arguments.add(compile(argument, depth + 1));
            }
            if (arguments.stream().anyMatch(Compiled::fallible)
                    && !List.of("$and", "$or", "$coalesce", "$case", "$nullif", "$identical", "$is_null", "$between").contains(name)) {
                // SQL strict functions stop at the first NULL argument, before evaluating later arguments.
                List<Compiled> boundArguments = new ArrayList<>();
                StringBuilder body = new StringBuilder();
                for (int index = 0; index < arguments.size(); index++) {
                    Compiled argument = arguments.get(index);
                    String local = "strictArgument" + index;
                    body.append("def ").append(local).append(" = ").append(argument.code()).append("; if (").append(local).append(" == null) return null; ");
                    boundArguments.add(new Compiled(local, argument.type(), argument.dependent(), argument.fallible(), argument.onNull()));
                }
                Compiled result = compileCall(call, boundArguments);
                body.append("return ").append(result.code()).append(";");
                return new Compiled(lazyFunction(body.toString(), false), result.type(), result.dependent(), result.fallible(), result.onNull());
            }
            return compileCall(call, arguments);
        }

        private Compiled compileCall(Call call, List<Compiled> arguments)
        {
            String name = call.getFunctionName().getName();
            boolean dependent = arguments.stream().anyMatch(Compiled::dependent);
            boolean fallible = arguments.stream().anyMatch(Compiled::fallible);
            Type type = call.getType();
            Optional<ElasticsearchFunctionRegistry.Function> registered = ElasticsearchFunctionRegistry.resolve(call);
            if (registered.isPresent()) {
                var function = registered.orElseThrow();
                families.add(function.family());
                Compiled right = arguments.size() == 2 ? arguments.get(1) : constant(new Constant(0L, BIGINT));
                List<Compiled> values = List.of(arguments.getFirst(), right);
                if (function.family() == ElasticsearchFunctionRegistry.Family.TRANSCENDENTAL) {
                    return new Compiled(
                            "sqlTranscendental(" + codes(values) + ", " + function.operation() + ")",
                            type,
                            dependent,
                            fallible,
                            strict(values, items -> transcendentalValue(((Number) items.get(0)).doubleValue(), ((Number) items.get(1)).doubleValue(), function.operation())));
                }
                if (function.family() == ElasticsearchFunctionRegistry.Family.LITERAL_REGEX) {
                    if (function.operation() == 3) {
                        return new Compiled("sqlCardinality(" + arguments.getFirst().code() + ")", type, dependent, fallible, strictNull(arguments));
                    }
                    Compiled pattern = arguments.get(1);
                    if (pattern.dependent() || !(pattern.onNull().value() instanceof String text)) {
                        throw new UnsupportedExpression();
                    }
                    String literal = literalRegex(text);
                    if (literal == null) {
                        throw new UnsupportedExpression();
                    }
                    if (function.operation() == 0 && arguments.size() == 3 && (arguments.get(2).dependent() || !Long.valueOf(0).equals(arguments.get(2).onNull().value()))) {
                        throw new UnsupportedExpression();
                    }
                    Compiled replacement = function.operation() == 1 ? arguments.get(2) : constant(new Constant(utf8Slice(""), VARCHAR));
                    if (function.operation() == 1 && (replacement.dependent() || !(replacement.onNull().value() instanceof String string) || string.contains("$") || string.contains("\\"))) {
                        throw new UnsupportedExpression();
                    }
                    if (function.fallible()) {
                        guardedOperations++;
                    }
                    String code = "sqlLiteralRegex(" + arguments.getFirst().code() + ", " + parameter(literal) + ", " + replacement.code() + ", " + function.operation() + ")";
                    return new Compiled(code, type, dependent, fallible || function.fallible(), strictNull(arguments));
                }
                if (function.family() == ElasticsearchFunctionRegistry.Family.JSON) {
                    Compiled path = arguments.get(1);
                    if (path.dependent() || !(path.onNull().value() instanceof String text) || !simpleJsonPath(text)) {
                        throw new UnsupportedExpression();
                    }
                    guardedOperations++;
                    return new Compiled("sqlJsonScalar(" + codes(arguments) + ")", type, dependent, true, strictNull(arguments));
                }
                if (function.family() == ElasticsearchFunctionRegistry.Family.BINARY) {
                    if (function.fallible()) {
                        guardedOperations++;
                    }
                    return new Compiled("sqlBinary(" + arguments.getFirst().code() + ", " + function.operation() + ")", type, dependent, fallible || function.fallible(), strict(arguments, items -> binaryValue(items.getFirst(), function.operation())));
                }
                if (function.family() != ElasticsearchFunctionRegistry.Family.BITWISE) {
                    throw new UnsupportedExpression();
                }
                int width = type.equals(TINYINT) ? 8 : type.equals(SMALLINT) ? 16 : type.equals(INTEGER) ? 32 : 64;
                return new Compiled(
                        "sqlBitwise(" + codes(values) + ", " + function.operation() + ", " + width + ")",
                        type,
                        dependent,
                        fallible || function.fallible(),
                        strict(values, items -> bitwiseValue(((Number) items.get(0)).longValue(), ((Number) items.get(1)).longValue(), function.operation(), width)));
            }
            if (name.equals("$and") || name.equals("$or")) {
                if (arguments.isEmpty() || arguments.stream().anyMatch(value -> !value.type().equals(BOOLEAN))) {
                    throw new UnsupportedExpression();
                }
                Compiled result = arguments.getFirst();
                for (Compiled next : arguments.subList(1, arguments.size())) {
                    Compiled left = result;
                    Known value = logical(left.onNull(), next.onNull(), name.equals("$and"));
                    result = new Compiled("sqlBoolean(" + left.code() + ", " + next.code() + ", " + (name.equals("$and") ? 0 : 1) + ")", BOOLEAN, dependent, fallible, value);
                }
                if (fallible) {
                    return new Compiled(lazyFunction(booleanBody(arguments.stream().map(Compiled::code).toList(), name.equals("$and")), false), BOOLEAN, dependent, true, result.onNull());
                }
                return result;
            }
            if (name.equals("$not") && arguments.size() == 1 && arguments.getFirst().type().equals(BOOLEAN)) {
                Known value = arguments.getFirst().onNull();
                return new Compiled(
                        "sqlBoolean(" + arguments.getFirst().code() + ", null, 2)",
                        BOOLEAN,
                        dependent,
                        fallible,
                        value.known() ? Known.of(value.value() == null ? null : !((Boolean) value.value())) : Known.unknown());
            }
            if (name.equals("$is_null") && arguments.size() == 1) {
                Known value = arguments.getFirst().onNull();
                return new Compiled("(" + arguments.getFirst().code() + " == null)", BOOLEAN, dependent, fallible, value.known() ? Known.of(value.value() == null) : Known.unknown());
            }
            if (name.equals("$coalesce") && arguments.size() >= 2) {
                if (arguments.stream().anyMatch(value -> !value.type().equals(type))) {
                    throw new UnsupportedExpression();
                }
                Known value = Known.of(null);
                for (Compiled argument : arguments) {
                    value = argument.onNull();
                    if (!value.known() || value.value() != null) {
                        break;
                    }
                }
                StringBuilder body = new StringBuilder("def value; ");
                for (Compiled argument : arguments) {
                    body.append("value = ").append(argument.code()).append("; if (value != null) return value; ");
                }
                body.append("return null;");
                return new Compiled(lazyFunction(body.toString(), false), type, dependent, fallible, value);
            }
            if (name.equals("$case") && arguments.size() >= 3 && arguments.size() % 2 == 1) {
                Compiled otherwise = arguments.getLast();
                if (!otherwise.type().equals(type)) {
                    throw new UnsupportedExpression();
                }
                String code = otherwise.code();
                Known value = otherwise.onNull();
                for (int index = arguments.size() - 3; index >= 0; index -= 2) {
                    Compiled condition = arguments.get(index);
                    Compiled result = arguments.get(index + 1);
                    if (!condition.type().equals(BOOLEAN) || !result.type().equals(type)) {
                        throw new UnsupportedExpression();
                    }
                    code = "(Boolean.TRUE.equals(" + condition.code() + ") ? " + result.code() + " : " + code + ")";
                    if (!condition.onNull().known()) {
                        value = Known.unknown();
                    }
                    else if (Boolean.TRUE.equals(condition.onNull().value())) {
                        value = result.onNull();
                    }
                }
                return new Compiled(code, type, dependent, fallible, value);
            }
            int comparison = List.of("$equal", "$not_equal", "$less_than", "$less_than_or_equal", "$greater_than", "$greater_than_or_equal", "$identical").indexOf(name);
            if (comparison >= 0 && arguments.size() == 2 && arguments.get(0).type().equals(arguments.get(1).type())) {
                int kind = kind(arguments.getFirst().type());
                return new Compiled(
                        "sqlCompare(" + codes(arguments) + ", " + kind + ", " + comparison + ")",
                        BOOLEAN,
                        dependent,
                        fallible,
                        evaluate(arguments, values -> compare(values.get(0), values.get(1), kind, comparison)));
            }
            if (name.equals("$between") && arguments.size() == 3 && arguments.stream().allMatch(value -> value.type().equals(arguments.getFirst().type()))) {
                int kind = kind(arguments.getFirst().type());
                String code = "sqlBoolean(sqlCompare(" + arguments.get(0).code() + ", " + arguments.get(1).code() + ", " + kind + ", 5), sqlCompare("
                        + arguments.get(0).code() + ", " + arguments.get(2).code() + ", " + kind + ", 3), 0)";
                Known lower = evaluate(arguments, values -> compare(values.get(0), values.get(1), kind, 5));
                Known upper = evaluate(arguments, values -> compare(values.get(0), values.get(2), kind, 3));
                if (fallible) {
                    String value = "betweenValue";
                    String lowerCode = "sqlCompare(" + value + ", " + arguments.get(1).code() + ", " + kind + ", 5)";
                    String upperCode = "sqlCompare(" + value + ", " + arguments.get(2).code() + ", " + kind + ", 3)";
                    code = lazyFunction("def " + value + " = " + arguments.getFirst().code() + "; " + booleanBody(List.of(lowerCode, upperCode), true), false);
                }
                return new Compiled(code, BOOLEAN, dependent, fallible, logical(lower, upper, true));
            }
            if (name.equals("$nullif") && arguments.size() == 2 && arguments.get(0).type().equals(type) && arguments.get(1).type().equals(type)) {
                int kind = kind(type);
                return new Compiled(
                        "sqlNullIf(" + codes(arguments) + ", " + kind + ")",
                        type,
                        dependent,
                        fallible,
                        evaluate(arguments, values -> Boolean.TRUE.equals(compare(values.get(0), values.get(1), kind, 0)) ? null : values.get(0)));
            }
            if ((name.equals("$cast") || name.equals("$try_cast")) && arguments.size() == 1) {
                return cast(arguments.getFirst(), type, name.equals("$try_cast"));
            }
            int operation = List.of("$add", "$subtract", "$multiply", "$divide", "$modulo").indexOf(name);
            if (name.equals("mod")) {
                operation = 4;
            }
            if (operation >= 0 && arguments.size() == 2 && numeric(type) && arguments.stream().allMatch(value -> value.type().equals(type) || (type instanceof DecimalType && value.type() instanceof DecimalType))) {
                int operator = operation;
                if (type instanceof DecimalType decimal) {
                    int scale = operator == 2 ? ((DecimalType) arguments.get(0).type()).getScale() + ((DecimalType) arguments.get(1).type()).getScale()
                            : Math.max(((DecimalType) arguments.get(0).type()).getScale(), ((DecimalType) arguments.get(1).type()).getScale());
                    if (operator != 3 && decimal.getScale() < scale) {
                        throw new UnsupportedExpression();
                    }
                }
                int kind = kind(type);
                boolean canFail = kind == 0 || kind == 3;
                Compiled divisor = arguments.get(1);
                if (kind == 0 && (operator == 3 || operator == 4) && !divisor.dependent() && divisor.onNull().known()
                        && divisor.onNull().value() instanceof Long number && number != 0 && (operator == 4 || number != -1)) {
                    canFail = false;
                }
                else if (kind == 0 && operator == 0 && isBoundedModuloDayOfWeekPlusOne(call)) {
                    canFail = false;
                }
                return new Compiled(
                        "sqlArithmetic(" + codes(arguments) + ", " + kind + ", " + operator + ", " + limits(type) + ")",
                        type,
                        dependent,
                        fallible || canFail,
                        strict(arguments, values -> arithmetic(values.get(0), values.get(1), type, operator)));
            }
            if (name.equals("$negate") && arguments.size() == 1 && numeric(type)) {
                return math(arguments, type, 5);
            }
            int math = List.of("abs", "ceil", "floor", "round", "truncate", "negate", "sign", "sqrt", "pow").indexOf(name);
            if (name.equals("ceiling")) {
                math = 1;
            }
            if (name.equals("power")) {
                math = 8;
            }
            if (math >= 0 && numeric(type) && (arguments.size() == 1 || arguments.size() == 2)) {
                return math(arguments, type, math);
            }
            if (name.equals("concat") && arguments.size() >= 2 && arguments.stream().allMatch(value -> value.type() instanceof VarcharType)) {
                guardedOperations++;
                return new Compiled(
                        "sqlConcat(" + list(arguments) + ")",
                        type,
                        dependent,
                        true,
                        strict(arguments, values -> {
                            String text = String.join("", values.stream().map(String.class::cast).toList());
                            if (text.getBytes(UTF_8).length > 1_048_576) {
                                throw new ArithmeticException("SQL concat limit");
                            }
                            return text;
                        }));
            }
            if ((name.equals("substr") || name.equals("substring")) && (arguments.size() == 2 || arguments.size() == 3) && arguments.getFirst().type() instanceof VarcharType
                    && arguments.subList(1, arguments.size()).stream().allMatch(value -> integral(value.type()))) {
                Compiled length = arguments.size() == 2 ? constant(new Constant(Long.MAX_VALUE, BIGINT)) : arguments.get(2);
                List<Compiled> values = List.of(arguments.get(0), arguments.get(1), length);
                boolean bounded = arguments.size() == 3;
                if (bounded) {
                    guardedOperations++;
                }
                return new Compiled(
                        "sqlSubstring(" + codes(values) + ", " + bounded + ")",
                        type,
                        dependent,
                        fallible || bounded,
                        strict(values, items -> {
                            if (bounded && ((Number) items.get(2)).longValue() > 1_000_000) {
                                throw new ArithmeticException();
                            }
                            return substring((String) items.get(0), ((Number) items.get(1)).longValue(), ((Number) items.get(2)).longValue());
                        }));
            }
            int string = List.of("length", "lower", "upper", "starts_with", "ends_with", "strpos", "replace", "trim", "ltrim", "rtrim").indexOf(name);
            if (string >= 0 && !arguments.isEmpty() && arguments.getFirst().type() instanceof VarcharType) {
                return string(arguments, type, string);
            }
            return temporal(name, arguments, type, dependent);
        }

        private Compiled constant(Constant constant)
        {
            Type type = constant.getType();
            Object value = constant.getValue();
            if (value == null) {
                return new Compiled("null", type, false, false, Known.of(null));
            }
            String code;
            if (type.equals(REAL)) {
                value = Float.intBitsToFloat(((Long) value).intValue());
                code = "Float.intBitsToFloat((int)(long)" + parameter(constant.getValue()) + ")";
            }
            else if (type.equals(DOUBLE)) {
                code = "Double.longBitsToDouble((long)" + parameter(Double.doubleToRawLongBits((Double) value)) + ")";
            }
            else if (type instanceof DecimalType decimal) {
                String text = value instanceof Long number ? Decimals.toString(number, decimal.getScale()) : Decimals.toString((Int128) value, decimal.getScale());
                value = new BigDecimal(text);
                code = "new BigDecimal((String)" + parameter(text) + ")";
            }
            else if (type.equals(VARBINARY) && value instanceof Slice slice) {
                families.add(ElasticsearchFunctionRegistry.Family.BINARY);
                value = slice.getBytes();
                code = "sqlBinary(" + parameter(HexFormat.of().formatHex((byte[]) value)) + ", 1)";
            }
            else if (type instanceof VarcharType && value instanceof Slice slice) {
                value = slice.toStringUtf8();
                code = parameter(value);
            }
            else if (type.equals(TIMESTAMP_TZ_MILLIS)) {
                long packed = (Long) value;
                long millis = unpackMillisUtc(packed);
                String zone = unpackZoneKey(packed).getId();
                value = List.of(millis, zone);
                code = "[" + parameter(millis) + ", " + parameter(zone) + "]";
            }
            else if (type.equals(TIMESTAMP_MICROS)) {
                code = parameter(value);
            }
            else if (type.equals(TIMESTAMP_MILLIS)) {
                long micros = (Long) value;
                if (micros % 1000 != 0) {
                    throw new UnsupportedExpression();
                }
                value = micros / 1000;
                code = parameter(value);
            }
            else if (integral(type) || type.equals(DATE) || type.equals(BOOLEAN)) {
                code = parameter(value);
            }
            else {
                throw new UnsupportedExpression();
            }
            return new Compiled(code, type, false, false, Known.of(value));
        }

        private String parameter(Object value)
        {
            if (parameters.size() >= policy.maxTermsValues()) {
                throw new UnsupportedExpression();
            }
            String name = "p" + parameters.size();
            parameters.put(name, ElasticsearchRemotePredicate.Value.of(value));
            return "params." + name;
        }

        private Compiled cast(Compiled value, Type target, boolean tryCast)
        {
            Type from = value.type();
            if (from.equals(target) || (from instanceof VarcharType source && target instanceof VarcharType result && (result.isUnbounded() || (!source.isUnbounded() && result.getBoundedLength() >= source.getBoundedLength())))) {
                return new Compiled(value.code(), target, value.dependent(), value.fallible(), value.onNull(), value.constantZone());
            }
            if (from.equals(TIMESTAMP_MILLIS) && target.equals(TIMESTAMP_TZ_MILLIS)) {
                String sessionZone = sessionTimeZone.getId();
                validateZone(sessionZone);
                return new Compiled(
                        "sqlToTimestampTz(" + value.code() + ", " + parameter(sessionZone) + ")",
                        TIMESTAMP_TZ_MILLIS,
                        value.dependent(),
                        value.fallible(),
                        strictNull(List.of(value)),
                        Optional.of(sessionZone));
            }
            if (from.equals(TIMESTAMP_MILLIS) && target.equals(DATE)) {
                return new Compiled(
                        "sqlTimestampToDate(" + value.code() + ")",
                        DATE,
                        value.dependent(),
                        value.fallible(),
                        strictNull(List.of(value)));
            }
            if (from.equals(TIMESTAMP_TZ_MILLIS) && target.equals(DATE)) {
                return new Compiled(
                        "sqlTimestampTzToDate(" + value.code() + ")",
                        DATE,
                        value.dependent(),
                        value.fallible(),
                        strictNull(List.of(value)));
            }
            if (from instanceof VarcharType && target.equals(DATE)) {
                families.add(ElasticsearchFunctionRegistry.Family.TEMPORAL_FORMAT);
                guardedOperations++;
                Known onNull = value.onNull().known() && value.onNull().value() == null ? Known.of(null) : Known.unknown();
                return new Compiled("sqlDateCast(" + value.code() + ", " + tryCast + ")", DATE, value.dependent(), true, onNull);
            }
            boolean extended = (from instanceof VarcharType && (numeric(target) || target.equals(BOOLEAN)))
                    || ((integral(from) || from instanceof DecimalType || from.equals(BOOLEAN)) && target instanceof VarcharType)
                    || (from instanceof VarcharType && target instanceof VarcharType)
                    || (numeric(from) && target.equals(BOOLEAN))
                    || (from.equals(BOOLEAN) && numeric(target));
            if (extended) {
                int length = target instanceof VarcharType varchar && !varchar.isUnbounded() ? varchar.getBoundedLength() : Integer.MAX_VALUE;
                Known onNull = evaluate(List.of(value), values -> {
                    try {
                        return extendedCastValue(values.getFirst(), from, target);
                    }
                    catch (ArithmeticException | IllegalArgumentException e) {
                        if (tryCast) {
                            return null;
                        }
                        throw e;
                    }
                });
                boolean canFail = from instanceof VarcharType && !(target instanceof VarcharType) || target instanceof DecimalType || target instanceof VarcharType && !(from instanceof VarcharType) && length != Integer.MAX_VALUE;
                return new Compiled("sqlExtendedCast(" + value.code() + ", " + kind(from) + ", " + kind(target) + ", " + limits(target) + ", " + length + ", " + tryCast + ")", target, value.dependent(), value.fallible() || !tryCast && canFail, onNull);
            }
            if (!numeric(from) || !numeric(target)) {
                throw new UnsupportedExpression();
            }
            boolean safe = (integral(from) && integral(target) && minimum(target) <= minimum(from) && maximum(target) >= maximum(from))
                    || target.equals(REAL) || target.equals(DOUBLE)
                    || (integral(from) && target instanceof DecimalType result && result.getPrecision() - result.getScale() >= BigInteger.valueOf(minimum(from)).abs().toString().length())
                    || (from instanceof DecimalType source && target instanceof DecimalType result && result.getScale() >= source.getScale()
                    && result.getPrecision() - result.getScale() >= source.getPrecision() - source.getScale());
            Known onNull = evaluate(List.of(value), values -> {
                try {
                    return castValue(values.getFirst(), target);
                }
                catch (ArithmeticException | IllegalArgumentException e) {
                    if (tryCast) {
                        return null;
                    }
                    throw e;
                }
            });
            return new Compiled(
                    "sqlCast(" + value.code() + ", " + kind(from) + ", " + kind(target) + ", " + limits(target) + ", " + tryCast + ")",
                    target,
                    value.dependent(),
                    value.fallible() || (!tryCast && !safe),
                    onNull);
        }

        private Compiled math(List<Compiled> arguments, Type type, int operation)
        {
            if (operation >= 7 && !type.equals(DOUBLE)) {
                throw new UnsupportedExpression();
            }
            if (arguments.size() == 2 && operation != 3 && operation != 8) {
                throw new UnsupportedExpression();
            }
            Compiled argument = arguments.size() == 2 ? arguments.get(1) : constant(new Constant(0L, INTEGER));
            if (operation == 3 && !integral(argument.type())) {
                throw new UnsupportedExpression();
            }
            if (operation == 3 && type instanceof DecimalType && (argument.dependent() || !argument.onNull().known()
                    || !(argument.onNull().value() instanceof Long places) || places < -38 || places > 38)) {
                throw new UnsupportedExpression();
            }
            List<Compiled> values = List.of(arguments.getFirst(), argument);
            boolean fallible = values.stream().anyMatch(Compiled::fallible) || integral(type) || type instanceof DecimalType;
            return new Compiled(
                    "sqlMath(" + codes(values) + ", " + kind(type) + ", " + operation + ", " + limits(type) + ")",
                    type,
                    values.stream().anyMatch(Compiled::dependent),
                    fallible,
                    strict(values, items -> mathValue(items.get(0), items.get(1), type, operation)));
        }

        private Compiled string(List<Compiled> arguments, Type type, int operation)
        {
            int required = operation >= 3 && operation <= 6 ? 2 : 1;
            if (arguments.size() < required || arguments.size() > (operation == 6 ? 3 : required)
                    || arguments.stream().anyMatch(value -> !(value.type() instanceof VarcharType))) {
                throw new UnsupportedExpression();
            }
            if (operation == 1 || operation == 2 || operation == 6) {
                guardedOperations++;
            }
            if (sourceCaseEnabled && (operation == 1 || operation == 2)) {
                sourceCaseUsed = true;
                Compiled value = arguments.getFirst();
                return new Compiled(
                        "sourceCase(" + value.code() + ", " + (operation == 2) + ")",
                        type,
                        value.dependent(),
                        value.fallible(),
                        value.onNull().known() && value.onNull().value() == null ? Known.of(null) : Known.unknown());
            }
            Compiled empty = constant(new Constant(utf8Slice(""), VARCHAR));
            List<Compiled> values = List.of(arguments.getFirst(), arguments.size() > 1 ? arguments.get(1) : empty, arguments.size() > 2 ? arguments.get(2) : empty);
            return new Compiled(
                    "sqlString(" + codes(values) + ", " + operation + ")",
                    type,
                    arguments.stream().anyMatch(Compiled::dependent),
                    arguments.stream().anyMatch(Compiled::fallible) || operation == 1 || operation == 2 || operation == 6,
                    strict(values, items -> stringValue((String) items.get(0), (String) items.get(1), (String) items.get(2), operation)));
        }

        private Compiled membership(Call call, int depth)
        {
            if (call.getArguments().size() != 2) {
                throw new UnsupportedExpression();
            }
            Compiled value = compile(call.getArguments().get(0), depth + 1);
            ConnectorExpression candidates = call.getArguments().get(1);
            List<Compiled> values = new ArrayList<>();
            if (candidates instanceof Call array && ARRAY_CONSTRUCTOR_FUNCTION_NAME.equals(array.getFunctionName())) {
                for (ConnectorExpression argument : array.getArguments()) {
                    if (!(argument instanceof Constant) || !argument.getType().equals(value.type())) {
                        throw new UnsupportedExpression();
                    }
                    values.add(compile(argument, depth + 1));
                }
            }
            else if (candidates instanceof Constant constant && constant.getType() instanceof ArrayType array && array.getElementType().equals(value.type()) && constant.getValue() instanceof Block block) {
                if (block.getPositionCount() > MAX_NODES) {
                    throw new UnsupportedExpression();
                }
                for (int index = 0; index < block.getPositionCount(); index++) {
                    values.add(compile(new Constant(readNativeValue(value.type(), block, index), value.type()), depth + 1));
                }
            }
            else {
                throw new UnsupportedExpression();
            }
            if (values.isEmpty()) {
                throw new UnsupportedExpression();
            }
            List<Compiled> all = new ArrayList<>(List.of(value));
            all.addAll(values);
            int kind = kind(value.type());
            return new Compiled("sqlIn(" + value.code() + ", " + list(values) + ", " + kind + ")", BOOLEAN, value.dependent(), value.fallible(),
                    evaluate(all, items -> {
                        if (items.getFirst() == null) {
                            return null;
                        }
                        boolean unknown = false;
                        for (Object candidate : items.subList(1, items.size())) {
                            if (candidate == null) {
                                unknown = true;
                            }
                            else if (Boolean.TRUE.equals(compare(items.getFirst(), candidate, kind, 0))) {
                                return true;
                            }
                        }
                        return unknown ? null : false;
                    }));
        }

        private Compiled like(Call call, int depth)
        {
            if (call.getArguments().size() < 2 || call.getArguments().size() > 3 || !(call.getArguments().get(1) instanceof Constant pattern)
                    || !(pattern.getValue() instanceof Slice text)) {
                throw new UnsupportedExpression();
            }
            Compiled value = compile(call.getArguments().getFirst(), depth + 1);
            if (!(value.type() instanceof VarcharType)) {
                throw new UnsupportedExpression();
            }
            int escape = -1;
            if (call.getArguments().size() == 3) {
                if (!(call.getArguments().get(2) instanceof Constant constant) || !(constant.getValue() instanceof Slice escaped) || escaped.toStringUtf8().codePointCount(0, escaped.toStringUtf8().length()) != 1) {
                    throw new UnsupportedExpression();
                }
                escape = escaped.toStringUtf8().codePointAt(0);
            }
            List<Integer> tokens = new ArrayList<>();
            int[] points = text.toStringUtf8().codePoints().toArray();
            if (points.length > 1024) {
                throw new UnsupportedExpression();
            }
            for (int index = 0; index < points.length; index++) {
                int point = points[index];
                if (point == escape) {
                    if (++index >= points.length || (points[index] != escape && points[index] != '%' && points[index] != '_')) {
                        throw new UnsupportedExpression();
                    }
                    tokens.add(points[index]);
                }
                else {
                    tokens.add(point == '%' ? -1 : point == '_' ? -2 : point);
                }
            }
            String literal = "new int[]{" + String.join(",", tokens.stream().map(Object::toString).toList()) + "}";
            Known onNull = value.onNull().known() && value.onNull().value() == null ? Known.of(null) : Known.unknown();
            return new Compiled("sqlLike(" + value.code() + ", " + literal + ")", BOOLEAN, value.dependent(), value.fallible(), onNull);
        }

        private Compiled temporal(String name, List<Compiled> arguments, Type type, boolean dependent)
        {
            if (name.equals("at_timezone") && arguments.size() == 2 && arguments.getFirst().type().equals(TIMESTAMP_TZ_MILLIS) && arguments.get(1).type() instanceof VarcharType && type.equals(TIMESTAMP_TZ_MILLIS)) {
                Compiled zoneArgument = arguments.get(1);
                if (!zoneArgument.dependent() && zoneArgument.onNull().known()) {
                    if (zoneArgument.onNull().value() == null) {
                        return new Compiled("null", TIMESTAMP_TZ_MILLIS, dependent, arguments.getFirst().fallible(), Known.of(null));
                    }
                    if (!(zoneArgument.onNull().value() instanceof String zone)) {
                        throw new UnsupportedExpression();
                    }
                    validateZone(zone);
                    return new Compiled(
                            "sqlAtTimeZone(" + arguments.getFirst().code() + ", " + zoneArgument.code() + ")",
                            TIMESTAMP_TZ_MILLIS,
                            dependent,
                            arguments.getFirst().fallible(),
                            strictNull(arguments),
                            Optional.of(zone));
                }
                guardedOperations++;
                return new Compiled("sqlAtTimeZone(" + codes(arguments) + ")", TIMESTAMP_TZ_MILLIS, dependent, true, strictNull(arguments));
            }
            if (name.equals("date") && arguments.size() == 1 && type.equals(DATE)
                    && (arguments.getFirst().type().equals(TIMESTAMP_MILLIS) || arguments.getFirst().type().equals(TIMESTAMP_TZ_MILLIS))) {
                return cast(arguments.getFirst(), DATE, false);
            }
            if (name.equals("parse_datetime")) {
                guardedOperations++;
                families.add(ElasticsearchFunctionRegistry.Family.TEMPORAL_FORMAT);
                if (arguments.size() != 2 || !(arguments.getFirst().type() instanceof VarcharType) || !type.equals(TIMESTAMP_TZ_MILLIS) || arguments.get(1).dependent() || !"yyyy-MM-dd HH:mm:ss Z".equals(arguments.get(1).onNull().value())) {
                    throw new UnsupportedExpression();
                }
                return new Compiled("sqlZonedParse(" + arguments.getFirst().code() + ")", type, dependent, true, strictNull(arguments));
            }
            if (List.of("date_parse", "date_format", "format_datetime").contains(name)) {
                guardedOperations++;
                families.add(ElasticsearchFunctionRegistry.Family.TEMPORAL_FORMAT);
                if (arguments.size() != 2 || !(arguments.get(1).type() instanceof VarcharType) || arguments.get(1).dependent() || !(arguments.get(1).onNull().value() instanceof String format)) {
                    throw new UnsupportedExpression();
                }
                boolean parse = name.equals("date_parse");
                if (name.equals("format_datetime") && arguments.getFirst().type().equals(TIMESTAMP_TZ_MILLIS) && type instanceof VarcharType) {
                    String javaFormat = switch (format) {
                        case "yyyy-MM-dd" -> "uuuu-MM-dd";
                        case "yyyy-MM-dd HH:mm:ss" -> "uuuu-MM-dd HH:mm:ss";
                        case "yyyy-MM-dd HH:mm:ss Z" -> "uuuu-MM-dd HH:mm:ss xx";
                        default -> throw new UnsupportedExpression();
                    };
                    return new Compiled("sqlZonedFormat(" + arguments.getFirst().code() + ", " + parameter(javaFormat) + ")", type, dependent, true, strictNull(arguments));
                }

                if (parse && (!(arguments.getFirst().type() instanceof VarcharType) || !(type.equals(TIMESTAMP_MILLIS) || type.equals(TIMESTAMP_MICROS)))
                        || !parse && (!(arguments.getFirst().type() instanceof TimestampType timestamp) || timestamp.getPrecision() > 6 || !(type instanceof VarcharType))) {
                    throw new UnsupportedExpression();
                }
                String javaFormat = switch (format) {
                    case "%Y-%m-%d", "yyyy-MM-dd" -> "uuuu-MM-dd";
                    case "%Y-%m-%d %H:%i:%s", "yyyy-MM-dd HH:mm:ss" -> "uuuu-MM-dd HH:mm:ss";
                    case "%Y%m%d", "yyyyMMdd" -> "uuuuMMdd";
                    default -> throw new UnsupportedExpression();
                };
                if (name.equals("format_datetime") == format.contains("%")) {
                    throw new UnsupportedExpression();
                }
                Compiled pattern = constant(new Constant(utf8Slice(javaFormat), VARCHAR));
                Type timestampType = parse ? type : arguments.getFirst().type();
                long scale = timestampType instanceof TimestampType timestamp && timestamp.getPrecision() > 3 ? 1000 : 1;
                List<Compiled> inputs = List.of(arguments.getFirst(), pattern);
                return new Compiled("sqlTemporalFormat(" + codes(inputs) + ", " + parse + ", " + scale + "L)", type, dependent, true, strictNull(inputs));
            }
            int operation = List.of("year", "month", "day", "hour", "minute", "second", "day_of_week", "day_of_year").indexOf(name);
            if (name.equals("day_of_month")) {
                operation = 2;
            }
            if (name.equals("dow")) {
                operation = 6;
            }
            if (name.equals("doy")) {
                operation = 7;
            }
            if (name.equals("quarter")) {
                operation = 10;
            }
            if (name.equals("week") || name.equals("week_of_year")) {
                operation = 11;
            }
            int unit = 0;
            Compiled value;
            Compiled amount = constant(new Constant(0L, BIGINT));
            boolean fallible = false;
            if (operation >= 0 && arguments.size() == 1) {
                value = arguments.getFirst();
                fallible = value.fallible();
            }
            else if ((name.equals("date_trunc") && arguments.size() == 2) || (name.equals("date_add") && arguments.size() == 3)) {
                if (!arguments.getFirst().onNull().known() || arguments.getFirst().dependent() || !(arguments.getFirst().onNull().value() instanceof String text)) {
                    throw new UnsupportedExpression();
                }
                unit = List.of("millisecond", "second", "minute", "hour", "day", "week", "month", "quarter", "year").indexOf(text.toLowerCase(Locale.ENGLISH));
                if (unit < 0) {
                    throw new UnsupportedExpression();
                }
                value = arguments.getLast();
                operation = name.equals("date_trunc") ? 8 : 9;
                if (operation == 9) {
                    amount = arguments.get(1);
                    if (!integral(amount.type())) {
                        throw new UnsupportedExpression();
                    }
                    boolean safeSmallConstant = !amount.dependent()
                            && amount.onNull().known()
                            && amount.onNull().value() instanceof Number number
                            && Math.abs(number.longValue()) <= 366;
                    fallible = value.fallible() || amount.fallible() || !safeSmallConstant;
                    if (!safeSmallConstant) {
                        guardedOperations++;
                    }
                }
                else {
                    fallible = value.fallible();
                }
            }
            else if (name.equals("date_diff") && arguments.size() == 3 && arguments.get(1).type().equals(TIMESTAMP_MILLIS) && arguments.get(2).type().equals(TIMESTAMP_MILLIS)) {
                guardedOperations++;
                if (!arguments.getFirst().onNull().known() || arguments.getFirst().dependent() || !(arguments.getFirst().onNull().value() instanceof String text)) {
                    throw new UnsupportedExpression();
                }
                Long factor = Map.of("millisecond", 1L, "second", 1000L, "minute", 60_000L, "hour", 3_600_000L, "day", 86_400_000L, "week", 604_800_000L).get(text.toLowerCase(Locale.ENGLISH));
                if (factor == null) {
                    throw new UnsupportedExpression();
                }
                Known onNull = strictNull(List.of(arguments.get(1), arguments.get(2)));
                return new Compiled("sqlDateDiff(" + arguments.get(1).code() + ", " + arguments.get(2).code() + ", " + factor + "L)", type, dependent, true, onNull);
            }
            else {
                throw new UnsupportedExpression();
            }
            int inputKind;
            if (value.type().equals(TIMESTAMP_MILLIS)) {
                inputKind = 0;
            }
            else if (value.type().equals(TIMESTAMP_TZ_MILLIS)) {
                inputKind = 1;
            }
            else if (value.type().equals(DATE)) {
                inputKind = 2;
                if (operation >= 3 && operation <= 5) {
                    throw new UnsupportedExpression();
                }
                if ((operation == 8 || operation == 9) && unit < 4) {
                    throw new UnsupportedExpression();
                }
            }
            else {
                throw new UnsupportedExpression();
            }
            Optional<String> constantZone = (inputKind == 1 && (operation == 8 || operation == 9)) ? value.constantZone() : Optional.empty();
            Known onNull = strictNull(List.of(value, amount));
            if (inputKind == 0) {
                return new Compiled("sqlTemporal(" + value.code() + ", " + amount.code() + ", " + operation + ", " + unit + ")", type, dependent, fallible, onNull, constantZone);
            }
            return new Compiled("sqlTemporal(" + value.code() + ", " + amount.code() + ", " + operation + ", " + unit + ", " + inputKind + ")", type, dependent, fallible, onNull, constantZone);
        }

        private static boolean isBoundedModuloDayOfWeekPlusOne(Call call)
        {
            List<ConnectorExpression> args = call.getArguments();
            if (args.size() != 2) {
                return false;
            }
            for (int i = 0; i < 2; i++) {
                if (args.get(i) instanceof Constant one
                        && integral(one.getType())
                        && one.getValue() instanceof Number oneValue
                        && oneValue.longValue() == 1L
                        && args.get(1 - i) instanceof Call modCall
                        && modCall.getFunctionName().getCatalogSchema().isEmpty()
                        && (modCall.getFunctionName().getName().equals("$modulo") || modCall.getFunctionName().getName().equals("mod"))
                        && modCall.getArguments().size() == 2
                        && modCall.getArguments().get(1) instanceof Constant seven
                        && integral(seven.getType())
                        && seven.getValue() instanceof Number sevenValue
                        && sevenValue.longValue() == 7L
                        && modCall.getArguments().get(0) instanceof Call dowCall
                        && dowCall.getFunctionName().getCatalogSchema().isEmpty()
                        && (dowCall.getFunctionName().getName().equals("day_of_week") || dowCall.getFunctionName().getName().equals("dow"))
                        && dowCall.getArguments().size() == 1) {
                    return true;
                }
            }
            return false;
        }

        private static void validateZone(String zone)
        {
            if (zone == null || zone.isEmpty()) {
                throw new UnsupportedExpression();
            }
            try {
                TimeZoneKey.getTimeZoneKey(zone);
                ZoneId.of(zone);
            }
            catch (TimeZoneNotSupportedException | DateTimeException e) {
                throw new UnsupportedExpression();
            }
        }
    }

    private static String codes(List<Compiled> values)
    {
        return String.join(", ", values.stream().map(Compiled::code).toList());
    }

    private static String list(List<Compiled> values)
    {
        return "[" + codes(values) + "]";
    }

    private static boolean integral(Type type)
    {
        return type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER) || type.equals(BIGINT);
    }

    private static boolean numeric(Type type)
    {
        return integral(type) || type.equals(REAL) || type.equals(DOUBLE) || type instanceof DecimalType;
    }

    private static int kind(Type type)
    {
        if (integral(type) || type.equals(DATE) || type.equals(TIMESTAMP_MILLIS) || type.equals(TIMESTAMP_MICROS)) {
            return 0;
        }
        if (type.equals(REAL)) {
            return 1;
        }
        if (type.equals(DOUBLE)) {
            return 2;
        }
        if (type instanceof DecimalType) {
            return 3;
        }
        if (type instanceof VarcharType) {
            return 4;
        }
        if (type.equals(BOOLEAN)) {
            return 5;
        }
        if (type.equals(VARBINARY)) {
            return 6;
        }
        if (type.equals(TIMESTAMP_TZ_MILLIS)) {
            return 7;
        }
        throw new UnsupportedExpression();
    }

    private static long minimum(Type type)
    {
        if (type.equals(TINYINT)) {
            return Byte.MIN_VALUE;
        }
        if (type.equals(SMALLINT)) {
            return Short.MIN_VALUE;
        }
        return type.equals(INTEGER) ? Integer.MIN_VALUE : Long.MIN_VALUE;
    }

    private static long maximum(Type type)
    {
        if (type.equals(TINYINT)) {
            return Byte.MAX_VALUE;
        }
        if (type.equals(SMALLINT)) {
            return Short.MAX_VALUE;
        }
        return type.equals(INTEGER) ? Integer.MAX_VALUE : Long.MAX_VALUE;
    }

    private static String limits(Type type)
    {
        return (minimum(type) == Long.MIN_VALUE ? "Long.MIN_VALUE" : minimum(type) + "L") + ", " + (maximum(type) == Long.MAX_VALUE ? "Long.MAX_VALUE" : maximum(type) + "L") + ", " + (type instanceof DecimalType decimal ? decimal.getPrecision() : 0) + ", " + (type instanceof DecimalType decimal ? decimal.getScale() : 0);
    }

    private static Known evaluate(List<Compiled> arguments, Function<List<Object>, Object> function)
    {
        if (arguments.stream().anyMatch(value -> !value.onNull().known())) {
            return Known.unknown();
        }
        List<Object> values = new ArrayList<>();
        arguments.forEach(value -> values.add(value.onNull().value()));
        try {
            return Known.of(function.apply(values));
        }
        catch (ArithmeticException | IllegalArgumentException e) {
            return Known.unknown();
        }
    }

    private static Known strict(List<Compiled> arguments, Function<List<Object>, Object> function)
    {
        return evaluate(arguments, values -> values.stream().anyMatch(value -> value == null) ? null : function.apply(values));
    }

    private static Known strictNull(List<Compiled> arguments)
    {
        // An unindexed NULL element may still evaluate a failing argument before the strict function returns NULL.
        if (arguments.stream().allMatch(argument -> argument.onNull().known()) && arguments.stream().anyMatch(argument -> argument.onNull().value() == null)) {
            return Known.of(null);
        }
        return Known.unknown();
    }

    private static Known logical(Known left, Known right, boolean and)
    {
        if (!left.known() || !right.known()) {
            return Known.unknown();
        }
        if (and && ((left.known() && Boolean.FALSE.equals(left.value())) || (right.known() && Boolean.FALSE.equals(right.value())))) {
            return Known.of(false);
        }
        if (!and && ((left.known() && Boolean.TRUE.equals(left.value())) || (right.known() && Boolean.TRUE.equals(right.value())))) {
            return Known.of(true);
        }
        if (left.value() == null || right.value() == null) {
            return Known.of(null);
        }
        return Known.of(and);
    }

    private static Object compare(Object left, Object right, int kind, int operation)
    {
        if (operation == 6 && (left == null || right == null)) {
            return left == null && right == null;
        }
        if (left == null || right == null) {
            return null;
        }
        int compared;
        if (kind == 0) {
            compared = Long.compare(((Number) left).longValue(), ((Number) right).longValue());
        }
        else if (kind == 1 || kind == 2) {
            double a = ((Number) left).doubleValue();
            double b = ((Number) right).doubleValue();
            return switch (operation) {
                case 6 -> a == b || (Double.isNaN(a) && Double.isNaN(b));
                case 0 -> a == b;
                case 1 -> a != b;
                case 2 -> a < b;
                case 3 -> a <= b;
                case 4 -> a > b;
                case 5 -> a >= b;
                default -> throw new UnsupportedExpression();
            };
        }
        else if (kind == 3) {
            compared = ((BigDecimal) left).compareTo((BigDecimal) right);
        }
        else if (kind == 4) {
            compared = Arrays.compare(((String) left).codePoints().toArray(), ((String) right).codePoints().toArray());
        }
        else if (kind == 6) {
            compared = Arrays.compareUnsigned((byte[]) left, (byte[]) right);
        }
        else if (kind == 7) {
            compared = Long.compare(((Number) ((List<?>) left).getFirst()).longValue(), ((Number) ((List<?>) right).getFirst()).longValue());
        }
        else {
            compared = Boolean.compare((Boolean) left, (Boolean) right);
        }
        return switch (operation) {
            case 0, 6 -> compared == 0;
            case 1 -> compared != 0;
            case 2 -> compared < 0;
            case 3 -> compared <= 0;
            case 4 -> compared > 0;
            case 5 -> compared >= 0;
            default -> throw new UnsupportedExpression();
        };
    }

    private static Object castValue(Object value, Type to)
    {
        if (value == null) {
            return null;
        }
        if (integral(to)) {
            long number;
            if (value instanceof Float || value instanceof Double) {
                double floating = ((Number) value).doubleValue();
                if (Double.isNaN(floating)) {
                    throw new ArithmeticException("Cannot cast NaN");
                }
                if (to.equals(BIGINT)) {
                    double absolute = Math.abs(floating);
                    double floor = Math.floor(absolute);
                    double rounded = Math.copySign(floor + (absolute - floor >= 0.5 ? 1 : 0), floating);
                    if (!(rounded >= -0x1.0p63 && rounded < 0x1.0p63)) {
                        throw new ArithmeticException("Integer overflow");
                    }
                    number = (long) rounded;
                }
                else {
                    number = (long) round(floating, 0);
                }
            }
            else {
                number = value instanceof BigDecimal decimal ? decimal.setScale(0, RoundingMode.HALF_UP).longValueExact() : ((Number) value).longValue();
            }
            if (number < minimum(to) || number > maximum(to)) {
                throw new ArithmeticException();
            }
            return number;
        }
        if (to.equals(REAL)) {
            return ((Number) value).floatValue();
        }
        if (to.equals(DOUBLE)) {
            return ((Number) value).doubleValue();
        }
        return decimalCheck(value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString()), (DecimalType) to);
    }

    private static BigDecimal decimalCheck(BigDecimal value, DecimalType type)
    {
        BigDecimal result = value.setScale(type.getScale(), RoundingMode.HALF_UP);
        if (result.precision() > type.getPrecision()) {
            throw new ArithmeticException();
        }
        return result;
    }

    private static Object arithmetic(Object left, Object right, Type type, int operation)
    {
        if (type instanceof DecimalType decimal) {
            BigDecimal a = (BigDecimal) left;
            BigDecimal b = (BigDecimal) right;
            BigDecimal result = switch (operation) {
                case 0 -> a.add(b);
                case 1 -> a.subtract(b);
                case 2 -> a.multiply(b);
                case 3 -> a.divide(b, decimal.getScale(), RoundingMode.HALF_UP);
                case 4 -> a.remainder(b);
                default -> throw new UnsupportedExpression();
            };
            return decimalCheck(result, decimal);
        }
        if (integral(type)) {
            BigInteger a = BigInteger.valueOf(((Number) left).longValue());
            BigInteger b = BigInteger.valueOf(((Number) right).longValue());
            BigInteger result = switch (operation) {
                case 0 -> a.add(b);
                case 1 -> a.subtract(b);
                case 2 -> a.multiply(b);
                case 3 -> a.divide(b);
                case 4 -> a.remainder(b);
                default -> throw new UnsupportedExpression();
            };
            return castValue(result.longValueExact(), type);
        }
        if (type.equals(REAL)) {
            float a = ((Number) left).floatValue();
            float b = ((Number) right).floatValue();
            return switch (operation) {
                case 0 -> a + b;
                case 1 -> a - b;
                case 2 -> a * b;
                case 3 -> a / b;
                case 4 -> a % b;
                default -> throw new UnsupportedExpression();
            };
        }
        double a = ((Number) left).doubleValue();
        double b = ((Number) right).doubleValue();
        return switch (operation) {
            case 0 -> a + b;
            case 1 -> a - b;
            case 2 -> a * b;
            case 3 -> a / b;
            case 4 -> a % b;
            default -> throw new UnsupportedExpression();
        };
    }

    private static Object mathValue(Object value, Object argument, Type type, int operation)
    {
        if (integral(type) || type instanceof DecimalType) {
            BigDecimal number = value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString());
            if (integral(type) && operation == 3) {
                long places = ((Number) argument).longValue();
                if (places < -18) {
                    throw new ArithmeticException();
                }
                if (places >= 0) {
                    return castValue(value, type);
                }
            }
            BigDecimal result = switch (operation) {
                case 0 -> number.abs();
                case 1 -> number.setScale(0, RoundingMode.CEILING);
                case 2 -> number.setScale(0, RoundingMode.FLOOR);
                case 3 -> number.setScale(((Number) argument).intValue(), RoundingMode.HALF_UP);
                case 4 -> number.setScale(0, RoundingMode.DOWN);
                case 5 -> number.negate();
                case 6 -> BigDecimal.valueOf(number.signum());
                default -> throw new UnsupportedExpression();
            };
            return type instanceof DecimalType decimal ? decimalCheck(result, decimal) : castValue(result, type);
        }
        double number = ((Number) value).doubleValue();
        double result = switch (operation) {
            case 0 -> Math.abs(number);
            case 1 -> Math.ceil(number);
            case 2 -> Math.floor(number);
            case 3 -> round(number, ((Number) argument).longValue());
            case 4 -> Math.signum(number) * Math.floor(Math.abs(number));
            case 5 -> -number;
            case 6 -> Math.signum(number);
            case 7 -> Math.sqrt(number);
            case 8 -> Math.pow(number, ((Number) argument).doubleValue());
            default -> throw new UnsupportedExpression();
        };
        if (type.equals(REAL)) {
            return (float) result;
        }
        return result;
    }

    private static double round(double value, long places)
    {
        if (!Double.isFinite(value)) {
            return value;
        }
        double factor = Math.pow(10, (double) places);
        int sign = value < 0 ? -1 : 1;
        if (factor == 0) {
            return sign * 0.0;
        }
        double rescaled = sign * value * factor;
        long rounded = Math.round(rescaled);
        if (rounded != Long.MAX_VALUE) {
            return sign * (rounded / factor);
        }
        if (Double.isInfinite(rescaled)) {
            return value;
        }
        return sign * rescaled / factor;
    }

    private static String substring(String text, long beginning, long length)
    {
        if (beginning == 0 || length <= 0) {
            return "";
        }
        int points = text.codePointCount(0, text.length());
        long position = beginning > 0 ? beginning - 1 : points + beginning;
        if (position < 0 || position >= points) {
            return "";
        }
        int from = text.offsetByCodePoints(0, (int) position);
        return text.substring(from, text.offsetByCodePoints(from, (int) Math.min(length, points - position)));
    }

    private static Object stringValue(String text, String argument, String replacement, int operation)
    {
        return switch (operation) {
            case 0 -> (long) text.codePointCount(0, text.length());
            case 1, 2 -> {
                if (!text.chars().allMatch(value -> value <= 127)) {
                    throw new IllegalArgumentException();
                }
                yield operation == 1 ? text.toLowerCase(Locale.ENGLISH) : text.toUpperCase(Locale.ENGLISH);
            }
            case 3 -> text.startsWith(argument);
            case 4 -> text.endsWith(argument);
            case 5 -> {
                int position = text.indexOf(argument);
                yield position < 0 ? 0L : (long) text.codePointCount(0, position) + 1;
            }
            case 6 -> {
                if (argument.isEmpty()) {
                    throw new IllegalArgumentException();
                }
                yield text.replace(argument, replacement);
            }
            case 7 -> SliceUtf8.trim(utf8Slice(text)).toStringUtf8();
            case 8 -> SliceUtf8.leftTrim(utf8Slice(text)).toStringUtf8();
            case 9 -> SliceUtf8.rightTrim(utf8Slice(text)).toStringUtf8();
            default -> throw new UnsupportedExpression();
        };
    }

    private static double transcendentalValue(double number, double argument, int operation)
    {
        return switch (operation) {
            case 0 -> Math.sin(number);
            case 1 -> Math.cos(number);
            case 2 -> Math.log(number);
            case 3 -> Math.log(number) / Math.log(2);
            case 4 -> Math.log10(number);
            case 5 -> Math.log(argument) / Math.log(number);
            case 6 -> Math.tan(number);
            case 7 -> Math.asin(number);
            case 8 -> Math.acos(number);
            case 9 -> Math.atan(number);
            case 10 -> Math.atan2(number, argument);
            case 11 -> Math.sinh(number);
            case 12 -> Math.cosh(number);
            case 13 -> Math.tanh(number);
            case 14 -> Math.exp(number);
            case 15 -> Math.toDegrees(number);
            case 16 -> Math.toRadians(number);
            default -> throw new UnsupportedExpression();
        };
    }

    private static long bitwiseValue(long value, long argument, int operation, int width)
    {
        if (operation == 0) {
            return ~value;
        }
        if (operation == 1) {
            return value & argument;
        }
        if (operation == 2) {
            return value | argument;
        }
        if (operation == 3) {
            return value ^ argument;
        }
        if (operation == 4) {
            if (argument == 64) {
                return Long.bitCount(value);
            }
            if (argument < 2 || argument > 64 || value > (1L << (argument - 1)) - 1 || value < -(1L << (argument - 1))) {
                throw new ArithmeticException("Invalid bit_count argument");
            }
            return Long.bitCount(value & ((1L << argument) - 1));
        }
        if (argument >= 64) {
            return operation == 7 && value < 0 ? -1 : 0;
        }
        if (operation == 6 && argument == 0) {
            return value;
        }
        long mask = width == 64 ? -1L : (1L << width) - 1;
        if (operation == 6) {
            return (value & mask) >>> argument;
        }
        if (operation == 7) {
            return value >> argument;
        }
        long result = value << argument;
        if (width == 64) {
            return result;
        }
        long sign = 1L << (width - 1);
        return (result & sign) == 0 ? result & mask : result | ~mask;
    }

    private static Object extendedCastValue(Object value, Type from, Type target)
    {
        if (value == null) {
            return null;
        }
        if (target instanceof VarcharType varchar) {
            String text = value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
            int length = varchar.isUnbounded() ? Integer.MAX_VALUE : varchar.getBoundedLength();
            if (text.codePointCount(0, text.length()) > length) {
                if (!(from instanceof VarcharType)) {
                    throw new ArithmeticException("Value cannot be represented as VARCHAR");
                }
                text = text.substring(0, text.offsetByCodePoints(0, length));
            }
            return text;
        }
        if (target.equals(BOOLEAN)) {
            if (value instanceof String text) {
                if (text.chars().anyMatch(c -> c > 127)) {
                    throw new IllegalArgumentException("Invalid boolean");
                }
                if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("t") || text.equals("1")) {
                    return true;
                }
                if (text.equalsIgnoreCase("false") || text.equalsIgnoreCase("f") || text.equals("0")) {
                    return false;
                }
                throw new IllegalArgumentException("Invalid boolean");
            }
            return value instanceof BigDecimal decimal ? decimal.signum() != 0 : ((Number) value).doubleValue() != 0;
        }
        if (value instanceof Boolean bool) {
            value = bool ? 1L : 0L;
        }
        if (value instanceof String text) {
            if (integral(target)) {
                value = Long.parseLong(text.trim());
            }
            else if (target.equals(REAL)) {
                return Float.parseFloat(text);
            }
            else if (target.equals(DOUBLE)) {
                return Double.parseDouble(text);
            }
            else {
                value = new BigDecimal(text);
            }
        }
        return castValue(value, target);
    }

    private static Object binaryValue(Object value, int operation)
    {
        if (operation == 5) {
            return (long) ((byte[]) value).length;
        }
        if (operation == 4) {
            return ((String) value).getBytes(UTF_8);
        }
        if (operation == 0) {
            return HexFormat.of().withUpperCase().formatHex((byte[]) value);
        }
        if (operation == 2 || operation == 6) {
            return (operation == 2 ? Base64.getEncoder() : Base64.getUrlEncoder()).encodeToString((byte[]) value);
        }
        String text = value instanceof byte[] bytes ? new String(bytes, UTF_8) : (String) value;
        if (operation == 1) {
            return HexFormat.of().parseHex(text);
        }
        return (operation == 3 ? Base64.getDecoder() : Base64.getUrlDecoder()).decode(text);
    }

    private static boolean simpleJsonPath(String path)
    {
        if (!path.startsWith("$.") || path.length() < 3 || path.length() > 128) {
            return false;
        }
        for (int i = 2; i < path.length(); i++) {
            char c = path.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || i > 2 && c >= '0' && c <= '9')) {
                return false;
            }
        }
        return true;
    }

    private static String literalRegex(String pattern)
    {
        if (pattern.length() > 1000) {
            return null;
        }
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\') {
                if (++i == pattern.length() || "\\.^$|?*+()[]{}".indexOf(pattern.charAt(i)) < 0) {
                    return null;
                }
                literal.append(pattern.charAt(i));
            }
            else {
                if (".^$|?*+()[]{}".indexOf(c) >= 0) {
                    return null;
                }
                literal.append(c);
            }
        }
        return literal.toString();
    }
}
