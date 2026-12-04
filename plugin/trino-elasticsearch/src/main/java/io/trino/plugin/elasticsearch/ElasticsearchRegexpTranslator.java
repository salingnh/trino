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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Parses a bounded regular-language subset before lowering substring matches to Lucene whole-term matches.
 * Grouping and alternation precedence are preserved. Unsupported syntax is never copied into a remote regexp.
 */
final class ElasticsearchRegexpTranslator
{
    private static final int MAX_PATTERN_LENGTH = 1000;
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 256;
    private static final int MAX_REPETITIONS = 1000;

    private ElasticsearchRegexpTranslator() {}

    static Optional<Translation> translateRegexpLike(String pattern)
    {
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Parser(pattern).parse());
        }
        catch (UnsupportedPattern _) {
            return Optional.empty();
        }
    }

    record Translation(String pattern, Quality quality) {}

    enum Quality
    {
        EXACT,
        SUPERSET,
        APPROXIMATE;

        boolean safeForPrefilter()
        {
            return this != APPROXIMATE;
        }
    }

    private static final class UnsupportedPattern
            extends RuntimeException {}

    private static final class Parser
    {
        private final String source;
        private int position;
        private int nodes;
        private Quality quality = Quality.EXACT;

        public Parser(String source)
        {
            this.source = source;
        }

        public Translation parse()
        {
            List<String> branches = new ArrayList<>();
            do {
                boolean start = take('^');
                String body = sequence(0);
                boolean end = take('$');
                if (position < source.length() && source.charAt(position) != '|') {
                    throw new UnsupportedPattern();
                }
                if (body.isEmpty() && (!branches.isEmpty() || position < source.length())) {
                    throw new UnsupportedPattern();
                }
                String branch = "";
                if (!start) {
                    branch += ".*";
                }
                if (!body.isEmpty()) {
                    branch += "(" + body + ")";
                }
                if (end) {
                    // Joni accepts a final LF before '$', while RE2J requires the absolute end.
                    // Keeping the optional LF is lossless for both engines, and requires a SQL residual.
                    branch += "(\n)?";
                    weaken(Quality.SUPERSET);
                }
                else {
                    branch += ".*";
                }
                branches.add(branch);
            }
            while (take('|'));
            String pattern = String.join("|", branches);
            if (branches.size() > 1) {
                pattern = "(" + pattern + ")";
            }
            if (pattern.length() > MAX_PATTERN_LENGTH) {
                throw new UnsupportedPattern();
            }
            return new Translation(pattern, quality);
        }

        private String sequence(int depth)
        {
            if (depth > MAX_DEPTH) {
                throw new UnsupportedPattern();
            }
            StringBuilder result = new StringBuilder();
            while (position < source.length() && "|)$".indexOf(source.charAt(position)) < 0) {
                if (++nodes > MAX_NODES) {
                    throw new UnsupportedPattern();
                }
                String atom = atom(depth);
                result.append(atom).append(quantifier());
            }
            return result.toString();
        }

        private String atom(int depth)
        {
            if (take('(')) {
                if (take('?') && !take(':')) {
                    throw new UnsupportedPattern();
                }
                List<String> branches = new ArrayList<>();
                do {
                    String branch = sequence(depth + 1);
                    if (branch.isEmpty()) {
                        throw new UnsupportedPattern();
                    }
                    branches.add(branch);
                }
                while (take('|'));
                require(')');
                return "(" + String.join("|", branches) + ")";
            }
            if (take('[')) {
                return characterClass();
            }
            if (take('.')) {
                // Unlike Lucene '.', the default SQL regexp engines exclude LF.
                return "[^\n]";
            }
            if (take('\\')) {
                if (position >= source.length()) {
                    throw new UnsupportedPattern();
                }
                char escaped = source.charAt(position++);
                String shorthand = switch (escaped) {
                    case 'd' -> "[0-9]";
                    case 'D' -> "[^0-9]";
                    case 'w' -> "[A-Za-z0-9_]";
                    case 'W' -> "[^A-Za-z0-9_]";
                    default -> null;
                };
                if (shorthand != null) {
                    // Retain the existing explicit UNSAFE policy for shorthand character classes.
                    weaken(Quality.APPROXIMATE);
                    return shorthand;
                }
                return literal(escapedCharacter(escaped));
            }
            int character = source.codePointAt(position);
            position += Character.charCount(character);
            if ("^$*+?{}])".indexOf(character) >= 0) {
                throw new UnsupportedPattern();
            }
            return literal(character);
        }

        private String characterClass()
        {
            StringBuilder result = new StringBuilder("[");
            if (take('^')) {
                result.append('^');
            }
            int members = 0;
            while (position < source.length() && source.charAt(position) != ']') {
                int first = classCharacter();
                members++;
                result.append(classLiteral(first));
                if (position + 1 < source.length() && source.charAt(position) == '-' && source.charAt(position + 1) != ']') {
                    position++;
                    int last = classCharacter();
                    // Only explicit ASCII ranges are claimed equivalent across the SQL regexp engines.
                    if (first > last || last > 127) {
                        throw new UnsupportedPattern();
                    }
                    result.append('-').append(classLiteral(last));
                    if (position + 1 < source.length() && source.charAt(position) == '-' && source.charAt(position + 1) != ']') {
                        // Joni can interpret a chained range differently from Lucene and RE2J.
                        throw new UnsupportedPattern();
                    }
                }
            }
            if (members == 0) {
                throw new UnsupportedPattern();
            }
            require(']');
            return result.append(']').toString();
        }

        private int classCharacter()
        {
            if (position >= source.length()) {
                throw new UnsupportedPattern();
            }
            if (take('\\')) {
                if (position >= source.length()) {
                    throw new UnsupportedPattern();
                }
                return escapedCharacter(source.charAt(position++));
            }
            int character = source.codePointAt(position);
            position += Character.charCount(character);
            if (character == '[' || character == ']' || character == '&') {
                // Nested classes and intersections require different lowering rules.
                throw new UnsupportedPattern();
            }
            return character;
        }

        private String quantifier()
        {
            int start = position;
            if (take('{')) {
                int minimum = repetitionCount();
                if (take(',')) {
                    if (position < source.length() && source.charAt(position) != '}' && repetitionCount() < minimum) {
                        throw new UnsupportedPattern();
                    }
                }
                require('}');
            }
            else if (!take('*') && !take('+') && !take('?')) {
                return "";
            }
            String result = source.substring(start, position);
            // Reluctance changes match selection, but not regexp_like's existence test.
            take('?');
            if (position < source.length() && "*+?{".indexOf(source.charAt(position)) >= 0) {
                throw new UnsupportedPattern();
            }
            return result;
        }

        private int repetitionCount()
        {
            int start = position;
            int value = 0;
            while (position < source.length() && source.charAt(position) >= '0' && source.charAt(position) <= '9') {
                value = value * 10 + source.charAt(position++) - '0';
                if (value > MAX_REPETITIONS) {
                    throw new UnsupportedPattern();
                }
            }
            if (start == position) {
                throw new UnsupportedPattern();
            }
            return value;
        }

        private boolean take(char character)
        {
            if (position < source.length() && source.charAt(position) == character) {
                position++;
                return true;
            }
            return false;
        }

        private void require(char character)
        {
            if (!take(character)) {
                throw new UnsupportedPattern();
            }
        }

        private void weaken(Quality next)
        {
            if (next.ordinal() > quality.ordinal()) {
                quality = next;
            }
        }
    }

    private static int escapedCharacter(char character)
    {
        return switch (character) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'f' -> '\f';
            case '\\', '.', '^', '$', '|', '?', '*', '+', '(', ')', '[', ']', '{', '}', '-', '/', '"', '#', '@', '&', '<', '>', '~' -> character;
            default -> throw new UnsupportedPattern();
        };
    }

    private static String literal(int character)
    {
        String value = new String(Character.toChars(character));
        if (".?+*|{}[]()\"\\#@&<>~^$".indexOf(character) >= 0) {
            return "\\" + value;
        }
        return value;
    }

    private static String classLiteral(int character)
    {
        if (character == '-') {
            return "\\-";
        }
        return literal(character);
    }
}
