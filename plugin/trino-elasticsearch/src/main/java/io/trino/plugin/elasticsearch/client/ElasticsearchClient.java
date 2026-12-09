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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.Cache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.inject.Inject;
import io.airlift.json.JsonCodec;
import io.airlift.json.JsonMapperProvider;
import io.airlift.log.Logger;
import io.airlift.stats.TimeStat;
import io.airlift.units.Duration;
import io.trino.cache.EvictableCacheBuilder;
import io.trino.plugin.elasticsearch.AwsSecurityConfig;
import io.trino.plugin.elasticsearch.ElasticsearchConfig;
import io.trino.plugin.elasticsearch.ElasticsearchPushdownDiagnostics;
import io.trino.plugin.elasticsearch.PasswordConfig;
import io.trino.spi.TrinoException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.nio.client.HttpAsyncClientBuilder;
import org.apache.http.impl.nio.reactor.IOReactorConfig;
import org.apache.http.message.BasicHeader;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.weakref.jmx.Managed;
import org.weakref.jmx.Nested;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;

import javax.net.ssl.SSLContext;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Throwables.throwIfUnchecked;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static io.airlift.concurrent.Threads.daemonThreadsNamed;
import static io.airlift.json.JsonCodec.jsonCodec;
import static io.trino.cache.CacheUtils.uncheckedCacheGet;
import static io.trino.plugin.base.ssl.SslUtils.createSSLContext;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_CONNECTION_ERROR;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_INVALID_METADATA;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_INVALID_RESPONSE;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_QUERY_FAILURE;
import static io.trino.plugin.elasticsearch.ElasticsearchErrorCode.ELASTICSEARCH_SSL_INITIALIZATION_FAILURE;
import static java.lang.StrictMath.toIntExact;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

public class ElasticsearchClient
{
    private static final Logger LOG = Logger.get(ElasticsearchClient.class);

    private static final JsonCodec<SearchShardsResponse> SEARCH_SHARDS_RESPONSE_CODEC = jsonCodec(SearchShardsResponse.class);
    private static final JsonCodec<NodesResponse> NODES_RESPONSE_CODEC = jsonCodec(NodesResponse.class);
    private static final JsonMapper JSON_MAPPER = new JsonMapperProvider().get();
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private static final Pattern ADDRESS_PATTERN = Pattern.compile("((?<cname>[^/]+)/)?(?<ip>.+):(?<port>\\d+)");
    private static final Set<String> NODE_ROLES = ImmutableSet.of("data", "data_content", "data_hot", "data_warm", "data_cold", "data_frozen");

    private final BackpressureRestClient client;
    private final ElasticsearchPushdownDiagnostics diagnostics;
    private final SearchResponseDecoder searchResponseDecoder;
    private final int scrollSize;
    private final boolean pointInTimeSearchEnabled;
    private volatile boolean pointInTimeSupported;
    private volatile Boolean docValuePatternQueriesSupported;
    private final Duration scrollTimeout;
    private final int requestTimeoutMillis;
    private final int statisticsRequestTimeoutMillis;

    private final AtomicReference<Set<ElasticsearchNode>> nodes = new AtomicReference<>(ImmutableSet.of());
    private final ScheduledExecutorService executor = newSingleThreadScheduledExecutor(daemonThreadsNamed("NodeRefresher"));
    private final AtomicBoolean started = new AtomicBoolean();
    private final Duration refreshInterval;
    private final boolean tlsEnabled;
    private final boolean ignorePublishAddress;
    private final boolean keywordSubfieldPushdownWithIgnoreAbove;
    private final boolean schemaInferenceEnabled;
    private final Cache<InferenceKey, Optional<IndexMetadata.ObjectType>> inferredSchemas = EvictableCacheBuilder.newBuilder()
            .maximumSize(512)
            .expireAfterWrite(java.time.Duration.ofMinutes(5))
            .build();

    private final TimeStat searchStats = new TimeStat(MILLISECONDS);
    private final TimeStat nextPageStats = new TimeStat(MILLISECONDS);
    private final TimeStat countStats = new TimeStat(MILLISECONDS);
    private final TimeStat backpressureStats = new TimeStat(MILLISECONDS);

    public ElasticsearchClient(
            ElasticsearchConfig config,
            Optional<AwsSecurityConfig> awsSecurityConfig,
            Optional<PasswordConfig> passwordConfig)
    {
        this(config, awsSecurityConfig, passwordConfig, new ElasticsearchPushdownDiagnostics());
    }

    @Inject
    public ElasticsearchClient(
            ElasticsearchConfig config,
            Optional<AwsSecurityConfig> awsSecurityConfig,
            Optional<PasswordConfig> passwordConfig,
            ElasticsearchPushdownDiagnostics diagnostics)
    {
        client = createClient(config, awsSecurityConfig, passwordConfig, backpressureStats, diagnostics);
        this.diagnostics = requireNonNull(diagnostics, "diagnostics is null");

        this.ignorePublishAddress = config.isIgnorePublishAddress();
        this.scrollSize = config.getScrollSize();
        this.pointInTimeSearchEnabled = config.getSearchStrategy() == ElasticsearchConfig.SearchStrategy.PIT;
        this.searchResponseDecoder = switch (config.getResponseDecoder()) {
            case MATERIALIZED -> new MaterializedSearchResponseDecoder();
            case STREAMING -> new StreamingSearchResponseDecoder();
        };
        this.scrollTimeout = config.getScrollTimeout();
        this.requestTimeoutMillis = toIntExact(config.getRequestTimeout().toMillis());
        this.statisticsRequestTimeoutMillis = toIntExact(config.getStatisticsRequestTimeout().toMillis());
        this.refreshInterval = config.getNodeRefreshInterval();
        this.tlsEnabled = config.isTlsEnabled();
        this.keywordSubfieldPushdownWithIgnoreAbove = config.isKeywordSubfieldPushdownWithIgnoreAbove();
        this.schemaInferenceEnabled = config.isSchemaInferenceEnabled();
    }

    @PostConstruct
    public void initialize()
    {
        if (!started.getAndSet(true)) {
            // do the first refresh eagerly
            refreshNodes();

            executor.scheduleWithFixedDelay(this::refreshNodes, refreshInterval.toMillis(), refreshInterval.toMillis(), MILLISECONDS);
        }
    }

    @PreDestroy
    public void close()
            throws IOException
    {
        executor.shutdownNow();
        client.close();
    }

