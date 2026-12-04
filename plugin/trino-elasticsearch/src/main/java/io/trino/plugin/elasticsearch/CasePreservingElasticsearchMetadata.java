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

import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import io.airlift.slice.Slice;
import io.trino.plugin.base.expression.ConnectorExpressions;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.Constraint;
import io.trino.spi.connector.ConstraintApplicationResult;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.type.TypeManager;
import io.trino.spi.type.VarcharType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.trino.plugin.elasticsearch.ElasticsearchSessionProperties.getFullTextPushdownMode;

/**
 * Exposes Trino-normalized column identifiers while preserving the original Elasticsearch field path in the
 * {@link ElasticsearchColumnHandle}. Trino clients can therefore use the lowercase column names returned by metadata,
 * while every Elasticsearch request continues to target the case-sensitive remote field name stored in the handle.
 */
public class CasePreservingElasticsearchMetadata
        extends ElasticsearchMetadata
{
    private static final FunctionName REGEXP_LIKE_FUNCTION_NAME = new FunctionName("regexp_like");

    @Inject
    public CasePreservingElasticsearchMetadata(TypeManager typeManager, ElasticsearchClient client, ElasticsearchConfig config)
    {
        super(typeManager, client, config);
    }

    @Override
    public Map<String, ColumnHandle> getColumnHandles(ConnectorSession session, ConnectorTableHandle tableHandle)
    {
        return normalizeColumnHandles(super.getColumnHandles(session, tableHandle));
    }

    /**
     * Adds aggressive regexp_like pushdown on top of the correctness-oriented base metadata implementation.
     * <p>
     * DISABLED leaves regexp_like to Trino. SAFE only installs a proven full-value pre-filter and retains the Trino
     * residual. UNSAFE accepts Lucene/Joni semantic differences, installs the translated Elasticsearch regexp as the
     * authoritative predicate, and removes the residual expression.
     */
    @Override
    public Optional<ConstraintApplicationResult<ConnectorTableHandle>> applyFilter(ConnectorSession session, ConnectorTableHandle table, Constraint constraint)
    {
        Optional<ConstraintApplicationResult<ConnectorTableHandle>> baseResult = super.applyFilter(session, table, constraint);
        FullTextPushdownMode mode = getFullTextPushdownMode(session);
        if (mode == FullTextPushdownMode.DISABLED) {
            return baseResult;
        }

        ElasticsearchTableHandle pushedHandle = (ElasticsearchTableHandle) baseResult
                .map(ConstraintApplicationResult::getHandle)
                .orElse(table);
        ConnectorExpression remainingExpression = baseResult
                .flatMap(ConstraintApplicationResult::getRemainingExpression)
                .orElse(constraint.getExpression());
        TupleDomain<ColumnHandle> remainingFilter = baseResult
                .map(ConstraintApplicationResult::getRemainingFilter)
                .orElse(constraint.getSummary());
        boolean precalculateStatistics = baseResult
                .map(ConstraintApplicationResult::isPrecalculateStatistics)
                .orElse(false);

        Map<String, String> regexes = new HashMap<>(pushedHandle.regexes());
        List<ConnectorExpression> notHandled = new ArrayList<>();
        boolean changed = false;

        for (ConnectorExpression expression : ConnectorExpressions.extractConjuncts(remainingExpression)) {
            Optional<RegexpPushdown> pushdown = regexpPushdown(expression, constraint);
            if (pushdown.isEmpty()) {
                notHandled.add(expression);
                continue;
            }

            RegexpPushdown candidate = pushdown.orElseThrow();
            if (mode == FullTextPushdownMode.SAFE
                    && (!candidate.column().supportsPredicates() || !candidate.translation().quality().safeForPrefilter())) {
                notHandled.add(expression);
                continue;
            }

            String field = candidate.column().predicateName();
            String regexp = candidate.translation().pattern();
            String existingRegexp = regexes.get(field);
            if (existingRegexp != null) {
                // The table handle currently stores one regexp per field. An identical predicate is already pushed;
                // otherwise keep this conjunct in Trino rather than silently replacing the previous condition.
                if (existingRegexp.equals(regexp) && mode == FullTextPushdownMode.UNSAFE) {
                    changed = true;
                    continue;
                }
                notHandled.add(expression);
                continue;
            }
            if (pushedHandle.prefixes().containsKey(field) || pushedHandle.matchPhrasePrefixes().containsKey(field)) {
                notHandled.add(expression);
                continue;
            }

            regexes.put(field, regexp);
            changed = true;
            if (mode == FullTextPushdownMode.SAFE) {
                // SAFE uses Elasticsearch only as a candidate pre-filter. Trino remains authoritative.
                notHandled.add(expression);
            }
        }

        if (!changed) {
            return baseResult;
        }

        ElasticsearchTableHandle newHandle = pushedHandle;
        if (!pushedHandle.regexes().equals(regexes)) {
            newHandle = new ElasticsearchTableHandle(
                    pushedHandle.type(),
                    pushedHandle.schema(),
                    pushedHandle.index(),
                    pushedHandle.constraint(),
                    regexes,
                    pushedHandle.prefixes(),
                    pushedHandle.matchPhrasePrefixes(),
                    pushedHandle.query(),
                    pushedHandle.limit(),
                    pushedHandle.sortOrder(),
                    pushedHandle.columns(),
                    pushedHandle.aggregation());
        }

        return Optional.of(new ConstraintApplicationResult<>(
                newHandle,
                remainingFilter,
                ConnectorExpressions.and(notHandled),
                precalculateStatistics));
    }

    private static Optional<RegexpPushdown> regexpPushdown(ConnectorExpression expression, Constraint constraint)
    {
        if (!(expression instanceof Call call) || !REGEXP_LIKE_FUNCTION_NAME.equals(call.getFunctionName())) {
            return Optional.empty();
        }

        List<ConnectorExpression> arguments = call.getArguments();
        if (arguments.size() != 2
                || !(arguments.get(0) instanceof Variable variable)
                || !(arguments.get(1) instanceof Constant constant)
                || !(constant.getValue() instanceof Slice regexp)) {
            return Optional.empty();
        }

        ElasticsearchColumnHandle column = (ElasticsearchColumnHandle) constraint.getAssignments().get(variable.getName());
        if (column == null || !column.predicateMappingSafe() || !(column.type() instanceof VarcharType)) {
            return Optional.empty();
        }

        return ElasticsearchRegexpTranslator.translateRegexpLike(regexp.toStringUtf8())
                .map(translation -> new RegexpPushdown(column, translation));
    }

    static Map<String, ColumnHandle> normalizeColumnHandles(Map<String, ColumnHandle> handles)
    {
        ImmutableMap.Builder<String, ColumnHandle> normalized = ImmutableMap.builder();
        handles.values().stream()
                .map(ElasticsearchColumnHandle.class::cast)
                .forEach(handle -> normalized.put(handle.logicalName(), handle));
        return normalized.buildOrThrow();
    }

    private record RegexpPushdown(ElasticsearchColumnHandle column, ElasticsearchRegexpTranslator.Translation translation) {}
}
