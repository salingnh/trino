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

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
final class TestRestHttp
{
    @Test
    void retriesGetAndPostWithIdenticalBodyAndCredentials()
            throws Exception
    {
        for (String method : List.of("GET", "POST", "TEMPLATE")) {
            var attempts = new CopyOnWriteArrayList<String>();
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        attempts.add(exchange.getRequestMethod() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                        assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer secret");
                        assertThat(exchange.getRequestHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
                        int status = attempts.size() < 3 ? 503 : 200;
                        byte[] body = "{\"data\":[{\"id\":1}],\"next_cursor\":null}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
                var config = TestingRestReader.config(api).setBearerToken("secret");
                var root = TestingRestReader.definition();
                root.putObject("http").put("maxRetries", 2).put("timeout", "5s");
                var read = (ObjectNode) root.path("tables").path("orders").path("read");
                read.put("method", method.equals("TEMPLATE") ? "POST" : method);
                if (method.equals("TEMPLATE")) {
                    read.put("bodyTemplate", "{\"tenant\":{{tenant}}}").putObject("bodyTemplateParameters").putObject("tenant").put("default", "example");
                }
                if (method.equals("POST")) {
                    read.put("bodyTemplate", "{\"tenant\":\"example\"}");
                }
                var table = TestingRestReader.table(config, root);
                try (var runtime = new RestRuntime(config);
                        var source = TestingRestReader.source(runtime, table)) {
                    assertThat(TestingRestReader.count(source)).isEqualTo(1);
                    assertThat(attempts).hasSize(3);
                    assertThat(attempts.stream().distinct().count()).isEqualTo(1);
                    assertThat(runtime.metrics().get("Retries")).isEqualTo(2);
                }
            }
        }
    }

    @Test
    void bearerTokenIsSentOnEveryPage()
            throws Exception
    {
        for (String method : List.of("GET", "POST")) {
            var headers = new CopyOnWriteArrayList<String>();
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
                        byte[] body = ("{\"data\":[{\"id\":" + headers.size() + "}],\"next_cursor\":" + (headers.size() == 1 ? "\"next\"" : "null") + "}").getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
                var config = TestingRestReader.config(api).setBearerToken("secret");
                var root = TestingRestReader.definition();
                ((ObjectNode) root.path("tables").path("orders").path("read")).put("method", method);
                var table = TestingRestReader.table(config, root);
                try (var runtime = new RestRuntime(config);
                        var source = TestingRestReader.source(runtime, table)) {
                    assertThat(TestingRestReader.count(source)).isEqualTo(2);
                    assertThat(headers).containsExactly("Bearer secret", "Bearer secret");
                }
            }
        }
    }

