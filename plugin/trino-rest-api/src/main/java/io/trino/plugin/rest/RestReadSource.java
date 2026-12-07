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

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.plugin.base.metrics.LongCount;
import io.trino.spi.PageBuilder;
import io.trino.spi.connector.ConnectorPageSource;
import io.trino.spi.connector.MemoryContext;
import io.trino.spi.connector.SourcePage;
import io.trino.spi.metrics.Metrics;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeManager;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RestReadSource
        implements ConnectorPageSource
{
    static final class Request
    {
        private final URI uri;
        private final Map<String, String> headers;
        private final byte[] body;
        private final long size;

        Request(URI uri, Map<String, String> headers, byte[] body, long size)
        {
            this.uri = uri;
            this.headers = Map.copyOf(headers);
            this.body = body == null ? null : body.clone();
            this.size = size;
        }

        URI uri()
        {
            return uri;
        }

        Map<String, String> headers()
        {
            return headers;
        }

        byte[] body()
        {
            return body == null ? null : body.clone();
        }

        int bodyLength()
        {
            return body == null ? 0 : body.length;
        }

        long size()
        {
            return size;
        }

        String signature(String method)
        {
            return RestJson.hash(method + uri + new TreeMap<>(headers) + (body == null ? "" : RestJson.hash(body)));
        }
    }

    private final RestRuntime runtime;
    private final RestHandle handle;
    private final String query;
    private final List<Type> types;
    private final List<JsonPointer> pointers;
    private final MemoryContext memory;
    private final Set<String> visited = new HashSet<>();
    private List<Map<String, JsonNode>> bodyCombinations;
    private int combinationIndex;
    private long page;
    private String token;
    private URI nextUri;
    private Request request;
    private long rowCount;
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong nanos = new AtomicLong();
    private long charged;
    private final AtomicLong peakMemory = new AtomicLong();
    private final AtomicLong pagesRead = new AtomicLong();
    private long pageMemory;
    private long requestMemory;
    private volatile RestHttp.Read response;
    private volatile RestJsonRows rows;
    private final AtomicBoolean closeOnce = new AtomicBoolean();
    private volatile boolean closed;
    private volatile boolean externallyClosed;
    private volatile boolean finished;
    private volatile CompletableFuture<SourcePage> nextPage;
    private volatile Future<?> producer;
    private final AtomicBoolean producerRunning = new AtomicBoolean();

    RestReadSource(RestRuntime runtime, RestHandle handle, String query, List<RestColumn> columns, TypeManager types, MemoryContext memory)
    {
        this.runtime = runtime;
        this.handle = handle;
        this.query = query;
        this.types = columns.stream().map(column -> types.fromSqlType(column.type())).toList();
        this.pointers = columns.stream().map(column -> JsonPointer.compile(column.pointer())).toList();
        this.memory = memory;
    }

    static Request request(RestRuntime runtime, RestHandle handle, long page, String token, URI next)
    {
        return request(runtime, handle, handle.table().plan().body().expand(handle.bodyNodes()).getFirst(), page, token, next);
    }

    static Request request(RestRuntime runtime, RestHandle handle, Map<String, JsonNode> bodyValues, long page, String token, URI next)
    {
        RestPlan plan = handle.table().plan();
        var read = plan.read();
        var paging = read.path("pagination");
        boolean post = plan.operation().method().equals("POST");
        Map<String, String> parameters = new LinkedHashMap<>(handle.parameters());
        Map<String, String> headers = new LinkedHashMap<>();
        ObjectNode body = plan.body().build(bodyValues);
        long size = paging.path("pageSize").asLong(1);
        if (read.path("mode").asText().equals("paged")) {
            if (!paging.path("type").asText().equals("next_url")) {
                if (post) {
                    body.put(paging.path("sizeParameter").asText(), size);
                }
                else {
                    parameters.put(paging.path("sizeParameter").asText(), Long.toString(size));
                }
            }
            switch (paging.path("type").asText()) {
                case "page" -> {
                    long number = Math.addExact(paging.path("firstPage").asLong(), page);
                    if (post) {
                        body.put(paging.path("pageParameter").asText(), number);
                    }
                    else {
                        parameters.put(paging.path("pageParameter").asText(), Long.toString(number));
                    }
                }
                case "offset" -> {
                    long offset = Math.addExact(paging.path("firstOffset").asLong(), Math.multiplyExact(page, size));
                    if (post) {
                        body.put(paging.path("offsetParameter").asText(), offset);
                    }
                    else {
                        parameters.put(paging.path("offsetParameter").asText(), Long.toString(offset));
                    }
                }
                case "cursor" -> {
                    String location = paging.path("request").path("location").asText();
                    if (location.equals("body")) {
                        String pointer = paging.path("request").path("pointer").asText();
                        RestJson.set(body, pointer, token == null ? RestClient.JSON.nullNode() : RestClient.JSON.getNodeFactory().textNode(token));
                    }
                    else if (token != null) {
                        if (location.equals("header")) {
                            headers.put(paging.path("request").path("name").asText(), token);
                        }
                        else {
                            parameters.put(paging.path("request").path("name").asText(), token);
                        }
                    }
                }
                case "next_url" -> {}
                default -> throw new IllegalArgumentException("Unknown pagination");
            }
        }
        for (String required : handle.table().requiredParameters()) {
            if (!parameters.containsKey(required)) {
                throw new IllegalArgumentException("Missing required REST parameter: " + required);
            }
        }
        URI uri = next == null ? runtime.http.uri(plan.operation().path(), parameters) : next;
        runtime.http.checkOrigin(uri);
        return new Request(uri, Map.copyOf(headers), post ? RestJson.encode(body) : null, size);
    }

    private boolean open()
    {
        RestPlan plan = handle.table().plan();
        if (bodyCombinations == null) {
            bodyCombinations = plan.body().expand(handle.bodyNodes());
        }
        if (combinationIndex >= bodyCombinations.size() || page >= plan.pageLimit()) {
            finished = true;
            return false;
        }
        request = request(runtime, handle, bodyCombinations.get(combinationIndex), page, token, nextUri);
        requestMemory = request.bodyLength() * 4L;
        setMemory(pageMemory + requestMemory + visited.size() * 128L);
        String signature = request.signature(plan.operation().method());
        if (!visited.add(signature)) {
            throw new IllegalArgumentException("REST pagination repeated token or request");
        }
        long start = System.nanoTime();
        RestHttp.Read opened = runtime.http.read(plan, query, request);
        response = opened;
        nanos.addAndGet(System.nanoTime() - start);
        if (closed) {
            opened.close();
            return false;
        }
        if (opened.status() != 200) {
            throw new IllegalStateException("REST read returned HTTP " + opened.status());
        }
        pagesRead.incrementAndGet();
        rowCount = 0;
        Set<String> metadata = new HashSet<>();
        var paging = plan.read().path("pagination");
        if (paging.path("next").path("location").asText().equals("body")) {
            metadata.add(paging.path("next").path("pointer").asText());
        }
        if (paging.path("end").path("type").asText().equals("total_pages")) {
            metadata.add(paging.path("end").path("pointer").asText());
        }
        rows = new RestJsonRows(opened.open(), plan.read().path("response").path("rows").asText(), plan.read().path("response").path("format").asText(), plan.read().path("response").path("shape").asText(), metadata, amount -> setMemory(amount + pageMemory + requestMemory + visited.size() * 128L));
        return true;
    }

    private void endResponse()
    {
        RestPlan plan = handle.table().plan();
        var paging = plan.read().path("pagination");
        boolean end = plan.read().path("mode").asText().equals("single_request");
        String type = paging.path("end").path("type").asText();
        if (type.equals("short_page")) {
            end |= rowCount < request.size();
        }
        if (type.equals("empty_page")) {
            end |= rowCount == 0;
        }
        if (type.equals("total_pages")) {
            JsonNode total = rows.metadata(paging.path("end").path("pointer").asText());
            if (!total.isIntegralNumber() || !total.canConvertToLong() || total.asLong() < 0) {
                throw new IllegalArgumentException("Invalid total_pages metadata");
            }
            end |= page + 1 >= total.asLong();
        }
        if (type.equals("missing_or_empty_next")) {
            var next = paging.path("next");
            if (next.path("location").asText().equals("body")) {
                JsonNode value = rows.metadata(next.path("pointer").asText());
                if (value.isContainerNode()) {
                    throw new IllegalArgumentException("Cursor must be scalar");
                }
                token = value.isNull() || value.isMissingNode() ? null : value.asText();
            }
            else {
                List<String> headerValues = response.headers().entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(next.path("name").asText())).flatMap(entry -> entry.getValue().stream()).toList();
                if (!next.path("location").asText().equals("link_header") && headerValues.size() > 1) {
                    throw new IllegalArgumentException("Ambiguous cursor response header");
                }
                String header = headerValues.isEmpty() ? null : String.join(",", headerValues);
                token = header;
                if (header != null && next.path("location").asText().equals("link_header")) {
                    token = null;
                    for (String link : header.split(",(?=\\s*<)", -1)) {
                        Matcher match = Pattern.compile("<([^>]+)>.*?;\\s*rel=\"?([^\";]+)\"?").matcher(link);
                        if (match.find() && List.of(match.group(2).trim().split("\\s+")).contains(next.path("rel").asText())) {
                            token = match.group(1);
                            break;
                        }
                    }
                }
            }
            end |= token == null || token.isEmpty();
            if (!end && paging.path("type").asText().equals("next_url")) {
                nextUri = token.startsWith("?") ? URI.create(response.uri().toString().split("\\?", 2)[0] + token) : response.uri().resolve(token);
                runtime.http.checkOrigin(nextUri);
            }
        }
        rows.close();
        rows = null;
        bytes.addAndGet(response.bytes());
        response.close();
        response = null;
        request = null;
        requestMemory = 0;
        page++;
        if (end || page >= plan.pageLimit()) {
            combinationIndex++;
            if (combinationIndex >= bodyCombinations.size()) {
                finished = true;
            }
            else {
                page = 0;
                token = null;
                nextUri = null;
                visited.clear();
            }
        }
    }

    @Override
    public SourcePage getNextSourcePage()
    {
        if (externallyClosed) {
            return null;
        }
        if (nextPage != null) {
            if (!nextPage.isDone()) {
                return null;
            }
            try {
                return nextPage.join();
            }
            catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                if (e.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(e.getCause());
            }
            finally {
                nextPage = null;
            }
        }
        if (closed || finished) {
            return null;
        }
        var result = new CompletableFuture<SourcePage>();
        nextPage = result;
        producer = runtime.executor.submit(() -> {
            producerRunning.set(true);
            SourcePage value = null;
            Throwable failure = null;
            try {
                while (!closed) {
                    value = producePage();
                    if (value != null || finished) {
                        break;
                    }
                }
            }
            catch (Throwable error) {
                if (!closed) {
                    failure = error instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : error;
                    try {
                        closeResources(false);
                    }
                    catch (Throwable cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            finally {
                try {
                    if (closed && rows != null) {
                        try {
                            rows.close();
                        }
                        catch (Throwable cleanup) {
                            if (failure != null) {
                                failure.addSuppressed(cleanup);
                            }
                            else if (!externallyClosed) {
                                failure = cleanup;
                            }
                        }
                    }
                }
                finally {
                    producerRunning.set(false);
                }
            }
            if (failure != null) {
                result.completeExceptionally(failure);
            }
            else if (closed) {
                result.cancel(false);
            }
            else {
                result.complete(value);
            }
        });
        return null;
    }

    private SourcePage producePage()
    {
        if (closed || finished) {
            return null;
        }
        setMemory(requestMemory + visited.size() * 128L);
        PageBuilder builder = new PageBuilder(types);
        while (!builder.isFull() && !finished && !closed) {
            pageMemory = builder.getRetainedSizeInBytes();
            if (rows == null && !open()) {
                break;
            }
            pageMemory = builder.getRetainedSizeInBytes();
            JsonNode row = rows.next();
            if (row == null) {
                endResponse();
                continue;
            }
            builder.declarePosition();
            rowCount++;
            for (int channel = 0;
                    channel < types.size();
                    channel++) {
                JsonNode value = row.at(pointers.get(channel));
                RestValues.append(types.get(channel), builder.getBlockBuilder(channel), value);
            }
            setMemory(builder.getRetainedSizeInBytes() + requestMemory + visited.size() * 128L);
        }
        return builder.isEmpty() ? null : SourcePage.create(builder.build());
    }

    private synchronized void setMemory(long value)
    {
        if (closed && value > 0) {
            return;
        }
        long quantum = runtime.memoryQuantum();
        long reservation = value == 0 ? 0 : Math.multiplyExact(Math.floorDiv(Math.addExact(value, quantum - 1), quantum), quantum);
        if (reservation != charged) {
            runtime.adjustMemory(query, reservation - charged);
            charged = reservation;
            memory.setBytes(reservation);
        }
        peakMemory.accumulateAndGet(value, Math::max);
    }

    @Override
    public CompletableFuture<?> isBlocked()
    {
        return nextPage == null ? NOT_BLOCKED : nextPage;
    }

    @Override
    public boolean isFinished()
    {
        return externallyClosed || ((closed || finished) && nextPage == null);
    }

    @Override
    public long getCompletedBytes()
    {
        RestHttp.Read current = response;
        return bytes.get() + (current == null ? 0 : current.bytes());
    }

    @Override
    public long getReadTimeNanos()
    {
        return nanos.get();
    }

    @Override
    public Metrics getMetrics()
    {
        return new Metrics(Map.of(
                "RestPagesRead", new LongCount(pagesRead.get()),
                "RestResponseBytes", new LongCount(bytes.get()),
                "RestPeakBufferBytes", new LongCount(peakMemory.get())));
    }

    @Override
    public void close()
    {
        closeResources(true);
    }

    private void closeResources(boolean cancelOutput)
    {
        if (cancelOutput) {
            externallyClosed = true;
        }
        if (!closeOnce.compareAndSet(false, true)) {
            return;
        }
        closed = true;
        if (cancelOutput && nextPage != null) {
            nextPage.cancel(false);
        }
        if (response != null) {
            response.close();
        }
        if (producer != null) {
            producer.cancel(true);
        }
        try {
            if (rows != null && !producerRunning.get()) {
                rows.close();
            }
        }
        finally {
            setMemory(0);
        }
    }
}
