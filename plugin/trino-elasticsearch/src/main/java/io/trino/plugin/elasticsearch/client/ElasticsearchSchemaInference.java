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

package io.trino.plugin.elasticsearch.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import io.trino.plugin.elasticsearch.client.IndexMetadata.Field;
import io.trino.plugin.elasticsearch.client.IndexMetadata.InferredMapping;
import io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode.DOC_VALUES;
import static io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode.DOC_VALUES_IGNORE_MALFORMED;
import static io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode.MAPPED_SOURCE;
import static io.trino.plugin.elasticsearch.client.IndexMetadata.InferredScalarMode.SOURCE;

final class ElasticsearchSchemaInference
{
    private static final int MAX_SAMPLE_BATCH_SIZE = 16;

    private ElasticsearchSchemaInference() {}

    record ExplicitMetadata(ObjectNode validMeta, List<String> invalidPaths) {}

    static boolean needsInference(JsonNode mappings)
    {
        return needsInference(mappings, sanitizeExplicitMetadata(mappings).validMeta());
    }

    static boolean needsInference(JsonNode mappings, JsonNode validMeta)
    {
        JsonNode properties = mappings.path("properties");
        return properties.isObject() && objectNeedsInference(properties, validMeta);
    }

    static ExplicitMetadata sanitizeExplicitMetadata(JsonNode mappings)
    {
        JsonNode properties = mappings.path("properties");
        JsonNode metadata = mappings.path("_meta");
        ObjectNode validMeta = instance.objectNode();
        if (!properties.isObject() || !metadata.isObject()) {
            return new ExplicitMetadata(validMeta, List.of());
        }
        String metaKey = "trino";
        JsonNode candidate = metadata.path("trino");
        if (candidate.isMissingNode() || candidate.isNull()) {
            metaKey = "presto";
            candidate = metadata.path("presto");
        }
        if (candidate.isMissingNode() || candidate.isNull()) {
            return new ExplicitMetadata(validMeta, List.of());
        }
        List<String> invalidPaths = new ArrayList<>();
        if (!candidate.isObject() || candidate.isEmpty()) {
            invalidPaths.add("_meta." + metaKey);
            return new ExplicitMetadata(validMeta, List.copyOf(invalidPaths));
        }
        for (Map.Entry<String, JsonNode> entry : candidate.properties()) {
            String name = entry.getKey();
            if (name.isEmpty()) {
                invalidPaths.add("\"\"");
                continue;
            }
            if (!properties.has(name)) {
                invalidPaths.add(name);
                continue;
            }
            sanitizeFieldMetadata(name, entry.getValue(), properties.get(name), invalidPaths)
                    .ifPresent(sanitized -> validMeta.set(name, sanitized));
        }
        return new ExplicitMetadata(validMeta, List.copyOf(invalidPaths));
    }

    static boolean hasExplicitOwnDirective(JsonNode metaNode)
    {
        return metaNode != null
                && metaNode.isObject()
                && (metaNode.path("isArray").isBoolean() || metaNode.path("asRawJson").isBoolean());
    }

