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
import io.trino.plugin.elasticsearch.ElasticsearchExpressionScriptTranslator.NestedField;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.client.IndexMetadata.DateTimeType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectArrayMapping;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Bound;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Value;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FieldDereference;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ARRAY_SCRIPT;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_EXPRESSION;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IS_NULL_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.NOT_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Translates positive existential filters over mapped arrays of objects.
 */
final class ElasticsearchObjectArrayPredicateTranslator
{
    private static final int MAX_SCRIPT_BYTES = 60_000;
    private static final FunctionName BETWEEN_FUNCTION_NAME = new FunctionName("$between");

    private ElasticsearchObjectArrayPredicateTranslator() {}

    static ElasticsearchPredicateTranslation<ConnectorExpression> translate(
            Call call,
            Lambda lambda,
            ElasticsearchColumnHandle column,
            ObjectType objectType,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled)
    {
        return translate(call, lambda, column, objectType, policy, arrayScriptPushdownEnabled, false, InferredArrayPushdownMode.PREFILTER);
    }

    static ElasticsearchPredicateTranslation<ConnectorExpression> translate(
            Call call,
            Lambda lambda,
            ElasticsearchColumnHandle column,
            ObjectType objectType,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        return translate(call, lambda, column, objectType, policy, arrayScriptPushdownEnabled, false, inferredArrayPushdownMode);
    }

    static ElasticsearchPredicateTranslation<ConnectorExpression> translate(
            Call call,
            Lambda lambda,
            ElasticsearchColumnHandle column,
            ObjectType objectType,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled,
            boolean scalarScriptPushdownEnabled,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        Variable element = lambda.getArguments().getFirst();
        if (!(column.type() instanceof ArrayType array) || !(array.getElementType() instanceof RowType row)
                || !row.equals(element.getType()) || objectType.arrayMapping().isEmpty()) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        ObjectArrayMapping mapping = objectType.arrayMapping().orElseThrow();
        boolean inferred = mapping.inferred();
        if (inferred && inferredArrayPushdownMode == InferredArrayPushdownMode.DISABLED) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        boolean inferredSafe = inferred && inferredArrayPushdownMode != InferredArrayPushdownMode.EXACT;
        Parser parser = new Parser(
                element,
                row,
                objectType,
                mapping,
                column.remoteName(),
                policy,
                scalarScriptPushdownEnabled,
                inferredSafe);
        Optional<Condition> parsed = parser.parse(lambda.getBody(), 0);
        if (parsed.isEmpty()) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }
        Condition condition = parsed.orElseThrow();
        Optional<NativeFilter> nativeFilter = Optional.empty();
        // Elasticsearch skips null nested elements. A matching null row would be invisible to any nested query.
        if (!mapping.nested() || !condition.matchesNullRow()) {
            nativeFilter = nativeFilter(condition, mapping, column.remoteName(), parser);
            if (mapping.nested()) {
                nativeFilter = nativeFilter.map(filter -> new NativeFilter(new ElasticsearchRemotePredicate.Nested(column.remoteName(), filter.predicate()), filter.exact()));
            }
            nativeFilter = nativeFilter.filter(filter -> ElasticsearchPredicateComposer.isWithinRequestBudget(filter.predicate(), policy));
        }
        if (nativeFilter.isPresent()) {
            NativeFilter filter = nativeFilter.orElseThrow();
            boolean exact = filter.exact() && (!inferred || inferredArrayPushdownMode == InferredArrayPushdownMode.EXACT);
            if (exact) {
                return ElasticsearchPredicateTranslation.exact(filter.predicate(), EXACT_ANY_MATCH);
            }
            return ElasticsearchPredicateTranslation.prefilter(filter.predicate(), call, PREFILTER_ANY_MATCH);
        }