    @Test
    void requestsWithoutTokenDoNotSendAuthorization()
            throws Exception
    {
        for (String token : List.of("", " ")) {
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
                        byte[] body = "{\"data\":[],\"next_cursor\":null}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
                var config = TestingRestReader.config(api).setBearerToken(token);
                var table = TestingRestReader.table(config, TestingRestReader.definition());
                try (var runtime = new RestRuntime(config);
                        var source = TestingRestReader.source(runtime, table)) {
                    assertThat(TestingRestReader.count(source)).isZero();
                }
            }
        }
    }

    @Test
    void maxRetriesZeroAndPermanentErrorsDoNotRetry()
            throws Exception
    {
        for (int status : List.of(400, 401, 404, 429, 503)) {
            var count = new AtomicInteger();
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        count.incrementAndGet();
                        exchange.sendResponseHeaders(status, -1);
                    }
                });
                var config = TestingRestReader.config(api);
                var root = TestingRestReader.definition();
                if (status < 429) {
                    ((ObjectNode) root.path("http")).put("maxRetries", 3);
                }
                var table = TestingRestReader.table(config, root);
                try (var runtime = new RestRuntime(config);
                        var source = TestingRestReader.source(runtime, table)) {
                    assertThatThrownBy(() -> TestingRestReader.count(source)).hasMessageContaining("HTTP " + status);
                    assertThat(count).hasValue(1);
                }
            }
        }
    }

    @Test
    void retryAfterHonoredWithinCommonDeadline()
            throws Exception
    {
        for (boolean fits : List.of(true, false)) {
            var count = new AtomicInteger();
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        int status = count.incrementAndGet() == 1 ? 429 : 200;
                        exchange.getResponseHeaders().set("Retry-After", fits ? "1" : "30");
                        byte[] body = "{\"data\":[],\"next_cursor\":null}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
                var config = TestingRestReader.config(api);
                var root = TestingRestReader.definition();
                root.putObject("http").put("timeout", "3s").put("maxRetries", 1);
                var table = TestingRestReader.table(config, root);
                try (var runtime = new RestRuntime(config);
                        var source = TestingRestReader.source(runtime, table)) {
                    if (fits) {
                        assertThat(TestingRestReader.count(source)).isZero();
                        assertThat(count).hasValue(2);
                    }
                    else {
                        assertThatThrownBy(() -> TestingRestReader.count(source)).hasMessageContaining("timeout budget");
                        assertThat(count).hasValue(1);
                    }
                }
            }
        }
    }

    @Test
    void timeoutCoversHeadersBodyAndConsumerPause()
            throws Exception
    {
        for (String mode : List.of("headers", "body", "consumer")) {
            var release = new CountDownLatch(1);
            try (var api = new TestingRestApi()) {
                api.server.createContext("/orders", exchange -> {
                    try (exchange) {
                        if (!mode.equals("headers")) {
                            exchange.sendResponseHeaders(200, 100);
                            exchange.getResponseBody().write('[');
                            exchange.getResponseBody().flush();
                        }
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                var config = TestingRestReader.config(api);
                var root = TestingRestReader.definition();
                root.putObject("http").put("timeout", "300ms").put("maxRetries", 2);
                var table = TestingRestReader.table(config, root);
                try (var runtime = new RestRuntime(config)) {
                    var request = RestReadSource.request(runtime, new RestHandle(table, Map.of()), 0, null, null);
                    if (mode.equals("headers")) {
                        assertThatThrownBy(() -> runtime.http.read(table.plan(), "q", request)).hasMessageContaining("timeout");
                    }
                    else {
                        try (var response = runtime.http.read(table.plan(), "q", request)) {
                            if (mode.equals("consumer")) {
                                Thread.sleep(450);
                            }
                            assertThatThrownBy(() -> response.open().readAllBytes()).isInstanceOf(IOException.class).hasMessageContaining("timeout");
                        }
                    }
                    assertThat(runtime.metrics().get("Requests")).isEqualTo(1);
                }
                finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void bodyFailureAfterHeadersNeverRetries()
            throws Exception
    {
        var count = new AtomicInteger();
        var release = new CountDownLatch(1);
        try (var api = new TestingRestApi()) {
            api.server.createContext("/orders", exchange -> {
                try (exchange) {
                    count.incrementAndGet();
                    exchange.sendResponseHeaders(200, 100);
                    exchange.getResponseBody().write('[');
                    exchange.getResponseBody().flush();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            var config = TestingRestReader.config(api);
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("http")).put("maxRetries", 3);
            var table = TestingRestReader.table(config, root);
            try (var runtime = new RestRuntime(config)) {
                try (var response = runtime.http.read(table.plan(), "q", RestReadSource.request(runtime, new RestHandle(table, Map.of()), 0, null, null))) {
                    release.countDown();
                    assertThatThrownBy(() -> response.open().readAllBytes()).isInstanceOf(IOException.class);
                }
                assertThat(count).hasValue(1);
                assertThat(runtime.metrics().get("TrackedMemoryBytes")).isZero();
            }
            finally {
                release.countDown();
            }
        }
    }

    @Test
    void cancelWhileWaitingForHeadersStopsSource()
            throws Exception
    {
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var api = new TestingRestApi()) {
            api.server.createContext("/orders", exchange -> {
                try (exchange) {
                    received.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            var config = TestingRestReader.config(api);
            var table = TestingRestReader.table(config, TestingRestReader.definition());
            try (var runtime = new RestRuntime(config);
                    var source = TestingRestReader.source(runtime, table)) {
                source.getNextSourcePage();
                assertThat(received.await(2, TimeUnit.SECONDS)).isTrue();
                var blocked = source.isBlocked();
                source.close();
                assertThat(blocked.isDone()).isTrue();
                assertThat(source.isFinished()).isTrue();
            }
            finally {
                release.countDown();
            }
        }
    }
}
