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

import io.trino.spi.type.Type;
import io.trino.testing.TestingConnectorContext;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestValues
{
    @Test
    void roundTripNestedValues()
            throws Exception
    {
        Type type = new TestingConnectorContext().getTypeManager().fromSqlType("row(id bigint, tags array(varchar), scores map(varchar,double), active boolean, day date, time timestamp(3) with time zone, extra json)");
        var input = RestClient.JSON.readTree(
                """
                {"id":9223372036854775807,"tags":["a",null],"scores":{"x":1.5},"active":true,"day":"2024-02-29","time":"2024-02-29T10:30:00Z","extra":{"any":[1,true]}}
                """);
        var builder = type.createBlockBuilder(null, 1);
        RestValues.append(type, builder, input);
        assertThat(RestValues.json(type, builder.build(), 0)).isEqualTo(input);
    }

    @Test
    void preservesTimestampOffset()
            throws Exception
    {
        Type type = new TestingConnectorContext().getTypeManager().fromSqlType("timestamp(3) with time zone");
        var input = RestClient.JSON.getNodeFactory().textNode("2024-02-29T10:30:00.123+07:00");
        var builder = type.createBlockBuilder(null, 1);
        RestValues.append(type, builder, input);
        assertThat(RestValues.json(type, builder.build(), 0)).isEqualTo(input);
    }

    @Test
    void rejectInvalidTypes()
            throws Exception
    {
        Type text = new TestingConnectorContext().getTypeManager().fromSqlType("varchar");
        assertThatThrownBy(() -> RestValues.append(text, text.createBlockBuilder(null, 1), RestClient.JSON.getNodeFactory().numberNode(1))).hasMessageContaining("does not match");
        Type type = new TestingConnectorContext().getTypeManager().fromSqlType("bigint");
        var value = RestClient.JSON.readTree("9223372036854775808");
        assertThatThrownBy(() -> RestValues.append(type, type.createBlockBuilder(null, 1), value)).hasMessageContaining("does not match");
    }

    @Test
    void distinguishMissingAndNull()
            throws Exception
    {
        Type type = new TestingConnectorContext().getTypeManager().fromSqlType("varchar");
        var builder = type.createBlockBuilder(null, 2);
        RestValues.append(type, builder, RestClient.JSON.missingNode());
        RestValues.append(type, builder, RestClient.JSON.nullNode());
        var block = builder.build();
        assertThat(block.isNull(0)).isTrue();
        assertThat(block.isNull(1)).isTrue();
    }
}
