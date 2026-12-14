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

/**
 * Controls how predicates on schema-inferred array columns without explicit {@code _meta.trino} array directives are pushed down.
 */
public enum InferredArrayPushdownMode
{
    /**
     * Do not push predicates on schema-inferred array columns without explicit {@code _meta.trino} {@code isArray} metadata.
     */
    DISABLED,
    /**
     * Push proven remote candidates for schema-inferred 1D arrays and retain the SQL predicate as an authoritative Trino residual.
     */
    PREFILTER,
    /**
     * Allow exact remote enforcement on schema-inferred 1D arrays when the underlying Elasticsearch mapping and predicate semantics are exact.
     */
    EXACT,
}
