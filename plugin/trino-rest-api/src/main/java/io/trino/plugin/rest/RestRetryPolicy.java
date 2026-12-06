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

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadLocalRandom;

final class RestRetryPolicy
{
    private static final Set<Integer> RETRY_STATUSES = Set.of(408, 429, 500, 502, 503, 504);

    private RestRetryPolicy() {}

    static boolean retryable(int status)
    {
        return RETRY_STATUSES.contains(status);
    }

    static void backoff(int attempt, String retryAfter, long deadline)
    {
        long delay = (long) (Math.min(5000, 200L << Math.min(attempt - 1, 5)) * ThreadLocalRandom.current().nextDouble(0.5, 1.0));
        if (retryAfter != null) {
            long requested;
            try {
                requested = Math.multiplyExact(Long.parseLong(retryAfter), 1000);
            }
            catch (NumberFormatException e) {
                try {
                    requested = Duration.between(Instant.now(), ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis();
                }
                catch (RuntimeException invalid) {
                    throw new IllegalArgumentException("Invalid Retry-After", invalid);
                }
            }
            delay = Math.max(delay, requested);
        }
        if (delay < 0 || Duration.ofMillis(delay).toNanos() >= deadline - System.nanoTime()) {
            throw new IllegalStateException("REST timeout budget exceeded by Retry-After or backoff");
        }
        try {
            Thread.sleep(delay);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("REST retry interrupted");
        }
    }
}
