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

import io.trino.spi.expression.Call;
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.util.List;
import java.util.Optional;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;

/**
 * Signature checks are shared by scalar, array, and projection compilation.
 */
final class ElasticsearchFunctionRegistry
{
    static final List<String> TRANSCENDENTAL = List.of("sin", "cos", "ln", "log2", "log10", "log", "tan", "asin", "acos", "atan", "atan2", "sinh", "cosh", "tanh", "exp", "degrees", "radians");
    static final List<String> BITWISE = List.of("bitwise_not", "bitwise_and", "bitwise_or", "bitwise_xor", "bit_count", "bitwise_left_shift", "bitwise_right_shift", "bitwise_right_shift_arithmetic");

    static final List<String> BINARY = List.of("to_hex", "from_hex", "to_base64", "from_base64", "to_utf8", "length", "to_base64url", "from_base64url");

    private ElasticsearchFunctionRegistry() {}

    enum Family
    {
        TRANSCENDENTAL,
        BITWISE,
        BINARY,
        TEMPORAL_FORMAT,
        JSON,
        LITERAL_REGEX,
    }

    record Function(Family family, int operation, boolean fallible) {}

    static Optional<Function> resolve(Call call)
    {
        if (call.getFunctionName().getCatalogSchema().isPresent()) {
            return Optional.empty();
        }
        String name = call.getFunctionName().getName();
        List<Type> inputs = call.getArguments().stream().map(value -> value.getType()).toList();
        int math = TRANSCENDENTAL.indexOf(name);
        if (math >= 0 && call.getType().equals(DOUBLE) && inputs.size() == (math == 5 || math == 10 ? 2 : 1) && inputs.stream().allMatch(DOUBLE::equals)) {
            return Optional.of(new Function(Family.TRANSCENDENTAL, math, false));
        }
        int bitwise = BITWISE.indexOf(name);
        if (bitwise >= 0 && inputs.size() == (bitwise == 0 ? 1 : 2)) {
            if (bitwise <= 4 && call.getType().equals(BIGINT) && inputs.stream().allMatch(BIGINT::equals)) {
                return Optional.of(new Function(Family.BITWISE, bitwise, bitwise == 4));
            }
            if (bitwise >= 5 && integral(call.getType()) && inputs.getFirst().equals(call.getType()) && inputs.get(1).equals(INTEGER)) {
                return Optional.of(new Function(Family.BITWISE, bitwise, false));
            }
        }
        int regex = List.of("regexp_extract", "regexp_replace", "regexp_split", "cardinality").indexOf(name);
        if (regex >= 0) {
            boolean valid = switch (regex) {
                case 0 -> (inputs.size() == 2 || inputs.size() == 3 && integral(inputs.get(2))) && inputs.get(0) instanceof VarcharType && inputs.get(1) instanceof VarcharType && call.getType() instanceof VarcharType;
                case 1 -> inputs.size() == 3 && inputs.stream().allMatch(VarcharType.class::isInstance) && call.getType() instanceof VarcharType;
                case 2 -> inputs.size() == 2 && inputs.stream().allMatch(VarcharType.class::isInstance) && call.getType() instanceof ArrayType array && array.getElementType() instanceof VarcharType;
                case 3 -> inputs.size() == 1 && inputs.getFirst() instanceof ArrayType && call.getType().equals(BIGINT);
                default -> false;
            };
            if (valid) {
                return Optional.of(new Function(Family.LITERAL_REGEX, regex, regex == 1 || regex == 2));
            }
        }
        if (name.equals("json_extract_scalar") && inputs.size() == 2 && inputs.stream().allMatch(VarcharType.class::isInstance) && call.getType() instanceof VarcharType) {
            return Optional.of(new Function(Family.JSON, 0, true));
        }
        int binary = BINARY.indexOf(name);
        if (binary >= 0 && inputs.size() == 1) {
            boolean valid = switch (binary) {
                case 0, 2, 6 -> inputs.getFirst().equals(VARBINARY) && call.getType() instanceof VarcharType;
                case 1, 3, 7 -> (inputs.getFirst() instanceof VarcharType || inputs.getFirst().equals(VARBINARY)) && call.getType().equals(VARBINARY);
                case 4 -> inputs.getFirst() instanceof VarcharType && call.getType().equals(VARBINARY);
                case 5 -> inputs.getFirst().equals(VARBINARY) && call.getType().equals(BIGINT);
                default -> false;
            };
            if (valid) {
                return Optional.of(new Function(Family.BINARY, binary, binary != 5));
            }
        }
        return Optional.empty();
    }

    static ElasticsearchPredicateTranslation.Reason unsupportedReason(ConnectorExpression expression)
    {
        if (expression instanceof Call call && call.getFunctionName().getCatalogSchema().isEmpty()) {
            String name = call.getFunctionName().getName();
            if (name.startsWith("json_") || call.getType().getDisplayName().equals("json")) {
                return ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_JSON_CONTEXT;
            }
            if (TRANSCENDENTAL.contains(name) || BITWISE.contains(name) || BINARY.contains(name) || List.of("date_parse", "date_format", "parse_datetime", "format_datetime", "$try", "$let", "regexp_extract", "regexp_replace", "regexp_split", "cardinality").contains(name)) {
                return ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_FUNCTION_SIGNATURE;
            }
        }
        for (ConnectorExpression child : expression.getChildren()) {
            var reason = unsupportedReason(child);
            if (reason != ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_EXPRESSION) {
                return reason;
            }
        }
        return ElasticsearchPredicateTranslation.Reason.UNSUPPORTED_EXPRESSION;
    }

    static boolean integral(Type type)
    {
        return type.equals(TINYINT) || type.equals(SMALLINT) || type.equals(INTEGER) || type.equals(BIGINT);
    }
}
