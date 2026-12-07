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

import io.airlift.configuration.Config;
import io.airlift.configuration.ConfigDescription;
import io.airlift.configuration.ConfigSecuritySensitive;
import io.airlift.configuration.DefunctConfig;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.net.URI;

@DefunctConfig({"rest-api.api-key", "rest-api.api-key-header", "rest-api.authorization", "rest-api.spec-location", "rest-api.max-pages", "rest-api.max-response-bytes", "rest-api.control-uri", "rest-api.control-secret", "rest-api.control-bind-address", "rest-api.control-keystore-path", "rest-api.control-keystore-password", "rest-api.control-truststore-path", "rest-api.control-truststore-password"})
public class RestConfig
{
    private URI baseUri;
    private String bearerToken;
    private String mappingFile;
    private String mappingYaml;

    @Pattern(regexp = "[-A-Za-z0-9._~+/]+=*", message = "must be a token without the Bearer prefix")
    public String getBearerToken()
    {
        return bearerToken;
    }

    @Config("rest-api.bearer-token")
    @ConfigDescription("Bearer token without the Bearer prefix; omitted or blank disables authentication")
    @ConfigSecuritySensitive
    public RestConfig setBearerToken(String value)
    {
        bearerToken = value == null || value.isBlank() ? null : value;
        return this;
    }

    @NotNull
    public URI getBaseUri()
    {
        return baseUri;
    }

    @Config("rest-api.base-uri")
    @ConfigDescription("Base URI of the REST API")
    public RestConfig setBaseUri(URI value)
    {
        baseUri = value;
        return this;
    }

    public String getMappingFile()
    {
        return mappingFile;
    }

    @Config("rest-api.mapping-file")
    @ConfigDescription("Local YAML file containing table mappings and overrides")
    public RestConfig setMappingFile(String value)
    {
        mappingFile = value;
        return this;
    }

    public String getMappingYaml()
    {
        return mappingYaml;
    }

    @Config("rest-api.mapping-yaml")
    @ConfigDescription("Inline YAML containing table mappings and overrides")
    public RestConfig setMappingYaml(String value)
    {
        mappingYaml = value;
        return this;
    }
}
