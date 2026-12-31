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
package io.trino.plugin.elasticsearch.decoders;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.trino.plugin.elasticsearch.DecoderDescriptor;
import io.trino.plugin.elasticsearch.client.SearchDocument;
import io.trino.spi.TrinoException;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.type.TimeZoneKey;

import java.util.Objects;
import java.util.function.Supplier;

import static io.trino.spi.StandardErrorCode.TYPE_MISMATCH;
import static io.trino.spi.type.DateTimeEncoding.packDateTimeWithZone;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

public class TimestampWithTimeZoneDecoder
        implements Decoder
{
    private final String path;
    private final TimeZoneKey timeZoneKey;

    public TimestampWithTimeZoneDecoder(String path, String timeZone)
    {
        this.path = requireNonNull(path, "path is null");
        this.timeZoneKey = TimeZoneKey.getTimeZoneKey(requireNonNull(timeZone, "timeZone is null"));
    }

    @Override
    public void decode(SearchDocument document, Supplier<Object> getter, BlockBuilder output)
    {
        Object value = getter.get();
        if (value == null) {
            output.appendNull();
            return;
        }
        long epochMillis;
        if (value instanceof Number number) {
            epochMillis = number.longValue();
        }
        else if (value instanceof String stringValue) {
            if (stringValue.isEmpty()) {
                output.appendNull();
                return;
            }
            try {
                epochMillis = Long.parseLong(stringValue);
            }
            catch (NumberFormatException e) {
                throw new TrinoException(TYPE_MISMATCH, format("Cannot parse value for field '%s' as TIMESTAMP WITH TIME ZONE: %s", path, value));
            }
        }
        else {
            throw new TrinoException(TYPE_MISMATCH, format("Expected epoch-millis value for field '%s' of type TIMESTAMP WITH TIME ZONE: %s [%s]", path, value, value.getClass().getSimpleName()));
        }
        try {
            TIMESTAMP_TZ_MILLIS.writeLong(output, packDateTimeWithZone(epochMillis, timeZoneKey));
        }
        catch (IllegalArgumentException e) {
            throw new TrinoException(TYPE_MISMATCH, format("Timestamp with time zone for field '%s' is outside Trino's supported range", path), e);
        }
    }

    public static class Descriptor
            implements DecoderDescriptor
    {
        private final String path;
        private final String timeZone;

        @JsonCreator
        public Descriptor(@JsonProperty("path") String path, @JsonProperty("timeZone") String timeZone)
        {
            this.path = requireNonNull(path, "path is null");
            this.timeZone = requireNonNull(timeZone, "timeZone is null");
        }

        @JsonProperty
        public String getPath()
        {
            return path;
        }

        @JsonProperty
        public String getTimeZone()
        {
            return timeZone;
        }

        @Override
        public Decoder createDecoder()
        {
            return new TimestampWithTimeZoneDecoder(path, timeZone);
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            Descriptor that = (Descriptor) o;
            return Objects.equals(path, that.path) && Objects.equals(timeZone, that.timeZone);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(path, timeZone);
        }
    }
}
