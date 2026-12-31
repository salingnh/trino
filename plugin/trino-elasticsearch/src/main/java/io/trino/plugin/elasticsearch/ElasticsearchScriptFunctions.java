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

import java.util.Set;

final class ElasticsearchScriptFunctions
{
    private ElasticsearchScriptFunctions() {}

    static String extensions(Set<ElasticsearchFunctionRegistry.Family> families)
    {
        StringBuilder source = new StringBuilder();
        for (var family : families) {
            source.append(switch (family) {
                case TRANSCENDENTAL -> TRANSCENDENTAL;
                case BITWISE -> BITWISE;
                case BINARY -> BINARY;
                case TEMPORAL_FORMAT -> TEMPORAL_FORMAT;
                case JSON -> JSON;
                case LITERAL_REGEX -> LITERAL_REGEX;
            });
        }
        return source.toString();
    }

    private static final String TRANSCENDENTAL =
            """
            def sqlTranscendental(def value, def argument, int operation) {
                if (value == null || argument == null) return null;
                double a = (double) value; double b = (double) argument;
                if (operation == 0) return Math.sin(a);
                if (operation == 1) return Math.cos(a);
                if (operation == 2) return Math.log(a);
                if (operation == 3) return Math.log(a) / Math.log(2);
                if (operation == 4) return Math.log10(a);
                if (operation == 5) return Math.log(b) / Math.log(a);
                if (operation == 6) return Math.tan(a);
                if (operation == 7) return Math.asin(a);
                if (operation == 8) return Math.acos(a);
                if (operation == 9) return Math.atan(a);
                if (operation == 10) return Math.atan2(a,b);
                if (operation == 11) return Math.sinh(a);
                if (operation == 12) return Math.cosh(a);
                if (operation == 13) return Math.tanh(a);
                if (operation == 14) return Math.exp(a);
                if (operation == 15) return Math.toDegrees(a);
                if (operation == 16) return Math.toRadians(a);
                throw new IllegalArgumentException('Unsupported math operation');
            }
            """;

    private static final String BITWISE =
            """
            def sqlBitwise(def value, def argument, int operation, int width) {
                if (value == null || argument == null) return null;
                long a = (long) value; long b = (long) argument;
                if (operation == 0) return ~a;
                if (operation == 1) return a & b;
                if (operation == 2) return a | b;
                if (operation == 3) return a ^ b;
                if (operation == 4) {
                    if (b == 64) return Long.bitCount(a);
                    if (b < 2 || b > 64 || a > (1L << (b - 1)) - 1 || a < -(1L << (b - 1))) throw new ArithmeticException('Invalid bit_count argument');
                    return Long.bitCount(a & ((1L << b) - 1));
                }
                if (b >= 64) return operation == 7 && a < 0 ? -1L : 0L;
                if (operation == 6 && b == 0) return a;
                long mask = width == 64 ? -1L : (1L << width) - 1;
                if (operation == 6) return (a & mask) >>> b;
                if (operation == 7) return a >> b;
                long result = a << b;
                if (width == 64) return result;
                long sign = 1L << (width - 1);
                return (result & sign) == 0 ? result & mask : result | ~mask;
            }
            """;

