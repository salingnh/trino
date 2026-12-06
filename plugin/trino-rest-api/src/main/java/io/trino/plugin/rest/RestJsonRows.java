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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongConsumer;

final class RestJsonRows
        implements AutoCloseable
{
    private final JsonParser parser;
    private final String rowsPointer;
    private final boolean ndjson;
    private final boolean object;
    private final LongConsumer reservation;
    private final Set<String> pointers;
    private final Map<String, JsonNode> metadata = new HashMap<>();
    private boolean selected;
    private boolean ended;
    private boolean sawRows;
    private boolean rootStarted;
    private int ndjsonLine;

    RestJsonRows(InputStream input, String rowsPointer, String format, String shape, Set<String> pointers)
    {
        this(input, rowsPointer, format, shape, pointers, _ -> {});
    }

    RestJsonRows(InputStream input, String rowsPointer, String format, String shape, Set<String> pointers, LongConsumer reservation)
    {
        this.reservation = reservation;
        try {
            JsonFactory factory = JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
            parser = factory.createParser(input);
            this.rowsPointer = rowsPointer;
            ndjson = format.equals("ndjson");
            object = shape.equals("object");
            this.pointers = Set.copyOf(pointers);
        }
        catch (IOException e) {
            throw RestJson.failure(e);
        }
    }

    JsonNode next()
    {
        if (ended) {
            return null;
        }
        try {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                String path = selected ? "" : parser.getParsingContext().pathAsPointer().toString();
                if (ndjson) {
                    if (token != JsonToken.START_OBJECT) {
                        throw new IOException("NDJSON records must be objects");
                    }
                    int line = parser.currentTokenLocation().getLineNr();
                    if (line <= ndjsonLine) {
                        throw new IOException("NDJSON requires one object per line");
                    }
                    JsonNode value = record();
                    if (parser.currentTokenLocation().getLineNr() != line) {
                        throw new IOException("NDJSON object spans multiple lines");
                    }
                    ndjsonLine = line;
                    return value;
                }
                if ((token.isStructStart() && parser.getParsingContext().getParent().inRoot()) || (token.isScalarValue() && parser.getParsingContext().inRoot())) {
                    if (rootStarted) {
                        throw new IOException("Multiple JSON response roots");
                    }
                    rootStarted = true;
                }
                if (!selected && !sawRows && path.equals(rowsPointer) && (token == JsonToken.START_ARRAY || token == JsonToken.START_OBJECT)) {
                    sawRows = true;
                    if (object) {
                        if (token != JsonToken.START_OBJECT) {
                            throw new IOException("Expected one response object");
                        }
                        return record();
                    }
                    if (token != JsonToken.START_ARRAY) {
                        throw new IOException("REST rows pointer must select an array");
                    }
                    selected = true;
                    continue;
                }
                if (selected) {
                    if (token == JsonToken.END_ARRAY) {
                        selected = false;
                        continue;
                    }
                    if (token != JsonToken.START_OBJECT) {
                        throw new IOException("REST rows must be objects");
                    }
                    return record();
                }
                if (pointers.contains(path) && token.isStructStart()) {
                    throw new IOException("REST pagination metadata must be scalar");
                }
                if (pointers.contains(path) && token.isScalarValue()) {
                    metadata.put(path, RestClient.JSON.readTree(parser));
                }
            }
            ended = true;
            if (!ndjson && !sawRows) {
                throw new IOException("REST row pointer was not found: " + rowsPointer);
            }
            return null;
        }
        catch (IOException e) {
            throw RestJson.failure(e);
        }
    }

    private JsonNode record()
            throws IOException
    {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        OutputStream tracked = new FilterOutputStream(bytes)
        {
            private long count;

            @Override
            public void write(int value)
                    throws IOException
            {
                reservation.accept((count + 1) * 8L + 1024);
                out.write(value);
                count++;
            }

            @Override
            public void write(byte[] value, int offset, int length)
                    throws IOException
            {
                reservation.accept((count + length) * 8L + 1024);
                out.write(value, offset, length);
                count += length;
            }
        };
        try (var generator = RestClient.JSON.createGenerator(tracked)) {
            generator.copyCurrentStructure(parser);
        }
        reservation.accept(bytes.size() * 8L + 1024);
        return RestClient.JSON.readTree(bytes.toByteArray());
    }

    JsonNode metadata(String pointer)
    {
        return metadata.getOrDefault(pointer, RestClient.JSON.missingNode());
    }

    @Override
    public void close()
    {
        try {
            parser.close();
        }
        catch (IOException e) {
            throw RestJson.failure(e);
        }
    }
}
