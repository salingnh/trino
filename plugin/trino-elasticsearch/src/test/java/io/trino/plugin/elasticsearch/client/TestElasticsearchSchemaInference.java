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
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.airlift.json.JsonMapperProvider;
import io.trino.plugin.elasticsearch.client.ElasticsearchSchemaInference.Sample;
import io.trino.plugin.elasticsearch.client.IndexMetadata.Field;
import io.trino.plugin.elasticsearch.client.IndexMetadata.InferredMapping;
import io.trino.plugin.elasticsearch.client.IndexMetadata.ObjectType;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TestElasticsearchSchemaInference
{
    private static final JsonMapper JSON = new JsonMapperProvider().get();

    @Test
    void testPatternCapabilityAcrossIndices()
    {
        var indexed = new IndexMetadata.PrimitiveType("keyword");
        for (boolean supported : List.of(false, true)) {
            var docValues = new IndexMetadata.PrimitiveType("keyword", Optional.empty(), true, true, false, supported);
            var schemas = List.of(indexed, docValues).stream()
                    .map(type -> new IndexMetadata.ObjectType(List.of(new IndexMetadata.Field(false, false, "word", type))))
                    .toList();
            var merged = (IndexMetadata.PrimitiveType) ElasticsearchSchemaInference.merge(schemas).fields().getFirst().type();
            assertThat(merged.indexed()).isFalse();
            assertThat(merged.supportsPatternQueries()).isEqualTo(supported);
        }
    }

    @Test
    void testIndexEligibility()
            throws Exception
    {
        for (String mapping : List.of(
                """
                {"_meta":{"application":"test"},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"presto":{}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"a":{"isArray":true}}},"properties":{"a":{"type":"keyword"},"b":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"child":{"isArray":true}}}},"properties":{"obj":{"properties":{"child":{"type":"keyword"}}}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"isArray":{"isArray":true}}}},"properties":{"obj":{"type":"object","properties":{"isArray":{"type":"keyword"}}}}}
                """)) {
            assertThat(ElasticsearchSchemaInference.needsInference(JSON.readTree(mapping)))
                    .as("Expected inference for mapping: %s", mapping)
                    .isTrue();
        }

        for (String mapping : List.of(
                """
                {"_meta":{"trino":{"a":{"isArray":true}}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"a":{"isArray":false}}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"a":{"asRawJson":true}}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"isArray":false,"child":{"isArray":true}}}},"properties":{"obj":{"properties":{"child":{"type":"keyword"}}}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"asRawJson":true}}},"properties":{"obj":{"type":"object","properties":{"child":{"type":"keyword"}}}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"asRawJson":true,"child":{"isArray":true}}}},"properties":{"obj":{"type":"object","properties":{"child":{"type":"keyword"}}}}}
                """,
                """
                {"_meta":{"trino":{"obj":{"asRawJson":true,"isArray":{"isArray":true}}}},"properties":{"obj":{"type":"object","properties":{"isArray":{"type":"keyword"}}}}}
                """,
                """
                {"_meta":{"presto":{"a":{"isArray":true}}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":null,"presto":{"a":{"isArray":true}}},"properties":{"a":{"type":"keyword"}}}
                """,
                """
                {"_meta":{"trino":{"a":{"isArray":true,"asRawJson":true}}},"properties":{"a":{"type":"keyword"}}}
                """)) {
            assertThat(ElasticsearchSchemaInference.needsInference(JSON.readTree(mapping)))
                    .as("Expected explicit metadata to skip inference for mapping: %s", mapping)
                    .isFalse();
        }
    }

    @Test
    void testPerFieldSanitizationAndSelectiveInference()
            throws Exception
    {
        JsonNode mappings = JSON.readTree(
                """
                {
                  "_meta": {
                    "trino": {
                      "": {"isArray": true},
                      "missing": {"isArray": true},
                      "good": {"isArray": true},
                      "bad_scalar": {"isArray": "yes"},
                      "bad_nested": {"nested": {"isArray": true}},
                      "empty_dir": {},
                      "raw_obj": {"asRawJson": true},
                      "partial_obj": {"isArray": "bad", "kept": {"isArray": true}, "extra": {"isArray": true}},
                      "explicit_obj": {"isArray": true, "declared": {"isArray": false}}
                    }
                  },
                  "properties": {
                    "good": {"type": "keyword"},
                    "bad_scalar": {"type": "long"},
                    "bad_nested": {"type": "keyword"},
                    "empty_dir": {"type": "keyword"},
                    "raw_obj": {"type": "object", "properties": {"child": {"type": "keyword"}}},
                    "partial_obj": {"properties": {"kept": {"type": "keyword"}, "undeclared": {"type": "long"}}},
                    "explicit_obj": {"type": "object", "properties": {"declared": {"type": "keyword"}, "inferred_child": {"type": "keyword"}}},
                    "undeclared": {"type": "keyword"}
                  }
                }
                """);
        var sanitized = ElasticsearchSchemaInference.sanitizeExplicitMetadata(mappings);
        assertThat(sanitized.invalidPaths()).containsExactlyInAnyOrder(
                "\"\"",
                "missing",
                "bad_scalar",
                "bad_nested",
                "empty_dir",
                "partial_obj.isArray",
                "partial_obj.extra");
        assertThat(sanitized.validMeta().has("good")).isTrue();
        assertThat(sanitized.validMeta().has("raw_obj")).isTrue();
        assertThat(sanitized.validMeta().has("bad_scalar")).isFalse();
        assertThat(sanitized.validMeta().path("partial_obj").has("isArray")).isFalse();
        assertThat(sanitized.validMeta().path("partial_obj").path("kept").path("isArray").asBoolean()).isTrue();
        assertThat(sanitized.validMeta().path("explicit_obj").path("isArray").asBoolean()).isTrue();
        assertThat(sanitized.validMeta().path("explicit_obj").path("declared").path("isArray").asBoolean()).isFalse();
        assertThat(ElasticsearchSchemaInference.needsInference(mappings, sanitized.validMeta())).isTrue();

        ObjectType schema = new ObjectType(List.of(
                new Field(false, true, "good", new PrimitiveType("keyword")),
                field("bad_scalar", "long"),
                new Field(true, false, "raw_obj", new ObjectType(List.of(field("child", "keyword")))),
                new Field(false, false, "partial_obj", new ObjectType(List.of(
                        new Field(false, true, "kept", new PrimitiveType("keyword")),
                        field("undeclared", "long")))),
                new Field(false, true, "explicit_obj", new ObjectType(List.of(
                        field("declared", "keyword"),
                        field("inferred_child", "keyword")))),
                field("undeclared", "keyword")));
        JsonNode index = JSON.createObjectNode().set("mappings", mappings);
        List<JsonNode> queries = new ArrayList<>();
        Sample extraSample = sample("2", "{\"undeclared\":\"found\"}");
        ObjectType inferred = ElasticsearchSchemaInference.infer(
                schema,
                index,
                sanitized.validMeta(),
                List.of(sample("1",
                        """
                        {"good":"ignored_because_explicit","bad_scalar":[1],"raw_obj":{"child":"ignored"},"partial_obj":{"kept":["x"],"undeclared":10},"explicit_obj":[{"declared":"ok","inferred_child":["a"]}]}
                        """)),
                batch -> {
                    queries.addAll(batch);
                    return List.of(extraSample);
                });

        assertThat(queries).extracting(query -> query.at("/exists/field").asText()).containsExactly("undeclared");
        assertThat(inferred.fields().get(0).inferredMapping()).isEmpty();
        assertThat(inferred.fields().get(0).isArray()).isTrue();
        assertThat(inferred.fields().get(1).inferredMapping()).isPresent();
        assertThat(inferred.fields().get(1).isArray()).isTrue();
        assertThat(inferred.fields().get(2).inferredMapping()).isEmpty();
        assertThat(inferred.fields().get(2).asRawJson()).isTrue();
        Field partialObj = inferred.fields().get(3);
        assertThat(partialObj.inferredMapping()).isPresent();
        assertThat(partialObj.isArray()).isFalse();
        assertThat(((ObjectType) partialObj.type()).fields().get(0).inferredMapping()).isEmpty();
        assertThat(((ObjectType) partialObj.type()).fields().get(0).isArray()).isTrue();
        assertThat(((ObjectType) partialObj.type()).fields().get(1).inferredMapping()).isPresent();
        Field explicitObj = inferred.fields().get(4);
        assertThat(explicitObj.inferredMapping()).isEmpty();
        assertThat(explicitObj.isArray()).isTrue();
        assertThat(((ObjectType) explicitObj.type()).fields().get(0).inferredMapping()).isEmpty();
        assertThat(((ObjectType) explicitObj.type()).fields().get(1).inferredMapping()).isPresent();
        assertThat(((ObjectType) explicitObj.type()).fields().get(1).isArray()).isTrue();
        assertThat(inferred.fields().get(5).inferredMapping()).isPresent();
    }

    @Test
    void testUndeclaredParentObjectWithExplicitChildStillSamplesChild()
            throws Exception
    {
        JsonNode mappings = JSON.readTree(
                """
                {
                  "_meta": {"trino": {"a": {"b": {"y": {"isArray": true}}}}},
                  "properties": {
                    "a": {"properties": {"b": {"properties": {"y": {"type": "keyword"}}}}}
                  }
                }
                """);
        var sanitized = ElasticsearchSchemaInference.sanitizeExplicitMetadata(mappings);
        ObjectType schema = new ObjectType(List.of(new Field(false, false, "a", new ObjectType(List.of(
                new Field(false, false, "b", new ObjectType(List.of(
                        new Field(false, true, "y", new PrimitiveType("keyword"))))))))));
        List<JsonNode> queries = new ArrayList<>();
        Sample extraSample = sample("2", "{\"a\":{\"b\":{\"y\":[\"ok\"]}}}");
        ObjectType inferred = ElasticsearchSchemaInference.infer(
                schema,
                JSON.createObjectNode().set("mappings", mappings),
                sanitized.validMeta(),
                List.of(sample("1", "{}")),
                batch -> {
                    queries.addAll(batch);
                    return List.of(extraSample);
                });
        assertThat(queries).extracting(query -> query.at("/exists/field").asText()).containsExactly("a.b.y");
        Field a = inferred.fields().getFirst();
        assertThat(a.asRawJson()).isFalse();
        assertThat(a.isArray()).isFalse();
        Field b = ((ObjectType) a.type()).fields().getFirst();
        assertThat(b.asRawJson()).isFalse();
        assertThat(b.isArray()).isFalse();
        Field y = ((ObjectType) b.type()).fields().getFirst();
        assertThat(y.inferredMapping()).isEmpty();
        assertThat(y.isArray()).isTrue();
    }

    @Test
    void testTargetedSamplesCoverNestedFields()
            throws Exception
    {
        ObjectType schema = new ObjectType(List.of(new Field(false, false, "users", new ObjectType(List.of(
                field("city", "keyword"),
                field("age", "long"),
                field("missing", "keyword"),
                field("source_only", "keyword"))))));
        JsonNode properties = JSON.readTree(
                """
                {"users":{"type":"nested","properties":{
                  "city":{"type":"keyword"},
                  "age":{"type":"long"},
                  "missing":{"type":"keyword"},
                  "source_only":{"type":"keyword","index":false,"doc_values":false}}}}
                """);
        List<JsonNode> queries = new ArrayList<>();
        List<List<Sample>> responses = List.of(
                List.of(sample("1",
                        """
                        {"users":[{"city":"Hà Nội","age":null}]}
                        """)),
                List.of(
                        sample("1",
                                """
                                {"users":[{"city":["ignored duplicate"],"age":"ignored duplicate"}]}
                                """),
                        sample("2",
                                """
                                {"users":[{"city":["Hà Nội","Huế"]},{"age":28}]}
                                """)),
                List.of());
        ObjectType result = ElasticsearchSchemaInference.infer(schema, mapping(properties), responses.getFirst(), batch -> {
            queries.addAll(batch);
            return responses.get(1);
        });

        assertThat(queries).hasSize(2);
        assertThat(queries.get(0).at("/nested/path").asText()).isEqualTo("users");
        assertThat(queries.get(0).at("/nested/query/exists/field").asText()).isEqualTo("users.age");
        assertThat(queries.get(1).at("/nested/query/exists/field").asText()).isEqualTo("users.missing");
        Field users = result.fields().getFirst();
        assertThat(users.isArray()).isTrue();
        assertThat(users.asRawJson()).isFalse();
        List<Field> children = ((ObjectType) users.type()).fields();
        assertThat(children.get(0).asRawJson()).isTrue();
        assertThat(children.get(1).inferredMapping().orElseThrow().observedTypes()).containsExactly("INTEGER");
        assertThat(children.get(2).asRawJson()).isTrue();
        assertThat(children.get(3).asRawJson()).isTrue();
    }

    @Test
    void testObjectArrayConflictAndArrayDepth()
            throws Exception
    {
        ObjectType schema = new ObjectType(List.of(
                new Field(false, false, "users", new ObjectType(List.of(field("name", "keyword")))),
                field("plate", "keyword"),
                field("ambiguous", "keyword"),
                field("empty", "long")));
        ObjectType result = infer(schema, List.of(
                sample("1",
                        """
                        {"users":{"name":"An"},"plate":[["29","30"],["A54321"]],"ambiguous":["x",["y"]],"empty":[]}
                        """),
                sample("2",
                        """
                        {"users":[{"name":"Bình"}],"plate":[["40"]],"empty":[null]}
                        """)));
        assertThat(result.fields().get(0).asRawJson()).isTrue();
        assertThat(result.fields().get(1).inferredMapping().orElseThrow().arrayDepth()).isEqualTo(2);
        assertThat(result.fields().get(2).asRawJson()).isTrue();
        assertThat(result.fields().get(3)).satisfies(field -> {
            assertThat(field.asRawJson()).isFalse();
            assertThat(field.isArray()).isTrue();
        });
    }

    @Test
    void testPrimitiveTypeConflictLimitAndPrecision()
            throws Exception
    {
        ObjectType schema = new ObjectType(List.of(
                field("two", "long"),
                field("bool", "keyword"),
                field("three", "keyword"),
                field("numeric", "double"),
                field("unsafe", "double")));
        ObjectType result = infer(schema, List.of(
                sample("1",
                        """
                        {"two":1,"bool":true,"three":1,"numeric":1,"unsafe":9007199254740993}
                        """),
                sample("2",
                        """
                        {"two":"2","bool":"false","three":"2","numeric":2.5,"unsafe":2.5}
                        """),
                sample("3",
                        """
                        {"two":null,"three":2.5}
                        """)));
        assertThat(result.fields().get(0).inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);
        assertThat(result.fields().get(1).inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);
        assertThat(result.fields().get(2).asRawJson()).isTrue();
        assertThat(result.fields().get(3).type()).isEqualTo(new PrimitiveType("double"));
        assertThat(result.fields().get(4).inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);
    }

    @Test
    void testAliasMergeCombinesObservedTypesAndChildren()
            throws Exception
    {
        ObjectType firstSchema = new ObjectType(List.of(
                field("amount", "long"),
                new Field(false, false, "user", new ObjectType(List.of(field("name", "keyword"))))));
        ObjectType secondSchema = new ObjectType(List.of(
                field("amount", "double"),
                new Field(false, false, "user", new ObjectType(List.of(field("age", "long"))))));
        ObjectType first = infer(firstSchema, List.of(sample("1",
                """
                {"amount":1,"user":{"name":"An"}}
                """)));
        ObjectType second = infer(secondSchema, List.of(sample("1",
                """
                {"amount":2.5,"user":{"age":28}}
                """)));
        ObjectType merged = ElasticsearchSchemaInference.merge(List.of(first, second));
        assertThat(primitive(merged, 0)).isEqualTo("double");
        assertThat(((ObjectType) merged.fields().get(1).type()).fields()).extracting(Field::name).containsExactly("name", "age");
        assertThat(merged.fields().getFirst().inferredMapping().map(InferredMapping::observedTypes)).contains(Set.of("INTEGER", "REAL"));
    }

    @Test
    void testAliasRetainsCompatibleScalarMappings()
            throws Exception
    {
        ObjectType schema = new ObjectType(List.of(field("age", "long")));
        ObjectType first = infer(schema, List.of(sample("1",
                """
                {"age":1}
                """)));
        ObjectType second = infer(schema, List.of(sample("1",
                """
                {"age":"02"}
                """)));
        Field merged = ElasticsearchSchemaInference.merge(List.of(first, second)).fields().getFirst();
        assertThat(merged.type()).isEqualTo(new PrimitiveType("long"));
        assertThat(merged.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);
        assertThat(merged.inferredMapping().orElseThrow().primitiveType()).isEmpty();
    }

    @Test
    void testMergePreservesExplicitNonInferredFields()
    {
        ObjectType first = new ObjectType(List.of(
                new Field(false, false, "msg", new PrimitiveType("text", Optional.of("keyword"), true)),
                new Field(false, false, "user", new ObjectType(List.of(field("name", "keyword")))),
                field("amount", "long")));
        ObjectType second = new ObjectType(List.of(
                new Field(false, false, "msg", new PrimitiveType("text", Optional.empty(), false)),
                new Field(false, false, "user", new ObjectType(List.of(field("age", "long")))),
                field("amount", "double")));

        ObjectType merged = ElasticsearchSchemaInference.merge(List.of(first, second));
        Field msg = merged.fields().get(0);
        assertThat(msg.asRawJson()).isFalse();
        assertThat(msg.inferredMapping()).isEmpty();
        assertThat(msg.type()).isEqualTo(new PrimitiveType("text", Optional.empty(), false));

        Field user = merged.fields().get(1);
        assertThat(user.asRawJson()).isFalse();
        assertThat(user.inferredMapping()).isEmpty();
        assertThat(((ObjectType) user.type()).fields()).extracting(Field::name).containsExactly("name", "age");
        assertThat(((ObjectType) user.type()).fields()).allSatisfy(child -> assertThat(child.inferredMapping()).isEmpty());

        Field amount = merged.fields().get(2);
        assertThat(amount.asRawJson()).isTrue();
        assertThat(amount.inferredMapping()).isEmpty();
    }

    @Test
    void testTextFieldWithMixedStringsAndNumbersAndAllNullMappedScalars()
            throws Exception
    {
        JsonNode mappings = JSON.readTree(
                """
                {
                  "_meta": {
                    "trino": {
                      "col": {
                        "b": {"isArray": true}
                      }
                    }
                  },
                  "properties": {
                    "comment": {"type": "text"},
                    "all_null": {"type": "long"},
                    "all_null_keyword": {"type": "keyword"},
                    "source_only": {"type": "long", "index": false, "doc_values": false},
                    "col": {
                      "properties": {
                        "a": {"type": "long"},
                        "b": {"type": "double"}
                      }
                    },
                    "nested_col": {
                      "type": "nested",
                      "properties": {
                        "missing": {"type": "long"}
                      }
                    }
                  }
                }
                """);
        var sanitized = ElasticsearchSchemaInference.sanitizeExplicitMetadata(mappings);
        ObjectType schema = new ObjectType(List.of(
                field("comment", "text"),
                field("all_null", "long"),
                field("all_null_keyword", "keyword"),
                field("source_only", "long"),
                new Field(false, false, "col", new ObjectType(List.of(
                        field("a", "long"),
                        new Field(false, true, "b", new PrimitiveType("double"))))),
                new Field(false, false, "nested_col", new ObjectType(List.of(field("missing", "long"))))));
        ObjectType result = ElasticsearchSchemaInference.infer(
                schema,
                JSON.createObjectNode().set("mappings", mappings),
                sanitized.validMeta(),
                List.of(
                        sample("1",
                                """
                                {"comment":"hello","all_null":null,"source_only":null,"col":{"a":null,"b":[1.5]},"nested_col":[{"missing":null}]}
                                """),
                        sample("2",
                                """
                                {"comment":123}
                                """),
                        sample("3",
                                """
                                {"comment":1.5}
                                """)),
                _ -> List.of());

        Field comment = result.fields().get(0);
        assertThat(comment.asRawJson()).isFalse();
        assertThat(comment.inferredMapping()).contains(new InferredMapping(0, Optional.empty(), Set.of("INTEGER", "REAL", "STRING"), true, IndexMetadata.InferredScalarMode.MAPPED_SOURCE));

        Field allNull = result.fields().get(1);
        assertThat(allNull.asRawJson()).isFalse();
        assertThat(allNull.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);

        Field allNullKeyword = result.fields().get(2);
        assertThat(allNullKeyword.asRawJson()).isFalse();
        assertThat(allNullKeyword.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);

        Field sourceOnly = result.fields().get(3);
        assertThat(sourceOnly.asRawJson()).isTrue();

        Field col = result.fields().get(4);
        assertThat(col.asRawJson()).isFalse();
        assertThat(col.isArray()).isFalse();
        Field colA = ((ObjectType) col.type()).fields().get(0);
        assertThat(colA.asRawJson()).isFalse();
        assertThat(colA.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.DOC_VALUES);
        assertThat(((ObjectType) col.type()).fields().get(1).inferredMapping()).isEmpty();

        Field nestedMissing = ((ObjectType) result.fields().get(5).type()).fields().getFirst();
        assertThat(nestedMissing.asRawJson()).isTrue();

        // Merging two text fields with mixed string/int/real keeps MAPPED_SOURCE instead of raw fallback.
        ObjectType textA = ElasticsearchSchemaInference.infer(
                new ObjectType(List.of(field("comment", "text"))),
                mapping(JSON.readTree("{\"comment\":{\"type\":\"text\"}}")),
                List.of(sample("1", "{\"comment\":\"hello\"}"), sample("2", "{\"comment\":123}")),
                _ -> List.of());
        ObjectType textB = ElasticsearchSchemaInference.infer(
                new ObjectType(List.of(field("comment", "text"))),
                mapping(JSON.readTree("{\"comment\":{\"type\":\"text\"}}")),
                List.of(sample("3", "{\"comment\":1.5}")),
                _ -> List.of());
        Field mergedText = ElasticsearchSchemaInference.merge(List.of(textA, textB)).fields().getFirst();
        assertThat(mergedText.asRawJson()).isFalse();
        assertThat(mergedText.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.MAPPED_SOURCE);

        // Text fields with an active keyword subfield cannot keep MAPPED_SOURCE across numeric values because exact
        // .keyword pushdown stores raw JSON strings while source Number.toString() can differ.
        Field textKwField = new Field(false, false, "text_kw", new PrimitiveType("text", Optional.of("keyword"), true, true, true));
        ObjectType textKw = ElasticsearchSchemaInference.infer(
                new ObjectType(List.of(textKwField)),
                mapping(JSON.readTree("{\"text_kw\":{\"type\":\"text\",\"fields\":{\"keyword\":{\"type\":\"keyword\"}}}}")),
                List.of(sample("1", "{\"text_kw\":\"ok\"}"), sample("2", "{\"text_kw\":1.5}")),
                _ -> List.of());
        Field resolvedTextKw = textKw.fields().getFirst();
        assertThat(resolvedTextKw.asRawJson()).isFalse();
        assertThat(resolvedTextKw.inferredMapping().orElseThrow().scalarMode()).isEqualTo(IndexMetadata.InferredScalarMode.SOURCE);
        assertThat(resolvedTextKw.inferredMapping().orElseThrow().primitiveType()).contains("keyword");
    }

    private static JsonNode mapping(JsonNode properties)
    {
        return JSON.createObjectNode().set("mappings", JSON.createObjectNode().set("properties", properties));
    }

    private static ObjectType infer(ObjectType schema, List<Sample> samples)
    {
        return ElasticsearchSchemaInference.infer(schema, mapping(JSON.createObjectNode()), samples, _ -> List.of());
    }

    private static String primitive(ObjectType result, int index)
    {
        return result.fields().get(index).inferredMapping().orElseThrow().primitiveType().orElseThrow();
    }

    private static Field field(String name, String type)
    {
        return new Field(false, false, name, new PrimitiveType(type));
    }

    private static Sample sample(String id, String source)
            throws Exception
    {
        return new Sample(id, JSON.readTree(source));
    }
}
