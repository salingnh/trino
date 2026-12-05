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
package io.trino.plugin.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.spi.TrinoException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static io.trino.spi.StandardErrorCode.GENERIC_EXTERNAL_ERROR;

public class RestClient
        implements AutoCloseable
{
    static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http;

    public RestClient(RestConfig config)
    {
        URI base = config.getBaseUri();
        if (!List.of("http", "https").contains(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("Invalid REST base URI");
        }
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    byte[] document(String location, RestOperationPlan operation)
    {
        long deadline = System.nanoTime() + operation.timeout().toNanos();
        for (int attempt = 0;
                ;
                attempt++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST metadata timeout budget exceeded");
            }
            var request = HttpRequest.newBuilder(URI.create(location)).GET().timeout(Duration.ofNanos(remaining)).header("Accept", "application/json, application/yaml").header("Cache-Control", "no-store").build();
            HttpResponse<byte[]> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 16777216));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST metadata request interrupted", e);
            }
            catch (IOException e) {
                if (deadline - System.nanoTime() <= 0 || attempt >= operation.maxRetries()) {
                    throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST metadata transport failure", e);
                }
                RestRetryPolicy.backoff(attempt + 1, null, deadline);
                continue;
            }
            if (RestRetryPolicy.retryable(response.statusCode()) && attempt < operation.maxRetries()) {
                RestRetryPolicy.backoff(attempt + 1, response.headers().firstValue("Retry-After").orElse(null), deadline);
                continue;
            }
            if (response.statusCode() != 200) {
                throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST metadata returned HTTP " + response.statusCode());
            }
            return response.body();
        }
    }

    static String encode(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static URI parameter(URI uri, String name, String value)
    {
        return URI.create(uri + (uri.getRawQuery() == null ? "?" : "&") + encode(name) + "=" + encode(value));
    }

    @Override
    public void close()
    {
        http.close();
    }
}