    private static boolean objectNeedsInference(JsonNode properties, JsonNode validMeta)
    {
        for (Map.Entry<String, JsonNode> entry : properties.properties()) {
            String name = entry.getKey();
            JsonNode definition = entry.getValue();
            JsonNode fieldMeta = validMeta.path(name);
            if (fieldMeta.path("asRawJson").asBoolean(false)) {
                continue;
            }
            if (!hasExplicitOwnDirective(fieldMeta)) {
                return true;
            }
            String fieldType = "object";
            if (definition.has("type")) {
                fieldType = definition.get("type").asText();
            }
            if ((fieldType.equals("object") || fieldType.equals("nested")) && definition.path("properties").isObject()) {
                if (objectNeedsInference(definition.path("properties"), fieldMeta)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Optional<ObjectNode> sanitizeFieldMetadata(String path, JsonNode fieldMeta, JsonNode fieldDefinition, List<String> invalidPaths)
    {
        if (!fieldMeta.isObject() || fieldMeta.isEmpty()) {
            invalidPaths.add(path);
            return Optional.empty();
        }
        String fieldType = "object";
        if (fieldDefinition.has("type")) {
            fieldType = fieldDefinition.get("type").asText();
        }
        boolean isObjectField = fieldType.equals("object") || fieldType.equals("nested");
        if (!isObjectField) {
            ObjectNode sanitized = instance.objectNode();
            for (Map.Entry<String, JsonNode> entry : fieldMeta.properties()) {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if ((!key.equals("isArray") && !key.equals("asRawJson")) || !value.isBoolean()) {
                    invalidPaths.add(path);
                    return Optional.empty();
                }
                sanitized.set(key, value);
            }
            return Optional.of(sanitized);
        }

        JsonNode childProperties = fieldDefinition.path("properties");
        Boolean ownIsArray = null;
        Boolean ownAsRawJson = null;
        boolean ownInvalid = false;
        ObjectNode children = instance.objectNode();

        for (Map.Entry<String, JsonNode> entry : fieldMeta.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (key.isEmpty()) {
                invalidPaths.add(path + ".\"\"");
                continue;
            }
            if (key.equals("isArray")) {
                if (value.isBoolean()) {
                    ownIsArray = value.booleanValue();
                }
                else if (childProperties.isObject() && childProperties.has("isArray")) {
                    sanitizeFieldMetadata(path + ".isArray", value, childProperties.get("isArray"), invalidPaths)
                            .ifPresent(sanitized -> children.set("isArray", sanitized));
                }
                else {
                    ownInvalid = true;
                    invalidPaths.add(path + ".isArray");
                }
                continue;
            }
            if (key.equals("asRawJson")) {
                if (value.isBoolean()) {
                    ownAsRawJson = value.booleanValue();
                }
                else if (childProperties.isObject() && childProperties.has("asRawJson")) {
                    sanitizeFieldMetadata(path + ".asRawJson", value, childProperties.get("asRawJson"), invalidPaths)
                            .ifPresent(sanitized -> children.set("asRawJson", sanitized));
                }
                else {
                    ownInvalid = true;
                    invalidPaths.add(path + ".asRawJson");
                }
                continue;
            }
            if (childProperties.isObject() && childProperties.has(key)) {
                sanitizeFieldMetadata(path + "." + key, value, childProperties.get(key), invalidPaths)
                        .ifPresent(sanitized -> children.set(key, sanitized));
            }
            else {
                invalidPaths.add(path + "." + key);
            }
        }

        ObjectNode result = instance.objectNode();
        if (!ownInvalid) {
            if (ownIsArray != null) {
                result.put("isArray", ownIsArray);
            }
            if (ownAsRawJson != null) {
                result.put("asRawJson", ownAsRawJson);
            }
        }
        result.setAll(children);
        if (result.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(result);
    }

    // A query per missing path avoids drawing the same three documents for unrelated sparse fields.
    static ObjectType infer(ObjectType schema, JsonNode index, List<Sample> initialSamples, Function<List<ObjectNode>, List<Sample>> search)
    {
        return infer(schema, index, instance.objectNode(), initialSamples, search);
    }

    static ObjectType infer(ObjectType schema, JsonNode index, JsonNode validMeta, List<Sample> initialSamples, Function<List<ObjectNode>, List<Sample>> search)
    {
        JsonNode mappings = index.path("mappings");
        JsonNode properties = mappings.path("properties");
        JsonNode settings = index.path("settings");
        boolean ignoreMalformed = settings.path("index.mapping.ignore_malformed").asBoolean(false);
        boolean boundedKeywords = settings.has("index.mapping.ignore_above");
        Set<String> copyTargets = new HashSet<>();
        ElasticsearchQueryShapeMapping.collectCopyTargets(properties, copyTargets);
        List<SampleField> fields = schema.fields().stream()
                .map(field -> new SampleField(
                        field,
                        properties.path(field.name()),
                        validMeta.path(field.name()),
                        "",
                        List.of(),
                        copyTargets,
                        mappings.path("runtime"),
                        boundedKeywords,
                        ignoreMalformed))
                .toList();
        Set<String> sampledIds = new HashSet<>();
        observe(fields, sampledIds, initialSamples);
        ImmutableList.Builder<SampleField> missing = ImmutableList.builder();
        fields.forEach(field -> field.collectMissing(missing));
        for (List<SampleField> batch : Lists.partition(missing.build(), MAX_SAMPLE_BATCH_SIZE)) {
            List<ObjectNode> queries = batch.stream()
                    .filter(field -> !field.hasValueSample())
                    .map(SampleField::existsQuery)
                    .toList();
            if (!queries.isEmpty()) {
                observe(fields, sampledIds, search.apply(queries));
            }
        }
        return new ObjectType(fields.stream().map(field -> field.resolve(true)).toList());
    }

    static ObjectType merge(List<ObjectType> schemas)
    {
        Map<String, List<Field>> fields = new LinkedHashMap<>();
        for (ObjectType schema : schemas) {
            for (Field field : schema.fields()) {
                fields.computeIfAbsent(field.name(), _ -> new ArrayList<>()).add(field);
            }
        }
        return new ObjectType(fields.values().stream().map(ElasticsearchSchemaInference::mergeField).toList());
    }

    private static Field mergeField(List<Field> fields)
    {
        Field first = fields.getFirst();
        if (fields.stream().allMatch(first::equals)) {
            return first;
        }
        if (fields.stream().allMatch(field -> field.inferredMapping().isEmpty())) {
            return mergeExplicitField(fields);
        }

        Set<String> observedTypes = new TreeSet<>();
        for (Field field : fields) {
            field.inferredMapping().ifPresent(mapping -> observedTypes.addAll(mapping.observedTypes()));
            if (field.inferredMapping().isEmpty() && field.type() instanceof PrimitiveType primitive) {
                observedTypes.add(switch (primitive.name()) {
                    case "long", "byte", "short", "integer" -> "INTEGER";
                    case "double", "float", "half_float" -> "REAL";
                    case "text", "keyword" -> "STRING";
                    case "boolean" -> "BOOLEAN";
                    default -> primitive.name();
                });
            }
        }

        int depth = arrayDepth(first);
        InferredScalarMode mode = first.inferredMapping().map(InferredMapping::scalarMode).orElse(SOURCE);
        boolean allTextMappedSource = depth == 0
                && mode == MAPPED_SOURCE
                && !observedTypes.isEmpty()
                && observedTypes.stream().allMatch(ElasticsearchSchemaInference::isTextSourceScalar)
                && fields.stream().allMatch(field -> !field.asRawJson()
                && arrayDepth(field) == 0
                && isAnalyzedTextOnly(field.type())
                && field.inferredMapping().map(InferredMapping::scalarMode).orElse(SOURCE) == MAPPED_SOURCE);
        if (allTextMappedSource) {
            return resolved(first, first.type(), depth, Optional.empty(), observedTypes, false, MAPPED_SOURCE);
        }
        if (observedTypes.size() > 2 || fields.stream().anyMatch(field -> field.asRawJson() || arrayDepth(field) != depth)) {
            return raw(first, observedTypes);
        }
        if (fields.stream().allMatch(field -> field.type() instanceof ObjectType)) {
            ObjectType children = merge(fields.stream().map(field -> (ObjectType) field.type()).toList());
            return resolved(first, children, depth, Optional.empty(), observedTypes);
        }
        if (mode != SOURCE && fields.stream().allMatch(field -> field.type().equals(first.type())
                && field.inferredMapping().map(InferredMapping::scalarMode).orElse(SOURCE) == mode)) {
            return resolved(first, first.type(), depth, Optional.empty(), observedTypes, false, mode);
        }
        if (observedTypes.size() == 2 && observedTypes.contains("STRING") &&
                (observedTypes.contains("INTEGER") || observedTypes.contains("REAL") || observedTypes.contains("BOOLEAN")) &&
                fields.stream().allMatch(field -> field.type() instanceof PrimitiveType)) {
            return resolved(first, first.type(), depth, Optional.of("keyword"), observedTypes);
        }
        if (observedTypes.equals(Set.of("INTEGER", "REAL")) &&
                fields.stream().allMatch(field -> field.inferredMapping().map(InferredMapping::integersFitDouble).orElse(false))) {
            return resolved(first, first.type(), depth, Optional.of("double"), observedTypes, true);
        }
        if (fields.stream().allMatch(field -> field.type().equals(first.type()) && inferredPrimitive(field).equals(inferredPrimitive(first)))) {
            return resolved(first, first.type(), depth, inferredPrimitive(first), observedTypes);
        }
        return raw(first, observedTypes);
    }

    private static Field mergeExplicitField(List<Field> fields)
    {
        Field first = fields.getFirst();
        if (fields.stream().anyMatch(field -> field.asRawJson() || field.isArray() != first.isArray())) {
            return explicitRaw(first);
        }
        if (fields.stream().allMatch(field -> field.type() instanceof ObjectType)) {
            ObjectType children = merge(fields.stream().map(field -> (ObjectType) field.type()).toList());
            return new Field(false, first.isArray(), first.name(), children);
        }
        if (first.type() instanceof PrimitiveType firstPrimitive
                && fields.stream().allMatch(field -> field.type() instanceof PrimitiveType primitive && primitive.name().equals(firstPrimitive.name()))) {
            Optional<String> keyword = fields.stream()
                    .map(field -> ((PrimitiveType) field.type()).keyword())
                    .allMatch(firstPrimitive.keyword()::equals)
                    ? firstPrimitive.keyword()
                    : Optional.empty();
            boolean aggregatable = fields.stream().allMatch(field -> ((PrimitiveType) field.type()).aggregatable());
            boolean sourceExact = fields.stream().allMatch(field -> ((PrimitiveType) field.type()).sourceValueSemanticsExact());
            boolean indexed = fields.stream().allMatch(field -> ((PrimitiveType) field.type()).indexed());
            return new Field(false, first.isArray(), first.name(), new PrimitiveType(firstPrimitive.name(), keyword, aggregatable, sourceExact, indexed, !indexed && fields.stream().allMatch(field -> ((PrimitiveType) field.type()).supportsPatternQueries())));
        }
        if (first.type() instanceof IndexMetadata.DateTimeType firstDate
                && fields.stream().allMatch(field -> field.type() instanceof IndexMetadata.DateTimeType date && date.formats().equals(firstDate.formats()))) {
            boolean aggregatable = fields.stream().allMatch(field -> ((IndexMetadata.DateTimeType) field.type()).aggregatable());
            boolean sourceExact = fields.stream().allMatch(field -> ((IndexMetadata.DateTimeType) field.type()).sourceValueSemanticsExact());
            return new Field(false, first.isArray(), first.name(), new IndexMetadata.DateTimeType(firstDate.formats(), aggregatable, sourceExact));
        }
        if (first.type() instanceof IndexMetadata.ScaledFloatType firstScaled
                && fields.stream().allMatch(field -> field.type() instanceof IndexMetadata.ScaledFloatType scaled && Double.compare(scaled.scale(), firstScaled.scale()) == 0)) {
            boolean aggregatable = fields.stream().allMatch(field -> ((IndexMetadata.ScaledFloatType) field.type()).aggregatable());
            boolean sourceExact = fields.stream().allMatch(field -> ((IndexMetadata.ScaledFloatType) field.type()).sourceValueSemanticsExact());
            return new Field(false, first.isArray(), first.name(), new IndexMetadata.ScaledFloatType(firstScaled.scale(), aggregatable, sourceExact));
        }
        return explicitRaw(first);
    }

    private static Field explicitRaw(Field field)
    {
        return new Field(true, false, field.name(), field.type(), false, false);
    }

    private static Optional<String> inferredPrimitive(Field field)
    {
        return field.inferredMapping().flatMap(InferredMapping::primitiveType);
    }

    private static int arrayDepth(Field field)
    {
        return field.inferredMapping().map(InferredMapping::arrayDepth).orElse(field.isArray() ? 1 : 0);
    }

    private static void observe(List<SampleField> fields, Set<String> sampledIds, List<Sample> documents)
    {
        for (Sample sample : documents) {
            if (sampledIds.add(sample.id())) {
                fields.forEach(field -> field.observe(fieldValue(sample.source(), field.field.name()), 0));
            }
        }
    }

    private static JsonNode fieldValue(JsonNode object, String name)
    {
        JsonNode value = object.path(name);
        if (!value.isMissingNode() && !value.isNull()) {
            return value;
        }
        // Match the scan decoder's handling of literal dotted names.
        String prefix = name + ".";
        ObjectNode children = instance.objectNode();
        object.properties().forEach(entry -> {
            if (entry.getKey().startsWith(prefix)) {
                children.set(entry.getKey().substring(prefix.length()), entry.getValue());
            }
        });
        return children.isEmpty() ? value : children;
    }

    private static Field raw(Field field, Set<String> observedTypes)
    {
        return new Field(true, false, field.name(), field.type(), false, false, Optional.of(new InferredMapping(0, Optional.empty(), observedTypes, false)));
    }

    private static Field resolved(Field field, IndexMetadata.Type type, int depth, Optional<String> primitive, Set<String> observedTypes)
    {
        return resolved(field, type, depth, primitive, observedTypes, false);
    }

    private static Field resolved(Field field, IndexMetadata.Type type, int depth, Optional<String> primitive, Set<String> observedTypes, boolean integersFitDouble)
    {
        return resolved(field, type, depth, primitive, observedTypes, integersFitDouble, SOURCE);
    }

    private static Field resolved(Field field, IndexMetadata.Type type, int depth, Optional<String> primitive, Set<String> observedTypes, boolean integersFitDouble, InferredScalarMode scalarMode)
    {
        return new Field(false, depth > 0, field.name(), type, false, false, Optional.of(new InferredMapping(depth, primitive, observedTypes, integersFitDouble, scalarMode)));
    }

    record Sample(String id, JsonNode source) {}

    private static final class SampleField
    {
        private final Field field;
        private final String path;
        private final List<String> nestedPaths;
        private final List<SampleField> children;
        private final boolean selfExplicit;
        private final boolean rawExplicit;
        private final boolean subtreeExplicit;
        private final boolean queryable;
        private final InferredScalarMode scalarMode;
        private final boolean keywordDocValues;
        private final Set<Integer> leafDepths = new HashSet<>();
        private final Set<String> observedTypes = new TreeSet<>();
        private int minimumArrayDepth;
        private boolean integersFitLong = true;
        private boolean integersFitDouble = true;
        private boolean valuesFitMapping = true;

        SampleField(
                Field field,
                JsonNode definition,
                JsonNode fieldMeta,
                String parent,
                List<String> parents,
                Set<String> copyTargets,
                JsonNode runtime,
                boolean boundedKeywords,
                boolean ignoreMalformedDefault)
        {
            this.field = field;
            this.selfExplicit = hasExplicitOwnDirective(fieldMeta);
            this.rawExplicit = selfExplicit && field.asRawJson();
            path = parent.isEmpty() ? field.name() : parent + "." + field.name();
            boolean useMapping = !copyTargets.contains(path)
                    && !runtime.has(path)
                    && !(boundedKeywords && definition.path("type").asText().equals("keyword"));
            scalarMode = useMapping ? scalarMode(field, definition, ignoreMalformedDefault) : SOURCE;
            keywordDocValues = scalarMode == MAPPED_SOURCE
                    && field.type() instanceof PrimitiveType primitive && primitive.name().equals("keyword")
                    && definition.path("doc_values").asBoolean(true) && !definition.has("ignore_above")
                    && !definition.has("normalizer");
            queryable = definition.path("enabled").asBoolean(true)
                    && (definition.path("index").asBoolean(true) || definition.path("doc_values").asBoolean(true));
            nestedPaths = definition.path("type").asText().equals("nested")
                    ? ImmutableList.<String>builder().addAll(parents).add(path).build()
                    : parents;
            if (!rawExplicit && field.type() instanceof ObjectType object) {
                children = object.fields().stream()
                        .map(child -> new SampleField(
                                child,
                                definition.path("properties").path(child.name()),
                                fieldMeta.path(child.name()),
                                path,
                                nestedPaths,
                                copyTargets,
                                runtime,
                                boundedKeywords,
                                ignoreMalformedDefault))
                        .toList();
            }
            else {
                children = List.of();
            }
            subtreeExplicit = rawExplicit || (selfExplicit && children.stream().allMatch(child -> child.subtreeExplicit));
        }

        void observe(JsonNode value, int depth)
        {
            if (subtreeExplicit || value.isNull() || value.isMissingNode()) {
                return;
            }
            if (value.isArray()) {
                minimumArrayDepth = Math.max(minimumArrayDepth, depth + 1);
                value.forEach(element -> observe(element, depth + 1));
                return;
            }

            leafDepths.add(depth);
            observedTypes.add(value.isIntegralNumber() ? "INTEGER" : value.isFloatingPointNumber() ? "REAL" : value.getNodeType().name());
            if (value.isIntegralNumber()) {
                integersFitLong &= value.canConvertToLong();
                double doubleValue = value.doubleValue();
                integersFitDouble &= Double.isFinite(doubleValue) && new BigDecimal(doubleValue).compareTo(value.decimalValue()) == 0;
            }
            if (field.type() instanceof PrimitiveType primitive) {
                valuesFitMapping &= fitsMappedPrimitive(primitive.name(), value);
            }
            else if (field.type() instanceof IndexMetadata.ScaledFloatType) {
                valuesFitMapping &= value.isNumber() && Double.isFinite(value.doubleValue());
            }
            else if (field.type() instanceof IndexMetadata.DateTimeType) {
                valuesFitMapping &= value.isTextual() || (value.isIntegralNumber() && value.canConvertToLong());
            }
            if (value.isObject()) {
                children.forEach(child -> child.observe(fieldValue(value, child.field.name()), 0));
            }
        }

        void collectMissing(ImmutableList.Builder<SampleField> missing)
        {
            if (subtreeExplicit) {
                return;
            }
            if (!selfExplicit && !hasValueSample() && children.isEmpty() && queryable) {
                missing.add(this);
                return;
            }
            if (!selfExplicit && !hasValueSample() && !children.isEmpty() && children.stream().allMatch(child -> child.subtreeExplicit)) {
                firstQueryableDescendant().ifPresent(missing::add);
                return;
            }
            children.forEach(child -> child.collectMissing(missing));
        }

        private Optional<SampleField> firstQueryableDescendant()
        {
            for (SampleField child : children) {
                if (child.children.isEmpty() && child.queryable) {
                    return Optional.of(child);
                }
                Optional<SampleField> nested = child.firstQueryableDescendant();
                if (nested.isPresent()) {
                    return nested;
                }
            }
            return Optional.empty();
        }

        boolean hasValueSample()
        {
            return !leafDepths.isEmpty();
        }

        ObjectNode existsQuery()
        {
            ObjectNode query = instance.objectNode();
            query.putObject("exists").put("field", path);
            for (String nestedPath : nestedPaths.reversed()) {
                ObjectNode outer = instance.objectNode();
                ObjectNode nested = outer.putObject("nested");
                nested.put("path", nestedPath);
                nested.put("score_mode", "none");
                nested.set("query", query);
                query = outer;
            }
            return query;
        }

        Field resolve(boolean canUseMapping)
        {
            if (rawExplicit) {
                return field;
            }
            if (selfExplicit) {
                if (field.type() instanceof ObjectType) {
                    if (children.isEmpty()) {
                        return field;
                    }
                    boolean childUseMapping = canUseMapping && !field.isArray() && nestedPaths.isEmpty();
                    return new Field(false, field.isArray(), field.name(), new ObjectType(children.stream().map(child -> child.resolve(childUseMapping)).toList()));
                }
                return field;
            }

            InferredScalarMode effectiveScalarMode = canUseMapping ? scalarMode : SOURCE;
            boolean effectiveKeywordDocValues = canUseMapping && keywordDocValues;
            int depth = leafDepths.stream().findFirst().orElse(minimumArrayDepth);
            if (!hasValueSample() && minimumArrayDepth == 0) {
                if (!(field.type() instanceof ObjectType) && queryable && effectiveScalarMode != SOURCE) {
                    InferredScalarMode resolvedMode = effectiveKeywordDocValues ? DOC_VALUES : effectiveScalarMode;
                    return resolved(field, field.type(), 0, Optional.empty(), Set.of(), true, resolvedMode);
                }
                return raw(field, observedTypes);
            }
            if (leafDepths.size() == 1 && depth == 0 && minimumArrayDepth == 0
                    && effectiveScalarMode == MAPPED_SOURCE
                    && isAnalyzedTextOnly(field.type())
                    && !observedTypes.isEmpty()
                    && observedTypes.stream().allMatch(ElasticsearchSchemaInference::isTextSourceScalar)) {
                return resolved(field, field.type(), 0, Optional.empty(), observedTypes, integersFitDouble, MAPPED_SOURCE);
            }
            if (leafDepths.size() > 1 || minimumArrayDepth > depth || observedTypes.size() > 2) {
                return raw(field, observedTypes);
            }

            if (field.type() instanceof ObjectType) {
                if (children.isEmpty() || (!observedTypes.isEmpty() && !observedTypes.equals(Set.of(JsonNodeType.OBJECT.name())))) {
                    return raw(field, observedTypes);
                }
                boolean childUseMapping = canUseMapping && depth == 0 && nestedPaths.isEmpty();
                return resolved(field, new ObjectType(children.stream().map(child -> child.resolve(childUseMapping)).toList()), depth, Optional.empty(), observedTypes);
            }

            if (observedTypes.contains(JsonNodeType.OBJECT.name())) {
                return raw(field, observedTypes);
            }

            if (depth == 0 && effectiveScalarMode != SOURCE && observedTypes.stream().allMatch(ElasticsearchSchemaInference::isScalarValue)) {
                if (effectiveScalarMode.usesDocValues() || observedTypes.equals(Set.of("STRING"))
                        || (field.type() instanceof PrimitiveType primitive && primitive.name().equals("boolean") && valuesFitMapping)) {
                    return resolved(field, field.type(), depth, Optional.empty(), observedTypes, integersFitDouble, effectiveScalarMode);
                }
                if (effectiveKeywordDocValues) {
                    return resolved(field, field.type(), depth, Optional.empty(), observedTypes, integersFitDouble, DOC_VALUES);
                }
            }
            if (field.type() instanceof PrimitiveType primitive && primitive.name().equals("boolean") && valuesFitMapping) {
                return resolved(field, field.type(), depth, Optional.empty(), observedTypes, integersFitDouble);
            }
            if (field.type() instanceof IndexMetadata.DateTimeType && supported(field.type()) && valuesFitMapping) {
                return resolved(field, field.type(), depth, Optional.empty(), observedTypes, integersFitDouble);
            }
            if (observedTypes.size() == 2) {
                if (observedTypes.contains("STRING") &&
                        (observedTypes.contains("INTEGER") || observedTypes.contains("REAL") || observedTypes.contains("BOOLEAN"))) {
                    return resolved(field, field.type(), depth, Optional.of("keyword"), observedTypes);
                }
                if (observedTypes.equals(Set.of("INTEGER", "REAL")) && integersFitDouble) {
                    return resolved(field, field.type(), depth, Optional.of("double"), observedTypes, true);
                }
                return raw(field, observedTypes);
            }
            if (valuesFitMapping && supported(field.type())) {
                return resolved(field, field.type(), depth, Optional.empty(), observedTypes, integersFitDouble);
            }
            if (!(field.type() instanceof PrimitiveType)) {
                return raw(field, observedTypes);
            }

            String inferred = switch (observedTypes.stream().findFirst().orElse("")) {
                case "STRING" -> "keyword";
                case "INTEGER" -> integersFitLong ? "long" : null;
                case "REAL" -> "double";
                case "BOOLEAN" -> "boolean";
                default -> null;
            };
            if (inferred == null) {
                return raw(field, observedTypes);
            }
            return resolved(field, field.type(), depth, Optional.of(inferred), observedTypes, integersFitDouble);
        }
    }

    private static boolean isScalarValue(String type)
    {
        return switch (type) {
            case "INTEGER", "REAL", "STRING", "BOOLEAN" -> true;
            default -> false;
        };
    }

    private static boolean isAnalyzedTextOnly(IndexMetadata.Type type)
    {
        return type instanceof PrimitiveType primitive && primitive.name().equals("text") && primitive.keyword().isEmpty();
    }

    private static boolean isTextSourceScalar(String type)
    {
        return switch (type) {
            case "INTEGER", "REAL", "STRING" -> true;
            default -> false;
        };
    }

    private static InferredScalarMode scalarMode(Field field, JsonNode definition, boolean ignoreMalformedDefault)
    {
        if (definition.has("null_value") || definition.has("script")) {
            return SOURCE;
        }
        if (field.type() instanceof PrimitiveType primitive && (primitive.name().equals("keyword") || primitive.name().equals("text"))) {
            return MAPPED_SOURCE;
        }
        if (!definition.path("doc_values").asBoolean(true)) {
            if (field.type() instanceof PrimitiveType primitive && primitive.name().equals("boolean") && !definition.path("ignore_malformed").asBoolean(ignoreMalformedDefault)) {
                return MAPPED_SOURCE;
            }
            return SOURCE;
        }
        boolean mappedScalar = switch (field.type()) {
            case PrimitiveType primitive -> switch (primitive.name()) {
                case "byte", "short", "integer", "long", "float", "half_float", "double", "boolean" -> true;
                default -> false;
            };
            case IndexMetadata.DateTimeType _, IndexMetadata.ScaledFloatType _ -> true;
            default -> false;
        };
        if (!mappedScalar) {
            return SOURCE;
        }
        return definition.path("ignore_malformed").asBoolean(ignoreMalformedDefault) ? DOC_VALUES_IGNORE_MALFORMED : DOC_VALUES;
    }

    private static boolean fitsMappedPrimitive(String type, JsonNode value)
    {
        return switch (type) {
            case "byte" -> value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= Byte.MIN_VALUE && value.intValue() <= Byte.MAX_VALUE;
            case "short" -> value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= Short.MIN_VALUE && value.intValue() <= Short.MAX_VALUE;
            case "integer" -> value.isIntegralNumber() && value.canConvertToInt();
            case "long" -> value.isIntegralNumber() && value.canConvertToLong();
            case "float", "double" -> value.isNumber();
            case "text", "keyword" -> value.isTextual();
            case "boolean" -> value.isBoolean() || (value.isTextual() && switch (value.textValue()) {
                case "", "true", "false" -> true;
                default -> false;
            });
            case "ip", "binary" -> value.isTextual();
            default -> false;
        };
    }

    private static boolean supported(IndexMetadata.Type type)
    {
        return switch (type) {
            case PrimitiveType primitive -> switch (primitive.name()) {
                case "byte", "short", "integer", "long", "float", "double", "text", "keyword", "boolean", "ip", "binary" -> true;
                default -> false;
            };
            case IndexMetadata.DateTimeType date -> date.formats().isEmpty();
            case IndexMetadata.ScaledFloatType _ -> true;
            default -> false;
        };
    }
}
