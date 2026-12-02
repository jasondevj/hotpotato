/*
 * Copyright 2026 Jason
 *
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

package com.jasondevj.hotpotato.benchmark;

import com.jasondevj.hotpotato.client.DefaultHttpClient;
import com.jasondevj.hotpotato.client.HttpClient;
import com.jasondevj.hotpotato.client.HttpExchange;
import com.jasondevj.hotpotato.client.Transport;
import com.jasondevj.hotpotato.client.factory.DefaultHttpClientFactory;
import com.jasondevj.hotpotato.request.HttpRequestFuture;
import com.jasondevj.hotpotato.request.HttpRequestFutureListener;
import com.jasondevj.hotpotato.response.BodyAsStringProcessor;
import com.jasondevj.hotpotato.response.DiscardProcessor;
import com.jasondevj.hotpotato.response.HttpResponseProcessor;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * End-to-end client benchmark, run against {@link BenchmarkServer}. {@code src/benchmark/compare.sh} builds each
 * compared version with its own copy of this class, so scenarios using newer API (the {@code exchange-*} ones) are
 * simply missing from older builds.
 * <p/>
 * Each invocation is one fork: it warms up, measures, and prints a single {@code RESULT} line.
 * <p/>
 * Usage: {@code ClientBenchmark <label> <scenario> <host> <port> [warmupSeconds] [measureSeconds]}
 * <p/>
 * {@code -Dhotpotato.transport=NIO|KQUEUE|EPOLL|IO_URING} overrides the default (fastest available) transport;
 * {@code hotpotato.ioThreads}, {@code awaitSpinMicros}, {@code maxQueuedRequests}, {@code busyPollIo},
 * {@code maxReadSize} and {@code pipelineDepth} (requests in flight per pipelining connection) tune the client.
 * {@code src/benchmark/legacy} holds the same harness for pre-2.0 (Netty 3) builds.
 *
 * @author Jason
 */
public final class ClientBenchmark {

    private static final int BURST_SIZE = 4000;
    private static final int ASYNC_IN_FLIGHT = 512;
    private static final int CONCURRENT_CALLERS = 64;
    // Requests in flight per pipelining connection; the chained pipelined workloads keep every connection full.
    private static final int PIPELINE_DEPTH = Integer.getInteger("hotpotato.pipelineDepth", 50);

    private final String host;
    private final int port;
    private final HttpRequest request;

    private ClientBenchmark(String host, int port) {
        this.host = host;
        this.port = port;
        this.request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    }

    private static DefaultHttpClientFactory factory(boolean pipelining, int connections) {
        DefaultHttpClientFactory factory = new DefaultHttpClientFactory();
        factory.setTransport(Transport.valueOf(System.getProperty("hotpotato.transport", "AUTO")));
        factory.setIoThreads(Integer.getInteger("hotpotato.ioThreads", 0));
        factory.setAwaitSpinMicros(Integer.getInteger("hotpotato.awaitSpinMicros", 0));
        factory.setMaxQueuedRequests(Integer.getInteger("hotpotato.maxQueuedRequests", Short.MAX_VALUE));
        factory.setBusyPollIo(Boolean.getBoolean("hotpotato.busyPollIo"));
        factory.setMaxReadSize(Integer.getInteger("hotpotato.maxReadSize", factory.getMaxReadSize()));
        factory.setMaxRequestsInPipeline(PIPELINE_DEPTH);
        factory.setMaxConnectionsPerHost(connections);
        factory.setConnectionTimeoutInMillis(10000);
        factory.setRequestTimeoutInMillis(2000);
        factory.setPipelining(pipelining);
        return factory;
    }

    private interface Workload {
        long run(HttpClient client, long deadlineNanos, Histogram histogram, Stats stats) throws Exception;
    }

