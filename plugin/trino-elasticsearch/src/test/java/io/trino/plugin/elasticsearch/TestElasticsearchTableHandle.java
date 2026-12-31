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

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import io.airlift.json.JsonCodec;
import io.airlift.json.JsonCodecFactory;
import io.airlift.json.JsonMapperProvider;
import io.trino.metadata.HandleJsonModule;
import io.trino.metadata.HandleResolver;
import io.trino.plugin.elasticsearch.client.IndexMetadata.PrimitiveType;
import io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.type.TimestampWithTimeZoneType;
import io.trino.type.InternalTypeManager;
import io.trino.type.TypeDeserializer;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalLong;

import static io.trino.plugin.elasticsearch.ElasticsearchTableHandle.Type.SCAN;
import static io.trino.plugin.elasticsearch.expression.ElasticsearchRemotePredicate.Enforcement.PREFILTER;
import static org.assertj.core.api.Assertions.assertThat;

public class TestElasticsearchTableHandle
{
    @Test
    void testPrimitiveIndexCapabilityRoundTrip()
    {
        JsonCodec<PrimitiveType> codec = new JsonCodecFactory(new JsonMapperProvider().get()).jsonCodec(PrimitiveType.class);
        PrimitiveType type = new PrimitiveType("keyword", Optional.empty(), true, true, false);
        assertThat(codec.fromJson(codec.toJson(type))).isEqualTo(type);
        assertThat(codec.fromJson(codec.toJson(type)).indexed()).isFalse();
    }

    private static final JsonCodec<ElasticsearchTableHandle> TABLE_CODEC = new JsonCodecFactory(new JsonMapperProvider().get())
            .jsonCodec(ElasticsearchTableHandle.class);
    private static final JsonCodec<ConnectorTableHandle> CONNECTOR_TABLE_CODEC = connectorTableCodec();

    private static JsonCodec<ConnectorTableHandle> connectorTableCodec()
    {
        JsonMapper mapper = new JsonMapperProvider().get();
        mapper.registerModule(HandleJsonModule.tableHandleModule(new HandleResolver()));
        return new JsonCodecFactory(mapper).jsonCodec(ConnectorTableHandle.class);
    }

    @Test
    public void testRemotePredicateJsonRoundTrip()
    {
        ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.And(ImmutableList.of(
                new ElasticsearchRemotePredicate.ArrayScript("Numbers", "return params.value > 0;", ImmutableMap.of(
                        "field", ElasticsearchRemotePredicate.Value.of("Numbers"),
                        "value", ElasticsearchRemotePredicate.Value.of(2L))),
                new ElasticsearchRemotePredicate.ScalarScript("Word", "return params.field != null;", ImmutableMap.of("field", ElasticsearchRemotePredicate.Value.of("Word"))),
                new ElasticsearchRemotePredicate.Term("status.keyword", "active"),
                new ElasticsearchRemotePredicate.MatchNone(),
                new ElasticsearchRemotePredicate.Terms("id", ImmutableList.of(1L, 2L, 3L)),
                new ElasticsearchRemotePredicate.Range(
                        "score",
                        Optional.of(new ElasticsearchRemotePredicate.Bound(1.5, true)),
                        Optional.empty()),
                new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrase("description", "apache trino"),
                        PREFILTER)));

        ElasticsearchTableHandle handle = new ElasticsearchTableHandle(
                SCAN,
                "default",
                "events",
                TupleDomain.all(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                Optional.empty(),
                OptionalLong.empty(),
                ImmutableList.of(),
                ImmutableSet.of(),
                Optional.empty(),
                Optional.of(predicate));

        String json = TABLE_CODEC.toJson(handle);
        ElasticsearchTableHandle copy = TABLE_CODEC.fromJson(json);

        assertThat(json).contains("\"@type\":\"and\"");
        assertThat(json).contains("\"@type\":\"enforced\"");
        assertThat(json).contains("\"enforcement\":\"PREFILTER\"");
        assertThat(copy).isEqualTo(handle);
        assertThat(copy.remotePredicate()).contains(predicate);
    }