    private void refreshNodes()
    {
        // discover other nodes in the cluster and add them to the client
        try {
            Set<ElasticsearchNode> nodes = fetchNodes();

            HttpHost[] hosts = nodes.stream()
                    .map(ElasticsearchNode::address)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .map(address -> HttpHost.create(format("%s://%s", tlsEnabled ? "https" : "http", address)))
                    .toArray(HttpHost[]::new);

            if (hosts.length > 0 && !ignorePublishAddress) {
                client.setHosts(hosts);
            }

            this.nodes.set(nodes);
        }
        catch (Throwable e) {
            // Catch all exceptions here since throwing an exception from executor#scheduleWithFixedDelay method
            // suppresses all future scheduled invocations
            LOG.error(e, "Error refreshing nodes");
        }
    }

    private static BackpressureRestClient createClient(
            ElasticsearchConfig config,
            Optional<AwsSecurityConfig> awsSecurityConfig,
            Optional<PasswordConfig> passwordConfig,
            TimeStat backpressureStats,
            ElasticsearchPushdownDiagnostics diagnostics)
    {
        RestClientBuilder builder = RestClient.builder(
                config.getHosts().stream()
                        .map(httpHost -> new HttpHost(httpHost, config.getPort(), config.isTlsEnabled() ? "https" : "http"))
                        .toArray(HttpHost[]::new));

        builder.setHttpClientConfigCallback(_ -> {
            RequestConfig requestConfig = RequestConfig.custom()
                    .setConnectTimeout(toIntExact(config.getConnectTimeout().toMillis()))
                    .setSocketTimeout(toIntExact(config.getRequestTimeout().toMillis()))
                    .build();

            IOReactorConfig reactorConfig = IOReactorConfig.custom()
                    .setIoThreadCount(config.getHttpThreadCount())
                    .build();

            // the client builder passed to the call-back is configured to use system properties, which makes it
            // impossible to configure concurrency settings, so we need to build a new one from scratch
            HttpAsyncClientBuilder clientBuilder = HttpAsyncClientBuilder.create()
                    .setDefaultRequestConfig(requestConfig)
                    .setDefaultIOReactorConfig(reactorConfig)
                    .setMaxConnPerRoute(config.getMaxHttpConnections())
                    .setMaxConnTotal(config.getMaxHttpConnections());
            if (config.isTlsEnabled()) {
                buildSslContext(config.getKeystorePath(), config.getKeystorePassword(), config.getTrustStorePath(), config.getTruststorePassword())
                        .ifPresent(clientBuilder::setSSLContext);

                if (!config.isVerifyHostnames()) {
                    clientBuilder.setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE);
                }
            }

            passwordConfig.ifPresent(securityConfig -> {
                CredentialsProvider credentials = new BasicCredentialsProvider();
                credentials.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(securityConfig.getUser(), securityConfig.getPassword()));
                clientBuilder.setDefaultCredentialsProvider(credentials);
            });

            awsSecurityConfig.ifPresent(securityConfig -> clientBuilder.addInterceptorLast(new AwsRequestSigner(
                    securityConfig.getRegion(),
                    getAwsCredentialsProvider(securityConfig))));

            return clientBuilder;
        });

        return new BackpressureRestClient(builder.build(), config, backpressureStats, diagnostics);
    }

    private static AwsCredentialsProvider getAwsCredentialsProvider(AwsSecurityConfig config)
    {
        AwsCredentialsProvider credentialsProvider = DefaultCredentialsProvider.create();

        if (config.getAccessKey().isPresent() && config.getSecretKey().isPresent()) {
            credentialsProvider = StaticCredentialsProvider.create(AwsBasicCredentials.create(
                    config.getAccessKey().get(),
                    config.getSecretKey().get()));
        }

        if (config.getIamRole().isPresent()) {
            StsAssumeRoleCredentialsProvider.Builder credentialsProviderBuilder = StsAssumeRoleCredentialsProvider.builder()
                    .stsClient(StsClient.builder()
                            .region(Region.of(config.getRegion()))
                            .credentialsProvider(credentialsProvider)
                            .build())
                    .refreshRequest(request -> {
                        request
                                .roleArn(config.getIamRole().get())
                                .roleSessionName("trino-session");
                        config.getExternalId().ifPresent(request::externalId);
                    });
            credentialsProvider = credentialsProviderBuilder.build();
        }

        return credentialsProvider;
    }

    private static Optional<SSLContext> buildSslContext(
            Optional<File> keyStorePath,
            Optional<String> keyStorePassword,
            Optional<File> trustStorePath,
            Optional<String> trustStorePassword)
    {
        if (keyStorePath.isEmpty() && trustStorePath.isEmpty()) {
            return Optional.empty();
        }

        try {
            return Optional.of(createSSLContext(keyStorePath, keyStorePassword, trustStorePath, trustStorePassword));
        }
        catch (GeneralSecurityException | IOException e) {
            throw new TrinoException(ELASTICSEARCH_SSL_INITIALIZATION_FAILURE, e);
        }
    }

    private Set<ElasticsearchNode> fetchNodes()
    {
        NodesResponse nodesResponse = doRequest("/_nodes/http", NODES_RESPONSE_CODEC::fromJson);

        ImmutableSet.Builder<ElasticsearchNode> result = ImmutableSet.builder();
        for (Entry<String, NodesResponse.Node> entry : nodesResponse.getNodes().entrySet()) {
            String nodeId = entry.getKey();
            NodesResponse.Node node = entry.getValue();

            if (!Sets.intersection(node.getRoles(), NODE_ROLES).isEmpty()) {
                Optional<String> address = node.getAddress()
                        .flatMap(ElasticsearchClient::extractAddress);

                result.add(new ElasticsearchNode(nodeId, address));
            }
        }

        return result.build();
    }

    public Set<ElasticsearchNode> getNodes()
    {
        return nodes.get();
    }

    public List<Shard> getSearchShards(String index)
    {
        Map<String, ElasticsearchNode> nodeById = getNodes().stream()
                .collect(toImmutableMap(ElasticsearchNode::id, Function.identity()));

        SearchShardsResponse shardsResponse = doRequest(format("/%s/_search_shards", index), SEARCH_SHARDS_RESPONSE_CODEC::fromJson);

        ImmutableList.Builder<Shard> shards = ImmutableList.builder();
        List<ElasticsearchNode> nodes = ImmutableList.copyOf(nodeById.values());

        for (List<SearchShardsResponse.Shard> shardGroup : shardsResponse.getShardGroups()) {
            Optional<SearchShardsResponse.Shard> candidate = shardGroup.stream()
                    .filter(shard -> shard.getNode() != null && nodeById.containsKey(shard.getNode()))
                    .min(this::shardPreference);

            SearchShardsResponse.Shard chosen;
            ElasticsearchNode node;
            if (candidate.isEmpty()) {
                // pick an arbitrary shard with and assign to an arbitrary node
                chosen = shardGroup.stream()
                        .min(this::shardPreference)
                        .get();
                node = nodes.get(chosen.getShard() % nodes.size());
            }
            else {
                chosen = candidate.get();
                node = nodeById.get(chosen.getNode());
            }

            shards.add(new Shard(chosen.getIndex(), chosen.getShard(), node.address()));
        }

        return shards.build();
    }

    private int shardPreference(SearchShardsResponse.Shard left, SearchShardsResponse.Shard right)
    {
        // Favor non-primary shards
        if (left.isPrimary() == right.isPrimary()) {
            return 0;
        }

        return left.isPrimary() ? 1 : -1;
    }

    public boolean indexExists(String index)
    {
        String path = format("/%s/_mappings", index);

        try {
            Response response = client.performRequest("GET", path);

            return response.getStatusLine().getStatusCode() == 200;
        }
        catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return false;
            }
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
    }

    public List<String> getIndexes()
    {
        return getIndexes(true);
    }

    private List<String> getIndexes(boolean requireMappedFields)
    {
        return doRequest("/_cat/indices?h=index,docs.count,docs.deleted&format=json&s=index:asc", body -> {
            try {
                ImmutableList.Builder<String> result = ImmutableList.builder();
                JsonNode root = JSON_MAPPER.readTree(body);
                for (int i = 0; i < root.size(); i++) {
                    String index = root.get(i).get("index").asText();
                    // make sure the index has mappings we can use to derive the schema
                    int docsCount = root.get(i).get("docs.count").asInt();
                    int deletedDocsCount = root.get(i).get("docs.deleted").asInt();
                    if (requireMappedFields && docsCount == 0 && deletedDocsCount == 0) {
                        try {
                            // without documents, the index won't have any dynamic mappings, but maybe there are some explicit ones
                            if (getIndexMetadata(index, keywordSubfieldPushdownWithIgnoreAbove, false, false).schema().fields().isEmpty()) {
                                continue;
                            }
                        }
                        catch (TrinoException e) {
                            if (e.getErrorCode().equals(ELASTICSEARCH_INVALID_METADATA.toErrorCode())) {
                                continue;
                            }
                            if (e.getCause() instanceof ResponseException cause && cause.getResponse().getStatusLine().getStatusCode() == 404) {
                                continue;
                            }
                            throw e;
                        }
                    }
                    result.add(index);
                }
                return result.build();
            }
            catch (IOException e) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
            }
        });
    }

    public Map<String, List<String>> getAliases()
    {
        return doRequest("/_aliases", body -> {
            try {
                ImmutableMap.Builder<String, List<String>> result = ImmutableMap.builder();
                JsonNode root = JSON_MAPPER.readTree(body);

                for (Entry<String, JsonNode> element : root.properties()) {
                    JsonNode aliases = element.getValue().get("aliases");
                    Iterator<String> aliasNames = aliases.fieldNames();
                    if (aliasNames.hasNext()) {
                        result.put(element.getKey(), ImmutableList.copyOf(aliasNames));
                    }
                }
                return result.buildOrThrow();
            }
            catch (IOException e) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
            }
        });
    }

    public boolean isKeywordSubfieldPushdownWithIgnoreAbove()
    {
        return keywordSubfieldPushdownWithIgnoreAbove;
    }

    public IndexMetadata getIndexMetadata(String index)
    {
        return getIndexMetadata(index, keywordSubfieldPushdownWithIgnoreAbove);
    }

    public IndexMetadata getIndexMetadata(String index, boolean useBoundedKeyword)
    {
        return getIndexMetadata(index, useBoundedKeyword, false, schemaInferenceEnabled);
    }

    public IndexMetadata getIndexMetadataForStatistics(String index, boolean useBoundedKeyword)
    {
        return getIndexMetadata(index, useBoundedKeyword, true, false);
    }

    private IndexMetadata getIndexMetadata(String index, boolean useBoundedKeyword, boolean statisticsRequest, boolean infer)
    {
        String path = statisticsRequest
                ? format("/%s/_mappings", index)
                : format("/%s?flat_settings=true&filter_path=*.mappings,*.settings", index);

        return doRequest(path, statisticsRequest, body -> {
            try {
                JsonNode indices = JSON_MAPPER.readTree(body);
                if (indices.isEmpty()) {
                    return new IndexMetadata(new IndexMetadata.ObjectType(ImmutableList.of()));
                }
                IndexMetadata.ObjectType schema = ElasticsearchSchemaInference.merge(indices.properties().stream()
                        .map(entry -> infer
                                ? schemaForIndex(entry.getKey(), entry.getValue(), useBoundedKeyword)
                                : mappedSchema(entry.getValue().path("mappings"), useBoundedKeyword))
                        .toList());
                if (statisticsRequest) {
                    return new IndexMetadata(schema);
                }
                Map<String, Set<String>> ignoredMalformedFields = ImmutableMap.of();
                for (JsonNode indexMetadata : indices) {
                    if (ElasticsearchQueryShapeMapping.requiresFieldMappingDefaults(indexMetadata)) {
                        ignoredMalformedFields = fetchIgnoredMalformedFields(index);
                        break;
                    }
                }
                return new IndexMetadata(ElasticsearchQueryShapeMapping.apply(schema, indices, ignoredMalformedFields));
            }
            catch (IOException e) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
            }
        });
    }

    private IndexMetadata.ObjectType mappedSchema(JsonNode mappings, boolean useBoundedKeyword)
    {
        if (!mappings.has("properties") && mappings.elements().hasNext()) {
            mappings = mappings.elements().next();
        }
        JsonNode meta = mappings.path("_meta");
        JsonNode trino = nullSafeNode(meta, "trino");
        if (trino.isNull()) {
            trino = nullSafeNode(meta, "presto");
        }
        return parseType(mappings.path("properties"), trino, useBoundedKeyword, false);
    }

    private IndexMetadata.ObjectType schemaForIndex(String index, JsonNode definition, boolean useBoundedKeyword)
    {
        JsonNode mappings = definition.path("mappings");
        if (!mappings.path("properties").isObject()) {
            return mappedSchema(mappings, useBoundedKeyword);
        }

        ElasticsearchSchemaInference.ExplicitMetadata explicitMetadata = ElasticsearchSchemaInference.sanitizeExplicitMetadata(mappings);
        if (!ElasticsearchSchemaInference.needsInference(mappings, explicitMetadata.validMeta())) {
            if (!explicitMetadata.invalidPaths().isEmpty()) {
                LOG.warn("Ignoring invalid _meta.trino/_meta.presto entries %s on Elasticsearch index '%s'", explicitMetadata.invalidPaths(), index);
            }
            return parseType(mappings.path("properties"), explicitMetadata.validMeta(), useBoundedKeyword, false);
        }

        InferenceKey key = new InferenceKey(index, useBoundedKeyword, definition);
        Optional<IndexMetadata.ObjectType> cached;
        try {
            cached = uncheckedCacheGet(inferredSchemas, key, () -> inferSchema(index, definition, explicitMetadata, useBoundedKeyword));
        }
        catch (UncheckedExecutionException e) {
            throwIfUnchecked(e.getCause());
            throw e;
        }
        if (cached.isEmpty()) {
            // Use mapping types for an empty index and retry on the next metadata lookup.
            inferredSchemas.asMap().remove(key, cached);
            return parseType(mappings.path("properties"), explicitMetadata.validMeta(), useBoundedKeyword, false);
        }
        return cached.orElseThrow();
    }

    private Optional<IndexMetadata.ObjectType> inferSchema(String index, JsonNode definition, ElasticsearchSchemaInference.ExplicitMetadata explicitMetadata, boolean useBoundedKeyword)
    {
        JsonNode mappings = definition.path("mappings");
        if (!explicitMetadata.invalidPaths().isEmpty()) {
            LOG.warn("Ignoring invalid _meta.trino/_meta.presto entries %s on Elasticsearch index '%s' and falling back to schema inference for those fields", explicitMetadata.invalidPaths(), index);
        }
        IndexMetadata.ObjectType mapped = parseType(mappings.path("properties"), explicitMetadata.validMeta(), useBoundedKeyword, true);
        if (mapped.fields().isEmpty() || !mappings.path("_source").path("enabled").asBoolean(true)) {
            return Optional.of(mapped);
        }
        List<ElasticsearchSchemaInference.Sample> samples = fetchSchemaSample(index, JSON.objectNode().set("match_all", JSON.objectNode()));
        if (samples.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ElasticsearchSchemaInference.infer(mapped, definition, explicitMetadata.validMeta(), samples, queries -> fetchSchemaSamples(index, queries)));
    }

    private static ObjectNode schemaSampleRequest(ObjectNode query)
    {
        ObjectNode body = JSON.objectNode();
        body.put("size", 3);
        body.put("track_total_hits", false);
        body.putArray("sort").add("_doc");
        body.set("query", query);
        return body;
    }

    private List<ElasticsearchSchemaInference.Sample> fetchSchemaSample(String index, ObjectNode query)
    {
        try {
            Response response = client.performRequestWithTimeout(
                    "POST",
                    format("/%s/_search", index),
                    ImmutableMap.of("allow_partial_search_results", "false"),
                    new StringEntity(schemaSampleRequest(query).toString(), UTF_8),
                    requestTimeoutMillis,
                    new BasicHeader("Content-Type", "application/json"));
            try (InputStream stream = response.getEntity().getContent()) {
                return readSchemaSamples(index, JSON_MAPPER.readTree(stream));
            }
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_METADATA, format("Could not sample Elasticsearch index '%s' for schema inference. Provide _meta.trino for this index or retry.", index), e);
        }
    }

    private List<ElasticsearchSchemaInference.Sample> fetchSchemaSamples(String index, List<ObjectNode> queries)
    {
        if (queries.size() == 1) {
            return fetchSchemaSample(index, queries.getFirst());
        }

        StringBuilder payload = new StringBuilder();
        for (ObjectNode query : queries) {
            payload.append("{\"allow_partial_search_results\":false}\n").append(schemaSampleRequest(query)).append('\n');
        }
        try {
            Response response = client.performRequestWithTimeout(
                    "POST",
                    format("/%s/_msearch", index),
                    ImmutableMap.of("max_concurrent_searches", "2"),
                    new StringEntity(payload.toString(), UTF_8),
                    requestTimeoutMillis,
                    new BasicHeader("Content-Type", "application/x-ndjson"));
            try (InputStream stream = response.getEntity().getContent()) {
                JsonNode responseBody = JSON_MAPPER.readTree(stream);
                JsonNode results = responseBody == null ? null : responseBody.path("responses");
                if (results == null || !results.isArray() || results.size() != queries.size()) {
                    throw incompleteSchemaSample(index);
                }
                ImmutableList.Builder<ElasticsearchSchemaInference.Sample> samples = ImmutableList.builder();
                for (JsonNode result : results) {
                    samples.addAll(readSchemaSamples(index, result));
                }
                return samples.build();
            }
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_METADATA, format("Could not sample Elasticsearch index '%s' for schema inference. Provide _meta.trino for this index or retry.", index), e);
        }
    }

    private static List<ElasticsearchSchemaInference.Sample> readSchemaSamples(String index, JsonNode result)
    {
        if (result == null || result.path("timed_out").asBoolean() || result.path("_shards").path("failed").asInt() > 0 || !result.path("hits").path("hits").isArray()) {
            throw incompleteSchemaSample(index);
        }
        ImmutableList.Builder<ElasticsearchSchemaInference.Sample> samples = ImmutableList.builder();
        for (JsonNode hit : result.path("hits").path("hits")) {
            if (hit.path("_source").isObject()) {
                samples.add(new ElasticsearchSchemaInference.Sample(hit.path("_id").asText(), hit.path("_source")));
            }
        }
        return samples.build();
    }

    private static TrinoException incompleteSchemaSample(String index)
    {
        return new TrinoException(ELASTICSEARCH_INVALID_METADATA, format("Incomplete schema sample for Elasticsearch index '%s'. Provide _meta.trino for this index or retry.", index));
    }

    private record InferenceKey(String index, boolean useBoundedKeyword, JsonNode definition) {}

    private Map<String, Set<String>> fetchIgnoredMalformedFields(String index)
    {
        try {
            return doRequest(format("/%s/_mapping/field/*?include_defaults=true&filter_path=*.mappings.*.full_name,*.mappings.*.mapping.*.ignore_malformed", index), body -> {
                try {
                    ImmutableMap.Builder<String, Set<String>> result = ImmutableMap.builder();
                    for (Entry<String, JsonNode> indexEntry : JSON_MAPPER.readTree(body).properties()) {
                        ImmutableSet.Builder<String> fields = ImmutableSet.builder();
                        for (JsonNode field : indexEntry.getValue().path("mappings")) {
                            for (JsonNode mapping : field.path("mapping")) {
                                if (mapping.path("ignore_malformed").asBoolean(false)) {
                                    fields.add(field.path("full_name").asText());
                                }
                            }
                        }
                        result.put(indexEntry.getKey(), fields.build());
                    }
                    return result.buildOrThrow();
                }
                catch (IOException e) {
                    throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
                }
            });
        }
        catch (TrinoException e) {
            if (e.getCause() instanceof ResponseException responseException && responseException.getResponse().getStatusLine().getStatusCode() == 404) {
                // Closed indices retain mappings but cannot supply field defaults.
                return ImmutableMap.of();
            }
            throw e;
        }
    }

    private IndexMetadata.ObjectType parseType(JsonNode properties, JsonNode metaProperties, boolean useBoundedKeyword, boolean includeEmptyObjects)
    {
        ImmutableList.Builder<IndexMetadata.Field> result = ImmutableList.builder();
        for (Entry<String, JsonNode> field : properties.properties()) {
            String name = field.getKey();
            JsonNode value = field.getValue();

            // default type is object
            String type = "object";
            if (value.has("type")) {
                type = value.get("type").asText();
            }
            JsonNode metaNode = nullSafeNode(metaProperties, name);
            boolean isArray = !metaNode.isNull() && metaNode.has("isArray") && metaNode.get("isArray").asBoolean();
            boolean asRawJson = !metaNode.isNull() && metaNode.has("asRawJson") && metaNode.get("asRawJson").asBoolean();
            boolean normalizedKeyword = type.equals("keyword") && value.get("normalizer") != null;
            boolean sourceValueSemanticsExact = !value.has("null_value") && !normalizedKeyword;

            // While it is possible to handle isArray and asRawJson in the same column by creating a ARRAY(VARCHAR) type, we chose not to take
            // this route, as it will likely lead to confusion in dealing with array syntax in Trino and potentially nested array and other
            // syntax when parsing the raw json.
            if (isArray && asRawJson) {
                throw new TrinoException(
                        ELASTICSEARCH_INVALID_METADATA,
                        format("A column, (%s) cannot be declared as a Trino array and also be rendered as json.", name));
            }

            switch (type) {
                case "date" -> {
                    List<String> formats = ImmutableList.of();
                    if (value.has("format")) {
                        formats = Arrays.asList(value.get("format").asText().split("\\|\\|"));
                    }
                    boolean aggregatable = sourceValueSemanticsExact && (!value.has("doc_values") || value.get("doc_values").asBoolean());
                    result.add(new IndexMetadata.Field(asRawJson, isArray, name, new IndexMetadata.DateTimeType(formats, aggregatable, sourceValueSemanticsExact)));
                }
                case "scaled_float" -> {
                    boolean aggregatable = sourceValueSemanticsExact && (!value.has("doc_values") || value.get("doc_values").asBoolean());
                    result.add(new IndexMetadata.Field(asRawJson, isArray, name, new IndexMetadata.ScaledFloatType(value.get("scaling_factor").asDouble(), aggregatable, sourceValueSemanticsExact)));
                }
                case "nested", "object" -> {
                    if (value.has("properties") || includeEmptyObjects || asRawJson) {
                        result.add(new IndexMetadata.Field(asRawJson, isArray, name, parseType(value.path("properties"), metaNode, useBoundedKeyword, includeEmptyObjects)));
                    }
                    else {
                        LOG.debug("Ignoring empty object field: %s", name);
                    }
                }
                default -> {
                    boolean aggregatable = sourceValueSemanticsExact && (!value.has("doc_values") || value.get("doc_values").asBoolean());
                    IndexMetadata.PrimitiveType primitiveType;
                    if (type.equals("text")) {
                        Optional<String> keyword = keywordSubfield(value, useBoundedKeyword);
                        boolean keywordAggregatable = keyword
                                .map(keywordName -> value.path("fields").path(keywordName))
                                .map(ElasticsearchClient::hasDocValues)
                                .orElse(false);
                        boolean arrayPhraseScopeSafe = !isArray
                                || !value.has("position_increment_gap")
                                || value.get("position_increment_gap").asInt() > 0;
                        boolean predicateSemanticsExact = sourceValueSemanticsExact && (keyword.isPresent() || arrayPhraseScopeSafe);
                        primitiveType = new IndexMetadata.PrimitiveType(
                                type,
                                keyword,
                                keywordAggregatable && predicateSemanticsExact,
                                predicateSemanticsExact,
                                keyword.isPresent() || value.path("index").asBoolean(true));
                    }
                    else if (type.equals("keyword") && !sourceValueSemanticsExact) {
                        // A normalizer or null_value rewrites the indexed value while _source remains unchanged. Treat the
                        // field as analyzed text so exact predicate/sort/aggregation paths cannot claim source semantics.
                        primitiveType = new IndexMetadata.PrimitiveType("text", Optional.empty(), false, false, value.path("index").asBoolean(true));
                    }
                    else {
                        primitiveType = new IndexMetadata.PrimitiveType(
                                type,
                                Optional.empty(),
                                aggregatable && IndexMetadata.PrimitiveType.isDocValueType(type),
                                sourceValueSemanticsExact,
                                value.path("index").asBoolean(true),
                                type.equals("keyword") && !value.path("index").asBoolean(true) && aggregatable && supportsDocValuePatternQueries());
                    }
                    result.add(new IndexMetadata.Field(asRawJson, isArray, name, primitiveType));
                }
            }
        }

        return new IndexMetadata.ObjectType(result.build());
    }

    @VisibleForTesting
    static Optional<String> keywordSubfield(JsonNode fieldNode, boolean pushDownWithIgnoreAbove)
    {
        JsonNode fields = fieldNode.get("fields");
        if (fields == null) {
            return Optional.empty();
        }
        Optional<String> boundedSubfield = Optional.empty();
        for (Entry<String, JsonNode> subfield : fields.properties()) {
            JsonNode subfieldNode = subfield.getValue();
            JsonNode type = subfieldNode.get("type");
            if (type == null || !"keyword".equals(type.asText())) {
                continue;
            }
            // A normalizer or null_value rewrites the indexed value while _source remains unchanged, so the sub-field
            // cannot be used as an exact source-value predicate/sort/aggregation target.
            if (subfieldNode.get("normalizer") != null || subfieldNode.has("null_value")) {
                continue;
            }
            // Exact term/prefix predicates use the inverted index and do not require doc values. A keyword field with
            // index=false is still queryable through doc values, so keep the sub-field if either access path is available.
            boolean indexed = !subfieldNode.has("index") || subfieldNode.get("index").asBoolean();
            boolean docValues = hasDocValues(subfieldNode);
            if (!indexed && !docValues) {
                continue;
            }
            // A keyword sub-field without ignore_above indexes every value and is always safe for pushdown, so prefer it
            if (subfieldNode.get("ignore_above") == null) {
                return Optional.of(subfield.getKey());
            }
            // A sub-field with ignore_above may drop longer values from its index; it is only used, as a fallback,
            // when the operator explicitly opts in and no unbounded keyword sub-field is available.
            if (boundedSubfield.isEmpty()) {
                boundedSubfield = Optional.of(subfield.getKey());
            }
        }
        if (pushDownWithIgnoreAbove) {
            return boundedSubfield;
        }
        return Optional.empty();
    }

    @VisibleForTesting
    static boolean hasDocValues(JsonNode fieldNode)
    {
        return !fieldNode.has("doc_values") || fieldNode.get("doc_values").asBoolean();
    }

    private JsonNode nullSafeNode(JsonNode jsonNode, String name)
    {
        if (jsonNode == null || jsonNode.isNull() || jsonNode.get(name) == null) {
            return NullNode.getInstance();
        }
        return jsonNode.get(name);
    }

    public String executeQuery(String index, String query)
    {
        String path = format("/%s/_search", index);

        Response response;
        try {
            response = client.performRequest(
                    "GET",
                    path,
                    ImmutableMap.of(),
                    new ByteArrayEntity(query.getBytes(UTF_8)),
                    new BasicHeader("Content-Type", "application/json"),
                    new BasicHeader("Accept-Encoding", "application/json"));
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }

        String body;
        try {
            body = EntityUtils.toString(response.getEntity());
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
        }

        return body;
    }

    public SearchResult beginSearch(String index, int shard, JsonNode query, Optional<List<String>> fields, List<DocValueField> documentFields, List<JsonNode> sort, OptionalLong limit)
    {
        return beginSearch(index, shard, query, fields, documentFields, sort, limit, _ -> {});
    }

    public SearchResult beginSearch(String index, int shard, JsonNode query, Optional<List<String>> fields, List<DocValueField> documentFields, List<JsonNode> sort, OptionalLong limit, Consumer<String> context)
    {
        return beginSearch(index, shard, query, fields, documentFields, sort, limit, context, JSON.objectNode());
    }

    public SearchResult beginSearch(String index, int shard, JsonNode query, Optional<List<String>> fields, List<DocValueField> documentFields, List<JsonNode> sort, OptionalLong limit, Consumer<String> context, JsonNode runtimeMappings)
    {
        ObjectNode searchBody = searchBody(query, fields, documentFields, sort, limit);
        if (!runtimeMappings.isEmpty()) {
            searchBody.withObject("runtime_mappings").setAll((ObjectNode) runtimeMappings);
        }

        LOG.debug("Begin search: %s:%s, query: %s", index, shard, searchBody);

        String endpoint = format("/%s/_search?preference=_shards:%s&scroll=%sms", index, shard, scrollTimeout.toMillis());

        long start = System.nanoTime();
        try {
            Response response = client.performRequest(
                    "POST",
                    endpoint,
                    ImmutableMap.of(),
                    new StringEntity(searchBody.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json"));
            return parseSearchResponse(response, context, _ -> {});
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
        finally {
            searchStats.add(Duration.nanosSince(start));
        }
    }

    private ObjectNode searchBody(JsonNode query, Optional<List<String>> fields, List<DocValueField> documentFields, List<JsonNode> sort, OptionalLong limit)
    {
        ObjectNode searchBody = JSON.objectNode();
        searchBody.set("query", query);

        int size;
        if (limit.isPresent() && limit.orElseThrow() < scrollSize) {
            size = toIntExact(limit.orElseThrow());
        }
        else {
            size = scrollSize;
        }
        searchBody.put("size", size);

        if (!sort.isEmpty()) {
            ArrayNode sortArray = JSON.arrayNode();
            sort.forEach(sortArray::add);
            searchBody.set("sort", sortArray);
        }

        fields.ifPresent(values -> {
            if (values.isEmpty()) {
                searchBody.put("_source", false);
            }
            else {
                ArrayNode includes = JSON.arrayNode();
                values.forEach(includes::add);
                searchBody.set("_source", JSON.objectNode().set("includes", includes));
            }
        });

        if (!documentFields.isEmpty()) {
            ArrayNode docFields = JSON.arrayNode();
            ArrayNode runtimeFields = JSON.arrayNode();
            ObjectNode runtimeMappings = JSON.objectNode();
            documentFields.forEach(field -> {
                if (field.runtimeMapping().isPresent()) {
                    runtimeFields.add(field.name());
                    runtimeMappings.set(field.name(), field.runtimeMapping().orElseThrow());
                    return;
                }
                if (field.format().isPresent()) {
                    docFields.addObject().put("field", field.name()).put("format", field.format().orElseThrow());
                }
                else {
                    docFields.add(field.name());
                }
            });
            if (!docFields.isEmpty()) {
                searchBody.set("docvalue_fields", docFields);
            }
            if (!runtimeFields.isEmpty()) {
                searchBody.set("fields", runtimeFields);
                searchBody.set("runtime_mappings", runtimeMappings);
            }
        }

        return searchBody;
    }

    public record DocValueField(String name, Optional<String> format, Optional<JsonNode> runtimeMapping)
    {
        public DocValueField(String name)
        {
            this(name, Optional.empty(), Optional.empty());
        }

        public DocValueField(String name, Optional<String> format)
        {
            this(name, format, Optional.empty());
        }

        public DocValueField
        {
            requireNonNull(runtimeMapping, "runtimeMapping is null");
            requireNonNull(name, "name is null");
            requireNonNull(format, "format is null");
        }
    }

    private boolean supportsDocValuePatternQueries()
    {
        Boolean supported = docValuePatternQueriesSupported;
        if (supported == null) {
            try {
                supported = doRequest("/", response -> {
                    try {
                        String version = JSON_MAPPER.readTree(response).path("version").path("number").asText();
                        return version.startsWith("8.") || version.startsWith("9.");
                    }
                    catch (IOException e) {
                        throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
                    }
                });
            }
            catch (TrinoException e) {
                LOG.debug(e, "Unable to establish doc-values pattern query support");
                supported = false;
            }
            docValuePatternQueriesSupported = supported;
        }
        return supported;
    }

    public boolean isPointInTimeSearchEnabled()
    {
        return pointInTimeSearchEnabled;
    }

    public String openPointInTime(String index, int shard)
    {
        if (!pointInTimeSupported) {
            JsonNode info = pointInTimeRequest("GET", "/", JSON.objectNode());
            String[] version = info.path("version").path("number").asText().split("\\.");
            if (version.length < 2 || !(version[0].equals("9") || version[0].equals("8") || (version[0].equals("7") && Integer.parseInt(version[1]) >= 17))) {
                throw new TrinoException(ELASTICSEARCH_QUERY_FAILURE, "PIT search requires Elasticsearch 7.17, 8.x, or 9.x; use SCROLL for this cluster");
            }
            pointInTimeSupported = true;
        }
        JsonNode response = pointInTimeRequest(
                "POST",
                format("/%s/_pit?keep_alive=%sms&preference=_shards:%s", index, scrollTimeout.toMillis(), shard),
                JSON.objectNode());
        String id = response.path("id").asText();
        if (id.isEmpty()) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Missing point-in-time identifier");
        }
        return id;
    }

    public SearchResult searchPointInTime(
            String id,
            JsonNode query,
            Optional<List<String>> fields,
            List<DocValueField> documentFields,
            List<JsonNode> sort,
            OptionalLong limit,
            List<JsonNode> searchAfter,
            Consumer<String> context)
    {
        return searchPointInTime(id, query, fields, documentFields, sort, limit, searchAfter, context, JSON.objectNode());
    }

    public SearchResult searchPointInTime(
            String id,
            JsonNode query,
            Optional<List<String>> fields,
            List<DocValueField> documentFields,
            List<JsonNode> sort,
            OptionalLong limit,
            List<JsonNode> searchAfter,
            Consumer<String> context,
            JsonNode runtimeMappings)
    {
        ObjectNode body = searchBody(query, fields, documentFields, sort, limit);
        if (!runtimeMappings.isEmpty()) {
            body.withObject("runtime_mappings").setAll((ObjectNode) runtimeMappings);
        }
        body.set("pit", JSON.objectNode().put("id", id).put("keep_alive", scrollTimeout.toMillis() + "ms"));
        body.put("track_total_hits", false);
        // Stable within the PIT, unlike _doc across independently executed requests.
        ArrayNode sorts = JSON.arrayNode();
        sort.stream().filter(value -> !value.asText().equals("_doc") && !value.has("_doc")).forEach(sorts::add);
        if (sort.isEmpty()) {
            sorts.add(JSON.objectNode().put("_score", "desc"));
        }
        sorts.add(JSON.objectNode().put("_shard_doc", "asc"));
        body.set("sort", sorts);
        if (!searchAfter.isEmpty()) {
            ArrayNode values = JSON.arrayNode();
            searchAfter.forEach(values::add);
            body.set("search_after", values);
        }
        try {
            return parseSearchResponse(client.performRequest(
                    "POST",
                    "/_search?allow_partial_search_results=false",
                    ImmutableMap.of(),
                    new StringEntity(body.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json")), _ -> {}, context);
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
    }

    public void closePointInTime(String id)
    {
        pointInTimeRequest("DELETE", "/_pit", JSON.objectNode().put("id", id));
    }

    private JsonNode pointInTimeRequest(String method, String endpoint, JsonNode body)
    {
        try {
            Response response = client.performRequest(
                    method,
                    endpoint,
                    ImmutableMap.of(),
                    body.isEmpty() ? null : new StringEntity(body.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json"));
            try (InputStream input = response.getEntity().getContent()) {
                return JSON_MAPPER.readTree(input);
            }
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
    }

    public SearchResult nextPage(String scrollId)
    {
        return nextPage(scrollId, _ -> {});
    }

    public SearchResult nextPage(String scrollId, Consumer<String> context)
    {
        LOG.debug("Next page: %s", scrollId);

        ObjectNode scrollBody = JSON.objectNode();
        scrollBody.put("scroll", scrollTimeout.toMillis() + "ms");
        scrollBody.put("scroll_id", scrollId);

        long start = System.nanoTime();
        try {
            Response response = client.performRequest(
                    "POST",
                    "/_search/scroll",
                    ImmutableMap.of(),
                    new StringEntity(scrollBody.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json"));
            return parseSearchResponse(response, context, _ -> {});
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
        finally {
            nextPageStats.add(Duration.nanosSince(start));
        }
    }

    public long count(String index, int shard, JsonNode query)
    {
        return count(index, shard, query, JSON.objectNode());
    }

    public long count(String index, int shard, JsonNode query, JsonNode runtimeMappings)
    {
        ObjectNode countBody = JSON.objectNode();
        if (!runtimeMappings.isEmpty()) {
            countBody.set("runtime_mappings", runtimeMappings);
        }
        countBody.put("size", 0);
        countBody.put("track_total_hits", true);
        countBody.set("query", query);

        LOG.debug("Count: %s:%s, query: %s", index, shard, countBody);

        long start = System.nanoTime();
        try {
            Response response;
            try {
                response = client.performRequest(
                        "POST",
                        format("/%s/_search?preference=_shards:%s&pre_filter_shard_size=1&allow_partial_search_results=false", index, shard),
                        ImmutableMap.of(),
                        new StringEntity(countBody.toString(), UTF_8),
                        new BasicHeader("Content-Type", "application/json"));
            }
            catch (ResponseException e) {
                throw propagate(e);
            }
            catch (IOException e) {
                throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
            }

            try (InputStream input = response.getEntity().getContent()) {
                return parseCountResponse(input.readAllBytes());
            }
            catch (IOException e) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
            }
        }
        finally {
            countStats.add(Duration.nanosSince(start));
        }
    }

    @VisibleForTesting
    static long parseCountResponse(byte[] responseBody)
            throws IOException
    {
        JsonNode response = JSON_MAPPER.readTree(responseBody);
        if (response == null || !response.path("timed_out").isBoolean() || !response.path("_shards").path("failed").isIntegralNumber()) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Elasticsearch count response is missing search completion information");
        }
        if (response.path("timed_out").asBoolean()) {
            throw new TrinoException(ELASTICSEARCH_QUERY_FAILURE, "Elasticsearch count search timed out");
        }
        if (response.path("_shards").path("failed").bigIntegerValue().signum() != 0) {
            throw new TrinoException(ELASTICSEARCH_QUERY_FAILURE, "Elasticsearch count search failed on one or more shards: " + response.path("_shards").path("failures"));
        }
        JsonNode total = response.path("hits").path("total");
        JsonNode value = total.path("value");
        if (!"eq".equals(total.path("relation").asText()) || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Elasticsearch count response is missing an exact nonnegative hit count");
        }
        return value.longValue();
    }

    public IndexStatistics getIndexStatistics(String index, JsonNode query, List<String> fields, Set<String> rangeFields, boolean includeCardinality)
    {
        diagnostics.recordRemoteRequest(ElasticsearchPushdownDiagnostics.RemoteRequestKind.STATISTICS);
        try {
            return fetchIndexStatistics(index, query, fields, rangeFields, includeCardinality);
        }
        catch (RuntimeException e) {
            diagnostics.recordFailure();
            throw e;
        }
    }

    private IndexStatistics fetchIndexStatistics(String index, JsonNode query, List<String> fields, Set<String> rangeFields, boolean includeCardinality)
    {
        ObjectNode body = JSON.objectNode();
        body.put("size", 0);
        body.put("timeout", statisticsRequestTimeoutMillis + "ms");
        body.put("track_total_hits", true);
        body.set("query", query);

        ObjectNode aggregations = JSON.objectNode();
        for (int i = 0; i < fields.size(); i++) {
            String field = fields.get(i);
            String name = "f" + i;
            // cardinality (HyperLogLog) is the expensive per-document aggregation; skip it on large indices
            if (includeCardinality) {
                aggregations.set(name + "_card", fieldAggregation("cardinality", field));
            }
            aggregations.set(name + "_count", fieldAggregation("value_count", field));
            if (rangeFields.contains(field)) {
                aggregations.set(name + "_min", fieldAggregation("min", field));
                aggregations.set(name + "_max", fieldAggregation("max", field));
            }
        }
        if (!aggregations.isEmpty()) {
            body.set("aggs", aggregations);
        }

        Response response;
        try {
            response = client.performRequestWithTimeout(
                    "POST",
                    format("/%s/_search", index),
                    ImmutableMap.of(),
                    new StringEntity(body.toString(), UTF_8),
                    statisticsRequestTimeoutMillis,
                    new BasicHeader("Content-Type", "application/json"));
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }

        try (InputStream input = response.getEntity().getContent()) {
            JsonNode root = JSON_MAPPER.readTree(input);
            if (root.path("timed_out").asBoolean() || root.path("_shards").path("failed").asInt() > 0
                    || !root.path("hits").path("total").path("relation").asText().equals("eq")) {
                throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, "Statistics returned incomplete results");
            }
            long documentCount = root.path("hits").path("total").path("value").asLong();

            JsonNode aggregationResults = root.path("aggregations");
            ImmutableMap.Builder<String, FieldStatistics> statistics = ImmutableMap.builder();
            for (int i = 0; i < fields.size(); i++) {
                String name = "f" + i;
                statistics.put(fields.get(i), new FieldStatistics(
                        longValue(aggregationResults.path(name + "_card")),
                        longValue(aggregationResults.path(name + "_count")),
                        doubleValue(aggregationResults.path(name + "_min")),
                        doubleValue(aggregationResults.path(name + "_max"))));
            }
            return new IndexStatistics(documentCount, statistics.buildOrThrow());
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
        }
    }

    public JsonNode aggregate(String index, JsonNode body)
    {
        Response response;
        try {
            response = client.performRequest(
                    "POST",
                    format("/%s/_search?allow_partial_search_results=false", index),
                    ImmutableMap.of(),
                    new StringEntity(body.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json"));
        }
        catch (ResponseException e) {
            throw propagate(e);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }

        try (InputStream input = response.getEntity().getContent()) {
            return JSON_MAPPER.readTree(input);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
        }
    }

    private static ObjectNode fieldAggregation(String aggregation, String field)
    {
        return JSON.objectNode().set(aggregation, JSON.objectNode().put("field", field));
    }

    private static OptionalLong longValue(JsonNode aggregation)
    {
        JsonNode value = aggregation.path("value");
        return value.isNumber() ? OptionalLong.of(value.asLong()) : OptionalLong.empty();
    }

    private static OptionalDouble doubleValue(JsonNode aggregation)
    {
        JsonNode value = aggregation.path("value");
        return value.isNumber() ? OptionalDouble.of(value.asDouble()) : OptionalDouble.empty();
    }

    public void clearScroll(String scrollId)
    {
        ObjectNode body = JSON.objectNode();
        ArrayNode scrollIds = JSON.arrayNode();
        scrollIds.add(scrollId);
        body.set("scroll_id", scrollIds);

        try {
            client.performRequest(
                    "DELETE",
                    "/_search/scroll",
                    ImmutableMap.of(),
                    new StringEntity(body.toString(), UTF_8),
                    new BasicHeader("Content-Type", "application/json"));
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }
    }

    private SearchResult parseSearchResponse(Response response, Consumer<String> scrollContext, Consumer<String> pointInTimeContext)
    {
        try (InputStream input = response.getEntity().getContent()) {
            return searchResponseDecoder.decode(input, scrollContext, pointInTimeContext);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
        }
    }

    @Managed
    @Nested
    public TimeStat getSearchStats()
    {
        return searchStats;
    }

    @Managed
    @Nested
    public TimeStat getNextPageStats()
    {
        return nextPageStats;
    }

    @Managed
    @Nested
    public TimeStat getCountStats()
    {
        return countStats;
    }

    @Managed
    @Nested
    public TimeStat getBackpressureStats()
    {
        return backpressureStats;
    }

    private <T> T doRequest(String path, ResponseHandler<T> handler)
    {
        return doRequest(path, false, handler);
    }

    private <T> T doRequest(String path, boolean statisticsRequest, ResponseHandler<T> handler)
    {
        checkArgument(path.startsWith("/"), "path must be an absolute path");

        Response response;
        try {
            response = statisticsRequest
                    ? client.performRequestWithTimeout("GET", path, ImmutableMap.of(), null, statisticsRequestTimeoutMillis)
                    : client.performRequest("GET", path);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_CONNECTION_ERROR, e);
        }

        try (InputStream stream = response.getEntity().getContent()) {
            return handler.process(stream);
        }
        catch (IOException e) {
            throw new TrinoException(ELASTICSEARCH_INVALID_RESPONSE, e);
        }
    }

    private static TrinoException propagate(ResponseException exception)
    {
        HttpEntity entity = exception.getResponse().getEntity();

        if (entity != null && entity.getContentType() != null) {
            try {
                JsonNode reason = JSON_MAPPER.readTree(entity.getContent()).path("error")
                        .path("root_cause")
                        .path(0)
                        .path("reason");

                if (!reason.isMissingNode()) {
                    throw new TrinoException(ELASTICSEARCH_QUERY_FAILURE, reason.asText(), exception);
                }
            }
            catch (IOException e) {
                TrinoException result = new TrinoException(ELASTICSEARCH_QUERY_FAILURE, exception);
                result.addSuppressed(e);
                throw result;
            }
        }

        throw new TrinoException(ELASTICSEARCH_QUERY_FAILURE, exception);
    }

    @VisibleForTesting
    static Optional<String> extractAddress(String address)
    {
        Matcher matcher = ADDRESS_PATTERN.matcher(address);

        if (!matcher.matches()) {
            return Optional.empty();
        }

        String cname = matcher.group("cname");
        String ip = matcher.group("ip");
        String port = matcher.group("port");

        if (cname != null) {
            return Optional.of(cname + ":" + port);
        }

        return Optional.of(ip + ":" + port);
    }

    private interface ResponseHandler<T>
    {
        T process(InputStream stream);
    }
}
