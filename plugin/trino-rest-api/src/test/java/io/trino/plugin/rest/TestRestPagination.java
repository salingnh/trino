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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
final class TestRestPagination
{
    @Test
    void readsAllGetAndPostPagingModesSequentially()
            throws Exception
    {
        for (String mode : List.of("page", "offset", "cursor", "header", "next_url", "link_header", "post_cursor", "post_page", "post_offset")) {
            check(mode, false);
        }
    }

    @Test
    void intentionalPageLimitStopsCleanly()
            throws Exception
    {
        check("cursor", true);
    }

    @Test
    void repeatedPostCursorFailsBeforeAnotherRequest()
            throws Exception
    {
        var attempts = new AtomicInteger();
        try (var api = new TestingRestApi()) {
            api.server.createContext("/orders", exchange -> {
                try (exchange) {
                    attempts.incrementAndGet();
                    byte[] body = "{\"data\":[],\"next_cursor\":\"same\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            var config = TestingRestReader.config(api);
            var root = TestingRestReader.definition();
            ((ObjectNode) root.path("tables").path("orders").path("read")).put("method", "POST").put("readOnly", true);
            var table = TestingRestReader.table(config, root);
            try (var runtime = new RestRuntime(config);
                    var source = TestingRestReader.source(runtime, table)) {
                assertThatThrownBy(() -> TestingRestReader.count(source)).hasMessageContaining("repeated token");
                assertThat(attempts).hasValue(2);
            }
        }
    }

    private void check(String mode, boolean cap)
            throws Exception
    {
        var requests = new CopyOnWriteArrayList<String>();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        try (var api = new TestingRestApi()) {
            api.server.createContext("/orders", exchange -> {
                int running = active.incrementAndGet();
                peak.accumulateAndGet(running, Math::max);
                try (exchange) {
                    String query = exchange.getRequestURI().getQuery();
                    query = query == null ? "" : query;
                    String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    requests.add(exchange.getRequestMethod() + " " + query + " " + request);
                    int page = 1;
                    if (mode.startsWith("post_")) {
                        var body = RestClient.JSON.readTree(request);
                        page = mode.equals("post_page") ? body.path("page").asInt() : mode.equals("post_offset") ? body.path("offset").asInt() / 2 + 1 : body.path("cursor").isNull() ? 1 : 2;
                        assertThat(body.path("page_size").asInt()).isEqualTo(2);
                    }
                    else if (query.contains("page=")) {
                        page = Integer.parseInt(query.replaceAll(".*(?:^|&)page=([0-9]+).*", "$1"));
                    }
                    else if (query.contains("offset=")) {
                        page = Integer.parseInt(query.replaceAll(".*(?:^|&)offset=([0-9]+).*", "$1")) / 2 + 1;
                    }
                    else if (query.contains("cursor=") || exchange.getRequestHeaders().containsKey("X-Cursor")) {
                        page = 2;
                    }
                    String body = "{\"data\":" + (page == 1 ? "[{\"id\":1,\"name\":\"a\"},{\"id\":2,\"name\":\"b\"}]" : "[{\"id\":3,\"name\":\"c\"}]") + ",\"total_pages\":2,\"next_cursor\":" + (page == 1 ? "\"two\"" : "null") + ",\"next_url\":" + (page == 1 ? "\"?page=2\"" : "null") + "}";
                    if (page == 1) {
                        exchange.getResponseHeaders().set("X-Next", "two");
                        exchange.getResponseHeaders().set("Link", "</orders?page=2>; rel=\"next\"");
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
                finally {
                    active.decrementAndGet();
                }
            });
            var config = TestingRestReader.config(api);
            var root = TestingRestReader.definition();
            var read = (ObjectNode) root.path("tables").path("orders").path("read");
            String type = mode.replace("post_", "");
            if (mode.startsWith("post_")) {
                read.put("method", "POST").put("readOnly", true);
            }
            if (type.equals("page") || type.equals("offset")) {
                var paging = read.putObject("pagination").put("type", type).put("pageSize", 2);
                paging.putObject("end").put("type", type.equals("page") ? "total_pages" : "short_page");
                if (type.equals("page")) {
                    ((ObjectNode) paging.path("end")).put("pointer", "/total_pages");
                }
            }
            if (type.equals("header")) {
                var paging = (ObjectNode) read.path("pagination");
                paging.putObject("request").put("location", "header").put("name", "X-Cursor");
                paging.putObject("next").put("location", "header").put("name", "X-Next");
            }
            if (type.equals("next_url") || type.equals("link_header")) {
                var paging = read.putObject("pagination").put("type", "next_url");
                if (type.equals("next_url")) {
                    paging.putObject("next").put("location", "body").put("pointer", "/next_url");
                }
                else {
                    paging.putObject("next").put("location", "link_header").put("name", "Link").put("rel", "next");
                }
                paging.putObject("end").put("type", "missing_or_empty_next");
            }
            if (cap) {
                read.putObject("limit").put("mode", "pages").put("count", 1);
            }
            var table = TestingRestReader.table(config, root);
            try (var runtime = new RestRuntime(config)) {
                try (var source = TestingRestReader.source(runtime, table)) {
                    assertThat(TestingRestReader.count(source)).describedAs(mode).isEqualTo(cap ? 2 : 3);
                }
                assertThat(runtime.metrics().get("TrackedMemoryBytes")).isZero();
                assertThat(requests).hasSize(cap ? 1 : 2);
                assertThat(peak).hasValue(1);
                try (var source = TestingRestReader.source(runtime, table)) {
                    assertThat(TestingRestReader.count(source)).isEqualTo(cap ? 2 : 3);
                }
                assertThat(requests).hasSize(cap ? 2 : 4);
            }
        }
    }
}