    @Test
    public void testRemotePredicateJsonRoundTripThroughConnectorHandleCodec()
    {
        ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.And(ImmutableList.of(
                new ElasticsearchRemotePredicate.ScalarScript("Word", "return params.field != null;", ImmutableMap.of("field", ElasticsearchRemotePredicate.Value.of("Word"))),
                new ElasticsearchRemotePredicate.Term("status.keyword", "active"),
                new ElasticsearchRemotePredicate.Enforced(
                        new ElasticsearchRemotePredicate.MatchPhrase("description", "apache trino"),
                        PREFILTER)));

        ElasticsearchTableHandle handle = new ElasticsearchTableHandle(
                SCAN,
                "default",
                "events",
                TupleDomain.all(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                Optional.empty(),
                OptionalLong.empty(),
                ImmutableList.of(),
                ImmutableSet.of(),
                Optional.empty(),
                Optional.of(predicate));

        String json = CONNECTOR_TABLE_CODEC.toJson(handle);
        ConnectorTableHandle copy = CONNECTOR_TABLE_CODEC.fromJson(json);

        assertThat(json).contains("\"remotePredicate\":{");
        assertThat(json).contains("\"@type\":\"and\"");
        assertThat(copy).isEqualTo(handle);
    }

    @Test
    public void testCopyOperationsPreserveRemotePredicate()
    {
        ElasticsearchRemotePredicate predicate = new ElasticsearchRemotePredicate.Term("status.keyword", "active");
        ElasticsearchTableHandle handle = new ElasticsearchTableHandle(
                SCAN,
                "default",
                "events",
                TupleDomain.all(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                ImmutableMap.of(),
                Optional.empty(),
                OptionalLong.empty(),
                ImmutableList.of(),
                ImmutableSet.of(),
                Optional.empty(),
                Optional.of(predicate));

        assertThat(handle.withColumns(ImmutableSet.of()).remotePredicate()).contains(predicate);
        assertThat(handle.withConstraint(TupleDomain.<ColumnHandle>all()).remotePredicate()).contains(predicate);
        assertThat(handle.withTopN(10, ImmutableList.of()).remotePredicate()).contains(predicate);
    }

    @Test
    public void testLegacyConstructorHasNoRemotePredicate()
    {
        ElasticsearchTableHandle handle = new ElasticsearchTableHandle(SCAN, "default", "events", Optional.empty());

        assertThat(handle.remotePredicate()).isEmpty();
    }

    @Test
    public void testTemporalDecoderDescriptorsJsonRoundTrip()
    {
        JsonMapper mapper = new JsonMapperProvider().get();
        mapper.registerModule(new SimpleModule()
                .addDeserializer(io.trino.spi.type.Type.class, new TypeDeserializer(InternalTypeManager.TESTING_TYPE_MANAGER)));
        JsonCodec<DecoderDescriptor> codec = new JsonCodecFactory(mapper).jsonCodec(DecoderDescriptor.class);

        DecoderDescriptor dateDesc = new io.trino.plugin.elasticsearch.decoders.DateDecoder.Descriptor("d");
        assertThat(codec.fromJson(codec.toJson(dateDesc))).isEqualTo(dateDesc);

        DecoderDescriptor tzDesc = new io.trino.plugin.elasticsearch.decoders.TimestampWithTimeZoneDecoder.Descriptor("tz", "Asia/Ho_Chi_Minh");
        assertThat(codec.fromJson(codec.toJson(tzDesc))).isEqualTo(tzDesc);

        ElasticsearchTemporalBucket bucket = new ElasticsearchTemporalBucket(
                "ts",
                ImmutableList.of("ts"),
                ElasticsearchTemporalBucket.Kind.DATE_TRUNC,
                ElasticsearchTemporalBucket.CalendarUnit.MONTH,
                "Asia/Ho_Chi_Minh",
                Optional.of("Asia/Ho_Chi_Minh"),
                0L,
                TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS);
        DecoderDescriptor bucketDesc = new io.trino.plugin.elasticsearch.decoders.TemporalBucketDecoder.Descriptor(
                bucket,
                new io.trino.plugin.elasticsearch.decoders.TimestampDecoder.Descriptor("ts"));
        String bucketJson = codec.toJson(bucketDesc);
        assertThat(bucketJson).contains("\"@type\":\"temporalBucket\"");
        assertThat(codec.fromJson(bucketJson)).isEqualTo(bucketDesc);
    }
}