    private Workload burst(Supplier<HttpResponseProcessor<?>> processors) {
        return (client, deadline, histogram, stats) -> {
            long completed = 0;
            long[] submitted = new long[BURST_SIZE];
            long[] finished = new long[BURST_SIZE];
            while (System.nanoTime() < deadline) {
                CountDownLatch latch = new CountDownLatch(BURST_SIZE);
                for (int i = 0; i < BURST_SIZE; i++) {
                    final int index = i;
                    submitted[i] = System.nanoTime();
                    @SuppressWarnings("unchecked")
                    HttpRequestFuture<Object> future = client.execute(
                            this.host, this.port, this.request, (HttpResponseProcessor<Object>) processors.get());
                    future.addListener(new HttpRequestFutureListener<Object>() {
                        @Override
                        public void operationComplete(HttpRequestFuture<Object> f) {
                            finished[index] = System.nanoTime();
                            stats.record(f);
                            latch.countDown();
                        }
                    });
                }
                latch.await();
                for (int i = 0; i < BURST_SIZE; i++) {
                    histogram.record(finished[i] - submitted[i]);
                }
                completed += BURST_SIZE;
            }
            return completed;
        };
    }

    private Workload asyncBoundedThreads(int submitters) {
        return (client, deadline, histogram, stats) -> {
            Workload single = this.asyncBounded();
            AtomicLong completed = new AtomicLong();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread[] threads = new Thread[submitters];
            for (int t = 0; t < submitters; t++) {
                threads[t] = Thread.ofPlatform().start(() -> {
                    try {
                        completed.addAndGet(single.run(client, deadline, histogram, stats));
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                });
            }
            for (Thread thread : threads) {
                thread.join();
            }
            if (error.get() != null) {
                throw new RuntimeException(error.get());
            }
            return completed.get();
        };
    }

    /**
     * Closed loop driven from the completion callbacks themselves, like the native clients: {@code chains} requests
     * are started, and each listener (running on the I/O thread) issues the next request of its chain. No submitter
     * thread, no cross-thread signalling, and nothing allocated or shared per request by the harness itself (one
     * reusable listener per chain, a striped counter), so what is measured is the client.
     */
    private Workload chained(int chains) {
        return (client, deadline, histogram, stats) -> {
            LongAdder completed = new LongAdder();
            CountDownLatch finished = new CountDownLatch(chains);
            for (int i = 0; i < chains; i++) {
                new Chain(client, deadline, histogram, stats, completed, finished).next();
            }
            finished.await();
            return completed.sum();
        };
    }

    private final class Chain implements HttpRequestFutureListener<Object> {

        private final HttpClient client;
        private final long deadline;
        private final Histogram histogram;
        private final Stats stats;
        private final LongAdder completed;
        private final CountDownLatch finished;
        private long start;

        Chain(HttpClient client, long deadline, Histogram histogram, Stats stats, LongAdder completed,
              CountDownLatch finished) {
            this.client = client;
            this.deadline = deadline;
            this.histogram = histogram;
            this.stats = stats;
            this.completed = completed;
            this.finished = finished;
        }

        void next() {
            this.start = System.nanoTime();
            this.client.execute(host, port, request, DiscardProcessor.getInstance()).addListener(this);
        }

        @Override
        public void operationComplete(HttpRequestFuture<Object> future) {
            long now = System.nanoTime();
            this.histogram.recordConcurrent(now - this.start);
            this.stats.record(future);
            this.completed.increment();
            if (now < this.deadline) {
                this.next();
            } else {
                this.finished.countDown();
            }
        }
    }

    /**
     * Like {@link #chained(int)}, through the allocation-free {@link HttpExchange} API: each chain is one exchange that
     * sends its next request from its own completion callback.
     */
    private Workload exchanges(int chains) {
        return (client, deadline, histogram, stats) -> {
            LongAdder completed = new LongAdder();
            CountDownLatch finished = new CountDownLatch(chains);
            for (int i = 0; i < chains; i++) {
                new ExchangeChain((DefaultHttpClient) client, deadline, histogram, stats, completed, finished).next();
            }
            finished.await();
            return completed.sum();
        };
    }

    private final class ExchangeChain extends HttpExchange {

        private final DefaultHttpClient client;
        private final long deadline;
        private final Histogram histogram;
        private final Stats stats;
        private final LongAdder completed;
        private final CountDownLatch finished;
        private long start;

        ExchangeChain(DefaultHttpClient client, long deadline, Histogram histogram, Stats stats, LongAdder completed,
                      CountDownLatch finished) {
            this.client = client;
            this.deadline = deadline;
            this.histogram = histogram;
            this.stats = stats;
            this.completed = completed;
            this.finished = finished;
        }

        void next() {
            this.start = System.nanoTime();
            this.client.send(host, port, request, this);
        }

        @Override
        protected boolean onHead(io.netty.handler.codec.http.HttpResponse head) {
            return false;
        }

        @Override
        protected void onComplete(io.netty.handler.codec.http.HttpResponse response) {
            if (response.status().code() != 200) {
                this.stats.failures.incrementAndGet();
            }
            this.done();
        }

        @Override
        protected void onFailure(Throwable cause) {
            this.stats.failures.incrementAndGet();
            this.stats.firstFailure.compareAndSet(null, String.valueOf(cause).replace('"', '\''));
            this.done();
        }

        private void done() {
            long now = System.nanoTime();
            this.histogram.recordConcurrent(now - this.start);
            this.completed.increment();
            if (now < this.deadline) {
                this.next();
            } else {
                this.finished.countDown();
            }
        }
    }

    private Workload asyncBounded() {
        return (client, deadline, histogram, stats) -> {
            Semaphore inFlight = new Semaphore(ASYNC_IN_FLIGHT);
            long completed = 0;
            while (System.nanoTime() < deadline) {
                inFlight.acquire();
                final long start = System.nanoTime();
                HttpRequestFuture<Object> future =
                        client.execute(this.host, this.port, this.request, DiscardProcessor.getInstance());
                future.addListener(new HttpRequestFutureListener<Object>() {
                    @Override
                    public void operationComplete(HttpRequestFuture<Object> f) {
                        histogram.recordConcurrent(System.nanoTime() - start);
                        stats.record(f);
                        inFlight.release();
                    }
                });
                completed++;
            }
            inFlight.acquire(ASYNC_IN_FLIGHT);
            return completed;
        };
    }

    private Workload synchronousCallers(int callers) {
        return (client, deadline, histogram, stats) -> {
            AtomicLong completed = new AtomicLong();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread[] threads = new Thread[callers];
            Histogram[] perThread = new Histogram[callers];
            for (int t = 0; t < callers; t++) {
                Histogram local = perThread[t] = new Histogram();
                threads[t] = Thread.ofPlatform().start(() -> {
                    try {
                        long done = 0;
                        while (System.nanoTime() < deadline) {
                            long start = System.nanoTime();
                            HttpRequestFuture<?> future = client.execute(this.host, this.port, this.request,
                                                                         DiscardProcessor.getInstance());
                            future.awaitUninterruptibly();
                            local.record(System.nanoTime() - start);
                            stats.record(future);
                            done++;
                        }
                        completed.addAndGet(done);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                });
            }
            for (Thread thread : threads) {
                thread.join();
            }
            if (error.get() != null) {
                throw new RuntimeException(error.get());
            }
            for (Histogram h : perThread) {
                histogram.merge(h);
            }
            return completed.get();
        };
    }

    /**
     * The JDK's own java.net.http client, as a reference point; it keeps one connection per concurrent caller.
     */
    private Workload jdkSynchronousCallers(int callers) {
        return (unused, deadline, histogram, stats) -> {
            java.net.http.HttpRequest request = java.net.http.HttpRequest
                    .newBuilder(URI.create("http://" + this.host + ":" + this.port + "/")).GET().build();
            AtomicLong completed = new AtomicLong();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread[] threads = new Thread[callers];
            Histogram[] perThread = new Histogram[callers];
            for (int t = 0; t < callers; t++) {
                Histogram local = perThread[t] = new Histogram();
                threads[t] = Thread.ofPlatform().start(() -> {
                    try {
                        long done = 0;
                        while (System.nanoTime() < deadline) {
                            long start = System.nanoTime();
                            HttpResponse<Void> response = this.jdkClient.send(
                                    request, HttpResponse.BodyHandlers.discarding());
                            local.record(System.nanoTime() - start);
                            if (response.statusCode() != 200) {
                                stats.failures.incrementAndGet();
                            }
                            done++;
                        }
                        completed.addAndGet(done);
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                });
            }
            for (Thread thread : threads) {
                thread.join();
            }
            if (error.get() != null) {
                throw new RuntimeException(error.get());
            }
            for (Histogram h : perThread) {
                histogram.merge(h);
            }
            return completed.get();
        };
    }

    /**
     * The JDK client's asynchronous API, chained like {@link #chained(int)}: each chain sends its next request when the
     * previous one completes. Each chain keeps its own histogram: the JDK's default executor may complete every
     * response on a different thread, and a per-thread shard would then cost a new histogram per request.
     */
    private Workload jdkChained(int chains) {
        return (unused, deadline, histogram, stats) -> {
            java.net.http.HttpRequest request = java.net.http.HttpRequest
                    .newBuilder(URI.create("http://" + this.host + ":" + this.port + "/")).GET().build();
            LongAdder completed = new LongAdder();
            CountDownLatch finished = new CountDownLatch(chains);
            AtomicReference<Throwable> error = new AtomicReference<>();
            JdkChain[] all = new JdkChain[chains];
            for (int i = 0; i < chains; i++) {
                all[i] = new JdkChain(request, deadline, stats, completed, finished, error);
                all[i].next();
            }
            finished.await();
            if (error.get() != null) {
                throw new RuntimeException(error.get());
            }
            for (JdkChain chain : all) {
                histogram.merge(chain.histogram);
            }
            return completed.sum();
        };
    }

    private final class JdkChain implements BiConsumer<HttpResponse<Void>, Throwable> {

        private final java.net.http.HttpRequest request;
        private final long deadline;
        private final Histogram histogram = new Histogram();
        private final Stats stats;
        private final LongAdder completed;
        private final CountDownLatch finished;
        private final AtomicReference<Throwable> error;
        private long start;

        JdkChain(java.net.http.HttpRequest request, long deadline, Stats stats, LongAdder completed,
                 CountDownLatch finished, AtomicReference<Throwable> error) {
            this.request = request;
            this.deadline = deadline;
            this.stats = stats;
            this.completed = completed;
            this.finished = finished;
            this.error = error;
        }

        void next() {
            this.start = System.nanoTime();
            ClientBenchmark.this.jdkClient.sendAsync(this.request, HttpResponse.BodyHandlers.discarding())
                                          .whenComplete(this);
        }

        @Override
        public void accept(HttpResponse<Void> response, Throwable failure) {
            long now = System.nanoTime();
            try {
                if (failure != null) {
                    throw failure;
                }
                this.histogram.record(now - this.start);
                if (response.statusCode() != 200) {
                    this.stats.failures.incrementAndGet();
                }
                this.completed.increment();
                if (now < this.deadline) {
                    this.next();
                    return;
                }
            } catch (Throwable e) {
                // whenComplete() swallows what its action throws; without this the chain would stop silently.
                this.error.compareAndSet(null, e);
            }
            this.finished.countDown();
        }
    }

    private java.net.http.HttpClient jdkClient;

    private record Scenario(DefaultHttpClientFactory factory, Workload workload) {
    }

    private Scenario scenario(String name) {
        return switch (name) {
            case "burst-pipelined" -> new Scenario(factory(true, 10), burst(DiscardProcessor::getInstance));
            case "burst-default" -> new Scenario(factory(false, 10), burst(BodyAsStringProcessor::new));
            case "async-pipelined" -> new Scenario(factory(true, 10), asyncBounded());
            case "async-pipelined-4t" -> new Scenario(factory(true, 10), asyncBoundedThreads(4));
            case "chained-pipelined" -> new Scenario(factory(true, 10), chained(10 * PIPELINE_DEPTH));
            case "chained-keepalive-16" -> new Scenario(factory(false, 16), chained(16));
            case "chained-sequential" -> new Scenario(factory(false, 1), chained(1));
            case "exchange-pipelined" -> new Scenario(factory(true, 10), exchanges(10 * PIPELINE_DEPTH));
            case "exchange-keepalive-16" -> new Scenario(factory(false, 16), exchanges(16));
            case "exchange-sequential" -> new Scenario(factory(false, 1), exchanges(1));
            case "sequential" -> new Scenario(factory(false, 1), synchronousCallers(1));
            case "concurrent" -> new Scenario(factory(false, 16), synchronousCallers(CONCURRENT_CALLERS));
            case "keepalive-16" -> new Scenario(factory(false, 16), synchronousCallers(16));
            case "jdk-sequential" -> new Scenario(null, jdkSynchronousCallers(1));
            case "jdk-async-sequential" -> new Scenario(null, jdkChained(1));
            case "jdk-keepalive-16" -> new Scenario(null, jdkSynchronousCallers(16));
            default -> this.keepAliveScenario(name);
        };
    }

    /**
     * {@code [chained-|exchange-|jdk-|jdk-async-]keepalive-N}: N connections with one request in flight each, for any N.
     */
    private Scenario keepAliveScenario(String name) {
        Matcher m = Pattern.compile("(chained-|exchange-|jdk-async-|jdk-)?keepalive-(\\d+)").matcher(name);
        if (!m.matches()) {
            throw new IllegalArgumentException("Unknown scenario: " + name);
        }
        int connections = Integer.parseInt(m.group(2));
        String kind = m.group(1) == null ? "" : m.group(1);
        return switch (kind) {
            case "chained-" -> new Scenario(factory(false, connections), chained(connections));
            case "exchange-" -> new Scenario(factory(false, connections), exchanges(connections));
            case "jdk-" -> new Scenario(null, jdkSynchronousCallers(connections));
            case "jdk-async-" -> new Scenario(null, jdkChained(connections));
            default -> new Scenario(factory(false, connections), synchronousCallers(connections));
        };
    }

    private String run(String label, String scenarioName, int warmupSeconds, int measureSeconds) throws Exception {
        Scenario scenario = this.scenario(scenarioName);
        HttpClient client = null;
        if (scenario.factory() == null) {
            this.jdkClient = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1)
                                                     .build();
        } else {
            client = scenario.factory().getClient();
            if (!client.init()) {
                throw new IllegalStateException("Client failed to initialise");
            }
        }
        try {
            scenario.workload().run(client, System.nanoTime() + warmupSeconds * 1_000_000_000L,
                                    new Histogram(), new Stats());

            System.gc();
            Thread.sleep(200);

            Histogram histogram = new Histogram();
            Stats stats = new Stats();
            Snapshot before = Snapshot.take();
            long start = System.nanoTime();
            long requests = scenario.workload().run(client, start + measureSeconds * 1_000_000_000L, histogram, stats);
            long elapsed = System.nanoTime() - start;
            Snapshot after = Snapshot.take();

            double seconds = elapsed / 1e9;
            return String.format(Locale.ROOT,
                    "RESULT {\"label\":\"%s\",\"scenario\":\"%s\",\"requests\":%d,\"failures\":%d," +
                    "\"seconds\":%.3f,\"throughput\":%.1f,\"cpuUsPerReq\":%.3f,\"allocBytesPerReq\":%.1f," +
                    "\"gcCount\":%d,\"gcMs\":%d,\"p50us\":%.1f,\"p90us\":%.1f,\"p99us\":%.1f,\"p999us\":%.1f," +
                    "\"maxUs\":%.1f,\"firstFailure\":\"%s\"}",
                    label, scenarioName, requests, stats.failures.get(), seconds, requests / seconds,
                    (after.cpuNanos - before.cpuNanos) / 1000.0 / requests,
                    (after.allocatedBytes - before.allocatedBytes) / (double) requests,
                    after.gcCount - before.gcCount, after.gcMillis - before.gcMillis,
                    histogram.percentileMicros(0.50), histogram.percentileMicros(0.90),
                    histogram.percentileMicros(0.99), histogram.percentileMicros(0.999),
                    histogram.maxMicros(), stats.firstFailure.get() == null ? "" : stats.firstFailure.get());
        } finally {
            if (client != null) {
                client.terminate();
            }
            if (this.jdkClient != null) {
                this.jdkClient.close();
            }
        }
    }

    private static final class Stats {
        final AtomicLong failures = new AtomicLong();
        final AtomicReference<String> firstFailure = new AtomicReference<>();

        void record(HttpRequestFuture<?> future) {
            if (!future.isSuccess()) {
                this.failures.incrementAndGet();
                this.firstFailure.compareAndSet(null, String.valueOf(future.getCause()).replace('"', '\''));
            }
        }
    }

    private record Snapshot(long cpuNanos, long allocatedBytes, long gcCount, long gcMillis) {
        static Snapshot take() {
            com.sun.management.OperatingSystemMXBean os =
                    (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            com.sun.management.ThreadMXBean threads =
                    (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long count = 0;
            long millis = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                count += Math.max(0, gc.getCollectionCount());
                millis += Math.max(0, gc.getCollectionTime());
            }
            return new Snapshot(os.getProcessCpuTime(), threads.getTotalThreadAllocatedBytes(), count, millis);
        }
    }

    /**
     * Fixed 1µs-resolution histogram up to 200ms; anything slower lands in the overflow bucket.
     */
    private static final class Histogram {
        private static final int BUCKETS = 200_000;
        private final long[] counts = new long[BUCKETS + 1];
        private long total;
        private long maxNanos;

        void record(long nanos) {
            int bucket = (int) Math.min(BUCKETS, Math.max(0, nanos / 1000));
            this.counts[bucket]++;
            this.total++;
            if (nanos > this.maxNanos) {
                this.maxNanos = nanos;
            }
        }

        // Called from many I/O threads at millions of events per second: a shared lock here would throttle the
        // client being measured, so each thread records into its own histogram, merged when reporting.
        private final ThreadLocal<Histogram> perThread = ThreadLocal.withInitial(this::newShard);
        private final java.util.List<Histogram> shards = new java.util.concurrent.CopyOnWriteArrayList<>();

        void recordConcurrent(long nanos) {
            this.perThread.get().record(nanos);
        }

        private Histogram newShard() {
            Histogram shard = new Histogram();
            this.shards.add(shard);
            return shard;
        }

        private void mergeShards() {
            for (Histogram shard : this.shards) {
                this.merge(shard);
            }
            this.shards.clear();
        }

        synchronized void merge(Histogram other) {
            for (int i = 0; i <= BUCKETS; i++) {
                this.counts[i] += other.counts[i];
            }
            this.total += other.total;
            this.maxNanos = Math.max(this.maxNanos, other.maxNanos);
        }

        synchronized double percentileMicros(double percentile) {
            this.mergeShards();
            if (this.total == 0) {
                return 0;
            }
            long target = (long) Math.ceil(percentile * this.total);
            long seen = 0;
            for (int i = 0; i <= BUCKETS; i++) {
                seen += this.counts[i];
                if (seen >= target) {
                    return i;
                }
            }
            return BUCKETS;
        }

        synchronized double maxMicros() {
            this.mergeShards();
            return this.maxNanos / 1000.0;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: ClientBenchmark <label> <scenario> <host> <port> [warmupSeconds] [measureSeconds]");
            System.exit(2);
        }
        int warmup = args.length > 4 ? Integer.parseInt(args[4]) : 4;
        int measure = args.length > 5 ? Integer.parseInt(args[5]) : 8;
        String result = new ClientBenchmark(args[2], Integer.parseInt(args[3])).run(args[0], args[1], warmup, measure);
        System.out.println(result);
        System.exit(0);
    }
}
