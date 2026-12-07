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

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestJsonRows
{
    @Test
    void nestedRowsAndTrailingMetadata()
    {
        try (var rows = rows("{\"payload\":{\"items\":[{\"id\":1},{\"id\":2}]},\"next\":\"cursor\"}", "/payload/items", false, Set.of("/next"))) {
            assertThat(rows.next().path("id").asInt()).isEqualTo(1);
            assertThat(rows.next().path("id").asInt()).isEqualTo(2);
            assertThat(rows.next()).isNull();
            assertThat(rows.metadata("/next").asText()).isEqualTo("cursor");
        }
    }

    @Test
    void infersArrayAndObjectAutomatically()
    {
        try (var rows = rows("{\"id\":1}", "", true, Set.of())) {
            assertThat(rows.next().path("id").asInt()).isEqualTo(1);
            assertThat(rows.next()).isNull();
        }
        try (var rows = rows("{\"result\":{\"id\":1}}", "/result", true, Set.of())) {
            assertThat(rows.next().path("id").asInt()).isEqualTo(1);
            assertThat(rows.next()).isNull();
        }
        try (var rows = rows("[{\"id\":1},{\"id\":2}]", "", true, Set.of())) {
            assertThat(rows.next().path("id").asInt()).isEqualTo(1);
            assertThat(rows.next().path("id").asInt()).isEqualTo(2);
            assertThat(rows.next()).isNull();
        }
        try (var rows = rows("{\"id\":1}", "", false, Set.of())) {
            assertThatThrownBy(rows::next).hasMessageContaining("Paged responses must contain arrays");
        }
        for (String scalar : List.of("{\"data\":\"bad\"}", "{\"data\":null}")) {
            try (var rows = rows(scalar, "/data", true, Set.of())) {
                assertThatThrownBy(rows::next).hasMessageContaining("REST rows pointer must select an array or object");
            }
        }
    }

    @Test
    void rejectsMalformedDuplicateAndMultipleRoots()
    {
        for (String input : List.of("{\"data\":[{\"id\":1,\"id\":2}]}", "{\"data\":[]} {\"data\":[]}", "{\"other\":[]}", "{\"data\":[")) {
            try (var rows = rows(input, "/data", true, Set.of())) {
                assertThatThrownBy(() -> {
                    while (rows.next() != null) {
                        /* Consume the complete document to detect trailing errors. */
                    }
                }).isInstanceOf(RuntimeException.class);
            }
        }
    }

    @Test
    void acceptsLargeRowsAndRejectsMetadataObjects()
    {
        try (var rows = rows("{\"data\":[{\"name\":\"" + "x".repeat(9 * 1024 * 1024) + "\"}]}", "/data", true, Set.of())) {
            assertThat(rows.next().path("name").asText()).hasSize(9 * 1024 * 1024);
            assertThat(rows.next()).isNull();
        }
        try (var rows = rows("{\"data\":[],\"next\":{\"a\":1}}", "/data", true, Set.of("/next"))) {
            assertThatThrownBy(rows::next).isInstanceOf(RuntimeException.class);
        }
    }

    private RestJsonRows rows(String body, String pointer, boolean allowObject, Set<String> metadata)
    {
        return new RestJsonRows(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), pointer, allowObject, metadata);
    }
}
