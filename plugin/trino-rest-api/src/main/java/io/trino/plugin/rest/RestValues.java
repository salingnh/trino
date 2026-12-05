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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.spi.block.ArrayBlockBuilder;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.MapBlockBuilder;
import io.trino.spi.block.RowBlockBuilder;
import io.trino.spi.block.SqlMap;
import io.trino.spi.block.SqlRow;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.BigintType;
import io.trino.spi.type.BooleanType;
import io.trino.spi.type.DateTimeEncoding;
import io.trino.spi.type.DateType;
import io.trino.spi.type.DoubleType;
import io.trino.spi.type.MapType;
import io.trino.spi.type.RowType;
import io.trino.spi.type.TimeZoneKey;
import io.trino.spi.type.TimestampWithTimeZoneType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.DateTimeEncoding.unpackMillisUtc;

final class RestValues
{
    private RestValues() {}

    static void validate(Type type)
    {
        if (type instanceof ArrayType array) {
            validate(array.getElementType());
            return;
        }
        if (type instanceof RowType row) {
            row.getFields().forEach(field -> validate(field.getType()));
            return;
        }
        if (type instanceof MapType map && map.getKeyType().equals(VarcharType.VARCHAR)) {
            validate(map.getValueType());
            return;
        }
        if (type.equals(BooleanType.BOOLEAN) || type.equals(BigintType.BIGINT) || type.equals(DoubleType.DOUBLE) || type.equals(DateType.DATE) || type.equals(VarcharType.VARCHAR) || type.equals(TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS) || type.getDisplayName().equals("json")) {
            return;
        }
        throw new IllegalArgumentException("Unsupported REST type: " + type);
    }

    static void append(Type type, BlockBuilder builder, JsonNode node)
    {
        if (node.isMissingNode() || node.isNull()) {
            builder.appendNull();
            return;
        }
        if (type instanceof ArrayType array) {
            require(node.isArray(), type, node);
            ((ArrayBlockBuilder) builder).buildEntry(elements -> node.forEach(value -> append(array.getElementType(), elements, value)));
        }
        else if (type instanceof RowType row) {
            require(node.isObject(), type, node);
            ((RowBlockBuilder) builder).buildEntry(fields -> {
                for (int i = 0;
                        i < fields.size();
                        i++) {
                    append(row.getFields().get(i).getType(), fields.get(i), node.path(row.getFields().get(i).getName().orElseThrow()));
                }
            });
        }
        else if (type instanceof MapType map) {
            require(node.isObject(), type, node);
            ((MapBlockBuilder) builder).buildEntry((keys, values) -> node.properties().forEach(entry -> {
                map.getKeyType().writeSlice(keys, utf8Slice(entry.getKey()));
                append(map.getValueType(), values, entry.getValue());
            }));
        }
        else if (type.equals(BooleanType.BOOLEAN)) {
            require(node.isBoolean(), type, node);
            type.writeBoolean(builder, node.booleanValue());
        }
        else if (type.equals(BigintType.BIGINT)) {
            require(node.isIntegralNumber() && node.canConvertToLong(), type, node);
            type.writeLong(builder, node.longValue());
        }
        else if (type.equals(DoubleType.DOUBLE)) {
            require(node.isNumber(), type, node);
            type.writeDouble(builder, node.doubleValue());
        }
        else if (type.equals(DateType.DATE)) {
            require(node.isTextual(), type, node);
            type.writeLong(builder, LocalDate.parse(node.textValue()).toEpochDay());
        }
        else if (type instanceof TimestampWithTimeZoneType) {
            require(node.isTextual(), type, node);
            OffsetDateTime value = OffsetDateTime.parse(node.textValue());
            int seconds = value.getOffset().getTotalSeconds();
            if (seconds % 60 != 0) {
                throw new IllegalArgumentException("REST timestamp offset must use whole minutes");
            }
            type.writeLong(builder, packDateTimeWithZone(value.toInstant().toEpochMilli(), TimeZoneKey.getTimeZoneKeyForOffset(seconds / 60)));
        }
        else if (type instanceof VarcharType) {
            require(node.isTextual(), type, node);
            type.writeSlice(builder, utf8Slice(node.textValue()));
        }
        else if (type.getDisplayName().equals("json")) {
            type.writeSlice(builder, utf8Slice(node.toString()));
        }
        else {
            throw new IllegalArgumentException("Unsupported REST type: " + type);
        }
    }

    static JsonNode json(Type type, Block block, int position)
    {
        if (block.isNull(position)) {
            return RestClient.JSON.nullNode();
        }
        if (type instanceof ArrayType array) {
            var result = RestClient.JSON.createArrayNode();
            Block elements = array.getObject(block, position);
            for (int i = 0;
                    i < elements.getPositionCount();
                    i++) {
                result.add(json(array.getElementType(), elements, i));
            }
            return result;
        }
        if (type instanceof RowType row) {
            ObjectNode result = RestClient.JSON.createObjectNode();
            SqlRow value = row.getObject(block, position);
            for (int i = 0;
                    i < row.getFields().size();
                    i++) {
                result.set(row.getFields().get(i).getName().orElseThrow(), json(row.getFields().get(i).getType(), value.getRawFieldBlock(i), value.getRawIndex()));
            }
            return result;
        }
        if (type instanceof MapType map) {
            ObjectNode result = RestClient.JSON.createObjectNode();
            SqlMap value = map.getObject(block, position);
            for (int i = 0;
                    i < value.getSize();
                    i++) {
                int offset = value.getRawOffset() + i;
                result.set(map.getKeyType().getSlice(value.getRawKeyBlock(), offset).toStringUtf8(), json(map.getValueType(), value.getRawValueBlock(), offset));
            }
            return result;
        }
        if (type.equals(DateType.DATE)) {
            return RestClient.JSON.getNodeFactory().textNode(LocalDate.ofEpochDay(type.getLong(block, position)).toString());
        }
        if (type instanceof TimestampWithTimeZoneType) {
            long packed = type.getLong(block, position);
            return RestClient.JSON.getNodeFactory().textNode(Instant.ofEpochMilli(unpackMillisUtc(packed)).atZone(DateTimeEncoding.unpackZoneKey(packed).getZoneId()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        }
        if (type.equals(BooleanType.BOOLEAN)) {
            return RestClient.JSON.getNodeFactory().booleanNode(type.getBoolean(block, position));
        }
        if (type.equals(DoubleType.DOUBLE)) {
            return RestClient.JSON.getNodeFactory().numberNode(type.getDouble(block, position));
        }
        if (type.equals(BigintType.BIGINT)) {
            return RestClient.JSON.getNodeFactory().numberNode(type.getLong(block, position));
        }
        if (type.getDisplayName().equals("json")) {
            try {
                return RestClient.JSON.readTree(type.getSlice(block, position).toStringUtf8());
            }
            catch (IOException e) {
                throw new IllegalArgumentException("Invalid JSON value", e);
            }
        }
        if (type instanceof VarcharType) {
            return RestClient.JSON.getNodeFactory().textNode(type.getSlice(block, position).toStringUtf8());
        }
        throw new IllegalArgumentException("Unsupported REST type: " + type);
    }

    private static void require(boolean valid, Type type, JsonNode node)
    {
        if (!valid) {
            throw new IllegalArgumentException("REST value does not match " + type + ": " + node.getNodeType());
        }
    }
}
