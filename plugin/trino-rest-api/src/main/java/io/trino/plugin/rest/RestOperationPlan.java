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

import java.time.Duration;

record RestOperationPlan(String method, String path, Duration timeout, int maxRetries)
{
    static RestOperationPlan from(JsonNode read, JsonNode defaults)
    {
        JsonNode http = read.path("http");
        return new RestOperationPlan(
                read.path("method").asText(),
                read.path("path").asText(),
                RestPlan.duration(http.has("timeout") ? http.path("timeout") : defaults.path("timeout"), "60s"),
                http.path("maxRetries").asInt(defaults.path("maxRetries").asInt(2)));
    }
}
