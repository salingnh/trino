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

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.spi.TrinoException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static io.trino.spi.StandardErrorCode.GENERIC_EXTERNAL_ERROR;

final class RestJson
{
    private RestJson() {}

    static String hash(String value)
    {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }

    static String hash(byte[] value)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        }
        catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static RuntimeException failure(IOException error)
    {
        return new TrinoException(GENERIC_EXTERNAL_ERROR, "REST JSON failure: " + error.getMessage(), error);
    }

    static void set(ObjectNode target, String pointer, JsonNode value)
    {
        JsonPointer path = JsonPointer.compile(pointer);
        if (path.matches()) {
            throw new IllegalArgumentException("Body pointer must select an object field");
        }
        JsonNode parent = target;
        while (!path.tail().matches()) {
            String key = path.getMatchingProperty();
            if (parent instanceof ObjectNode object) {
                if (!object.has(key)) {
                    object.putObject(key);
                }
                parent = object.get(key);
            }
            else if (parent instanceof ArrayNode array && path.getMatchingIndex() >= 0 && path.getMatchingIndex() < array.size()) {
                parent = array.get(path.getMatchingIndex());
            }
            else {
                throw new IllegalArgumentException("Invalid JSON body array index or pointer: " + pointer);
            }
            if (!parent.isContainerNode()) {
                throw new IllegalArgumentException("Conflicting JSON body pointer: " + pointer);
            }
            path = path.tail();
        }
        if (parent instanceof ObjectNode object) {
            object.set(path.getMatchingProperty(), value);
        }
        else if (parent instanceof ArrayNode array && path.getMatchingIndex() >= 0 && path.getMatchingIndex() < array.size()) {
            array.set(path.getMatchingIndex(), value);
        }
        else {
            throw new IllegalArgumentException("Invalid JSON body array index or pointer: " + pointer);
        }
    }

    static byte[] encode(JsonNode value)
    {
        try {
            return RestClient.JSON.writeValueAsBytes(value);
        }
        catch (IOException e) {
            throw failure(e);
        }
    }
}
