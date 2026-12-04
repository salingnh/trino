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

import com.fasterxml.jackson.databind.module.SimpleModule;
import io.airlift.json.JsonCodecFactory;
import io.airlift.json.JsonMapperProvider;
import io.trino.plugin.elasticsearch.client.ElasticsearchClient;
import io.trino.plugin.elasticsearch.client.IndexMetadata;
import io.trino.plugin.elasticsearch.client.SearchDocument;
import io.trino.plugin.elasticsearch.decoders.BigintDecoder;
import io.trino.plugin.elasticsearch.decoders.DoubleDecoder;
import io.trino.plugin.elasticsearch.decoders.ExpressionDecoder;
import io.trino.plugin.elasticsearch.decoders.IntegerDecoder;
import io.trino.plugin.elasticsearch.decoders.RowDecoder;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Term;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.FieldDereference;
import io.trino.spi.expression.FunctionName;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.RowType;
import io.trino.spi.type.Type;
import io.trino.testing.TestingConnectorSession;
import io.trino.type.TypeDeserializer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.trino.plugin.elasticsearch.ElasticsearchRemotePredicateTranslator.withRemotePredicate;
import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.SCAN;
import static io.trino.spi.expression.StandardFunctions.CAST_FUNCTION_NAME;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.type.InternalTypeManager.TESTING_TYPE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestElasticsearchQueryShapeHandles
{
    @Test
    void testPatternCapabilityRoundTripAndLegacyJson()
    {
        var mapper = new JsonMapperProvider().get();
        var codec = new JsonCodecFactory(mapper).jsonCodec(IndexMetadata.PrimitiveType.class);
        for (boolean indexed : List.of(false, true)) {
            var type = new IndexMetadata.PrimitiveType("keyword", Optional.empty(), true, true, indexed, true);
            assertThat(codec.fromJson(codec.toJson(type))).isEqualTo(type);
            String legacy = codec.toJson(type).replaceAll(",?\\s*\"docValuePatternQueries\"\\s*:\\s*true", "");
            assertThat(codec.fromJson(legacy).supportsPatternQueries()).isEqualTo(indexed);
        }
    }

    @Test
    void testCapabilitySerialization()
    {
        var mapper = new JsonMapperProvider().get();
        mapper.registerModule(new SimpleModule().addDeserializer(Type.class, new TypeDeserializer(TESTING_TYPE_MANAGER)));
        var codec = new JsonCodecFactory(mapper).jsonCodec(ElasticsearchColumnHandle.class);
        for (boolean safe : List.of(false, true)) {
            var field = new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("integer"), safe);
            var column = new ElasticsearchColumnHandle(List.of("value"), INTEGER, field.type(), new IntegerDecoder.Descriptor("value"), true, safe);
            assertThat(codec.fromJson(codec.toJson(column))).isEqualTo(column);
            var fieldCodec = new JsonCodecFactory(mapper).jsonCodec(IndexMetadata.Field.class);
            assertThat(fieldCodec.fromJson(fieldCodec.toJson(field))).isEqualTo(field);
        }
    }

    @Test
    void testComputedProjectionAndMultipleInputFieldsRoundTrip()
    {
        var mapper = new JsonMapperProvider().get();
        mapper.registerModule(new SimpleModule().addDeserializer(Type.class, new TypeDeserializer(TESTING_TYPE_MANAGER)));
        var codec = new JsonCodecFactory(mapper).jsonCodec(ElasticsearchTableHandle.class);
        var descriptor = new ExpressionDecoder.Descriptor("__trino_expr_test", "double", "emit(params.value);", Map.of("value", ElasticsearchRemotePredicate.Value.of(1L)), new DoubleDecoder.Descriptor("__trino_expr_test"));
        var column = new ElasticsearchColumnHandle(List.of("__trino_expr_test"), DOUBLE, new IndexMetadata.PrimitiveType("double"), descriptor, false, false, false);
        var script = new ElasticsearchRemotePredicate.ScalarScript("left", "return true;", Map.of("field", ElasticsearchRemotePredicate.Value.of("left")), List.of("left", "right"));
        var table = withRemotePredicate(new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty()).withColumns(Set.of(column)), Optional.of(script));
        assertThat(codec.fromJson(codec.toJson(table))).isEqualTo(table);
        var builder = DOUBLE.createBlockBuilder(null, 2);
        var document = new SearchDocument("1", 0, Map.of(), "{}", 2, Map.of("__trino_expr_test", List.of(1.5)));
        descriptor.createDecoder().decode(document, () -> null, builder);
        descriptor.createDecoder().decode(new SearchDocument("2", 0, Map.of(), "{}", 2, Map.of()), () -> null, builder);
        var block = builder.build();
        assertThat(DOUBLE.getDouble(block, 0)).isEqualTo(1.5);
        assertThat(block.isNull(1)).isTrue();
        assertThatThrownBy(() -> descriptor.createDecoder().decode(new SearchDocument("3", 0, Map.of(), "{}", 2, Map.of("__trino_expr_test", List.of(1.0, 2.0))), () -> null, builder))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("multiple values");
    }

    @Test
    void testRuntimeProjectionDoesNotShadowPhysicalField()
            throws Exception
    {
        ElasticsearchConfig config = new ElasticsearchConfig().setHosts(List.of("localhost")).setScalarScriptPushdownEnabled(true);
        var client = new ElasticsearchClient(config, Optional.empty(), Optional.empty());
        try {
            var metadata = new RuleBasedElasticsearchMetadata(TESTING_TYPE_MANAGER, client, config);
            var session = TestingConnectorSession.builder().setPropertyMetadata(new ElasticsearchSessionProperties(config).getSessionProperties()).build();
            var input = new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty());
            var column = new ElasticsearchColumnHandle(List.of("value"), DOUBLE, new IndexMetadata.PrimitiveType("double"), new DoubleDecoder.Descriptor("value"), true);
            var expression = new Call(DOUBLE, new FunctionName("sin"), List.of(new Variable("v", DOUBLE)));
            var projected = metadata.applyProjection(session, input, List.of(expression), Map.of("v", column)).orElseThrow();
            var runtime = (ElasticsearchColumnHandle) projected.getAssignments().getFirst().getColumn();
            assertThat(runtime.decoderDescriptor()).isInstanceOf(ExpressionDecoder.Descriptor.class);
            var physical = new ElasticsearchColumnHandle(List.of(runtime.remoteName()), BIGINT, new IndexMetadata.PrimitiveType("long"), new BigintDecoder.Descriptor(runtime.remoteName()), true);
            var projections = List.of(expression, new Variable("raw_alias", BIGINT));
            var result = metadata.applyProjection(session, input.withColumns(Set.of(column, physical)), projections, Map.of("v", column, "raw_alias", physical));
            assertThat(result.map(value -> value.getProjections()).orElse(projections)).contains(expression);
            result.ifPresent(value -> assertThat(value.getAssignments()).allMatch(assignment -> !(((ElasticsearchColumnHandle) assignment.getColumn()).decoderDescriptor() instanceof ExpressionDecoder.Descriptor)));
        }
        finally {
            client.close();
        }
    }

    @Test
    void testLosslessIntegerCastProjectionPreservesSafetyAndDistinctOutputs()
            throws Exception
    {
        ElasticsearchConfig config = new ElasticsearchConfig().setHosts(List.of("localhost"));
        var client = new ElasticsearchClient(config, Optional.empty(), Optional.empty());
        try {
            var metadata = new RuleBasedElasticsearchMetadata(TESTING_TYPE_MANAGER, client, config);
            for (boolean safe : List.of(false, true)) {
                var column = new ElasticsearchColumnHandle(List.of("value"), INTEGER, new IndexMetadata.PrimitiveType("integer"), new IntegerDecoder.Descriptor("value"), true, safe);
                var variable = new Variable("v", INTEGER);
                var cast = new Call(BIGINT, CAST_FUNCTION_NAME, List.of(variable));
                var input = withRemotePredicate(new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty()), Optional.of(new Term("id", 1L)));
                var result = metadata.applyProjection(TestingConnectorSession.SESSION, input, List.of(variable, cast), Map.of("v", column)).orElseThrow();
                assertThat(result.getProjections()).allMatch(Variable.class::isInstance);
                assertThat(result.getAssignments()).hasSize(2);
                assertThat(result.getAssignments().stream().map(assignment -> assignment.getVariable()).distinct().count()).isEqualTo(2);
                var widened = result.getAssignments().stream().map(assignment -> (ElasticsearchColumnHandle) assignment.getColumn())
                        .filter(handle -> handle.type().equals(BIGINT)).findFirst().orElseThrow();
                assertThat(widened.path()).isEqualTo(column.path());
                assertThat(widened.supportsQueryShapes()).isEqualTo(safe);
                assertThat(widened.decoderDescriptor()).isInstanceOf(BigintDecoder.Descriptor.class);
                assertThat(((ElasticsearchTableHandle) result.getHandle()).remotePredicate()).isEqualTo(input.remotePredicate());
            }
        }
        finally {
            client.close();
        }
    }

    @Test
    void testProjectionPreservesAncestorCapabilityAndUsesFieldName()
            throws Exception
    {
        ElasticsearchConfig config = new ElasticsearchConfig().setHosts(List.of("localhost"));
        var client = new ElasticsearchClient(config, Optional.empty(), Optional.empty());
        try {
            var metadata = new RuleBasedElasticsearchMetadata(TESTING_TYPE_MANAGER, client, config);
            var session = TestingConnectorSession.builder().setPropertyMetadata(new ElasticsearchSessionProperties(config).getSessionProperties()).build();
            var row = RowType.rowType(RowType.field("value", INTEGER));
            var descriptor = new RowDecoder.Descriptor("obj", List.of(new RowDecoder.NameAndDescriptor("value", new IntegerDecoder.Descriptor("obj.value"))));
            for (boolean ancestor : List.of(false, true)) {
                for (boolean child : List.of(false, true)) {
                    var mapping = new IndexMetadata.ObjectType(List.of(
                            new IndexMetadata.Field(false, false, "unsupported", new IndexMetadata.PrimitiveType("unsupported")),
                            new IndexMetadata.Field(false, false, "value", new IndexMetadata.PrimitiveType("integer"), child)));
                    var column = new ElasticsearchColumnHandle(List.of("obj"), row, mapping, descriptor, false, ancestor);
                    var input = withRemotePredicate(new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty()), Optional.of(new Term("id", 1L)));
                    var result = metadata.applyProjection(
                            session,
                            input,
                            List.of(new FieldDereference(INTEGER, new Variable("obj", row), 0)),
                            Map.of("obj", column)).orElseThrow();
                    var projected = (ElasticsearchColumnHandle) result.getAssignments().getFirst().getColumn();
                    assertThat(projected.name()).isEqualTo("obj.value");
                    assertThat(projected.supportsQueryShapes()).isEqualTo(ancestor && child);
                    assertThat(projected.elasticsearchType()).isEqualTo(new IndexMetadata.PrimitiveType("integer"));
                    assertThat(((ElasticsearchTableHandle) result.getHandle()).remotePredicate()).isEqualTo(input.remotePredicate());
                }
            }
        }
        finally {
            client.close();
        }
    }
}
