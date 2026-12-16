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

import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.airlift.json.JsonCodec.jsonCodec;
import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchQueryShapeMapping
{
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final IndexMetadata.ObjectType SCHEMA = new IndexMetadata.ObjectType(List.of(
            new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("long"))));

    @Test
    void testMappingOptionsAndDefaults()
            throws Exception
    {
        assertThat(eligible("{\"type\":\"long\"}", "{}", "")).isTrue();
        for (String option : List.of("\"doc_values\":false", "\"script\":{}", "\"null_value\":0", "\"ignore_malformed\":true")) {
            assertThat(eligible("{\"type\":\"long\"," + option + "}", "{}", "")).isFalse();
        }
        assertThat(eligible("{\"type\":\"long\"}", "{\"index.mapping.ignore_malformed\":\"true\"}", "")).isFalse();
        assertThat(eligible("{\"type\":\"long\",\"ignore_malformed\":false}", "{\"index.mapping.ignore_malformed\":\"true\"}", "")).isTrue();
        assertThat(eligible("{\"type\":\"keyword\",\"ignore_above\":3}", "{}", "")).isFalse();
    }

    @Test
    void testIndexLevelIgnoreAboveDisablesKeywordPushdown()
            throws Exception
    {
        var schema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("keyword"))));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{"index.mapping.ignore_above":"2"},"mappings":{"_meta":{"trino":{"value":{"isArray":false}}},"properties":{"value":{"type":"keyword"}}}}}
                """);
        var field = ElasticsearchQueryShapeMapping.apply(schema, indices).fields().getFirst();
        assertThat(field.predicateMappingSafe()).isFalse();
        assertThat(field.supportsQueryShapes()).isFalse();
        assertThat(eligible("{\"type\":\"long\"}", "{\"index.mapping.ignore_above\":\"2\"}", "")).isTrue();
    }

    @Test
    void testPredicateSafetyUsesEffectiveDefaultsButDoesNotRequireDocValues()
            throws Exception
    {
        var indices = JSON.readTree(
                """
                {"a":{"settings":{"index.mapping.ignore_malformed":"true"},"mappings":{"properties":{"value":{"type":"long","doc_values":false}}}}}
                """);
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, indices).fields().getFirst().predicateMappingSafe()).isFalse();
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, indices, Map.of("a", Set.of("value"))).fields().getFirst().predicateMappingSafe()).isFalse();
        var safe = ElasticsearchQueryShapeMapping.apply(SCHEMA, indices, Map.of("a", Set.of())).fields().getFirst();
        assertThat(safe.predicateMappingSafe()).isTrue();
        assertThat(safe.supportsQueryShapes()).isFalse();
    }

    @Test
    void testSourceFiltersRuntimeAndCopyTargets()
            throws Exception
    {
        assertThat(eligible("{\"type\":\"long\"}", "{}", ",\"_source\":{\"excludes\":[\"val*\"]}")).isFalse();
        assertThat(eligible("{\"type\":\"long\"}", "{}", ",\"_source\":{\"includes\":[\"other\"]}")).isFalse();
        assertThat(eligible("{\"type\":\"long\"}", "{}", ",\"runtime\":{\"value\":{\"type\":\"long\"}}")).isFalse();
        String indices = "{\"a\":{\"settings\":{},\"mappings\":{\"properties\":{\"value\":{\"type\":\"long\"},\"other\":{\"type\":\"long\",\"copy_to\":\"value\"}}}}}";
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, JSON.readTree(indices)).fields().getFirst().supportsQueryShapes()).isFalse();
    }

    @Test
    void testUnindexedValuesNeedDocValuesForPredicateSafety()
            throws Exception
    {
        var indices = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{"properties":{"value":{"type":"long","index":false,"doc_values":false}}}}}
                """);
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, indices).fields().getFirst().predicateMappingSafe()).isFalse();
    }

    @Test
    void testAllIndicesMustAgree()
            throws Exception
    {
        String valid = "{\"settings\":{},\"mappings\":{\"properties\":{\"value\":{\"type\":\"long\"}}}}";
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, JSON.readTree("{\"a\":" + valid + ",\"b\":" + valid + "}")).fields().getFirst().supportsQueryShapes()).isTrue();
        String missing = "{\"settings\":{},\"mappings\":{\"properties\":{}}}";
        assertThat(ElasticsearchQueryShapeMapping.apply(SCHEMA, JSON.readTree("{\"a\":" + valid + ",\"b\":" + missing + "}")).fields().getFirst().supportsQueryShapes()).isFalse();
    }

    @Test
    void testAncestorAndSourceRestrictions()
            throws Exception
    {
        var schema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, false, "obj", SCHEMA)));
        for (String options : List.of("\"type\":\"nested\",", "\"enabled\":false,", "")) {
            String mappings = "{\"a\":{\"settings\":{},\"mappings\":{\"properties\":{\"obj\":{" + options + "\"properties\":{\"value\":{\"type\":\"long\"}}}}}}}";
            var result = ElasticsearchQueryShapeMapping.apply(schema, JSON.readTree(mappings));
            var child = ((IndexMetadata.ObjectType) result.fields().getFirst().type()).fields().getFirst();
            assertThat(child.supportsQueryShapes()).isEqualTo(options.isEmpty());
        }
        assertThat(eligible("{\"type\":\"long\"}", "{}", ",\"_source\":{\"enabled\":false}")).isFalse();
        assertThat(eligible("{\"type\":\"long\"}", "{}", ",\"_meta\":{\"trino\":{\"value\":{\"isArray\":true}}}")).isFalse();
    }

    @Test
    void testInferredFieldIgnoresInvalidMeta()
            throws Exception
    {
        var inferredSchema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(
                false,
                false,
                "value",
                new IndexMetadata.PrimitiveType("long"),
                true,
                true,
                Optional.of(new IndexMetadata.InferredMapping(
                        0,
                        Optional.empty(),
                        Set.of("INTEGER"),
                        true,
                        IndexMetadata.InferredScalarMode.DOC_VALUES)))));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{"_meta":{"trino":{"":{"isArray":true},"value":{"isArray":"yes"},"other":{"isArray":true}}},"properties":{"value":{"type":"long"},"other":{"type":"keyword"}}}}}
                """);
        var field = ElasticsearchQueryShapeMapping.apply(inferredSchema, indices).fields().getFirst();
        assertThat(field.predicateMappingSafe()).isTrue();
        assertThat(field.supportsQueryShapes()).isTrue();
    }

    @Test
    void testObjectArrayMappingExcludesInferredRawAndCoercedChildren()
            throws Exception
    {
        var row = new IndexMetadata.ObjectType(List.of(
                new IndexMetadata.Field(false, false, "city", new IndexMetadata.PrimitiveType("keyword")),
                new IndexMetadata.Field(
                        true,
                        false,
                        "mixed",
                        new IndexMetadata.PrimitiveType("keyword"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(0, Optional.empty(), Set.of("STRING", "ARRAY"), false))),
                new IndexMetadata.Field(
                        false,
                        false,
                        "coerced",
                        new IndexMetadata.PrimitiveType("long"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(0, Optional.of("keyword"), Set.of("INTEGER", "STRING"), false)))));
        var schema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, true, "users", row)));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{
                  "_meta":{"trino":{"users":{"isArray":true,"city":{"isArray":false}}}},
                  "properties":{"users":{"type":"nested","properties":{
                    "city":{"type":"keyword"},
                    "mixed":{"type":"keyword"},
                    "coerced":{"type":"long"}
                  }}}
                }}}
                """);
        var mapped = ElasticsearchQueryShapeMapping.apply(schema, indices).fields().getFirst();
        assertThat(((IndexMetadata.ObjectType) mapped.type()).arrayMapping())
                .contains(new IndexMetadata.ObjectArrayMapping(true, Set.of("city")));
    }

    @Test
    void testObjectArrayMappingProof()
            throws Exception
    {
        for (String type : List.of("object", "nested")) {
            String index = arrayIndex(type, "{}", "");
            var field = objectArrayField(index, index);
            assertThat(((IndexMetadata.ObjectType) field.type()).arrayMapping())
                    .contains(new IndexMetadata.ObjectArrayMapping(type.equals("nested"), Set.of("city")));
            // Predicate eligibility inside the array must not enable the old scalar or query-shape path.
            assertThat(field.supportsQueryShapes()).isFalse();
            var codec = jsonCodec(IndexMetadata.Field.class);
            assertThat(codec.fromJson(codec.toJson(field))).isEqualTo(field);
        }

        String nested = arrayIndex("nested", "{}", "");
        String object = arrayIndex("object", "{}", "");
        assertThat(objectArrayMapping(nested, object)).isEmpty();
        assertThat(objectArrayMapping(nested, arrayIndex("nested", "{\"index.mapping.source.mode\":\"synthetic\"}", ""))).isEmpty();
        assertThat(objectArrayMapping(nested, arrayIndex("nested", "{}", ",\"null_value\":\"missing\"")))
                .contains(new IndexMetadata.ObjectArrayMapping(true, Set.of()));
        String ignoreAbove = arrayIndex("nested", "{\"index.mapping.ignore_above\":256}", "");
        assertThat(objectArrayMapping(ignoreAbove, ignoreAbove)).contains(new IndexMetadata.ObjectArrayMapping(true, Set.of()));
    }

    @Test
    void testInferredNestedObjectArrayMappingWithoutMeta()
            throws Exception
    {
        var row = new IndexMetadata.ObjectType(List.of(
                new IndexMetadata.Field(
                        false,
                        false,
                        "type",
                        new IndexMetadata.PrimitiveType("keyword"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(0, Optional.empty(), Set.of("STRING"), false))),
                new IndexMetadata.Field(
                        false,
                        false,
                        "value",
                        new IndexMetadata.PrimitiveType("keyword"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(0, Optional.empty(), Set.of("STRING"), false)))));
        var inferred1d = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(
                false,
                true,
                "metadata",
                row,
                false,
                false,
                Optional.of(new IndexMetadata.InferredMapping(1, Optional.empty(), Set.of("OBJECT"), false)))));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{"properties":{"metadata":{"type":"nested","properties":{"type":{"type":"keyword"},"value":{"type":"keyword"}}}}}}}
                """);

        var mapped = ElasticsearchQueryShapeMapping.apply(inferred1d, indices).fields().getFirst();
        assertThat(mapped.supportsQueryShapes()).isFalse();
        assertThat(((IndexMetadata.ObjectType) mapped.type()).arrayMapping())
                .contains(new IndexMetadata.ObjectArrayMapping(true, Set.of("type", "value"), true));
        var codec = jsonCodec(IndexMetadata.Field.class);
        assertThat(codec.fromJson(codec.toJson(mapped))).isEqualTo(mapped);

        var inferred2d = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(
                false,
                true,
                "metadata",
                row,
                false,
                false,
                Optional.of(new IndexMetadata.InferredMapping(2, Optional.empty(), Set.of("OBJECT"), false)))));
        var mapped2d = ElasticsearchQueryShapeMapping.apply(inferred2d, indices).fields().getFirst();
        assertThat(((IndexMetadata.ObjectType) mapped2d.type()).arrayMapping()).isEmpty();

        var explicitFalseMeta = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{"_meta":{"trino":{"metadata":{"isArray":false}}},"properties":{"metadata":{"type":"nested","properties":{"type":{"type":"keyword"},"value":{"type":"keyword"}}}}}}}
                """);
        var mappedFalse = ElasticsearchQueryShapeMapping.apply(inferred1d, explicitFalseMeta).fields().getFirst();
        assertThat(((IndexMetadata.ObjectType) mappedFalse.type()).arrayMapping()).isEmpty();
    }

    @Test
    void testInferredPrimitiveArrayPredicateSafety()
            throws Exception
    {
        var schema = new IndexMetadata.ObjectType(List.of(
                new IndexMetadata.Field(
                        false,
                        true,
                        "addresses",
                        new IndexMetadata.PrimitiveType("text", Optional.of("keyword")),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(1, Optional.empty(), Set.of("STRING"), false))),
                new IndexMetadata.Field(
                        false,
                        true,
                        "matrix",
                        new IndexMetadata.PrimitiveType("keyword"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(2, Optional.empty(), Set.of("STRING"), false))),
                new IndexMetadata.Field(
                        false,
                        true,
                        "coerced",
                        new IndexMetadata.PrimitiveType("long"),
                        false,
                        false,
                        Optional.of(new IndexMetadata.InferredMapping(1, Optional.of("keyword"), Set.of("INTEGER", "STRING"), false)))));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{},"mappings":{"properties":{
                  "addresses":{"type":"text","fields":{"keyword":{"type":"keyword","ignore_above":256}}},
                  "matrix":{"type":"keyword"},
                  "coerced":{"type":"long"}
                }}}}
                """);

        var fields = ElasticsearchQueryShapeMapping.apply(schema, indices).fields();
        assertThat(fields.get(0).predicateMappingSafe()).isTrue();
        assertThat(fields.get(0).supportsQueryShapes()).isFalse();
        assertThat(fields.get(1).predicateMappingSafe()).isFalse();
        assertThat(fields.get(2).predicateMappingSafe()).isFalse();
    }

    @Test
    void testObjectArrayMappingIncludesTypedNumericDateBooleanAndDocValuesFields()
            throws Exception
    {
        var row = new IndexMetadata.ObjectType(List.of(
                new IndexMetadata.Field(false, false, "type", new IndexMetadata.PrimitiveType("keyword")),
                new IndexMetadata.Field(false, false, "count", new IndexMetadata.PrimitiveType("long")),
                new IndexMetadata.Field(false, false, "score", new IndexMetadata.PrimitiveType("double")),
                new IndexMetadata.Field(false, false, "active", new IndexMetadata.PrimitiveType("boolean")),
                new IndexMetadata.Field(false, false, "created_at", new IndexMetadata.DateTimeType(List.of())),
                new IndexMetadata.Field(false, false, "no_doc_values", new IndexMetadata.PrimitiveType("long", Optional.empty(), false)),
                new IndexMetadata.Field(false, false, "unindexed", new IndexMetadata.PrimitiveType("long", Optional.empty(), true, true, false))));
        var schema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, true, "items", row)));
        var indices = JSON.readTree(
                """
                {"a":{"settings":{"index.mapping.ignore_above":256},"mappings":{
                  "_meta":{"trino":{"items":{"isArray":true}}},
                  "properties":{"items":{"type":"nested","properties":{
                    "type":{"type":"keyword"},
                    "count":{"type":"long"},
                    "score":{"type":"double"},
                    "active":{"type":"boolean"},
                    "created_at":{"type":"date"},
                    "no_doc_values":{"type":"long","doc_values":false},
                    "unindexed":{"type":"long","index":false}
                  }}}
                }}}
                """);
        var mapped = (IndexMetadata.ObjectType) ElasticsearchQueryShapeMapping.apply(schema, indices).fields().getFirst().type();
        var mapping = mapped.arrayMapping().orElseThrow();
        assertThat(mapping.nested()).isTrue();
        assertThat(mapping.indexedFields()).containsExactlyInAnyOrder("count", "score", "active", "created_at", "no_doc_values");
        assertThat(mapping.docValuesFields()).containsExactlyInAnyOrder("count", "score", "active", "created_at", "unindexed");
    }

    private static Optional<IndexMetadata.ObjectArrayMapping> objectArrayMapping(String first, String second)
            throws Exception
    {
        return ((IndexMetadata.ObjectType) objectArrayField(first, second).type()).arrayMapping();
    }

    private static IndexMetadata.Field objectArrayField(String first, String second)
            throws Exception
    {
        var row = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, false, "city", new IndexMetadata.PrimitiveType("keyword"))));
        var schema = new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, true, "users", row)));
        return ElasticsearchQueryShapeMapping.apply(schema, JSON.readTree("{\"a\":" + first + ",\"b\":" + second + "}")).fields().getFirst();
    }

    private static String arrayIndex(String type, String settings, String fieldOptions)
    {
        return """
               {"settings":%s,"mappings":{
                 "_meta":{"trino":{"users":{"isArray":true}}},
                 "properties":{"users":{"type":"%s","properties":{"city":{"type":"keyword"%s}}}}
               }}
               """.formatted(settings, type, fieldOptions);
    }

    private static boolean eligible(String mapping, String settings, String extra)
            throws Exception
    {
        String indices = "{\"a\":{\"settings\":" + settings + ",\"mappings\":{\"properties\":{\"value\":" + mapping + "}" + extra + "}}}";
        return ElasticsearchQueryShapeMapping.apply(SCHEMA, JSON.readTree(indices)).fields().getFirst().supportsQueryShapes();
    }
}