    private static final String BINARY =
            """
            def sqlBinary(def value, int operation) {
                if (value == null) return null;
                if (operation == 5) return (long) ((byte[]) value).length;
                if (operation == 4) {
                    if (((String) value).length() > 262144) throw new IllegalArgumentException('Binary resource guard');
                    String text = (String) value; byte[] bytes = new byte[text.length() * 3]; int output = 0;
                    for (int i = 0; i < text.length();) {
                        int c = text.codePointAt(i); i += Character.charCount(c);
                        if (c >= 55296 && c <= 57343) throw new IllegalArgumentException('UTF8 equivalence guard');
                        if (c < 128) bytes[output++] = (byte) c;
                        else if (c < 2048) { bytes[output++] = (byte) (192 | (c >>> 6)); bytes[output++] = (byte) (128 | (c & 63)); }
                        else if (c < 65536) { bytes[output++] = (byte) (224 | (c >>> 12)); bytes[output++] = (byte) (128 | ((c >>> 6) & 63)); bytes[output++] = (byte) (128 | (c & 63)); }
                        else { bytes[output++] = (byte) (240 | (c >>> 18)); bytes[output++] = (byte) (128 | ((c >>> 12) & 63)); bytes[output++] = (byte) (128 | ((c >>> 6) & 63)); bytes[output++] = (byte) (128 | (c & 63)); }
                    }
                    byte[] result = new byte[output]; for (int i = 0; i < output; i++) result[i] = bytes[i];
                    return result;
                }
                if (operation == 0) {
                    byte[] bytes = (byte[]) value;
                    if (bytes.length > 524288) throw new IllegalArgumentException('Binary resource guard');
                    String digits = '0123456789ABCDEF'; StringBuilder result = new StringBuilder();
                    for (int i = 0; i < bytes.length; i++) { int b = bytes[i] & 255; result.append(digits.charAt(b >>> 4)).append(digits.charAt(b & 15)); }
                    return result.toString();
                }
                String alphabet = (operation == 6 || operation == 7) ? 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_' : 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
                if (operation == 2 || operation == 6) {
                    byte[] bytes = (byte[]) value;
                    if (bytes.length > 524288) throw new IllegalArgumentException('Binary resource guard');
                    StringBuilder result = new StringBuilder();
                    for (int i = 0; i < bytes.length; i += 3) {
                        int a = bytes[i] & 255; int b = i + 1 < bytes.length ? bytes[i + 1] & 255 : 0; int c = i + 2 < bytes.length ? bytes[i + 2] & 255 : 0;
                        result.append(alphabet.charAt(a >>> 2)).append(alphabet.charAt(((a & 3) << 4) | (b >>> 4)));
                        if (i + 1 < bytes.length) result.append(alphabet.charAt(((b & 15) << 2) | (c >>> 6))); else result.append('=');
                        if (i + 2 < bytes.length) result.append(alphabet.charAt(c & 63)); else result.append('=');
                    }
                    return result.toString();
                }
                String text;
                if (value instanceof String) text = (String) value;
                else {
                    byte[] bytes = (byte[]) value; StringBuilder ascii = new StringBuilder();
                    if (bytes.length > 1048576) throw new IllegalArgumentException('Binary resource guard');
                    for (int i = 0; i < bytes.length; i++) ascii.append((char) (bytes[i] & 255));
                    text = ascii.toString();
                }
                if (text.length() > 1048576) throw new IllegalArgumentException('Binary resource guard');
                if (operation == 1) {
                    if (text.length() % 2 != 0) throw new IllegalArgumentException('Invalid hex length');
                    byte[] result = new byte[text.length() / 2]; String digits = '0123456789abcdef';
                    for (int i = 0; i < result.length; i++) {
                        int a = digits.indexOf(text.substring(2 * i, 2 * i + 1).toLowerCase(Locale.ROOT)); int b = digits.indexOf(text.substring(2 * i + 1, 2 * i + 2).toLowerCase(Locale.ROOT));
                        if (a < 0 || b < 0) throw new IllegalArgumentException('Invalid hex digit');
                        result[i] = (byte) ((a << 4) | b);
                    }
                    return result;
                }
                int length = text.length(); int padding = 0;
                while (length > 0 && text.charAt(length - 1) == 61) { padding++; length--; }
                if (padding > 2 || length % 4 == 1 || (padding > 0 && (text.length() % 4 != 0 || (length % 4 == 2 ? padding != 2 : length % 4 == 3 ? padding != 1 : true)))) throw new IllegalArgumentException('Invalid base64 padding');
                byte[] result = new byte[length * 6 / 8]; int bits = 0; int accumulator = 0; int output = 0;
                for (int i = 0; i < length; i++) {
                    int digit = alphabet.indexOf(text.substring(i, i + 1));
                    if (digit < 0) throw new IllegalArgumentException('Invalid base64 digit');
                    accumulator = (accumulator << 6) | digit; bits += 6;
                    if (bits >= 8) { bits -= 8; result[output++] = (byte) (accumulator >>> bits); }
                }
                return result;
            }
            """;

    private static final String TEMPORAL_FORMAT =
            """
            def sqlZonedParse(def value) {
                if (value == null) return null;
                String text = (String) value; String shape = '0000-00-00 00:00:00';
                if (text.length() != 25 || text.charAt(19) != 32 || (text.charAt(20) != 43 && text.charAt(20) != 45)) throw new IllegalArgumentException('Zoned parsing equivalence guard');
                for (int i = 0; i < 25; i++) {
                    if (i == 19 || i == 20) continue;
                    int c = text.charAt(i);
                    if (i < 19 && shape.charAt(i) != 48) {
                        if (c != shape.charAt(i)) throw new IllegalArgumentException('Zoned parsing equivalence guard');
                    }
                    else if (c < 48 || c > 57) throw new IllegalArgumentException('Zoned parsing equivalence guard');
                }
                def formatter = java.time.format.DateTimeFormatter.ofPattern('uuuu-MM-dd HH:mm:ss xx', Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT);
                def time = java.time.OffsetDateTime.parse(text, formatter);
                if (Math.abs(time.getOffset().getTotalSeconds()) > 50400) throw new IllegalArgumentException('Unsupported SQL time zone offset');
                return [time.toInstant().toEpochMilli(), time.getOffset().getId()];
            }
            def sqlZonedFormat(def value, def pattern) {
                if (value == null || pattern == null) return null;
                List time = (List) value; String zone = (String) time.get(1);
                if (!zone.equals('UTC') && !zone.equals('Z') && !zone.startsWith('+') && !zone.startsWith('-')) throw new IllegalArgumentException('Zoned formatting equivalence guard');
                def date = Instant.ofEpochMilli((long) time.get(0)).atZone(ZoneId.of(zone));
                if (date.getYear() < 0 || date.getYear() > 9999) throw new IllegalArgumentException('Zoned formatting equivalence guard');
                return date.format(java.time.format.DateTimeFormatter.ofPattern((String) pattern, Locale.ENGLISH));
            }
            def sqlTemporalFormat(def value, def format, boolean parse, long scale) {
                if (value == null || format == null) return null;
                String pattern = (String) format;
                def formatter = java.time.format.DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT);
                if (parse) {
                    String text = (String) value;
                    if (text.length() != pattern.length()) throw new IllegalArgumentException('Date parsing equivalence guard');
                    for (int i = 0; i < pattern.length(); i++) {
                        char expected = pattern.charAt(i); char actual = text.charAt(i);
                        if (Character.isLetter(expected)) {
                            if (actual < 48 || actual > 57) throw new IllegalArgumentException('Date parsing equivalence guard');
                        }
                        else if (actual != expected) throw new IllegalArgumentException('Date parsing equivalence guard');
                    }
                    def dateTime;
                    if (pattern.indexOf('H') >= 0) dateTime = LocalDateTime.parse(text, formatter);
                    else dateTime = LocalDate.parse(text, formatter).atStartOfDay();
                    return BigInteger.valueOf(dateTime.toInstant(ZoneOffset.UTC).toEpochMilli()).multiply(BigInteger.valueOf(scale)).longValueExact();
                }
                long micros = (long) value;
                long millis = micros / scale;
                long remainder = micros % scale;
                if (remainder >= (scale + 1) / 2) millis++;
                else if (remainder < -(scale / 2)) millis--;
                def dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
                if (dateTime.getYear() < 0 || dateTime.getYear() > 9999) throw new IllegalArgumentException('Date formatting equivalence guard');
                return dateTime.format(formatter);
            }
            """;

