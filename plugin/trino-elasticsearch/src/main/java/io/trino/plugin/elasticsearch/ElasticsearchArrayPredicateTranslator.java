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
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.block.Block;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.Lambda;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.APPROXIMATE_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.APPROXIMATE_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.EXACT_ARRAY_HYBRID;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ANY_MATCH;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.PREFILTER_ARRAY;
import static io.trino.plugin.elasticsearch.ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_EXPRESSION;
import static io.trino.spi.expression.StandardFunctions.AND_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.ARRAY_CONSTRUCTOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.IN_PREDICATE_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME;
import static io.trino.spi.expression.StandardFunctions.OR_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.TypeUtils.readNativeValue;
import static java.util.Objects.requireNonNull;

/**
 * Elasticsearch predicate translation for arrays.
 */
final class ElasticsearchArrayPredicateTranslator
{
    private ElasticsearchArrayPredicateTranslator() {}

    public static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode)
    {
        return translate(session, expression, assignments, fullTextMode, ElasticsearchPredicateCompositionPolicy.DEFAULT);
    }

    public static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        return translate(session, expression, assignments, fullTextMode, policy, false);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled)
    {
        return translate(session, expression, assignments, fullTextMode, policy, arrayScriptPushdownEnabled, InferredArrayPushdownMode.PREFILTER);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        return translate(session, expression, assignments, fullTextMode, policy, arrayScriptPushdownEnabled, false, inferredArrayPushdownMode);
    }

    static Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> translate(
            ConnectorSession session,
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled,
            boolean scalarScriptPushdownEnabled,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        requireNonNull(session, "session is null");
        requireNonNull(expression, "expression is null");
        requireNonNull(assignments, "assignments is null");
        requireNonNull(fullTextMode, "fullTextMode is null");
        requireNonNull(policy, "policy is null");
        requireNonNull(inferredArrayPushdownMode, "inferredArrayPushdownMode is null");

        if (!(expression instanceof Call call)) {
            return Optional.empty();
        }

        return switch (call.getFunctionName().getName()) {
            case "contains" -> Optional.of(translateContains(call, assignments, fullTextMode, policy, inferredArrayPushdownMode));
            case "arrays_overlap" -> Optional.of(translateArraysOverlap(call, assignments, fullTextMode, policy, inferredArrayPushdownMode));
            case "any_match" -> Optional.of(translateAnyMatch(session, call, assignments, fullTextMode, policy, arrayScriptPushdownEnabled, scalarScriptPushdownEnabled, inferredArrayPushdownMode));
            default -> Optional.empty();
        };
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> exactOrUnsupported(
            ConnectorExpression expression,
            Optional<ElasticsearchRemotePredicate> predicate,
            ElasticsearchPredicateTranslation.Reason exactReason,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (predicate.isPresent() && !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate.orElseThrow(), policy)) {
            return ElasticsearchPredicateTranslation.residual(expression, UNSUPPORTED_EXPRESSION);
        }
        return predicate
                .<ElasticsearchPredicateTranslation<ConnectorExpression>>map(value -> ElasticsearchPredicateTranslation.exact(value, exactReason))
                .orElseGet(() -> ElasticsearchPredicateTranslation.unsupported(
                        expression,
                        UNSUPPORTED_EXPRESSION));
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateContains(
            Call call,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        if (call.getArguments().size() != 2
                || !(call.getArguments().get(0) instanceof Variable variable)
                || !(call.getArguments().get(1) instanceof Constant constant)
                || constant.getValue() == null) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        ElasticsearchColumnHandle column = column(assignments, variable);
        if (column != null && column.inferred() && inferredArrayPushdownMode == InferredArrayPushdownMode.DISABLED) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }
        Optional<Type> elementType = arrayElementType(column);
        if (elementType.isEmpty() || !constant.getType().equals(elementType.orElseThrow())) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        return applyInferredArrayPolicy(
                call,
                column,
                translateElementMembership(
                        call,
                        column,
                        elementType.orElseThrow(),
                        List.of(ElasticsearchRemotePredicateTranslator.getValue(elementType.orElseThrow(), constant.getValue())),
                        fullTextMode,
                        EXACT_ARRAY,
                        APPROXIMATE_ARRAY,
                        policy),
                inferredArrayPushdownMode,
                PREFILTER_ARRAY);
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateArraysOverlap(
            Call call,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        if (call.getArguments().size() != 2
                || !(call.getArguments().get(0) instanceof Variable variable)) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        ElasticsearchColumnHandle column = column(assignments, variable);
        if (column != null && column.inferred() && inferredArrayPushdownMode == InferredArrayPushdownMode.DISABLED) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }
        Optional<Type> elementType = arrayElementType(column);
        if (elementType.isEmpty()) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        return translateConstantArray(call.getArguments().get(1), elementType.orElseThrow())
                .map(values -> applyInferredArrayPolicy(
                        call,
                        column,
                        translateElementMembership(
                                call,
                                column,
                                elementType.orElseThrow(),
                                values,
                                fullTextMode,
                                EXACT_ARRAY,
                                APPROXIMATE_ARRAY,
                                policy),
                        inferredArrayPushdownMode,
                        PREFILTER_ARRAY))
                .orElseGet(() -> ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION));
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateAnyMatch(
            ConnectorSession session,
            Call call,
            Map<String, ColumnHandle> assignments,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy,
            boolean arrayScriptPushdownEnabled,
            boolean scalarScriptPushdownEnabled,
            InferredArrayPushdownMode inferredArrayPushdownMode)
    {
        if (call.getArguments().size() != 2
                || !(call.getArguments().get(0) instanceof Variable arrayVariable)
                || !(call.getArguments().get(1) instanceof Lambda lambda)
                || lambda.getArguments().size() != 1) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        ElasticsearchColumnHandle column = column(assignments, arrayVariable);
        if (column != null && column.elasticsearchType() instanceof ObjectType objectType) {
            return ElasticsearchObjectArrayPredicateTranslator.translate(
                    call,
                    lambda,
                    column,
                    objectType,
                    policy,
                    arrayScriptPushdownEnabled,
                    scalarScriptPushdownEnabled,
                    inferredArrayPushdownMode);
        }
        if (column != null && column.inferred() && inferredArrayPushdownMode == InferredArrayPushdownMode.DISABLED) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }
        Optional<Type> elementType = arrayElementType(column);
        if (elementType.isEmpty()) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        Variable lambdaVariable = lambda.getArguments().getFirst();
        if (!lambdaVariable.getType().equals(elementType.orElseThrow())) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        if (isAnalyzedTextArray(column)) {
            if (fullTextMode != FullTextPushdownMode.UNSAFE) {
                return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
            }
            return applyInferredArrayPolicy(
                    call,
                    column,
                    translateAnalyzedAnyMatch(
                            session,
                            call,
                            lambda.getBody(),
                            lambdaVariable,
                            column,
                            elementType.orElseThrow(),
                            fullTextMode,
                            policy),
                    inferredArrayPushdownMode,
                    PREFILTER_ANY_MATCH);
        }

        Optional<ElasticsearchRemotePredicate> exact = translateNativeAnyMatchBody(session, lambda.getBody(), lambdaVariable, column, elementType.orElseThrow(), policy);
        if (exact.isPresent()) {
            return applyInferredArrayPolicy(
                    call,
                    column,
                    exactOrUnsupported(call, exact, EXACT_ANY_MATCH, policy),
                    inferredArrayPushdownMode,
                    PREFILTER_ANY_MATCH);
        }
        Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> script = Optional.empty();
        if (arrayScriptPushdownEnabled) {
            script = ElasticsearchArrayScriptTranslator.translate(call, lambda, column, policy);
            // A fallible script deliberately admits arithmetic errors and keeps the original residual. Adding an
            // independent native restriction could hide an error before the script/residual has a chance to see it.
            if (script.flatMap(ElasticsearchPredicateTranslation::enforcement).filter(value -> value == ElasticsearchRemotePredicate.Enforcement.PREFILTER).isEmpty()) {
                Optional<ElasticsearchRemotePredicate> hybrid = translateHybridAnyMatch(session, call, lambda, column, elementType.orElseThrow(), policy, 0);
                if (hybrid.isPresent() && ElasticsearchPredicateComposer.isWithinRequestBudget(hybrid.orElseThrow(), policy)) {
                    return applyInferredArrayPolicy(
                            call,
                            column,
                            ElasticsearchPredicateTranslation.exact(hybrid.orElseThrow(), EXACT_ARRAY_HYBRID),
                            inferredArrayPushdownMode,
                            PREFILTER_ANY_MATCH);
                }
            }
            if (script.flatMap(ElasticsearchPredicateTranslation::remotePredicate).isPresent()) {
                return applyInferredArrayPolicy(call, column, script.orElseThrow(), inferredArrayPushdownMode, PREFILTER_ANY_MATCH);
            }
        }
        if (exactArrayElementType(column).isEmpty()) {
            return ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION);
        }

        Optional<ElasticsearchRemotePredicate> candidate = extractNecessaryCondition(session, lambda.getBody(), lambdaVariable, column, elementType.orElseThrow(), policy);
        if (candidate.isEmpty()) {
            return script.orElseGet(() -> ElasticsearchPredicateTranslation.unsupported(call, UNSUPPORTED_EXPRESSION));
        }
        if (!ElasticsearchPredicateComposer.isWithinRequestBudget(candidate.orElseThrow(), policy)) {
            return ElasticsearchPredicateTranslation.residual(call, UNSUPPORTED_EXPRESSION);
        }
        return ElasticsearchPredicateTranslation.prefilter(candidate.orElseThrow(), call, PREFILTER_ANY_MATCH);
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> applyInferredArrayPolicy(
            Call call,
            ElasticsearchColumnHandle column,
            ElasticsearchPredicateTranslation<ConnectorExpression> translation,
            InferredArrayPushdownMode mode,
            ElasticsearchPredicateTranslation.Reason prefilterReason)
    {
        if (column != null
                && column.inferred()
                && mode == InferredArrayPushdownMode.PREFILTER
                && translation.enforcement().filter(ElasticsearchRemotePredicate.Enforcement.EXACT::equals).isPresent()
                && translation.remotePredicate().isPresent()) {
            return ElasticsearchPredicateTranslation.prefilter(translation.remotePredicate().orElseThrow(), call, prefilterReason);
        }
        return translation;
    }

    /**
     * Returns a document-level necessary condition for a positive existential lambda. An exact subtree is already a
     * valid candidate. AND may keep candidates from any children, while OR must retain a candidate for every child.
     * An empty result means no useful restriction, not false. These predicates may match different array elements,
     * so the caller must keep the complete original any_match as a residual, even when every child has a candidate.
     */
    private static Optional<ElasticsearchRemotePredicate> extractNecessaryCondition(
            ConnectorSession session,
            ConnectorExpression expression,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        Optional<ElasticsearchRemotePredicate> exact = ElasticsearchArrayNativePredicateTranslator.translateNecessaryCondition(session, expression, lambdaVariable, column, policy)
                .or(() -> translateAnyMatchBody(expression, lambdaVariable, column, elementType));
        if (exact.isPresent() && isSafeNecessaryCondition(exact.orElseThrow())) {
            return exact;
        }
        if (!(expression instanceof Call call)) {
            return Optional.empty();
        }
        boolean conjunction = AND_FUNCTION_NAME.equals(call.getFunctionName());
        boolean disjunction = OR_FUNCTION_NAME.equals(call.getFunctionName());
        if (!conjunction && !disjunction) {
            return Optional.empty();
        }

        List<ElasticsearchRemotePredicate> candidates = new ArrayList<>();
        for (ConnectorExpression argument : call.getArguments()) {
            Optional<ElasticsearchRemotePredicate> candidate = extractNecessaryCondition(session, argument, lambdaVariable, column, elementType, policy);
            if (candidate.isEmpty()) {
                if (disjunction) {
                    return Optional.empty();
                }
                continue;
            }
            candidates.add(candidate.orElseThrow());
        }
        if (conjunction) {
            return ElasticsearchRemotePredicateNormalizer.and(candidates);
        }
        return ElasticsearchRemotePredicateNormalizer.or(candidates);
    }

    static boolean isSafeNecessaryCondition(ElasticsearchRemotePredicate predicate)
    {
        return switch (predicate) {
            case ElasticsearchRemotePredicate.And and -> and.predicates().stream().allMatch(ElasticsearchArrayPredicateTranslator::isSafeNecessaryCondition);
            case ElasticsearchRemotePredicate.Or or -> or.predicates().stream().allMatch(ElasticsearchArrayPredicateTranslator::isSafeNecessaryCondition);
            case ElasticsearchRemotePredicate.Term term -> isSafePrefilterValue(term.value());
            case ElasticsearchRemotePredicate.Terms terms -> terms.values().stream().allMatch(ElasticsearchArrayPredicateTranslator::isSafePrefilterValue);
            case ElasticsearchRemotePredicate.Range range -> range.lower().map(bound -> isSafePrefilterValue(bound.value())).orElse(true)
                    && range.upper().map(bound -> isSafePrefilterValue(bound.value())).orElse(true);
            case ElasticsearchRemotePredicate.Prefix _, ElasticsearchRemotePredicate.Regexp _, ElasticsearchRemotePredicate.Exists _, ElasticsearchRemotePredicate.MatchNone _ -> true;
            default -> false;
        };
    }

    static boolean isSafePrefilterValue(ElasticsearchRemotePredicate.Value value)
    {
        if (value.type() != ElasticsearchRemotePredicate.ValueType.DOUBLE) {
            return true;
        }
        // Like scalar domain translation, do not assume SQL equality/order for signed zero or NaN. A residual cannot
        // recover a document rejected by a non-equivalent remote bound. Non-finite constants stay local as well.
        double number = Double.parseDouble(value.value());
        return Double.isFinite(number) && number != 0.0;
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateAnalyzedAnyMatch(
            ConnectorSession session,
            Call source,
            ConnectorExpression body,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (!(body instanceof Call call)) {
            return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
        }

        if (OR_FUNCTION_NAME.equals(call.getFunctionName())) {
            if (call.getArguments().isEmpty()) {
                return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
            }
            List<ElasticsearchPredicateTranslation<ConnectorExpression>> branches = call.getArguments().stream()
                    .map(argument -> translateAnalyzedAnyMatch(
                            session,
                            source,
                            argument,
                            lambdaVariable,
                            column,
                            elementType,
                            fullTextMode,
                            policy))
                    .toList();
            return ElasticsearchPredicateComposer.or(source, branches, policy);
        }

        Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> like = ElasticsearchFullTextPredicateTranslator.translateLikeElement(
                session,
                source,
                call,
                lambdaVariable,
                column,
                fullTextMode,
                APPROXIMATE_ANY_MATCH,
                policy);
        if (like.isPresent()) {
            return like.orElseThrow();
        }

        Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> startsWith = ElasticsearchFullTextPredicateTranslator.translateStartsWithElement(
                source,
                call,
                lambdaVariable,
                column,
                fullTextMode,
                APPROXIMATE_ANY_MATCH,
                policy);
        if (startsWith.isPresent()) {
            return startsWith.orElseThrow();
        }

        Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> regexp = ElasticsearchFullTextPredicateTranslator.translateRegexpElement(
                source,
                call,
                lambdaVariable,
                column,
                fullTextMode,
                APPROXIMATE_ANY_MATCH,
                policy);
        if (regexp.isPresent()) {
            return regexp.orElseThrow();
        }

        if (EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())) {
            if (call.getArguments().size() != 2) {
                return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
            }
            for (int variableIndex = 0; variableIndex < 2; variableIndex++) {
                if (isLambdaVariable(call.getArguments().get(variableIndex), lambdaVariable)
                        && call.getArguments().get(1 - variableIndex) instanceof Constant constant
                        && constant.getValue() != null
                        && constant.getType().equals(elementType)) {
                    return translateElementMembership(
                            source,
                            column,
                            elementType,
                            List.of(ElasticsearchRemotePredicateTranslator.getValue(elementType, constant.getValue())),
                            fullTextMode,
                            EXACT_ANY_MATCH,
                            APPROXIMATE_ANY_MATCH,
                            policy);
                }
            }
        }

        if (IN_PREDICATE_FUNCTION_NAME.equals(call.getFunctionName())
                && call.getArguments().size() == 2
                && isLambdaVariable(call.getArguments().get(0), lambdaVariable)) {
            return translateConstantArray(call.getArguments().get(1), elementType)
                    .map(values -> translateElementMembership(
                            source,
                            column,
                            elementType,
                            values,
                            fullTextMode,
                            EXACT_ANY_MATCH,
                            APPROXIMATE_ANY_MATCH,
                            policy))
                    .orElseGet(() -> ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION));
        }

        return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
    }

    private static ElasticsearchPredicateTranslation<ConnectorExpression> translateElementMembership(
            ConnectorExpression source,
            ElasticsearchColumnHandle column,
            Type elementType,
            List<Object> values,
            FullTextPushdownMode fullTextMode,
            ElasticsearchPredicateTranslation.Reason exactReason,
            ElasticsearchPredicateTranslation.Reason approximateReason,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        if (values.isEmpty() || values.stream().anyMatch(value -> !isSafePrefilterValue(ElasticsearchRemotePredicate.Value.of(value)))) {
            return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
        }

        if (exactArrayElementType(column).filter(elementType::equals).isPresent()) {
            ElasticsearchRemotePredicate predicate = values.size() == 1
                    ? new ElasticsearchRemotePredicate.Term(column.predicateName(), values.getFirst())
                    : new ElasticsearchRemotePredicate.Terms(column.predicateName(), values);
            if (values.size() > policy.maxTermsValues() || !ElasticsearchPredicateComposer.isWithinRequestBudget(predicate, policy)) {
                return ElasticsearchPredicateTranslation.residual(source, UNSUPPORTED_EXPRESSION);
            }
            return ElasticsearchPredicateTranslation.exact(predicate, exactReason);
        }

        if (fullTextMode == FullTextPushdownMode.UNSAFE && isAnalyzedTextArray(column) && elementType instanceof VarcharType) {
            if (values.size() > policy.maxBooleanClauses()) {
                return ElasticsearchPredicateTranslation.residual(source, UNSUPPORTED_EXPRESSION);
            }
            List<ElasticsearchPredicateTranslation<ConnectorExpression>> predicates = values.stream()
                    .map(value -> ElasticsearchPredicateComposer.approximateWithinBudget(
                            source,
                            new ElasticsearchRemotePredicate.MatchPhrase(column.predicateName(), (String) value),
                            approximateReason,
                            policy))
                    .toList();
            if (predicates.size() == 1) {
                return predicates.getFirst();
            }
            return ElasticsearchPredicateComposer.or(source, predicates, policy);
        }

        return ElasticsearchPredicateTranslation.unsupported(source, UNSUPPORTED_EXPRESSION);
    }

    private static Optional<ElasticsearchRemotePredicate> translateNativeAnyMatchBody(
            ConnectorSession session,
            ConnectorExpression expression,
            Variable element,
            ElasticsearchColumnHandle column,
            Type elementType,
            ElasticsearchPredicateCompositionPolicy policy)
    {
        return ElasticsearchArrayNativePredicateTranslator.translate(session, expression, element, column, policy)
                .or(() -> translateAnyMatchBody(expression, element, column, elementType))
                .filter(ElasticsearchArrayPredicateTranslator::isSafeNecessaryCondition);
    }

    private static Optional<ElasticsearchRemotePredicate> translateHybridAnyMatch(
            ConnectorSession session,
            Call source,
            Lambda lambda,
            ElasticsearchColumnHandle column,
            Type elementType,
            ElasticsearchPredicateCompositionPolicy policy,
            int depth)
    {
        if (!(lambda.getBody() instanceof Call body) || depth > policy.maxBooleanDepth()
                || body.getArguments().isEmpty() || body.getArguments().size() > policy.maxBooleanClauses()) {
            return Optional.empty();
        }
        Variable element = lambda.getArguments().getFirst();
        if (OR_FUNCTION_NAME.equals(body.getFunctionName())) {
            List<ElasticsearchRemotePredicate> children = new ArrayList<>();
            boolean hasScript = false;
            boolean hasNative = false;
            for (ConnectorExpression argument : body.getArguments()) {
                Optional<ElasticsearchRemotePredicate> nativeChild = translateNativeAnyMatchBody(session, argument, element, column, elementType, policy);
                if (nativeChild.isPresent()) {
                    children.add(nativeChild.orElseThrow());
                    hasNative = true;
                    continue;
                }
                Lambda branchLambda = new Lambda(lambda.getType(), lambda.getArguments(), argument);
                Call branch = new Call(source.getType(), source.getFunctionName(), List.of(source.getArguments().getFirst(), branchLambda));
                Optional<ElasticsearchRemotePredicate> hybrid = translateHybridAnyMatch(session, branch, branchLambda, column, elementType, policy, depth + 1);
                hasNative |= hybrid.isPresent();
                Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> script = ElasticsearchArrayScriptTranslator.translate(branch, branchLambda, column, policy);
                Optional<ElasticsearchRemotePredicate> translated = hybrid.or(() -> script
                        .filter(value -> value.enforcement().filter(enforcement -> enforcement == ElasticsearchRemotePredicate.Enforcement.EXACT).isPresent())
                        .flatMap(ElasticsearchPredicateTranslation::remotePredicate));
                if (translated.isEmpty()) {
                    return Optional.empty();
                }
                children.add(translated.orElseThrow());
                hasScript = true;
            }
            return hasScript && hasNative ? ElasticsearchRemotePredicateNormalizer.or(children) : Optional.empty();
        }
        if (AND_FUNCTION_NAME.equals(body.getFunctionName())) {
            Optional<ElasticsearchPredicateTranslation<ConnectorExpression>> script = ElasticsearchArrayScriptTranslator.translate(source, lambda, column, policy);
            if (script.flatMap(ElasticsearchPredicateTranslation::enforcement).filter(value -> value == ElasticsearchRemotePredicate.Enforcement.EXACT).isEmpty()) {
                return Optional.empty();
            }
            Optional<ElasticsearchRemotePredicate> candidate = extractNecessaryCondition(session, body, element, column, elementType, policy);
            if (candidate.isPresent()) {
                return ElasticsearchRemotePredicateNormalizer.and(List.of(candidate.orElseThrow(), script.orElseThrow().remotePredicate().orElseThrow()));
            }
        }
        return Optional.empty();
    }

    static Optional<ElasticsearchRemotePredicate> translateAnyMatchBody(
            ConnectorExpression expression,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (!(expression instanceof Call call)) {
            return Optional.empty();
        }

        if (EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())) {
            return translateAnyMatchEquality(call, lambdaVariable, column, elementType);
        }
        if (IN_PREDICATE_FUNCTION_NAME.equals(call.getFunctionName())) {
            return translateAnyMatchIn(call, lambdaVariable, column, elementType);
        }
        if (LESS_THAN_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())
                || LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())
                || GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())
                || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName())) {
            return translateAnyMatchRange(call, lambdaVariable, column, elementType);
        }
        if (OR_FUNCTION_NAME.equals(call.getFunctionName())) {
            return translateAnyMatchOr(call, lambdaVariable, column, elementType);
        }
        if (AND_FUNCTION_NAME.equals(call.getFunctionName())) {
            return translateAnyMatchAnd(call, lambdaVariable, column, elementType);
        }
        return Optional.empty();
    }

    private static Optional<ElasticsearchRemotePredicate> translateAnyMatchEquality(
            Call call,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (call.getArguments().size() != 2) {
            return Optional.empty();
        }

        for (int variableIndex = 0; variableIndex < 2; variableIndex++) {
            if (isLambdaVariable(call.getArguments().get(variableIndex), lambdaVariable)
                    && call.getArguments().get(1 - variableIndex) instanceof Constant constant
                    && constant.getValue() != null
                    && constant.getType().equals(elementType)) {
                return Optional.of(new ElasticsearchRemotePredicate.Term(
                        column.predicateName(),
                        ElasticsearchRemotePredicateTranslator.getValue(elementType, constant.getValue())));
            }
        }
        return Optional.empty();
    }

    private static Optional<ElasticsearchRemotePredicate> translateAnyMatchIn(
            Call call,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (call.getArguments().size() != 2 || !isLambdaVariable(call.getArguments().get(0), lambdaVariable)) {
            return Optional.empty();
        }

        return translateConstantArray(call.getArguments().get(1), elementType)
                .map(values -> values.size() == 1
                        ? new ElasticsearchRemotePredicate.Term(column.predicateName(), values.getFirst())
                        : new ElasticsearchRemotePredicate.Terms(column.predicateName(), values));
    }

    private static Optional<ElasticsearchRemotePredicate> translateAnyMatchRange(
            Call call,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (!supportsExactRange(elementType) || call.getArguments().size() != 2) {
            return Optional.empty();
        }

        boolean variableOnLeft = isLambdaVariable(call.getArguments().get(0), lambdaVariable);
        boolean variableOnRight = isLambdaVariable(call.getArguments().get(1), lambdaVariable);
        if (variableOnLeft == variableOnRight) {
            return Optional.empty();
        }

        ConnectorExpression constantExpression = call.getArguments().get(variableOnLeft ? 1 : 0);
        if (!(constantExpression instanceof Constant constant)
                || constant.getValue() == null
                || !constant.getType().equals(elementType)) {
            return Optional.empty();
        }

        Object value = ElasticsearchRemotePredicateTranslator.getValue(elementType, constant.getValue());
        boolean lessThan = LESS_THAN_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName());
        boolean lessThanOrEqual = LESS_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName());
        boolean greaterThan = GREATER_THAN_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName());
        boolean inclusive = lessThanOrEqual || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName());

        boolean upperBound = variableOnLeft ? (lessThan || lessThanOrEqual) : (greaterThan || GREATER_THAN_OR_EQUAL_OPERATOR_FUNCTION_NAME.equals(call.getFunctionName()));
        ElasticsearchRemotePredicate.Bound bound = new ElasticsearchRemotePredicate.Bound(value, inclusive);
        return Optional.of(new ElasticsearchRemotePredicate.Range(
                column.predicateName(),
                upperBound ? Optional.empty() : Optional.of(bound),
                upperBound ? Optional.of(bound) : Optional.empty()));
    }

    private static Optional<ElasticsearchRemotePredicate> translateAnyMatchOr(
            Call call,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }

        List<ElasticsearchRemotePredicate> predicates = new ArrayList<>(call.getArguments().size());
        for (ConnectorExpression argument : call.getArguments()) {
            Optional<ElasticsearchRemotePredicate> translated = translateAnyMatchBody(argument, lambdaVariable, column, elementType);
            if (translated.isEmpty()) {
                return Optional.empty();
            }
            predicates.add(translated.orElseThrow());
        }
        if (predicates.size() == 1) {
            return Optional.of(predicates.getFirst());
        }
        return Optional.of(new ElasticsearchRemotePredicate.Or(predicates));
    }

    private static Optional<ElasticsearchRemotePredicate> translateAnyMatchAnd(
            Call call,
            Variable lambdaVariable,
            ElasticsearchColumnHandle column,
            Type elementType)
    {
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }

        Optional<ElasticsearchRemotePredicate.Bound> lower = Optional.empty();
        Optional<ElasticsearchRemotePredicate.Bound> upper = Optional.empty();
        for (ConnectorExpression argument : call.getArguments()) {
            Optional<ElasticsearchRemotePredicate> translated = translateAnyMatchBody(argument, lambdaVariable, column, elementType);
            if (translated.isEmpty() || !(translated.orElseThrow() instanceof ElasticsearchRemotePredicate.Range range)) {
                return Optional.empty();
            }
            if (range.lower().isPresent()) {
                if (lower.isPresent()) {
                    return Optional.empty();
                }
                lower = range.lower();
            }
            if (range.upper().isPresent()) {
                if (upper.isPresent()) {
                    return Optional.empty();
                }
                upper = range.upper();
            }
        }
        if (lower.isEmpty() && upper.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ElasticsearchRemotePredicate.Range(column.predicateName(), lower, upper));
    }

    static Optional<List<Object>> translateConstantArray(ConnectorExpression expression, Type elementType)
    {
        if (expression instanceof Constant constant
                && constant.getType() instanceof ArrayType constantArrayType
                && constantArrayType.getElementType().equals(elementType)
                && constant.getValue() instanceof Block values) {
            if (values.getPositionCount() == 0) {
                return Optional.empty();
            }
            List<Object> translatedValues = new ArrayList<>(values.getPositionCount());
            for (int position = 0; position < values.getPositionCount(); position++) {
                if (values.isNull(position)) {
                    return Optional.empty();
                }
                translatedValues.add(ElasticsearchRemotePredicateTranslator.getValue(
                        elementType,
                        readNativeValue(elementType, values, position)));
            }
            return Optional.of(translatedValues);
        }

        if (expression instanceof Call arrayConstructor
                && ARRAY_CONSTRUCTOR_FUNCTION_NAME.equals(arrayConstructor.getFunctionName())
                && !arrayConstructor.getArguments().isEmpty()) {
            List<Object> translatedValues = new ArrayList<>(arrayConstructor.getArguments().size());
            for (ConnectorExpression argument : arrayConstructor.getArguments()) {
                if (!(argument instanceof Constant constant)
                        || constant.getValue() == null
                        || !constant.getType().equals(elementType)) {
                    return Optional.empty();
                }
                translatedValues.add(ElasticsearchRemotePredicateTranslator.getValue(elementType, constant.getValue()));
            }
            return Optional.of(translatedValues);
        }
        return Optional.empty();
    }

    private static boolean isLambdaVariable(ConnectorExpression expression, Variable lambdaVariable)
    {
        return expression instanceof Variable variable && variable.equals(lambdaVariable);
    }

    private static boolean supportsExactRange(Type elementType)
    {
        return elementType.equals(TINYINT)
                || elementType.equals(SMALLINT)
                || elementType.equals(INTEGER)
                || elementType.equals(BIGINT)
                || elementType.equals(REAL)
                || elementType.equals(DOUBLE)
                || elementType.equals(TIMESTAMP_MILLIS);
    }

    private static ElasticsearchColumnHandle column(Map<String, ColumnHandle> assignments, Variable variable)
    {
        ColumnHandle column = assignments.get(variable.getName());
        return column instanceof ElasticsearchColumnHandle elasticsearchColumn ? elasticsearchColumn : null;
    }

    private static Optional<Type> exactArrayElementType(ElasticsearchColumnHandle column)
    {
        Optional<Type> elementType = arrayElementType(column);
        if (elementType.isEmpty()) {
            return Optional.empty();
        }

        if (column.elasticsearchType() instanceof PrimitiveType primitiveType
                && primitiveType.name().equalsIgnoreCase("text")
                && primitiveType.keyword().isEmpty()) {
            return Optional.empty();
        }
        return elementType;
    }

    private static Optional<Type> arrayElementType(ElasticsearchColumnHandle column)
    {
        if (column == null || !column.sourceValueSemanticsExact() || !(column.type() instanceof ArrayType arrayType)) {
            return Optional.empty();
        }

        Type elementType = arrayType.getElementType();
        if (elementType.equals(TIMESTAMP_MILLIS)) {
            return column.elasticsearchType() instanceof DateTimeType ? Optional.of(elementType) : Optional.empty();
        }
        if (!(column.elasticsearchType() instanceof PrimitiveType)) {
            return Optional.empty();
        }

        boolean supportedElementType = elementType.equals(TINYINT)
                || elementType.equals(SMALLINT)
                || elementType.equals(INTEGER)
                || elementType.equals(BIGINT)
                || elementType.equals(REAL)
                || elementType.equals(DOUBLE)
                || elementType.equals(BOOLEAN)
                || elementType instanceof VarcharType
                || elementType.getBaseName().equalsIgnoreCase("ipaddress");
        return supportedElementType ? Optional.of(elementType) : Optional.empty();
    }

    private static boolean isAnalyzedTextArray(ElasticsearchColumnHandle column)
    {
        return column != null
                && column.predicateMappingSafe()
                && !column.supportsPredicates()
                && column.type() instanceof ArrayType arrayType
                && arrayType.getElementType() instanceof VarcharType
                && column.elasticsearchType() instanceof PrimitiveType primitiveType
                && primitiveType.name().equalsIgnoreCase("text")
                && primitiveType.keyword().isEmpty();
    }
}
