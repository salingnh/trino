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
import com.google.common.collect.ImmutableMap;
import com.google.common.io.Resources;
import com.google.common.net.HostAndPort;
import org.apache.http.HttpHost;
import org.apache.http.impl.nio.client.HttpAsyncClientBuilder;
import org.apache.http.message.BasicHeader;
import org.elasticsearch.client.RestClient;
import org.testcontainers.containers.Network;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

import javax.net.ssl.SSLContext;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;

import static com.google.common.io.MoreFiles.deleteRecursively;
import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static com.google.common.io.Resources.getResource;
import static io.trino.plugin.base.ssl.SslUtils.createSSLContext;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryRunner.PASSWORD;
import static io.trino.plugin.elasticsearch.ElasticsearchQueryRunner.USER;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.Files.createTempDirectory;
import static org.testcontainers.utility.MountableFile.forHostPath;

public class ElasticsearchServer
        implements Closeable
{
    public static final String ELASTICSEARCH_8_IMAGE = "elasticsearch:8.11.3";
    public static final String ELASTICSEARCH_9_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:9.5.6";

    private final URI externalAddress;
    private final Path configurationPath;
    private final ElasticsearchContainer container;

    public ElasticsearchServer(String image)
            throws IOException
    {
        this(Network.SHARED, image);
    }

    public ElasticsearchServer(Network network, String image)
            throws IOException
    {
        String major = image.substring(image.lastIndexOf(':') + 1).split("\\.")[0];
        String external = System.getProperty("testing.elasticsearch" + major + ".url");
        externalAddress = external == null ? null : URI.create(external);
        if (externalAddress != null) {
            if ((!externalAddress.getScheme().equals("http") && !externalAddress.getScheme().equals("https")) || externalAddress.getHost() == null || externalAddress.getPort() < 0) {
                throw new IllegalArgumentException("Test Elasticsearch URL must have an HTTP(S) scheme, host, and port");
            }
            configurationPath = null;
            container = null;
            return;
        }
        DockerImageName dockerImageName = DockerImageName.parse(image).asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch");
        container = new ElasticsearchContainer(dockerImageName);
        container.withNetwork(network);
        container.withNetworkAliases("elasticsearch-server");
        container.withStartupTimeout(Duration.ofMinutes(5));

        configurationPath = createTempDirectory(null);
        Map<String, String> configurationFiles = ImmutableMap.<String, String>builder()
                .put("elasticsearch.yml", loadResource("elasticsearch.yml"))
                .put("users", loadResource("users"))
                .put("users_roles", loadResource("users_roles"))
                .put("roles.yml", loadResource("roles.yml"))
                .put("ca.crt", loadResource("ca.crt"))
                .put("server.crt", loadResource("server.crt"))
                .put("server.key", loadResource("server.key"))
                .buildOrThrow();

        for (Entry<String, String> entry : configurationFiles.entrySet()) {
            String name = entry.getKey();
            String contents = entry.getValue();

            Path path = configurationPath.resolve(name);
            Files.writeString(path, contents, UTF_8);
            container.withCopyFileToContainer(forHostPath(path), "/usr/share/elasticsearch/config/" + name);
        }
        container.start();
    }

    @Override
    public void close()
            throws IOException
    {
        if (container != null) {
            container.close();
            deleteRecursively(configurationPath, ALLOW_INSECURE);
        }
    }

    public HostAndPort getAddress()
    {
        if (externalAddress != null) {
            return HostAndPort.fromParts(externalAddress.getHost(), externalAddress.getPort());
        }
        return HostAndPort.fromString(container.getHttpHostAddress());
    }

    public RestClient getClient()
    {
        HostAndPort address = getAddress();
        if (!tlsEnabled()) {
            return RestClient.builder(new HttpHost(address.getHost(), address.getPort(), "http")).build();
        }
        return RestClient.builder(new HttpHost(address.getHost(), address.getPort(), "https"))
                .setHttpClientConfigCallback(ElasticsearchServer::enableSecureCommunication)
                .build();
    }

    public boolean tlsEnabled()
    {
        return externalAddress == null || externalAddress.getScheme().equals("https");
    }

    private static HttpAsyncClientBuilder enableSecureCommunication(HttpAsyncClientBuilder clientBuilder)
    {
        return clientBuilder.setSSLContext(getSSLContext())
                .setDefaultHeaders(ImmutableList.of(new BasicHeader("Authorization", format("Basic %s", Base64.getEncoder().encodeToString(format("%s:%s", USER, PASSWORD).getBytes(StandardCharsets.UTF_8))))));
    }

    private static SSLContext getSSLContext()
    {
        try {
            return createSSLContext(
                    Optional.empty(),
                    Optional.empty(),
                    Optional.of(new File(getResource("truststore.jks").toURI())),
                    Optional.of("123456"));
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String loadResource(String file)
            throws IOException
    {
        return Resources.toString(getResource(file), UTF_8);
    }
}
