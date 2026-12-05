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

import io.trino.spi.connector.DynamicFilterSnapshot;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

final class TestRestSplits
{
    @Test
    void exactlyOneSplitWithoutApiProbe()
    {
        try (var source = new RestReadSplits()) {
            assertThat(source.isFinished()).isFalse();
            var splits = source.getNextBatch(100, DynamicFilterSnapshot.EMPTY).join();
            assertThat(splits).hasSize(1);
            assertThat(source.isFinished()).isTrue();
            assertThat(source.getNextBatch(100, DynamicFilterSnapshot.EMPTY).join()).isEmpty();
            assertThat(((RestSplit) splits.getFirst()).getRetainedSizeInBytes()).isGreaterThan(16);
        }
    }

    @Test
    void closingSourceDoesNotProduceMoreSplits()
    {
        var source = new RestReadSplits();
        source.close();
        assertThat(source.getNextBatch(1, DynamicFilterSnapshot.EMPTY).join()).isEmpty();
    }
}
