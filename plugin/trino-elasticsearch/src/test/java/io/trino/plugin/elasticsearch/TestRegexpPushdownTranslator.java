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

import io.trino.operator.scalar.Re2JRegexpFunctions;
import io.trino.type.Re2JRegexp;
import org.apache.lucene.util.automaton.CharacterRunAutomaton;
import org.apache.lucene.util.automaton.Operations;
import org.apache.lucene.util.automaton.RegExp;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.operator.scalar.JoniRegexpCasts.joniRegexp;
import static io.trino.operator.scalar.JoniRegexpFunctions.regexpLike;
import static io.trino.plugin.elasticsearch.ElasticsearchRegexpTranslator.Quality.APPROXIMATE;
import static io.trino.plugin.elasticsearch.ElasticsearchRegexpTranslator.Quality.EXACT;
import static io.trino.plugin.elasticsearch.ElasticsearchRegexpTranslator.Quality.SUPERSET;
import static io.trino.plugin.elasticsearch.ElasticsearchRegexpTranslator.translateRegexpLike;
import static org.assertj.core.api.Assertions.assertThat;

public class TestRegexpPushdownTranslator
{
    @Test
    public void testSubstringAndAnchors()
    {
        assertThat(translateRegexpLike("john"))
                .contains(new ElasticsearchRegexpTranslator.Translation(".*(john).*", EXACT));
        assertThat(translateRegexpLike("^john"))
                .contains(new ElasticsearchRegexpTranslator.Translation("(john).*", EXACT));
        assertThat(translateRegexpLike("john$"))
                .contains(new ElasticsearchRegexpTranslator.Translation(".*(john)(\n)?", SUPERSET));
        assertThat(translateRegexpLike("^john$"))
                .contains(new ElasticsearchRegexpTranslator.Translation("(john)(\n)?", SUPERSET));
    }

    @Test
    public void testCommonJoniSyntaxTranslation()
    {
        assertThat(translateRegexpLike("\\d+"))
                .contains(new ElasticsearchRegexpTranslator.Translation(".*([0-9]+).*", APPROXIMATE));
        assertThat(translateRegexpLike("\\w{2,4}"))
                .contains(new ElasticsearchRegexpTranslator.Translation(".*([A-Za-z0-9_]{2,4}).*", APPROXIMATE));
        assertThat(translateRegexpLike("(?:foo|bar)"))
                .contains(new ElasticsearchRegexpTranslator.Translation(".*((foo|bar)).*", EXACT));
    }

    @Test
    public void testUnsupportedJoniConstructsAreNotPushed()
    {
        assertThat(translateRegexpLike("foo(?=bar)")).isEmpty();
        assertThat(translateRegexpLike("(foo)\\1")).isEmpty();
        assertThat(translateRegexpLike("\\p{L}+")).isEmpty();
        assertThat(translateRegexpLike("foo^bar")).isEmpty();
    }

    @Test
    void testParsedRegularLanguageMatchesBothSqlEngines()
    {
        List<String> values = new ArrayList<>(List.of("", "abc", "abc\n", "abc\r\n", "x\nabc", "abcXYZ", "foo", "bar", "١", "é", "😀", "a@b", "a-b", "\u0000"));
        Random random = new Random(7361);
        List<String> alphabet = List.of("a", "b", "c", "1", "-", "@", "\n", "\r", "é", "😀");
        for (int sample = 0; sample < 1000; sample++) {
            StringBuilder value = new StringBuilder();
            for (int length = random.nextInt(9); length > 0; length--) {
                value.append(alphabet.get(random.nextInt(alphabet.size())));
            }
            values.add(value.toString());
        }
        for (String pattern : List.of("", "^", "$", "^$", "abc", "^abc", "abc$", "^abc$", "a|b", "^a|b$", "(?:a|bc)+", "(ab)?c", "a{0,3}", "a{2,}", "[a-c]+", "[^a-c]", "[-ac]", "[a-c-]", "[a\\-c]", "a.b", ".", ".*", "^.*$", "a+?b", "a@b", "a\\$", "\\n", "😀+", "[é😀]")) {
            var translation = translateRegexpLike(pattern).orElseThrow();
            CharacterRunAutomaton automaton = new CharacterRunAutomaton(Operations.determinize(new RegExp(translation.pattern()).toAutomaton(), 10_000));
            var joni = joniRegexp(utf8Slice(pattern));
            var re2j = new Re2JRegexp(10_000, 5, utf8Slice(pattern));
            for (String value : values) {
                boolean remote = automaton.run(value);
                for (boolean sql : List.of(regexpLike(utf8Slice(value), joni), Re2JRegexpFunctions.regexpLike(utf8Slice(value), re2j))) {
                    if (translation.quality() == EXACT) {
                        assertThat(remote).as("pattern %s, value %s", pattern, value).isEqualTo(sql);
                    }
                    else if (sql) {
                        assertThat(remote).as("lossless pattern %s, value %s", pattern, value).isTrue();
                    }
                }
            }
        }
    }

    @Test
    void testMalformedAndUnboundedPatternsRemainLocal()
    {
        for (String pattern : List.of("[a-c-x]", "[^a-c-x]", "(", "[", "[z-a]", "[a&&b]", "a{3,2}", "a{1001}", "a++", "a**", "a|", "|a", "(?i)abc", "(abc$)", "\\", "a".repeat(1001), "(".repeat(40) + "a" + ")".repeat(40))) {
            assertThat(translateRegexpLike(pattern)).as(pattern).isEmpty();
        }
    }
}