    private static final String JSON =
            """
            int sqlJsonSpace(String text, int position) {
                while (position < text.length()) {
                    int c = text.charAt(position);
                    if (c != 32 && c != 9 && c != 10 && c != 13) break;
                    position++;
                }
                return position;
            }
            String sqlJsonString(String text, int[] cursor) {
                int position = cursor[0];
                if (position >= text.length() || text.charAt(position) != 34) throw new IllegalArgumentException('JSON equivalence guard');
                int start = ++position;
                while (position < text.length() && text.charAt(position) != 34) {
                    int c = text.charAt(position++);
                    if (c == 92 || c < 32 || (c >= 55296 && c <= 57343)) throw new IllegalArgumentException('JSON equivalence guard');
                }
                if (position == text.length()) throw new IllegalArgumentException('JSON equivalence guard');
                cursor[0] = position + 1;
                return text.substring(start, position);
            }
            def sqlJsonValue(String text, int[] cursor) {
                int position = sqlJsonSpace(text, cursor[0]);
                if (position >= text.length()) throw new IllegalArgumentException('JSON equivalence guard');
                cursor[0] = position;
                if (text.charAt(position) == 34) return sqlJsonString(text, cursor);
                for (String literal : ['true', 'false', 'null']) {
                    if (text.startsWith(literal, position)) {
                        cursor[0] = position + literal.length();
                        return literal.equals('null') ? null : literal;
                    }
                }
                int start = position;
                if (text.charAt(position) == 45) position++;
                if (position >= text.length() || text.charAt(position) < 48 || text.charAt(position) > 57) throw new IllegalArgumentException('JSON equivalence guard');
                if (text.charAt(position) == 48) position++;
                else while (position < text.length() && text.charAt(position) >= 48 && text.charAt(position) <= 57) position++;
                if (position < text.length() && text.charAt(position) == 46) {
                    int digits = ++position;
                    while (position < text.length() && text.charAt(position) >= 48 && text.charAt(position) <= 57) position++;
                    if (position == digits) throw new IllegalArgumentException('JSON equivalence guard');
                }
                if (position < text.length() && (text.charAt(position) == 101 || text.charAt(position) == 69)) {
                    position++;
                    if (position < text.length() && (text.charAt(position) == 43 || text.charAt(position) == 45)) position++;
                    int digits = position;
                    while (position < text.length() && text.charAt(position) >= 48 && text.charAt(position) <= 57) position++;
                    if (position == digits) throw new IllegalArgumentException('JSON equivalence guard');
                }
                cursor[0] = position;
                return text.substring(start, position);
            }
            def sqlJsonScalar(def value, def path) {
                if (value == null || path == null) return null;
                String text = (String) value;
                if (text.length() > 16384) throw new IllegalArgumentException('JSON resource guard');
                int position = sqlJsonSpace(text, 0);
                if (position >= text.length() || text.charAt(position++) != 123) throw new IllegalArgumentException('JSON equivalence guard');
                Map fields = new HashMap();
                position = sqlJsonSpace(text, position);
                if (position < text.length() && text.charAt(position) != 125) {
                    while (true) {
                        int[] cursor = new int[] {sqlJsonSpace(text, position)};
                        String key = sqlJsonString(text, cursor);
                        position = sqlJsonSpace(text, cursor[0]);
                        if (position >= text.length() || text.charAt(position++) != 58) throw new IllegalArgumentException('JSON equivalence guard');
                        cursor[0] = position;
                        def scalar = sqlJsonValue(text, cursor);
                        if (fields.containsKey(key) || fields.size() >= 128) throw new IllegalArgumentException('JSON equivalence guard');
                        fields.put(key, scalar);
                        position = sqlJsonSpace(text, cursor[0]);
                        if (position >= text.length()) throw new IllegalArgumentException('JSON equivalence guard');
                        if (text.charAt(position) != 44) break;
                        position++;
                    }
                }
                if (position >= text.length() || text.charAt(position++) != 125 || sqlJsonSpace(text, position) != text.length()) throw new IllegalArgumentException('JSON equivalence guard');
                return fields.get(((String) path).substring(2));
            }
            """;

