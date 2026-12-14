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
import io.airlift.units.Duration;
import io.airlift.units.MinDuration;
import jakarta.validation.constraints.Min;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.airlift.configuration.testing.ConfigAssertions.assertFullMapping;
import static io.airlift.configuration.testing.ConfigAssertions.assertRecordedDefaults;
import static io.airlift.configuration.testing.ConfigAssertions.recordDefaults;
import static io.airlift.testing.ValidationAssertions.assertFailsValidation;
import static io.airlift.testing.ValidationAssertions.assertValidates;
import static io.trino.plugin.elasticsearch.ElasticsearchConfig.Security.AWS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;

public class TestElasticsearchConfig
{
    @Test
    public void testDefaults()
    {
        assertRecordedDefaults(recordDefaults(ElasticsearchConfig.class)
                .setHosts(null)
                .setPort(9200)
                .setDefaultSchema("default")
                .setScrollSize(1000)
                .setSchemaInferenceEnabled(true)
                .setSearchStrategy(ElasticsearchConfig.SearchStrategy.SCROLL)
                .setResponseDecoder(ElasticsearchConfig.ResponseDecoder.MATERIALIZED)
                .setScrollTimeout(new Duration(1, MINUTES))
                .setRequestTimeout(new Duration(10, SECONDS))
                .setConnectTimeout(new Duration(1, SECONDS))
                .setBackoffInitDelay(new Duration(500, MILLISECONDS))
                .setBackoffMaxDelay(new Duration(20, SECONDS))
                .setMaxRetryTime(new Duration(30, SECONDS))
                .setNodeRefreshInterval(new Duration(1, MINUTES))
                .setMaxHttpConnections(25)
                .setHttpThreadCount(Runtime.getRuntime().availableProcessors())
                .setTlsEnabled(false)
                .setKeystorePath(null)
                .setKeystorePassword(null)
                .setTrustStorePath(null)
                .setTruststorePassword(null)
                .setVerifyHostnames(true)
                .setIgnorePublishAddress(false)
                .setSecurity(null)
                .setStatisticsEnabled(true)
                .setStatisticsMaxIndexDocuments(20_000_000)
                .setStatisticsMaxColumns(32)
                .setStatisticsRequestTimeout(new Duration(5, SECONDS))
                .setDynamicFilteringWaitTimeout(new Duration(5, SECONDS))
                .setDynamicFilteringMaxValues(50_000)
                .setDynamicFilteringTermsBatchSize(1_000)
                .setDynamicFilteringMaxQueryBytes(1_048_576)
                .setKeywordSubfieldPushdownWithIgnoreAbove(false)
                .setAggregationPushdownEnabled(true)
                .setArrayScriptPushdownEnabled(false)
                .setScalarScriptPushdownEnabled(true)
                .setAggregationPageSize(10_000)
                .setFullTextPushdownMode(FullTextPushdownMode.DISABLED)
                .setInferredArrayPushdownMode(InferredArrayPushdownMode.PREFILTER));
    }

