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
import io.airlift.log.Logger;
import io.trino.Session;
import io.trino.sql.planner.plan.FilterNode;
import io.trino.testing.AbstractTestQueryFramework;
import io.trino.testing.QueryRunner;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.trino.testing.TestingNames.randomNameSuffix;
import static io.trino.testing.assertions.Assert.assertEqualsIgnoreOrder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class BaseElasticsearchExpressionPushdownTest
        extends AbstractTestQueryFramework
{
    private static final Logger LOG = Logger.get(BaseElasticsearchExpressionPushdownTest.class);

    private final String image;
    private final String strategy;
    private final String index = "expression_pushdown_" + randomNameSuffix();
    private RestClient client;

    protected BaseElasticsearchExpressionPushdownTest(String image)
    {
        this(image, "SCROLL");
    }

    protected BaseElasticsearchExpressionPushdownTest(String image, String strategy)
    {
        this.image = image;
        this.strategy = strategy;
    }

    @Override
    protected QueryRunner createQueryRunner()
            throws Exception
    {
        ElasticsearchServer server = closeAfterClass(new ElasticsearchServer(image));
        client = closeAfterClass(server.getClient());
        Request create = new Request("PUT", "/" + index);
        create.setJsonEntity(
                """
                {"mappings":{"_meta":{"trino":{"nums":{"isArray":true}}},"properties":{
                  "id":{"type":"keyword"},"n":{"type":"long"},"m":{"type":"long"},
                  "d":{"type":"double"},"word":{"type":"keyword"},"nums":{"type":"long"},
                  "ts":{"type":"date"},"blob":{"type":"binary"}
                }}}
                """);
        client.performRequest(create);
        closeAfterClass(() -> client.performRequest(new Request("DELETE", "/" + index)));
        JsonMapper json = JsonMapper.builder().build();
        List<Map<String, Object>> rows = List.of(
                Map.of("blob", "YWJj", "id", "a", "n", 0, "m", 1, "d", 0.0, "word", "abc", "nums", List.of(0, 1), "ts", "2024-02-29T12:34:56Z"),
                Map.of("blob", "", "id", "b", "n", 1, "m", 2, "d", 1.5, "word", "12", "nums", List.of(1, 12), "ts", "2000-01-01T00:00:00Z"),
                Map.of("id", "c", "n", -1, "m", 0, "d", -0.0, "word", "true", "nums", List.of(-1), "ts", "1969-12-31T23:59:59Z"),
                Map.of("id", "d", "n", 127, "m", 2, "d", -2.5, "word", "abc\n", "nums", List.of(127)),
                Map.of("id", "e", "word", "😀"),
                Map.of("id", "hyphen", "word", "-"),
                Map.of("id", "f", "word", "{\"k\":\"abc\"}"),
                Map.of("id", "g", "word", "{\"k\":1.5}"),
                Map.of("id", "h", "word", "{\"k\":null}"),
                Map.of("id", "i", "word", "{\"k\":{\"nested\":1}}"),
                Map.of("id", "j", "word", "{\"k\":1,\"k\":2}"),
                Map.of("id", "k", "n", Long.MIN_VALUE, "m", Long.MAX_VALUE, "d", 4503599627370497.0, "word", "falſe"),
                Map.of("id", "l", "n", Long.MAX_VALUE, "m", -1L, "d", -128.5, "word", "\t +12 \n"));
        for (Map<String, Object> row : rows) {
            Request insert = new Request("PUT", "/" + index + "/_doc/" + row.get("id"));
            insert.setJsonEntity(json.writeValueAsString(row));
            client.performRequest(insert);
        }
        client.performRequest(new Request("POST", "/" + index + "/_refresh"));
        return ElasticsearchQueryRunner.builder(server)
                .addConnectorProperties(Map.of(
                        "elasticsearch.search-strategy", strategy,
                        "elasticsearch.scalar-script-pushdown.enabled", "true",
                        "elasticsearch.array-script-pushdown.enabled", "true",
                        "elasticsearch.full-text-pushdown", "SAFE"))
                .build();
    }

    @Test
    void testFilterResultsAgainstTrino()
    {
        for (String predicate : List.of(
                "sin(d) > 0",
                "cos(d) = 1",
                "ln(d) > 0",
                "log(2.0, d) > 0",
                "log2(d) < 1",
                "log10(d) > 0",
                "bitwise_and(n, 3) = 1",
                "bitwise_or(n, 2) > 0",
                "bitwise_xor(n, 1) = 0",
                "bitwise_not(n) < 0",
                "bitwise_left_shift(n, 64) = 0",
                "bitwise_right_shift(n, 1) > 0",
                "bitwise_right_shift_arithmetic(n, 1) < 0",
                "TRY(n <> 0 AND 10 / n > 1) IS NULL",
                "TRY(n = 0 OR 10 / n > 1)",
                "TRY(10 / n > 1 OR n = 0)",
                "TRY(10 / n > 1 AND n <> 0) IS NULL",
                "TRY(coalesce(bitwise_and(CASE WHEN n = 0 THEN CAST(NULL AS BIGINT) ELSE m END, 10 / n), 7)) = 7",
                "format_datetime(CASE WHEN n = 0 THEN TIMESTAMP '1970-01-01 23:59:59.999900' ELSE TIMESTAMP '1970-01-01 00:00:00.000000' END, 'yyyy-MM-dd') = '1970-01-02'",
                "date_format(CASE WHEN n = 0 THEN TIMESTAMP '1969-12-31 23:59:59.999500' ELSE TIMESTAMP '1969-12-31 00:00:00.000000' END, '%Y-%m-%d') = '1970-01-01'",
                "TRY_CAST(d AS BIGINT) = n",
                "TRY_CAST(d AS TINYINT) = n",
                "TRY_CAST(d / 0.0 AS DECIMAL(20, 2)) IS NULL",
                "sin(d / 0.0) IS NOT DISTINCT FROM nan()",
                "ln(d) = -infinity()",
                "TRY(bit_count(n, 3)) > 0",
                "TRY(10 / n) > 1",
                "coalesce(TRY(10 / n), n) = 0",
                "TRY_CAST(word AS BIGINT) > 0",
                "TRY_CAST(word AS BOOLEAN) IS NOT NULL",
                "CAST(n AS VARCHAR) = '127'",
                "CASE TRY(abs(n)) WHEN 1 THEN true ELSE false END",
                "d + CAST(n AS DOUBLE) > CAST(m AS DOUBLE)",
                "year(ts) + n > 0",
                "length(blob) > 1",
                "to_hex(blob) = '616263'",
                "blob IS NULL",
                "blob = X'616263'",
                "length(to_utf8(word)) > 3",
                "to_hex(to_utf8(word)) = '616263'",
                "to_base64(to_utf8(word)) = 'YWJj'",
                "from_hex(to_hex(to_utf8(word))) = to_utf8(word)",
                "from_base64(to_base64(to_utf8(word))) = to_utf8(word)",
                "parse_datetime(CASE WHEN word = 'abc' THEN '2024-02-29 12:34:56 +0700' ELSE '2000-01-01 00:00:00 +0000' END, 'yyyy-MM-dd HH:mm:ss Z') > TIMESTAMP '2020-01-01 00:00:00 UTC'",
                "format_datetime(parse_datetime(CASE WHEN word = 'abc' THEN '2024-02-29 12:34:56 +0700' ELSE '2000-01-01 00:00:00 +0000' END, 'yyyy-MM-dd HH:mm:ss Z'), 'yyyy-MM-dd HH:mm:ss Z') = '2024-02-29 12:34:56 +0700'",
                "date_format(ts, '%Y-%m-%d') = '2024-02-29'",
                "format_datetime(ts, 'yyyy-MM-dd') = '2024-02-29'",
                "date_parse(CASE WHEN word = 'abc' THEN '2024-02-29' ELSE '2000-01-01' END, '%Y-%m-%d') > TIMESTAMP '2020-01-01 00:00:00'",
                "regexp_extract(word, 'abc') = 'abc'",
                "regexp_replace(word, 'abc', 'xyz') LIKE 'xyz%'",
                "cardinality(regexp_split(word, 'b')) > 1",
                "cardinality(regexp_split(word, '')) > 2",
                "json_extract_scalar(word, '$.k') = 'abc'",
                "json_extract_scalar(word, '$.k') IS NULL",
                "regexp_like(word, '(?:abc|12)+')",
                "regexp_like(word, '^abc$')",
                "regexp_like(word, '[a-c]+')",
                "regexp_like(word, '[^a-c-x]')",
                "any_match(nums, x -> sin(CAST(x AS DOUBLE)) > 0)",
                "any_match(nums, x -> bitwise_and(x, 3) = 1)")) {
            assertEquivalent("SELECT id FROM " + index + " WHERE " + predicate);
        }
    }

    @Test
    void testComputedProjectionAndNulls()
    {
        assertEquivalent("SELECT id, sin(d), cos(d), bitwise_and(n, 3), d + CAST(n AS DOUBLE), TRY(10 / n) FROM " + index);
        assertThat(query("SELECT sin(d), bitwise_and(n, 3), d + CAST(n AS DOUBLE) FROM " + index)).isFullyPushedDown();
        assertThat(query("SELECT id FROM " + index + " WHERE sin(d) > 0")).isFullyPushedDown();
        assertThat(query("SELECT id FROM " + index + " WHERE TRY(10 / n) > 1")).isFullyPushedDown();
        assertThat(query("SELECT id FROM " + index + " WHERE json_extract_scalar(word, '$.k') = 'abc'")).isNotFullyPushedDown(FilterNode.class);
        assertEquivalent("SELECT id, sin(d / 0.0), ln(d), TRY_CAST(d AS BIGINT) FROM " + index);
        assertEquivalent("SELECT id, CASE WHEN n = 0 THEN 1 ELSE TRY(10 / n) END FROM " + index + " ORDER BY id LIMIT 3");
    }

    @Test
    void testTryEvaluationOrderIsPushedDown()
    {
        assertThat(query("SELECT id FROM " + index + " WHERE TRY(10 / n > 1 OR n = 0)")).isFullyPushedDown();
        assertThat(query("SELECT id FROM " + index + " WHERE TRY(coalesce(bitwise_and(CASE WHEN n = 0 THEN CAST(NULL AS BIGINT) ELSE m END, 10 / n), 7)) = 7")).isFullyPushedDown();
    }

    @Test
    void testStartsWithDocValuesOnlyKeyword()
            throws IOException
    {
        String table = index + "_doc_values";
        Request create = new Request("PUT", "/" + table);
        create.setJsonEntity(
                """
                {"mappings":{"_meta":{"trino":{"id":{"isArray":false},"word":{"isArray":false},"indexed_word":{"isArray":false}}},"properties":{"id":{"type":"keyword"},"word":{"type":"keyword","index":false,"doc_values":true},"indexed_word":{"type":"keyword"}}}}
                """);
        client.performRequest(create);
        try {
            for (String value : List.of("abc", "abacus", "other", "", "éab")) {
                Request insert = new Request("POST", "/" + table + "/_doc");
                insert.setJsonEntity(JsonMapper.builder().build().writeValueAsString(Map.of("id", value, "word", value, "indexed_word", value)));
                client.performRequest(insert);
            }
            Request missing = new Request("POST", "/" + table + "/_doc");
            missing.setJsonEntity("{\"id\":\"missing\"}");
            client.performRequest(missing);
            client.performRequest(new Request("POST", "/" + table + "/_refresh"));
            for (boolean scripts : List.of(false, true)) {
                Session pushed = Session.builder(getSession()).setCatalogSessionProperty("elasticsearch", "scalar_script_pushdown_enabled", Boolean.toString(scripts)).build();
                Session local = Session.builder(pushed).setSystemProperty("allow_pushdown_into_connectors", "false").build();
                for (String prefix : List.of("ab", "", "é")) {
                    String sql = "SELECT id FROM " + table + " WHERE starts_with(word, '" + prefix + "')";
                    assertEqualsIgnoreOrder(computeActual(pushed, sql).getMaterializedRows(), computeActual(local, sql).getMaterializedRows(), sql);
                }
                String sql = "SELECT id FROM " + table + " WHERE starts_with(word, 'ab')";
                if (image.contains(":7.")) {
                    assertThat(query(pushed, sql)).isNotFullyPushedDown(FilterNode.class);
                }
                else {
                    assertThat(query(pushed, sql)).isFullyPushedDown();
                }
                assertThat(query(pushed, "SELECT id FROM " + table + " WHERE starts_with(indexed_word, 'ab')")).isFullyPushedDown();
            }
        }
        finally {
            client.performRequest(new Request("DELETE", "/" + table));
        }
    }

    @Test
    void testAffectedFunctionsPreserveNullArgumentEvaluation()
    {
        String nullable = "(CASE WHEN n = 0 THEN CAST(NULL AS BIGINT) ELSE m END)";
        String nullableText = "CAST(" + nullable + " AS VARCHAR)";
        String division = "(10 / n)";
        for (String expression : List.of(
                "bitwise_and(" + nullable + ", " + division + ")",
                "bitwise_or(" + nullable + ", " + division + ")",
                "bitwise_xor(" + nullable + ", " + division + ")",
                "bit_count(" + nullable + ", " + division + ")",
                "bitwise_left_shift(" + nullable + ", TRY_CAST(" + division + " AS INTEGER))",
                nullable + " + " + division,
                nullable + " * " + division,
                "CAST(" + nullable + " AS DOUBLE) + CAST(" + division + " AS DOUBLE)",
                "pow(CAST(" + nullable + " AS DOUBLE), CAST(" + division + " AS DOUBLE))",
                "log(CAST(" + nullable + " AS DOUBLE), CAST(" + division + " AS DOUBLE))",
                "length(concat(" + nullableText + ", CAST(" + division + " AS VARCHAR)))",
                "strpos(" + nullableText + ", CAST(" + division + " AS VARCHAR))",
                "length(substr(" + nullableText + ", " + division + "))",
                "sin(CAST(" + nullable + " + " + division + " AS DOUBLE))",
                "TRY_CAST(" + nullable + " + " + division + " AS DOUBLE)")) {
            assertEquivalent("SELECT id FROM " + index + " WHERE coalesce(TRY(" + expression + "), 7) = 7");
        }
        assertEquivalent("SELECT id FROM " + index + " WHERE TRY(CASE WHEN " + nullable + " = " + division + " THEN 1 ELSE 7 END) = 7");
        assertEquivalent("SELECT id FROM " + index + " WHERE coalesce(TRY(starts_with(" + nullableText + ", CAST(" + division + " AS VARCHAR))), true)");
    }

    @Test
    void testBitwiseWidthsAndShiftBoundaries()
    {
        for (String type : List.of("TINYINT", "SMALLINT", "INTEGER", "BIGINT")) {
            for (int shift : List.of(-1, 0, 1, 63, 64, 65)) {
                for (String function : List.of("bitwise_left_shift", "bitwise_right_shift", "bitwise_right_shift_arithmetic")) {
                    assertEquivalent("SELECT id, " + function + "(TRY_CAST(n AS " + type + "), INTEGER '" + shift + "') FROM " + index);
                }
            }
        }
        for (int bits : List.of(1, 2, 3, 63, 64, 65)) {
            assertEquivalent("SELECT id, TRY(bit_count(n, BIGINT '" + bits + "')) FROM " + index);
        }
    }

    @Test
    void testNumericAndUnicodeCastBoundaries()
    {
        assertEquivalent("SELECT id, TRY_CAST(d AS TINYINT), TRY_CAST(d AS SMALLINT), TRY_CAST(d AS INTEGER), TRY_CAST(d AS BIGINT), TRY_CAST(d AS DECIMAL(38, 3)) FROM " + index);
        assertEquivalent("SELECT id, TRY_CAST(CAST(d AS REAL) AS BIGINT), TRY_CAST(CAST(d / 0.0 AS REAL) AS DECIMAL(20, 2)) FROM " + index);
        assertEquivalent("SELECT id, CAST(word AS VARCHAR(1)), TRY_CAST(n AS VARCHAR(1)), TRY_CAST(word AS BOOLEAN) FROM " + index);
    }

    @Test
    void testIndexLevelIgnoreAboveProjection()
            throws IOException
    {
        if (!image.contains(":9.")) {
            return;
        }
        String table = index + "_bounded";
        Request create = new Request("PUT", "/" + table);
        create.setJsonEntity(
                """
                {"settings":{"index.mapping.ignore_above":2},"mappings":{"_meta":{"trino":{"word":{"isArray":false}}},"properties":{"word":{"type":"keyword"}}}}
                """);
        client.performRequest(create);
        try {
            Request insert = new Request("PUT", "/" + table + "/_doc/1?refresh=true");
            insert.setJsonEntity("{\"word\":\"abc\"}");
            client.performRequest(insert);
            assertEquivalent("SELECT length(word) FROM " + table);
            assertEquivalent("SELECT word FROM " + table + " WHERE length(word) = 3");
            assertThat(query("SELECT length(word) FROM " + table)).matches("VALUES BIGINT '3'");
        }
        finally {
            client.performRequest(new Request("DELETE", "/" + table));
        }
    }

    @Test
    void testUnsupportedTimeZoneOffsetRetainsSqlError()
    {
        String sql = "SELECT id FROM " + index + " WHERE parse_datetime(CASE WHEN n = 0 THEN '2024-01-01 00:00:00 +1500' ELSE '2024-01-01 00:00:00 +0000' END, 'yyyy-MM-dd HH:mm:ss Z') > TIMESTAMP '2030-01-01 00:00:00 UTC'";
        Session local = Session.builder(getSession()).setSystemProperty("allow_pushdown_into_connectors", "false").build();
        assertThatThrownBy(() -> computeActual(sql)).hasMessageContaining("Time zone not supported");
        assertThatThrownBy(() -> computeActual(local, sql)).hasMessageContaining("Time zone not supported");
    }

    @Test
    void testDivisionErrorsRemainSqlErrors()
    {
        String sql = "SELECT id FROM " + index + " WHERE 10 / n > 0";
        Session local = Session.builder(getSession()).setSystemProperty("allow_pushdown_into_connectors", "false").build();
        assertThatThrownBy(() -> computeActual(sql)).hasMessageContaining("Division by zero");
        assertThatThrownBy(() -> computeActual(local, sql)).hasMessageContaining("Division by zero");
    }

    @Test
    @EnabledIfSystemProperty(named = "testing.elasticsearch.expression.benchmark", matches = "true")
    void benchmarkExpressionPushdown()
            throws IOException
    {
        int rows = Integer.getInteger("testing.elasticsearch.expression.benchmark-rows", 10000);
        if (rows < 100 || rows > 100000) {
            throw new IllegalArgumentException("Benchmark rows must be between 100 and 100000");
        }
        JsonMapper json = JsonMapper.builder().build();
        for (int start = 0; start < rows; start += 1000) {
            StringBuilder bulk = new StringBuilder();
            for (int i = start; i < Math.min(start + 1000, rows); i++) {
                bulk.append("{\"index\":{\"_id\":\"bench_").append(i).append("\"}}\n");
                bulk.append(json.writeValueAsString(Map.of("id", "bench_" + i, "n", i, "d", (i % 1000) / 10.0 - 50.0, "word", i % 2 == 0 ? "abc" : "other"))).append('\n');
            }
            Request request = new Request("POST", "/" + index + "/_bulk");
            request.setJsonEntity(bulk.toString());
            try (var content = client.performRequest(request).getEntity().getContent()) {
                assertThat(json.readTree(content).path("errors").asBoolean()).isFalse();
            }
        }
        client.performRequest(new Request("POST", "/" + index + "/_refresh"));
        Session local = Session.builder(getSession()).setSystemProperty("allow_pushdown_into_connectors", "false").build();
        Session nativeOnly = Session.builder(getSession()).setCatalogSessionProperty("elasticsearch", "scalar_script_pushdown_enabled", "false").build();
        List<Session> sessions = List.of(local, nativeOnly, getSession());
        List<String> modes = List.of("local", "native-only", "scripted");
        for (String expression : List.of(
                "SELECT count(*) FROM " + index + " WHERE n > " + rows / 2,
                "SELECT count(*) FROM " + index + " WHERE sin(d) > 0",
                "SELECT count(*) FROM " + index + " WHERE starts_with(word, 'abc') AND sin(d) > 0",
                "SELECT count(*) FROM " + index + " WHERE bitwise_and(n, 1) = 1",
                "SELECT sum(CASE WHEN sin(d) > 0 THEN BIGINT '1' ELSE BIGINT '0' END) FROM " + index)) {
            var expected = computeActual(local, expression).getMaterializedRows();
            for (int mode = 0; mode < sessions.size(); mode++) {
                Session session = sessions.get(mode);
                for (int warmup = 0; warmup < 2; warmup++) {
                    assertEqualsIgnoreOrder(computeActual(session, expression).getMaterializedRows(), expected, expression);
                }
            }
            List<List<Long>> samples = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
            for (int repeat = 0; repeat < 3; repeat++) {
                for (int mode = 0; mode < sessions.size(); mode++) {
                    long start = System.nanoTime();
                    var actual = computeActual(sessions.get(mode), expression).getMaterializedRows();
                    samples.get(mode).add((System.nanoTime() - start) / 1000000);
                    assertEqualsIgnoreOrder(actual, expected, expression);
                }
            }
            for (int mode = 0; mode < sessions.size(); mode++) {
                List<Long> times = samples.get(mode).stream().sorted().toList();
                LOG.info("EXPRESSION_BENCHMARK image=%s strategy=%s rows=%s mode=%s median_ms=%s min_ms=%s max_ms=%s sql=%s", image, strategy, rows, modes.get(mode), times.get(1), times.getFirst(), times.getLast(), expression);
            }
        }
    }

    private void assertEquivalent(String sql)
    {
        Session local = Session.builder(getSession()).setSystemProperty("allow_pushdown_into_connectors", "false").build();
        assertEqualsIgnoreOrder(computeActual(sql).getMaterializedRows(), computeActual(local, sql).getMaterializedRows(), sql);
    }
}
