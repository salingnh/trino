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

import io.airlift.configuration.ConfigSecuritySensitive;
import io.airlift.configuration.ConfigurationFactory;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.airlift.configuration.testing.ConfigAssertions.assertFullMapping;
import static io.airlift.configuration.testing.ConfigAssertions.assertRecordedDefaults;
import static io.airlift.configuration.testing.ConfigAssertions.recordDefaults;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class TestRestConfig
{
    @Test
    void defaults()
    {
        assertRecordedDefaults(recordDefaults(RestConfig.class).setBearerToken(null).setBaseUri(null).setMappingFile(null).setMappingYaml(null));
    }

    @Test
    void mappings()
    {
        assertFullMapping(Map.of("rest-api.bearer-token", "token", "rest-api.base-uri", "https://example.org", "rest-api.mapping-file", "tables.yaml", "rest-api.mapping-yaml", "version: 1"),
                new RestConfig().setBearerToken("token").setBaseUri(URI.create("https://example.org")).setMappingFile("tables.yaml").setMappingYaml("version: 1"));
    }

    @Test
    void validatesBearerTokensAndRedactsConfiguration()
            throws Exception
    {
        for (String token : List.of("", " ", "example-token._~+/==")) {
            var config = new ConfigurationFactory(Map.of("rest-api.base-uri", "https://example.org", "rest-api.bearer-token", token)).build(RestConfig.class);
            assertThat(config.getBearerToken()).isEqualTo(token.isBlank() ? null : token);
        }
        for (String token : List.of("Bearer secret", "a b", "secret\r\nX-Other: value")) {
            assertThatThrownBy(() -> new ConfigurationFactory(Map.of("rest-api.base-uri", "https://example.org", "rest-api.bearer-token", token)).build(RestConfig.class))
                    .hasMessageContaining("must be a token without the Bearer prefix");
        }
        assertThat(RestConfig.class.getMethod("setBearerToken", String.class).isAnnotationPresent(ConfigSecuritySensitive.class)).isTrue();
    }

    @Test
    void removedPropertiesAreRejected()
    {
        for (String name : List.of("rest-api.authorization", "rest-api.api-key-header", "rest-api.api-key", "rest-api.spec-location", "rest-api.max-pages", "rest-api.max-response-bytes")) {
            assertThatThrownBy(() -> new ConfigurationFactory(Map.of("rest-api.base-uri", "https://example.org", name, "obsolete")).build(RestConfig.class))
                    .hasMessageContaining("Defunct");
        }
    }
}