    @Test
    public void testExplicitPropertyMappings()
            throws IOException
    {
        Path keystoreFile = Files.createTempFile(null, null);
        Path truststoreFile = Files.createTempFile(null, null);

        Map<String, String> properties = ImmutableMap.<String, String>builder()
                .put("elasticsearch.host", "example.com")
                .put("elasticsearch.port", "9999")
                .put("elasticsearch.default-schema-name", "test")
                .put("elasticsearch.scroll-size", "4000")
                .put("elasticsearch.schema-inference.enabled", "false")
                .put("elasticsearch.search-strategy", "PIT")
                .put("elasticsearch.response-decoder", "STREAMING")
                .put("elasticsearch.scroll-timeout", "20s")
                .put("elasticsearch.request-timeout", "1s")
                .put("elasticsearch.connect-timeout", "10s")
                .put("elasticsearch.backoff-init-delay", "100ms")
                .put("elasticsearch.backoff-max-delay", "15s")
                .put("elasticsearch.max-retry-time", "10s")
                .put("elasticsearch.node-refresh-interval", "10m")
                .put("elasticsearch.max-http-connections", "100")
                .put("elasticsearch.http-thread-count", "30")
                .put("elasticsearch.tls.enabled", "true")
                .put("elasticsearch.tls.keystore-path", keystoreFile.toString())
                .put("elasticsearch.tls.keystore-password", "keystore-password")
                .put("elasticsearch.tls.truststore-path", truststoreFile.toString())
                .put("elasticsearch.tls.truststore-password", "truststore-password")
                .put("elasticsearch.tls.verify-hostnames", "false")
                .put("elasticsearch.ignore-publish-address", "true")
                .put("elasticsearch.security", "AWS")
                .put("elasticsearch.statistics.enabled", "false")
                .put("elasticsearch.statistics.max-index-documents", "5000000")
                .put("elasticsearch.statistics.max-statistics-columns", "16")
                .put("elasticsearch.statistics.request-timeout", "20s")
                .put("elasticsearch.dynamic-filtering.wait-timeout", "10s")
                .put("elasticsearch.dynamic-filtering.max-values", "12000")
                .put("elasticsearch.dynamic-filtering.terms-batch-size", "500")
                .put("elasticsearch.dynamic-filtering.max-query-bytes", "262144")
                .put("elasticsearch.keyword-subfield-pushdown-with-ignore-above", "true")
                .put("elasticsearch.aggregation-pushdown.enabled", "false")
                .put("elasticsearch.array-script-pushdown.enabled", "true")
                .put("elasticsearch.scalar-script-pushdown.enabled", "false")
                .put("elasticsearch.aggregation-page-size", "2")
                .put("elasticsearch.full-text-pushdown", "SAFE")
                .put("elasticsearch.inferred-array-pushdown", "EXACT")
                .buildOrThrow();

        ElasticsearchConfig expected = new ElasticsearchConfig()
                .setHosts(Arrays.asList("example.com"))
                .setPort(9999)
                .setDefaultSchema("test")
                .setScrollSize(4000)
                .setSchemaInferenceEnabled(false)
                .setSearchStrategy(ElasticsearchConfig.SearchStrategy.PIT)
                .setResponseDecoder(ElasticsearchConfig.ResponseDecoder.STREAMING)
                .setScrollTimeout(new Duration(20, SECONDS))
                .setRequestTimeout(new Duration(1, SECONDS))
                .setConnectTimeout(new Duration(10, SECONDS))
                .setBackoffInitDelay(new Duration(100, MILLISECONDS))
                .setBackoffMaxDelay(new Duration(15, SECONDS))
                .setMaxRetryTime(new Duration(10, SECONDS))
                .setNodeRefreshInterval(new Duration(10, MINUTES))
                .setMaxHttpConnections(100)
                .setHttpThreadCount(30)
                .setTlsEnabled(true)
                .setKeystorePath(keystoreFile.toFile())
                .setKeystorePassword("keystore-password")
                .setTrustStorePath(truststoreFile.toFile())
                .setTruststorePassword("truststore-password")
                .setVerifyHostnames(false)
                .setIgnorePublishAddress(true)
                .setSecurity(AWS)
                .setStatisticsEnabled(false)
                .setStatisticsMaxIndexDocuments(5_000_000)
                .setStatisticsMaxColumns(16)
                .setStatisticsRequestTimeout(new Duration(20, SECONDS))
                .setDynamicFilteringWaitTimeout(new Duration(10, SECONDS))
                .setDynamicFilteringMaxValues(12_000)
                .setDynamicFilteringTermsBatchSize(500)
                .setDynamicFilteringMaxQueryBytes(262_144)
                .setKeywordSubfieldPushdownWithIgnoreAbove(true)
                .setAggregationPushdownEnabled(false)
                .setArrayScriptPushdownEnabled(true)
                .setScalarScriptPushdownEnabled(false)
                .setAggregationPageSize(2)
                .setFullTextPushdownMode(FullTextPushdownMode.SAFE)
                .setInferredArrayPushdownMode(InferredArrayPushdownMode.EXACT);

        assertFullMapping(properties, expected);
    }

    @Test
    public void testAggregationPageSizeValidation()
    {
        assertFailsValidation(new ElasticsearchConfig().setHosts(List.of("localhost")).setAggregationPageSize(0),
                "aggregationPageSize",
                "must be greater than or equal to 1",
                Min.class);
        assertValidates(new ElasticsearchConfig().setHosts(List.of("localhost")).setAggregationPageSize(1));
    }

    @Test
    public void testStatisticsRequestTimeoutValidation()
    {
        assertFailsValidation(
                new ElasticsearchConfig()
                        .setHosts(List.of("localhost"))
                        .setStatisticsRequestTimeout(new Duration(0, MILLISECONDS)),
                "statisticsRequestTimeout",
                "must be greater than or equal to 1ms",
                MinDuration.class);

        assertFailsValidation(
                new ElasticsearchConfig()
                        .setHosts(List.of("localhost"))
                        .setStatisticsRequestTimeout(new Duration(0.1, MILLISECONDS)),
                "statisticsRequestTimeout",
                "must be greater than or equal to 1ms",
                MinDuration.class);

        assertValidates(
                new ElasticsearchConfig()
                        .setHosts(List.of("localhost"))
                        .setStatisticsRequestTimeout(new Duration(1, MILLISECONDS)));
    }
}
