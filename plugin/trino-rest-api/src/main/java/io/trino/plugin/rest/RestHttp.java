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

import io.trino.spi.TrinoException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static io.trino.spi.StandardErrorCode.GENERIC_EXTERNAL_ERROR;

final class RestHttp
        implements AutoCloseable
{
    private static final int READ_BUFFER_BYTES = 524288;

    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final ExecutorService closer = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Read> active = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    private final URI base;
    private final String bearerToken;
    private final ScheduledExecutorService scheduler;
    private final BiConsumer<String, Long> memory;
    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong retries = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();

    RestHttp(RestConfig config, ScheduledExecutorService scheduler, BiConsumer<String, Long> memory)
    {
        base = config.getBaseUri();
        bearerToken = config.getBearerToken();
        this.scheduler = scheduler;
        this.memory = memory;
    }

    URI uri(String path, Map<String, String> parameters)
    {
        String expanded = path;
        for (var parameter : parameters.entrySet()) {
            expanded = expanded.replace("{" + parameter.getKey() + "}", RestClient.encode(parameter.getValue()));
        }
        if (expanded.contains("{")) {
            throw new IllegalArgumentException("Missing path parameter: " + path);
        }
        URI endpoint = URI.create(expanded);
        URI root = URI.create(base.toString().replaceAll("/+$", "") + "/");
        URI result = endpoint.isAbsolute() ? endpoint : root.resolve(expanded.replaceAll("^/+", ""));
        checkOrigin(result);
        for (var parameter : parameters.entrySet()) {
            if (!path.contains("{" + parameter.getKey() + "}")) {
                result = RestClient.parameter(result, parameter.getKey(), parameter.getValue());
            }
        }
        return result;
    }

    void checkOrigin(URI uri)
    {
        if (uri.getHost() == null || uri.getUserInfo() != null || !base.getScheme().equals(uri.getScheme()) || !base.getHost().equalsIgnoreCase(uri.getHost()) || port(base) != port(uri)) {
            throw new IllegalArgumentException("REST request must stay on configured origin");
        }
    }

    private static int port(URI uri)
    {
        return uri.getPort() == -1 ? uri.getScheme().equals("https") ? 443 : 80 : uri.getPort();
    }

    Read read(RestPlan plan, String query, RestReadSource.Request request)
    {
        if (shuttingDown.get()) {
            throw new IllegalStateException("REST client is closed");
        }
        checkOrigin(request.uri());
        RestOperationPlan operation = plan.operation();
        long deadline = System.nanoTime() + operation.timeout().toNanos();
        for (int attempt = 0;
                ;
                attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("REST request canceled");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                timeouts.incrementAndGet();
                throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST request timeout budget exceeded");
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(request.uri()).timeout(Duration.ofNanos(remaining))
                    .header("Accept", "application/json, application/x-ndjson").header("Cache-Control", "no-store");
            if (bearerToken != null) {
                builder.header("Authorization", "Bearer " + bearerToken);
            }
            request.headers().forEach(builder::header);
            if (operation.method().equals("POST")) {
                builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(request.body()));
            }
            else {
                builder.GET();
            }
            requests.incrementAndGet();
            HttpResponse<InputStream> response;
            try {
                response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("REST request interrupted");
            }
            catch (IOException e) {
                if (e instanceof HttpTimeoutException || deadline - System.nanoTime() <= 0) {
                    timeouts.incrementAndGet();
                    throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST request timeout budget exceeded", e);
                }
                if (attempt >= operation.maxRetries()) {
                    throw new TrinoException(GENERIC_EXTERNAL_ERROR, "REST transport failure before response", e);
                }
                retries.incrementAndGet();
                RestRetryPolicy.backoff(attempt + 1, null, deadline);
                continue;
            }
            if (RestRetryPolicy.retryable(response.statusCode()) && attempt < operation.maxRetries()) {
                try {
                    response.body().close();
                }
                catch (IOException e) {
                    throw new TrinoException(GENERIC_EXTERNAL_ERROR, "Cannot close REST retry response", e);
                }
                retries.incrementAndGet();
                RestRetryPolicy.backoff(attempt + 1, response.headers().firstValue("Retry-After").orElse(null), deadline);
                continue;
            }
            try {
                return new Read(response, query, deadline);
            }
            catch (RuntimeException e) {
                try {
                    response.body().close();
                }
                catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
        }
    }

    Map<String, Long> metrics()
    {
        return Map.of("Requests", requests.get(), "Retries", retries.get(), "Timeouts", timeouts.get(), "ActiveRequests", (long) active.size());
    }

    final class Read
            extends FilterInputStream
    {
        private final HttpResponse<InputStream> response;
        private final String query;
        private final long deadlineNanos;
        private final AtomicBoolean expired = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicLong received = new AtomicLong();
        private volatile ScheduledFuture<?> timeout;
        private volatile IOException failure;
        private volatile boolean eof;

        Read(HttpResponse<InputStream> response, String query, long deadline)
        {
            super(response.body());
            this.response = response;
            this.query = query;
            deadlineNanos = deadline;
            memory.accept(query, (long) READ_BUFFER_BYTES);
            try {
                timeout = scheduler.schedule(this::expire, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
            catch (RuntimeException e) {
                memory.accept(query, -(long) READ_BUFFER_BYTES);
                throw e;
            }
            active.add(this);
            if (shuttingDown.get()) {
                close();
            }
            if (closed.get()) {
                timeout.cancel(false);
                active.remove(this);
            }
        }

        private void expire()
        {
            if (closed.get() || !expired.compareAndSet(false, true)) {
                return;
            }
            failure = new IOException("REST request timeout budget exceeded");
            timeouts.incrementAndGet();
            try {
                closer.execute(this::close);
            }
            catch (RejectedExecutionException ignored) {
                /* Shutdown closes active bodies. */
            }
        }

        int status()
        {
            return response.statusCode();
        }

        Map<String, List<String>> headers()
        {
            return response.headers().map();
        }

        URI uri()
        {
            return response.uri();
        }

        long bytes()
        {
            return received.get();
        }

        InputStream open()
        {
            return this;
        }

        @Override
        public int read()
                throws IOException
        {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] value, int offset, int length)
                throws IOException
        {
            Objects.checkFromIndexSize(offset, length, value.length);
            if (length == 0) {
                return 0;
            }
            if (!eof && deadlineNanos - System.nanoTime() <= 0) {
                expire();
            }
            if (failure != null) {
                throw failure;
            }
            if (eof) {
                return -1;
            }
            if (closed.get()) {
                throw new IOException("REST response closed");
            }
            int count;
            try {
                count = in.read(value, offset, Math.min(length, READ_BUFFER_BYTES));
            }
            catch (IOException e) {
                if (failure != null) {
                    throw failure;
                }
                throw e;
            }
            if (failure != null) {
                throw failure;
            }
            if (count < 0) {
                eof = true;
                close();
                return -1;
            }
            received.addAndGet(count);
            return count;
        }

        @Override
        public void close()
        {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            var deadline = timeout;
            if (deadline != null) {
                deadline.cancel(false);
            }
            try {
                in.close();
            }
            catch (IOException e) {
                if (failure == null) {
                    failure = e;
                }
            }
            finally {
                active.remove(this);
                memory.accept(query, -(long) READ_BUFFER_BYTES);
            }
        }
    }

    @Override
    public void close()
    {
        shuttingDown.set(true);
        active.forEach(Read::close);
        client.shutdownNow();
        client.close();
        closer.shutdown();
        closer.close();
    }
}