    private static final String LITERAL_REGEX =
            """
            def sqlCardinality(def value) { if (value == null) return null; return (long) ((List) value).size(); }
            def sqlLiteralRegex(def value, def pattern, def replacement, int operation) {
                if (value == null || pattern == null || replacement == null) return null;
                String text = (String) value; String literal = (String) pattern;
                if (operation == 0) return text.indexOf(literal) < 0 ? null : literal;
                if (operation == 1) return sqlString(text, literal, replacement, 6);
                if (text.length() > 262144) throw new IllegalArgumentException('Regex split resource guard');
                List result = new ArrayList();
                if (literal.isEmpty()) {
                    result.add('');
                    for (int i = 0; i < text.length();) {
                        int next = i + Character.charCount(text.codePointAt(i));
                        result.add(text.substring(i, next)); i = next;
                    }
                    result.add('');
                    return result;
                }
                int start = 0;
                while (true) {
                    int next = text.indexOf(literal, start);
                    if (next < 0) break;
                    result.add(text.substring(start, next));
                    start = next + literal.length();
                }
                result.add(text.substring(start));
                return result;
            }
            """;

    static final String SOURCE =
            """

            int sqlBinaryCompare(byte[] left, byte[] right) {
                for (int i = 0; i < Math.min(left.length, right.length); i++) {
                    int a = left[i] & 255; int b = right[i] & 255;
                    if (a != b) return a < b ? -1 : 1;
                }
                return Integer.compare(left.length, right.length);
            }
            Boolean sqlBoolean(def left, def right, int operation) {
                if (operation == 2) {
                    if (left == null) return null;
                    return !((boolean) left);
                }
                if (operation == 0) {
                    if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) return false;
                    if (left == null || right == null) return null;
                    return true;
                }
                if (Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right)) return true;
                if (left == null || right == null) return null;
                return false;
            }
            int sqlStringCompare(String left, String right) {
                int a = 0; int b = 0;
                while (a < left.length() && b < right.length()) {
                    int x = left.codePointAt(a); int y = right.codePointAt(b);
                    if (x != y) return x < y ? -1 : 1;
                    a += Character.charCount(x); b += Character.charCount(y);
                }
                if (a == left.length() && b == right.length()) return 0;
                return a == left.length() ? -1 : 1;
            }
            Boolean sqlCompare(def left, def right, int kind, int operation) {
                if (operation == 6 && (left == null || right == null)) return left == null && right == null;
                if (left == null || right == null) return null;
                int compared;
                if (kind == 0) {
                    long a = (long) left; long b = (long) right;
                    compared = a == b ? 0 : a < b ? -1 : 1;
                }
                else if (kind == 1 || kind == 2) {
                    double a = (double) left; double b = (double) right;
                    if (operation == 6) return a == b || (Double.isNaN(a) && Double.isNaN(b));
                    if (operation == 0) return a == b;
                    if (operation == 1) return a != b;
                    if (operation == 2) return a < b;
                    if (operation == 3) return a <= b;
                    if (operation == 4) return a > b;
                    return a >= b;
                }
                else if (kind == 3) compared = ((BigDecimal) left).compareTo((BigDecimal) right);
                else if (kind == 4) compared = sqlStringCompare((String) left, (String) right);
                else if (kind == 6) compared = sqlBinaryCompare((byte[]) left, (byte[]) right);
                else if (kind == 7) compared = Long.compare((long) ((List) left).get(0), (long) ((List) right).get(0));
                else compared = Boolean.compare((boolean) left, (boolean) right);
                if (operation == 0 || operation == 6) return compared == 0;
                if (operation == 1) return compared != 0;
                if (operation == 2) return compared < 0;
                if (operation == 3) return compared <= 0;
                if (operation == 4) return compared > 0;
                return compared >= 0;
            }
            Boolean sqlIn(def value, List values, int kind) {
                if (value == null) return null;
                boolean unknown = false;
                for (def candidate : values) {
                    if (candidate == null) unknown = true;
                    else if (Boolean.TRUE.equals(sqlCompare(value, candidate, kind, 0))) return true;
                }
                if (unknown) return null;
                return false;
            }
            def sqlNullIf(def left, def right, int kind) {
                if (Boolean.TRUE.equals(sqlCompare(left, right, kind, 0))) return null;
                return left;
            }
            def sqlCoalesce(List values) {
                for (def value : values) if (value != null) return value;
                return null;
            }
            long sqlLongCheck(BigInteger value, long minimum, long maximum) {
                long result = value.longValueExact();
                if (result < minimum || result > maximum) throw new ArithmeticException('SQL integer overflow');
                return result;
            }
            BigDecimal sqlDecimalCheck(BigDecimal value, int precision, int scale) {
                BigDecimal result = value.setScale(scale, RoundingMode.HALF_UP);
                if (result.precision() > precision) throw new ArithmeticException('SQL decimal overflow');
                return result;
            }
            def sqlArithmetic(def left, def right, int kind, int operation, long minimum, long maximum, int precision, int scale) {
                if (left == null || right == null) return null;
                if (kind == 0) {
                    BigInteger a = new BigInteger(left.toString()); BigInteger b = new BigInteger(right.toString());
                    BigInteger result;
                    if (operation == 0) result = a.add(b);
                    else if (operation == 1) result = a.subtract(b);
                    else if (operation == 2) result = a.multiply(b);
                    else if (operation == 3) result = a.divide(b);
                    else result = a.remainder(b);
                    return sqlLongCheck(result, minimum, maximum);
                }
                if (kind == 1) {
                    float a = (float) left; float b = (float) right;
                    if (operation == 0) return a + b;
                    if (operation == 1) return a - b;
                    if (operation == 2) return a * b;
                    if (operation == 3) return a / b;
                    return a % b;
                }
                if (kind == 2) {
                    double a = (double) left; double b = (double) right;
                    if (operation == 0) return a + b;
                    if (operation == 1) return a - b;
                    if (operation == 2) return a * b;
                    if (operation == 3) return a / b;
                    return a % b;
                }
                BigDecimal a = (BigDecimal) left; BigDecimal b = (BigDecimal) right;
                BigDecimal result;
                if (operation == 0) result = a.add(b);
                else if (operation == 1) result = a.subtract(b);
                else if (operation == 2) result = a.multiply(b);
                else if (operation == 3) {
                    BigDecimal[] parts = a.movePointRight(scale).divideAndRemainder(b);
                    BigDecimal quotient = parts[0];
                    if (parts[1].abs().multiply(new BigDecimal('2')).compareTo(b.abs()) >= 0) {
                        quotient = quotient.add(new BigDecimal(Integer.toString(a.signum() * b.signum())));
                    }
                    result = quotient.movePointLeft(scale);
                }
                else result = a.remainder(b);
                return sqlDecimalCheck(result, precision, scale);
            }
            def sqlCast(def value, int from, int target, long minimum, long maximum, int precision, int scale, boolean tryCast) {
                if (value == null) return null;
                try {
                    if (target == 0) {
                        if (from == 0) return sqlLongCheck(new BigInteger(value.toString()), minimum, maximum);
                        if (from == 3) return sqlLongCheck(((BigDecimal) value).setScale(0, RoundingMode.HALF_UP).toBigIntegerExact(), minimum, maximum);
                        if (from == 1 || from == 2) {
                            double number = (double) value;
                            if (Double.isNaN(number)) throw new ArithmeticException('Cannot cast NaN');
                            long rounded;
                            if (minimum == Long.MIN_VALUE && maximum == Long.MAX_VALUE) {
                                double absolute = Math.abs(number); double floor = Math.floor(absolute);
                                double result = Math.copySign(floor + (absolute - floor >= 0.5 ? 1 : 0), number);
                                if (!(result >= -9.223372036854776E18 && result < 9.223372036854776E18)) throw new ArithmeticException('Integer overflow');
                                rounded = (long) result;
                            }
                            else rounded = (long) sqlRound(number, 0L);
                            if (rounded < minimum || rounded > maximum) throw new ArithmeticException('Integer overflow');
                            return rounded;
                        }
                        throw new ArithmeticException('Unsupported SQL cast');
                    }
                    if (target == 1) {
                        if (from == 3) return ((BigDecimal) value).floatValue();
                        return (float) value;
                    }
                    if (target == 2) {
                        if (from == 3) return ((BigDecimal) value).doubleValue();
                        return (double) value;
                    }
                    BigDecimal number;
                    if (from == 3) number = (BigDecimal) value;
                    else if (from == 0 || from == 1 || from == 2) number = new BigDecimal(value.toString());
                    else throw new ArithmeticException('Unsupported SQL decimal cast');
                    return sqlDecimalCheck(number, precision, scale);
                }
                catch (ArithmeticException e) {
                    if (tryCast) return null;
                    throw e;
                }
                catch (IllegalArgumentException e) {
                    if (tryCast) return null;
                    throw e;
                }
            }
            def sqlExtendedCast(def value, int from, int target, long minimum, long maximum, int precision, int scale, int length, boolean tryCast) {
                if (value == null) return null;
                try {
                    if (target == 4) {
                        String text = from == 3 ? ((BigDecimal) value).toPlainString() : value.toString();
                        if (text.codePointCount(0, text.length()) > length) {
                            if (from != 4) throw new ArithmeticException('Value cannot be represented as VARCHAR');
                            return text.substring(0, text.offsetByCodePoints(0, length));
                        }
                        return text;
                    }
                    if (target == 5) {
                        if (from == 4) {
                            String text = (String) value;
                            for (int i = 0; i < text.length(); i++) if (text.charAt(i) > 127) throw new IllegalArgumentException('Invalid boolean');
                            if (text.equalsIgnoreCase('true') || text.equalsIgnoreCase('t') || text.equals('1')) return true;
                            if (text.equalsIgnoreCase('false') || text.equalsIgnoreCase('f') || text.equals('0')) return false;
                            throw new IllegalArgumentException('Invalid boolean');
                        }
                        if (from == 3) return ((BigDecimal) value).signum() != 0;
                        return (double) value != 0;
                    }
                    if (from == 5) { value = ((boolean) value) ? 1L : 0L; from = 0; }
                    if (from == 4) {
                        String text = (String) value;
                        if (target == 0) return sqlLongCheck(BigInteger.valueOf(Long.parseLong(text.trim())), minimum, maximum);
                        if (target == 1) return Float.parseFloat(text);
                        if (target == 2) return Double.parseDouble(text);
                        return sqlDecimalCheck(new BigDecimal(text), precision, scale);
                    }
                    return sqlCast(value, from, target, minimum, maximum, precision, scale, tryCast);
                }
                catch (ArithmeticException e) { if (tryCast) return null; throw e; }
                catch (IllegalArgumentException e) { if (tryCast) return null; throw e; }
            }
            double sqlRound(double number, long decimals) {
                if (Double.isNaN(number) || Double.isInfinite(number)) return number;
                double factor = Math.pow(10, decimals);
                int sign = number < 0 ? -1 : 1;
                if (factor == 0) return sign * 0.0;
                double rescaled = sign * number * factor;
                long rounded = Math.round(rescaled);
                if (rounded != Long.MAX_VALUE) return sign * (rounded / factor);
                if (Double.isInfinite(rescaled)) return number;
                return sign * rescaled / factor;
            }
            def sqlMath(def value, def argument, int kind, int operation, long minimum, long maximum, int precision, int scale) {
                if (value == null || argument == null) return null;
                if (kind == 0) {
                    BigInteger number = new BigInteger(value.toString());
                    if (operation == 0) number = number.abs();
                    else if (operation == 5) number = number.negate();
                    else if (operation == 6) number = BigInteger.valueOf(number.signum());
                    else if (operation == 3 && (long) argument < 0) {
                        long places = (long) argument;
                        if (places < -18) throw new ArithmeticException('SQL round factor overflow');
                        number = new BigDecimal(number.toString()).setScale((int) places, RoundingMode.HALF_UP).toBigIntegerExact();
                    }
                    return sqlLongCheck(number, minimum, maximum);
                }
                if (kind == 3) {
                    BigDecimal number = (BigDecimal) value;
                    if (operation == 0) number = number.abs();
                    else if (operation == 1) number = number.setScale(0, RoundingMode.CEILING);
                    else if (operation == 2) number = number.setScale(0, RoundingMode.FLOOR);
                    else if (operation == 3) number = number.setScale((int) argument, RoundingMode.HALF_UP);
                    else if (operation == 4) number = number.setScale(0, RoundingMode.DOWN);
                    else if (operation == 5) number = number.negate();
                    else if (operation == 6) number = new BigDecimal(Integer.toString(number.signum()));
                    return sqlDecimalCheck(number, precision, scale);
                }
                double number = (double) value;
                double result;
                if (operation == 0) result = Math.abs(number);
                else if (operation == 1) result = Math.ceil(number);
                else if (operation == 2) result = Math.floor(number);
                else if (operation == 3) result = sqlRound(number, (long) argument);
                else if (operation == 4) result = Math.signum(number) * Math.floor(Math.abs(number));
                else if (operation == 5) result = -number;
                else if (operation == 6) result = Math.signum(number);
                else if (operation == 7) result = Math.sqrt(number);
                else result = Math.pow(number, (double) argument);
                if (kind == 1) return (float) result;
                return result;
            }
            boolean sqlWhitespace(int c) {
                return (c >= 9 && c <= 13) || (c >= 28 && c <= 32) || c == 5760 || (c >= 8192 && c <= 8198)
                    || (c >= 8200 && c <= 8202) || c == 8232 || c == 8233 || c == 8287 || c == 12288;
            }
            def sqlString(def value, def argument, def replacement, int operation) {
                if (value == null || argument == null || replacement == null) return null;
                String text = (String) value; String other = (String) argument;
                if (operation == 0) return (long) text.codePointCount(0, text.length());
                if (operation == 1 || operation == 2) {
                    for (int i = 0; i < text.length(); i++) if (text.charAt(i) > 127) throw new ArithmeticException('Unicode case conversion requires Trino');
                    StringBuilder result = new StringBuilder();
                    for (int i = 0; i < text.length(); i++) {
                        int c = text.charAt(i);
                        if (operation == 1 && c >= 65 && c <= 90) c += 32;
                        if (operation == 2 && c >= 97 && c <= 122) c -= 32;
                        result.appendCodePoint(c);
                    }
                    return result.toString();
                }
                if (operation == 3) return text.startsWith(other);
                if (operation == 4) return text.endsWith(other);
                if (operation == 5) {
                    int position = text.indexOf(other);
                    return position < 0 ? 0L : (long) text.codePointCount(0, position) + 1;
                }
                if (operation == 6) {
                    // Admit large expansions to Trino before allocating a large intermediate string.
                    long occurrences = other.isEmpty() ? (long) text.codePointCount(0, text.length()) + 1 : 0;
                    if (!other.isEmpty()) {
                        int offset = 0;
                        while ((offset = text.indexOf(other, offset)) >= 0) { occurrences++; offset += other.length(); }
                    }
                    long output = text.length() + occurrences * (((String) replacement).length() - (long) other.length());
                    if (output > 1048576) throw new ArithmeticException('Large SQL replace requires Trino');
                    if (!other.isEmpty()) return text.replace(other, (String) replacement);
                    StringBuilder result = new StringBuilder((String) replacement);
                    for (int offset = 0; offset < text.length();) {
                        int c = text.codePointAt(offset); offset += Character.charCount(c);
                        result.appendCodePoint(c).append((String) replacement);
                    }
                    return result.toString();
                }
                int start = 0; int end = text.length();
                if (operation != 9) {
                    while (start < end && sqlWhitespace(text.codePointAt(start))) start += Character.charCount(text.codePointAt(start));
                }
                if (operation != 8) {
                    while (end > start && sqlWhitespace(text.codePointBefore(end))) end -= Character.charCount(text.codePointBefore(end));
                }
                return text.substring(start, end);
            }
            def sqlSubstring(def value, def beginning, def count, boolean bounded) {
                if (value == null || beginning == null || count == null) return null;
                String text = (String) value; long start = (long) beginning; long length = (long) count;
                if (bounded && length > 1000000) throw new ArithmeticException('Large SQL substring length requires Trino');
                if (start == 0 || length <= 0) return '';
                int points = text.codePointCount(0, text.length());
                long position = start > 0 ? start - 1 : points + start;
                if (position < 0 || position >= points) return '';
                int from = text.offsetByCodePoints(0, (int) position);
                int to = text.offsetByCodePoints(from, (int) Math.min(length, points - position));
                return text.substring(from, to);
            }
            def sqlConcat(List values) {
                StringBuilder text = new StringBuilder();
                for (def value : values) {
                    if (value == null) return null;
                    String part = (String) value;
                    // UTF-16 units give a lower bound for UTF-8 bytes, so this also bounds allocation.
                    if ((long) text.length() + part.length() > 1048576) throw new ArithmeticException('SQL concat limit');
                    text.append(part);
                }
                long bytes = 0;
                for (int offset = 0; offset < text.length();) {
                    int c = text.codePointAt(offset); offset += Character.charCount(c);
                    bytes += c < 128 ? 1 : c < 2048 ? 2 : c < 65536 ? 3 : 4;
                    if (bytes > 1048576) throw new ArithmeticException('SQL concat limit');
                }
                return text.toString();
            }
            Boolean sqlLike(def value, int[] pattern) {
                if (value == null) return null;
                String text = (String) value;
                int offset = 0; int token = 0; int star = -1; int retry = 0;
                while (offset < text.length()) {
                    int c = text.codePointAt(offset);
                    if (token < pattern.length && (pattern[token] == -2 || pattern[token] == c)) {
                        offset += Character.charCount(c); token++;
                    }
                    else if (token < pattern.length && pattern[token] == -1) {
                        star = token++; retry = offset;
                    }
                    else if (star >= 0) {
                        if (retry >= text.length()) return false;
                        retry += Character.charCount(text.codePointAt(retry)); offset = retry; token = star + 1;
                    }
                    else return false;
                }
                while (token < pattern.length && pattern[token] == -1) token++;
                return token == pattern.length;
            }
            long sqlTimestampCheck(long value) {
                if (value < Long.MIN_VALUE / 1000 || value > Long.MAX_VALUE / 1000) throw new ArithmeticException('SQL timestamp overflow');
                return value;
            }
            def sqlToTimestampTz(def value, String zone) {
                if (value == null) return null;
                long millis = (long) value;
                if (zone.equals('UTC') || zone.equals('Z')) return [millis, zone];
                ZonedDateTime local = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC).atZone(ZoneId.of(zone));
                return [local.toInstant().toEpochMilli(), zone];
            }
            def sqlAtTimeZone(def value, def zone) {
                if (value == null || zone == null) return null;
                List time = (List) value;
                String z = (String) zone;
                ZoneId.of(z);
                return [time.get(0), z];
            }
            long sqlFloorDiv(long a, long b) {
                long q = a / b;
                long r = a % b;
                if (r != 0 && (a ^ b) < 0) q--;
                return q;
            }
            def sqlTimestampToDate(def value) {
                if (value == null) return null;
                return sqlFloorDiv((long) value, 86400000L);
            }
            def sqlTimestampTzToDate(def value) {
                if (value == null) return null;
                List time = (List) value;
                return Instant.ofEpochMilli((long) time.get(0)).atZone(ZoneId.of((String) time.get(1))).toLocalDate().toEpochDay();
            }
            def sqlTemporal(def value, def amount, int operation, int unit) {
                return sqlTemporal(value, amount, operation, unit, 0);
            }
            def sqlTemporal(def value, def amount, int operation, int unit, int inputKind) {
                if (value == null || amount == null) return null;
                ZoneId zone = ZoneOffset.UTC;
                ZonedDateTime date;
                if (inputKind == 1) {
                    List time = (List) value;
                    zone = ZoneId.of((String) time.get(1));
                    date = Instant.ofEpochMilli((long) time.get(0)).atZone(zone);
                }
                else if (inputKind == 2) {
                    date = LocalDate.ofEpochDay((long) value).atStartOfDay(zone);
                }
                else {
                    date = Instant.ofEpochMilli((long) value).atZone(zone);
                }
                if (operation == 0) return (long) date.getYear();
                if (operation == 1) return (long) date.getMonthValue();
                if (operation == 2) return (long) date.getDayOfMonth();
                if (operation == 3) return (long) date.getHour();
                if (operation == 4) return (long) date.getMinute();
                if (operation == 5) return (long) date.getSecond();
                if (operation == 6) return (long) date.getDayOfWeek().getValue();
                if (operation == 7) return (long) date.getDayOfYear();
                if (operation == 10) return (long) (((date.getMonthValue() - 1) / 3) + 1);
                if (operation == 11) {
                    long epochDay = date.toLocalDate().toEpochDay();
                    long thursday = sqlFloorDiv(epochDay + 3L, 7L) * 7L;
                    return (long) ((LocalDate.ofEpochDay(thursday).getDayOfYear() + 6) / 7);
                }
                if (operation == 8) {
                    if (unit == 0) {
                        if (inputKind == 1) return value;
                        return (long) value;
                    }
                    if (unit == 1) date = date.withNano(0);
                    else if (unit == 2) date = date.withSecond(0).withNano(0);
                    else if (unit == 3) date = date.withMinute(0).withSecond(0).withNano(0);
                    else {
                        date = date.toLocalDate().atStartOfDay(zone);
                        if (unit == 5) date = date.minusDays(date.getDayOfWeek().getValue() - 1);
                        if (unit == 6) date = date.withDayOfMonth(1);
                        if (unit == 7) date = date.withDayOfMonth(1).withMonth(((date.getMonthValue() - 1) / 3) * 3 + 1);
                        if (unit == 8) date = date.withDayOfYear(1);
                    }
                    if (inputKind == 1) return [date.toInstant().toEpochMilli(), ((List) value).get(1)];
                    if (inputKind == 2) return date.toLocalDate().toEpochDay();
                    return sqlTimestampCheck(date.toInstant().toEpochMilli());
                }
                long number = (long) amount;
                if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) throw new ArithmeticException('SQL date_add amount overflow');
                if (unit == 7 && (number * 3 < Integer.MIN_VALUE || number * 3 > Integer.MAX_VALUE)) throw new ArithmeticException('SQL quarter amount overflow');
                if (unit == 0) date = date.plusNanos(number * 1000000L);
                else if (unit == 1) date = date.plusSeconds(number);
                else if (unit == 2) date = date.plusMinutes(number);
                else if (unit == 3) date = date.plusHours(number);
                else if (unit == 4) date = date.plusDays(number);
                else if (unit == 5) date = date.plusWeeks(number);
                else if (unit == 6) date = date.plusMonths(number);
                else if (unit == 7) date = date.plusMonths(number * 3);
                else date = date.plusYears(number);
                if (inputKind == 1) return [date.toInstant().toEpochMilli(), ((List) value).get(1)];
                if (inputKind == 2) return date.toLocalDate().toEpochDay();
                return sqlTimestampCheck(date.toInstant().toEpochMilli());
            }
            def sqlDateDiff(def left, def right, long factor) {
                if (left == null || right == null) return null;
                return new BigInteger(right.toString()).subtract(new BigInteger(left.toString())).divide(BigInteger.valueOf(factor)).longValueExact();
            }
            def sqlDateCast(def value, boolean tryCast) {
                if (value == null) return null;
                String raw = (String) value;
                int start = 0;
                int end = raw.length();
                while (start < end && raw.charAt(start) == 32) start++;
                while (end > start && raw.charAt(end - 1) == 32) end--;
                if (start < end && (raw.charAt(start) < 32 || raw.charAt(start) > 127 || raw.charAt(end - 1) < 32 || raw.charAt(end - 1) > 127)) {
                    throw new IllegalArgumentException('Date cast equivalence guard');
                }
                String text = raw.substring(start, end);
                if (text.length() == 10 && text.charAt(4) == 45 && text.charAt(7) == 45) {
                    boolean digits = true;
                    for (int i = 0; i < 10; i++) {
                        if (i == 4 || i == 7) continue;
                        int c = text.charAt(i);
                        if (c < 48 || c > 57) { digits = false; break; }
                    }
                    if (digits) {
                        int year = Integer.parseInt(text.substring(0, 4));
                        int month = Integer.parseInt(text.substring(5, 7));
                        int day = Integer.parseInt(text.substring(8, 10));
                        try {
                            return LocalDate.of(year, month, day).toEpochDay();
                        }
                        catch (DateTimeException e) {
                            if (tryCast) return null;
                            throw new IllegalArgumentException('Invalid date');
                        }
                    }
                }
                boolean isoCandidate = !text.isEmpty();
                for (int i = 0; i < text.length(); i++) {
                    int c = text.charAt(i);
                    if (!((c >= 48 && c <= 57) || c == 45 || c == 43 || c == 87)) { isoCandidate = false; break; }
                }
                if (!isoCandidate) {
                    if (tryCast) return null;
                    throw new IllegalArgumentException('Invalid date');
                }
                throw new IllegalArgumentException('Date cast equivalence guard');
            }
            """;
}