        if (arrayScriptPushdownEnabled) {
            Optional<ElasticsearchRemotePredicate> script = sourceFilter(condition, column, policy);
            if (script.isPresent()) {
                return ElasticsearchPredicateTranslation.prefilter(script.orElseThrow(), call, PREFILTER_ARRAY_SCRIPT);
            }
        }
        return ElasticsearchPredicateTranslation.residual(call, UNSUPPORTED_EXPRESSION);
    }

    private static Optional<NativeFilter> nativeFilter(Condition condition, ObjectArrayMapping mapping, String path, Parser parser)
    {
        if (condition instanceof Leaf leaf) {
            if (!mapping.indexedFields().contains(leaf.field())) {
                return Optional.empty();
            }
            String field = path + "." + leaf.field();
            return switch (leaf.operation()) {
                case EQUAL -> Optional.of(new NativeFilter(new ElasticsearchRemotePredicate.Term(field, Value.of(leaf.value().orElseThrow())), true));
                case IN -> {
                    List<Object> values = leaf.values().orElseThrow();
                    ElasticsearchRemotePredicate predicate = values.size() == 1
                            ? new ElasticsearchRemotePredicate.Term(field, values.getFirst())
                            : new ElasticsearchRemotePredicate.Terms(field, values);
                    yield Optional.of(new NativeFilter(predicate, true));
                }
                case RANGE -> {
                    RangeBounds bounds = leaf.rangeBounds().orElseThrow();
                    yield Optional.of(new NativeFilter(new ElasticsearchRemotePredicate.Range(field, bounds.lower(), bounds.upper()), true));
                }
                case IS_NOT_NULL -> Optional.of(new NativeFilter(new ElasticsearchRemotePredicate.Exists(field), true));
                case IS_NULL -> {
                    if (mapping.nested()) {
                        yield Optional.of(new NativeFilter(new ElasticsearchRemotePredicate.Not(new ElasticsearchRemotePredicate.Exists(field)), true));
                    }
                    yield Optional.empty();
                }
            };
        }
        if (condition instanceof ScriptLeaf scriptLeaf) {
            return Optional.of(new NativeFilter(scriptLeaf.predicate(), !scriptLeaf.fallible()));
        }

        Junction junction = (Junction) condition;
        if (junction.conjunction()) {
            return translateConjunction(junction, mapping, path, parser);
        }
        return translateDisjunction(junction, mapping, path, parser);
    }

    private static Optional<NativeFilter> translateConjunction(Junction junction, ObjectArrayMapping mapping, String path, Parser parser)
    {
        List<Condition> children = junction.conditions();
        int firstFallibleIndex = -1;
        for (int index = 0; index < children.size(); index++) {
            if (children.get(index).hasFallible()) {
                firstFallibleIndex = index;
                break;
            }
        }

        if (firstFallibleIndex >= 0) {
            boolean hasPostFallibleNonScript = false;
            for (int index = firstFallibleIndex + 1; index < children.size(); index++) {
                if (!(children.get(index) instanceof ScriptLeaf)) {
                    hasPostFallibleNonScript = true;
                    break;
                }
            }
            if (hasPostFallibleNonScript) {
                Optional<ScriptLeaf> wholeScript = parser.compileNestedScript(junction.expression());
                if (wholeScript.isPresent()) {
                    ScriptLeaf compiled = wholeScript.orElseThrow();
                    return Optional.of(new NativeFilter(compiled.predicate(), !compiled.fallible()));
                }
            }
        }

        List<ElasticsearchRemotePredicate> predicates = new ArrayList<>();
        boolean exact = firstFallibleIndex < 0;
        for (int index = 0; index < children.size(); index++) {
            Condition child = children.get(index);
            if (firstFallibleIndex >= 0 && index > firstFallibleIndex && !(child instanceof ScriptLeaf)) {
                // Do not let a post-fallible native filter prune a row before the left-hand fallible check runs.
                continue;
            }
            Optional<NativeFilter> translated = nativeFilter(child, mapping, path, parser);
            if (translated.isEmpty()) {
                exact = false;
                continue;
            }
            NativeFilter filter = translated.orElseThrow();
            ElasticsearchRemotePredicate predicate = filter.predicate();
            if (firstFallibleIndex >= 0 && index < firstFallibleIndex) {
                // Missing-field SQL NULL does not prevent evaluating later fallible AND branches.
                predicate = guardMissingFieldNulls(predicate);
            }
            predicates.add(predicate);
            exact &= filter.exact();
        }
        if (predicates.isEmpty()) {
            return Optional.empty();
        }
        if (!mapping.nested() && predicates.size() > 1) {
            // A flat index can satisfy the conjuncts using different array elements.
            exact = false;
        }
        return Optional.of(new NativeFilter(ElasticsearchRemotePredicateNormalizer.and(predicates).orElseThrow(), exact));
    }

    private static Optional<NativeFilter> translateDisjunction(Junction junction, ObjectArrayMapping mapping, String path, Parser parser)
    {
        List<ElasticsearchRemotePredicate> predicates = new ArrayList<>();
        boolean exact = true;
        for (Condition child : junction.conditions()) {
            Optional<NativeFilter> translated = nativeFilter(child, mapping, path, parser);
            if (translated.isEmpty()) {
                return Optional.empty();
            }
            NativeFilter filter = translated.orElseThrow();
            predicates.add(filter.predicate());
            exact &= filter.exact();
        }
        if (predicates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new NativeFilter(ElasticsearchRemotePredicateNormalizer.or(predicates).orElseThrow(), exact));
    }

    private static ElasticsearchRemotePredicate guardMissingFieldNulls(ElasticsearchRemotePredicate predicate)
    {
        return switch (predicate) {
            case ElasticsearchRemotePredicate.And and -> new ElasticsearchRemotePredicate.And(and.predicates().stream()
                    .map(ElasticsearchObjectArrayPredicateTranslator::guardMissingFieldNulls)
                    .toList());
            case ElasticsearchRemotePredicate.Or or -> new ElasticsearchRemotePredicate.Or(or.predicates().stream()
                    .map(ElasticsearchObjectArrayPredicateTranslator::guardMissingFieldNulls)
                    .toList());
            case ElasticsearchRemotePredicate.Term term -> guardField(term, term.field());
            case ElasticsearchRemotePredicate.Terms terms -> guardField(terms, terms.field());
            case ElasticsearchRemotePredicate.Range range -> guardField(range, range.field());
            default -> predicate;
        };
    }

    private static ElasticsearchRemotePredicate guardField(ElasticsearchRemotePredicate predicate, String field)
    {
        return new ElasticsearchRemotePredicate.Or(List.of(
                predicate,
                new ElasticsearchRemotePredicate.Not(new ElasticsearchRemotePredicate.Exists(field))));
    }

    private static Optional<ElasticsearchRemotePredicate> sourceFilter(Condition condition, ElasticsearchColumnHandle column, ElasticsearchPredicateCompositionPolicy policy)
    {
        if (!supportsSourceFilter(condition)) {
            return Optional.empty();
        }
        Map<String, Value> parameters = new LinkedHashMap<>();
        parameters.put("field", Value.of(column.remoteName()));
        parameters.put("pathLength", Value.of(column.path().size()));
        for (int index = 0; index < column.path().size(); index++) {
            parameters.put("path" + index, Value.of(column.path().get(index)));
        }
        String body = sourceCondition(condition, parameters);
        String source =
                """
                def sourceField(def object, def name) {
                    if (object == null) { return null; }
                    if (!(object instanceof Map)) { throw new IllegalArgumentException('Expected an object'); }
                    def field = object.get(name);
                    if (field == null) {
                        for (def key : object.keySet()) {
                            if (key.startsWith(name + '.')) { throw new IllegalArgumentException('Dotted source field'); }
                        }
                    }
                    return field;
                }
                def sourceString(def object, def name) {
                    def value = sourceField(object, name);
                    if (value == null || value instanceof String) { return value; }
                    throw new IllegalArgumentException('Expected a string');
                }
                try {
                    def value = params._source;
                    for (int i = 0; i < params.pathLength; i++) {
                        value = sourceField(value, params.get('path' + i));
                    }
                    if (value == null) { emit(false); return; }
                    def values = value instanceof List ? value : [value];
                    for (def row : values) {
                        if (%s) { emit(true); return; }
                    }
                    emit(false);
                }
                catch (IllegalArgumentException e) { emit(true); }
                """.formatted(body);
        // On an unrecognized source representation, keep the row so Trino can decode and evaluate it.
        ElasticsearchRemotePredicate script = new ElasticsearchRemotePredicate.SourceScript(column.remoteName(), source, parameters, true);
        if (source.getBytes(UTF_8).length > MAX_SCRIPT_BYTES || !ElasticsearchPredicateComposer.isWithinRequestBudget(script, policy)) {
            return Optional.empty();
        }
        return Optional.of(script);
    }

    private static boolean supportsSourceFilter(Condition condition)
    {
        if (condition instanceof ScriptLeaf) {
            return false;
        }
        if (condition instanceof Leaf leaf) {
            return leaf.fieldType() instanceof VarcharType
                    && (leaf.operation() == Operation.EQUAL || leaf.operation() == Operation.IS_NULL || leaf.operation() == Operation.IS_NOT_NULL);
        }
        return ((Junction) condition).conditions().stream().allMatch(ElasticsearchObjectArrayPredicateTranslator::supportsSourceFilter);
    }

    private static String sourceCondition(Condition condition, Map<String, Value> parameters)
    {
        if (condition instanceof Leaf leaf) {
            String fieldParameter = "key" + parameters.size();
            parameters.put(fieldParameter, Value.of(leaf.field()));
            String field = "sourceString(row, params." + fieldParameter + ")";
            return switch (leaf.operation()) {
                case EQUAL -> {
                    String valueParameter = "value" + parameters.size();
                    parameters.put(valueParameter, Value.of(leaf.value().orElseThrow()));
                    yield "params." + valueParameter + ".equals(" + field + ")";
                }
                case IS_NULL -> field + " == null";
                case IS_NOT_NULL -> field + " != null";
                default -> throw new IllegalStateException("Unsupported source filter operation: " + leaf.operation());
            };
        }
        Junction junction = (Junction) condition;
        List<String> children = new ArrayList<>();
        for (Condition child : junction.conditions()) {
            children.add(sourceCondition(child, parameters));
        }
        return "(" + String.join(junction.conjunction() ? " && " : " || ", children) + ")";
    }

    private record NativeFilter(ElasticsearchRemotePredicate predicate, boolean exact) {}

    private enum Operation
    {
        EQUAL,
        IN,
        RANGE,
        IS_NULL,
        IS_NOT_NULL,
    }

    private record RangeBounds(Optional<Bound> lower, Optional<Bound> upper) {}

    private sealed interface Condition
            permits Junction,
                    Leaf,
                    ScriptLeaf
    {
        boolean matchesNullRow();

        boolean hasFallible();
    }

    private record Junction(boolean conjunction, List<Condition> conditions, ConnectorExpression expression)
            implements Condition
    {
        @Override
        public boolean matchesNullRow()
        {
            if (conjunction) {
                return conditions.stream().allMatch(Condition::matchesNullRow);
            }
            return conditions.stream().anyMatch(Condition::matchesNullRow);
        }

        @Override
        public boolean hasFallible()
        {
            return conditions.stream().anyMatch(Condition::hasFallible);
        }
    }

    private record Leaf(
            String field,
            Type fieldType,
            Operation operation,
            Optional<Object> value,
            Optional<List<Object>> values,
            Optional<RangeBounds> rangeBounds)
            implements Condition
    {
        @Override
        public boolean matchesNullRow()
        {
            return operation == Operation.IS_NULL;
        }

        @Override
        public boolean hasFallible()
        {
            return false;
        }
    }

    private record ScriptLeaf(
            ElasticsearchRemotePredicate.ScalarScript predicate,
            boolean fallible,
            boolean matchesNullRow)
            implements Condition
    {
        @Override
        public boolean hasFallible()
        {
            return fallible;
        }
    }

    private record ResolvedField(String name, Type trinoType, IndexMetadata.Type elasticsearchType) {}

    private static final class Parser
    {
        private final Variable element;
        private final RowType row;
        private final ObjectType object;
        private final ObjectArrayMapping mapping;
        private final String arrayPath;
        private final ElasticsearchPredicateCompositionPolicy policy;
        private final boolean scalarScriptEnabled;
        private final boolean inferredSafe;
        private int remainingNodes;

        private Parser(
                Variable element,
                RowType row,
                ObjectType object,
                ObjectArrayMapping mapping,
                String arrayPath,
                ElasticsearchPredicateCompositionPolicy policy,
                boolean scalarScriptEnabled,
                boolean inferredSafe)
        {
            this.element = element;
            this.row = row;
            this.object = object;
            this.mapping = mapping;
            this.arrayPath = arrayPath;
            this.policy = policy;
            this.scalarScriptEnabled = scalarScriptEnabled;
            this.inferredSafe = inferredSafe;
            this.remainingNodes = policy.maxBooleanClauses();
        }

        private Optional<Condition> parse(ConnectorExpression expression, int depth)
        {
            if (depth > policy.maxBooleanDepth() || remainingNodes-- <= 0 || !(expression instanceof Call call)) {
                return Optional.empty();
            }
            var function = call.getFunctionName();
            List<ConnectorExpression> arguments = call.getArguments();
            if (AND_FUNCTION_NAME.equals(function) || OR_FUNCTION_NAME.equals(function)) {
                if (arguments.isEmpty()) {
                    return Optional.empty();
                }
                ImmutableList.Builder<Condition> children = ImmutableList.builder();
                for (ConnectorExpression child : arguments) {
                    Optional<Condition> parsed = parse(child, depth + 1);
                    if (parsed.isEmpty()) {
                        return Optional.empty();
                    }
                    children.add(parsed.orElseThrow());
                }
                return Optional.of(new Junction(AND_FUNCTION_NAME.equals(function), children.build(), call));
            }
            if (IS_NULL_FUNCTION_NAME.equals(function) && arguments.size() == 1) {
                Optional<Leaf> leaf = resolveNativeField(arguments.getFirst())
                        .map(field -> new Leaf(field.name(), field.trinoType(), Operation.IS_NULL, Optional.empty(), Optional.empty(), Optional.empty()));
                if (leaf.isPresent()) {
                    return Optional.of(leaf.orElseThrow());
                }
            }
            if (NOT_FUNCTION_NAME.equals(function) && arguments.size() == 1 && arguments.getFirst() instanceof Call isNull
                    && IS_NULL_FUNCTION_NAME.equals(isNull.getFunctionName()) && isNull.getArguments().size() == 1) {
                Optional<Leaf> leaf = resolveNativeField(isNull.getArguments().getFirst())
                        .map(field -> new Leaf(field.name(), field.trinoType(), Operation.IS_NOT_NULL, Optional.empty(), Optional.empty(), Optional.empty()));
                if (leaf.isPresent()) {
                    return Optional.of(leaf.orElseThrow());
                }
            }
            if (EQUAL_OPERATOR_FUNCTION_NAME.equals(function) && arguments.size() == 2) {
                Optional<Leaf> equality = parseEquality(arguments);
                if (equality.isPresent()) {
                    return Optional.of(equality.orElseThrow());
                }
            }
            if (IN_PREDICATE_FUNCTION_NAME.equals(function) && arguments.size() == 2) {
                Optional<Leaf> in = parseIn(arguments);
                if (in.isPresent()) {
                    return Optional.of(in.orElseThrow());
                }
            }
            if ((LESS_THAN_OPERATOR_FUNCTION_NAME.equals(function)
                    || LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(function)
                    || GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(function)
                    || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(function))
                    && arguments.size() == 2) {
                Optional<Leaf> range = parseRange(call);
                if (range.isPresent()) {
                    return Optional.of(range.orElseThrow());
                }
            }
            if (BETWEEN_FUNCTION_NAME.equals(function) && arguments.size() == 3) {
                Optional<Leaf> between = parseBetween(arguments);
                if (between.isPresent()) {
                    return Optional.of(between.orElseThrow());
                }
            }
            return compileNestedScript(call).map(Condition.class::cast);
        }

        private Optional<Leaf> parseEquality(List<ConnectorExpression> arguments)
        {
            ConnectorExpression fieldExpression = arguments.getFirst();
            ConnectorExpression valueExpression = arguments.getLast();
            if (fieldExpression instanceof Constant) {
                fieldExpression = arguments.getLast();
                valueExpression = arguments.getFirst();
            }
            Optional<ResolvedField> resolved = resolveNativeField(fieldExpression);
            if (resolved.isEmpty() || !(valueExpression instanceof Constant constant) || constant.getValue() == null) {
                return Optional.empty();
            }
            ResolvedField field = resolved.orElseThrow();
            if (!constant.getType().equals(field.trinoType())) {
                return Optional.empty();
            }
            Object value = ElasticsearchRemotePredicateTranslator.getValue(field.trinoType(), constant.getValue());
            if (!ElasticsearchArrayPredicateTranslator.isSafePrefilterValue(Value.of(value))) {
                return Optional.empty();
            }
            return Optional.of(new Leaf(field.name(), field.trinoType(), Operation.EQUAL, Optional.of(value), Optional.empty(), Optional.empty()));
        }

        private Optional<Leaf> parseIn(List<ConnectorExpression> arguments)
        {
            Optional<ResolvedField> resolved = resolveNativeField(arguments.getFirst());
            if (resolved.isEmpty()) {
                return Optional.empty();
            }
            ResolvedField field = resolved.orElseThrow();
            Optional<List<Object>> values = ElasticsearchArrayPredicateTranslator.translateConstantArray(arguments.getLast(), field.trinoType());
            if (values.isEmpty()) {
                return Optional.empty();
            }
            List<Object> candidates = values.orElseThrow();
            if (candidates.size() > policy.maxTermsValues()
                    || candidates.stream().anyMatch(value -> !ElasticsearchArrayPredicateTranslator.isSafePrefilterValue(Value.of(value)))) {
                return Optional.empty();
            }
            return Optional.of(new Leaf(field.name(), field.trinoType(), Operation.IN, Optional.empty(), Optional.of(candidates), Optional.empty()));
        }

        private Optional<Leaf> parseRange(Call call)
        {
            Optional<ResolvedField> leftField = resolveNativeField(call.getArguments().getFirst());
            Optional<ResolvedField> rightField = resolveNativeField(call.getArguments().getLast());
            if (leftField.isPresent() == rightField.isPresent()) {
                return Optional.empty();
            }
            boolean fieldOnLeft = leftField.isPresent();
            ResolvedField field = fieldOnLeft ? leftField.orElseThrow() : rightField.orElseThrow();
            if (!supportsNativeRange(field.trinoType())) {
                return Optional.empty();
            }
            ConnectorExpression constantExpression = call.getArguments().get(fieldOnLeft ? 1 : 0);
            if (!(constantExpression instanceof Constant constant)
                    || constant.getValue() == null
                    || !constant.getType().equals(field.trinoType())) {
                return Optional.empty();
            }
            Object value = ElasticsearchRemotePredicateTranslator.getValue(field.trinoType(), constant.getValue());
            if (!ElasticsearchArrayPredicateTranslator.isSafePrefilterValue(Value.of(value))) {
                return Optional.empty();
            }
            var function = call.getFunctionName();
            boolean lessThan = LESS_THAN_OPERATOR_FUNCTION_NAME.equals(function);
            boolean lessThanOrEqual = LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(function);
            boolean greaterThan = GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(function);
            boolean inclusive = lessThanOrEqual || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(function);
            boolean upperBound = fieldOnLeft ? (lessThan || lessThanOrEqual) : (greaterThan || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(function));
            Bound bound = new Bound(Value.of(value), inclusive);
            RangeBounds bounds = new RangeBounds(
                    upperBound ? Optional.empty() : Optional.of(bound),
                    upperBound ? Optional.of(bound) : Optional.empty());
            return Optional.of(new Leaf(field.name(), field.trinoType(), Operation.RANGE, Optional.empty(), Optional.empty(), Optional.of(bounds)));
        }

        private Optional<Leaf> parseBetween(List<ConnectorExpression> arguments)
        {
            Optional<ResolvedField> resolved = resolveNativeField(arguments.getFirst());
            if (resolved.isEmpty() || !(arguments.get(1) instanceof Constant low) || !(arguments.get(2) instanceof Constant high)
                    || low.getValue() == null || high.getValue() == null) {
                return Optional.empty();
            }
            ResolvedField field = resolved.orElseThrow();
            if (!supportsNativeRange(field.trinoType())
                    || !low.getType().equals(field.trinoType())
                    || !high.getType().equals(field.trinoType())) {
                return Optional.empty();
            }
            Object lowValue = ElasticsearchRemotePredicateTranslator.getValue(field.trinoType(), low.getValue());
            Object highValue = ElasticsearchRemotePredicateTranslator.getValue(field.trinoType(), high.getValue());
            if (!ElasticsearchArrayPredicateTranslator.isSafePrefilterValue(Value.of(lowValue))
                    || !ElasticsearchArrayPredicateTranslator.isSafePrefilterValue(Value.of(highValue))) {
                return Optional.empty();
            }
            RangeBounds bounds = new RangeBounds(
                    Optional.of(new Bound(Value.of(lowValue), true)),
                    Optional.of(new Bound(Value.of(highValue), true)));
            return Optional.of(new Leaf(field.name(), field.trinoType(), Operation.RANGE, Optional.empty(), Optional.empty(), Optional.of(bounds)));
        }

        private Optional<ScriptLeaf> compileNestedScript(ConnectorExpression expression)
        {
            if (!mapping.nested() || !scalarScriptEnabled) {
                return Optional.empty();
            }
            Map<String, Variable> variablesByField = new HashMap<>();
            Map<Variable, NestedField> fields = new LinkedHashMap<>();
            Optional<ConnectorExpression> rewritten = rewriteForNestedScript(expression, Set.of(), variablesByField, fields);
            if (rewritten.isEmpty() || fields.isEmpty()) {
                return Optional.empty();
            }
            return ElasticsearchExpressionScriptTranslator.translateNested(rewritten.orElseThrow(), fields, policy, inferredSafe)
                    .map(translation -> new ScriptLeaf(translation.predicate(), translation.fallible(), translation.matchesNullRow()));
        }

        private Optional<ConnectorExpression> rewriteForNestedScript(
                ConnectorExpression expression,
                Set<Variable> localVariables,
                Map<String, Variable> variablesByField,
                Map<Variable, NestedField> fields)
        {
            if (expression instanceof FieldDereference dereference && dereference.getTarget().equals(element)) {
                Optional<ResolvedField> resolved = resolveScriptField(dereference);
                if (resolved.isEmpty()) {
                    return Optional.empty();
                }
                ResolvedField field = resolved.orElseThrow();
                Variable synthetic = variablesByField.computeIfAbsent(
                        field.name(),
                        name -> new Variable("__nested_" + name, field.trinoType()));
                fields.putIfAbsent(synthetic, new NestedField(arrayPath + "." + field.name(), field.trinoType(), field.elasticsearchType()));
                return Optional.of(synthetic);
            }
            if (expression instanceof Variable variable) {
                if (localVariables.contains(variable)) {
                    return Optional.of(variable);
                }
                return Optional.empty();
            }
            if (expression instanceof Constant) {
                return Optional.of(expression);
            }
            if (expression instanceof Lambda lambda) {
                if (lambda.getArguments().stream().anyMatch(element::equals)) {
                    return Optional.empty();
                }
                Set<Variable> nextLocals = new HashSet<>(localVariables);
                nextLocals.addAll(lambda.getArguments());
                return rewriteForNestedScript(lambda.getBody(), nextLocals, variablesByField, fields)
                        .map(body -> new Lambda(lambda.getType(), lambda.getArguments(), body));
            }
            if (expression instanceof Call call) {
                List<ConnectorExpression> rewrittenArgs = new ArrayList<>(call.getArguments().size());
                for (ConnectorExpression argument : call.getArguments()) {
                    Optional<ConnectorExpression> rewritten = rewriteForNestedScript(argument, localVariables, variablesByField, fields);
                    if (rewritten.isEmpty()) {
                        return Optional.empty();
                    }
                    rewrittenArgs.add(rewritten.orElseThrow());
                }
                return Optional.of(new Call(call.getType(), call.getFunctionName(), rewrittenArgs));
            }
            return Optional.empty();
        }

        private Optional<ResolvedField> resolveField(ConnectorExpression expression)
        {
            if (!(expression instanceof FieldDereference dereference) || !dereference.getTarget().equals(element)
                    || dereference.getField() >= row.getFields().size()) {
                return Optional.empty();
            }
            Optional<String> fieldName = row.getFields().get(dereference.getField()).getName();
            if (fieldName.isEmpty() || fieldName.orElseThrow().contains(".")) {
                return Optional.empty();
            }
            String name = fieldName.orElseThrow();
            Type trinoType = dereference.getType();
            return object.fields().stream()
                    .filter(field -> field.name().equals(name)
                            && !field.isArray()
                            && !field.asRawJson()
                            && field.inferredMapping().map(inferred -> inferred.primitiveType().isEmpty()).orElse(true))
                    .findFirst()
                    .map(IndexMetadata.Field::type)
                    .map(esType -> new ResolvedField(name, trinoType, esType));
        }

        private Optional<ResolvedField> resolveNativeField(ConnectorExpression expression)
        {
            return resolveField(expression)
                    .filter(field -> mapping.indexedFields().contains(field.name())
                            && isSupportedNativeType(field.trinoType(), field.elasticsearchType()));
        }

        private Optional<ResolvedField> resolveScriptField(ConnectorExpression expression)
        {
            return resolveField(expression)
                    .filter(field -> mapping.docValuesFields().contains(field.name())
                            && ElasticsearchExpressionScriptTranslator.isEligibleType(field.trinoType(), field.elasticsearchType()));
        }

        private static boolean isSupportedNativeType(Type trinoType, IndexMetadata.Type elasticsearchType)
        {
            if (trinoType.equals(TIMESTAMP_MILLIS)) {
                return elasticsearchType instanceof DateTimeType dateTime && dateTime.formats().isEmpty() && dateTime.sourceValueSemanticsExact();
            }
            if (!(elasticsearchType instanceof PrimitiveType primitive) || !primitive.sourceValueSemanticsExact()) {
                return false;
            }
            return (trinoType instanceof VarcharType && primitive.name().equals("keyword"))
                    || (trinoType.equals(TINYINT) && primitive.name().equals("byte"))
                    || (trinoType.equals(SMALLINT) && primitive.name().equals("short"))
                    || (trinoType.equals(INTEGER) && primitive.name().equals("integer"))
                    || (trinoType.equals(BIGINT) && primitive.name().equals("long"))
                    || (trinoType.equals(REAL) && primitive.name().equals("float"))
                    || (trinoType.equals(DOUBLE) && primitive.name().equals("double"))
                    || (trinoType.equals(BOOLEAN) && primitive.name().equals("boolean"));
        }

        private static boolean supportsNativeRange(Type type)
        {
            return type instanceof VarcharType
                    || type.equals(TINYINT)
                    || type.equals(SMALLINT)
                    || type.equals(INTEGER)
                    || type.equals(BIGINT)
                    || type.equals(REAL)
                    || type.equals(DOUBLE)
                    || type.equals(TIMESTAMP_MILLIS);
        }
    }
}
