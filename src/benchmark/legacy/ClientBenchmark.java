package com.biasedbit.hotpotato.benchmark;

import com.biasedbit.hotpotato.client.HttpClient;
import com.biasedbit.hotpotato.client.connection.factory.DefaultHttpConnectionFactory;
import com.biasedbit.hotpotato.client.connection.factory.PipeliningHttpConnectionFactory;
import com.biasedbit.hotpotato.client.factory.DefaultHttpClientFactory;
import com.biasedbit.hotpotato.client.host.factory.DefaultHostContextFactory;
import com.biasedbit.hotpotato.client.host.factory.EagerDrainHostContextFactory;
import com.biasedbit.hotpotato.request.HttpRequestFuture;
import com.biasedbit.hotpotato.request.HttpRequestFutureListener;
import com.biasedbit.hotpotato.response.BodyAsStringProcessor;
import com.biasedbit.hotpotato.response.DiscardProcessor;
import com.biasedbit.hotpotato.response.HttpResponseProcessor;
import org.jboss.netty.handler.codec.http.DefaultHttpRequest;
import org.jboss.netty.handler.codec.http.HttpMethod;
import org.jboss.netty.handler.codec.http.HttpRequest;
import org.jboss.netty.handler.codec.http.HttpVersion;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * End-to-end client benchmark. Only uses API that exists in every hotpotato version being compared, so the very same
 * source can be compiled against an old and a new build and run against {@link BenchmarkServer}.
 * <p/>
 * Each invocation is one fork: it warms up, measures, and prints a single {@code RESULT} line.
 * <p/>
 * Usage: {@code ClientBenchmark <label> <scenario> <host> <port> [warmupSeconds] [measureSeconds]}
 */
public final class ClientBenchmark {

    private static final int BURST_SIZE = 4000;
    private static final int ASYNC_IN_FLIGHT = 512;
    private static final int CONCURRENT_CALLERS = 64;

    private final String host;
    private final int port;
    private final HttpRequest request;

    private ClientBenchmark(String host, int port) {
        this.host = host;
        this.port = port;
        this.request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    }

    private static DefaultHttpClientFactory factory(boolean nio, boolean pipelining, int connections) {
        DefaultHttpClientFactory factory = new DefaultHttpClientFactory();
        factory.setUseNio(nio);
        factory.setMaxConnectionsPerHost(connections);
        factory.setConnectionTimeoutInMillis(10000);
        factory.setRequestTimeoutInMillis(2000);
        if (pipelining) {
            factory.setConnectionFactory(new PipeliningHttpConnectionFactory());
            factory.setHostContextFactory(new EagerDrainHostContextFactory());
        } else {
            factory.setConnectionFactory(new DefaultHttpConnectionFactory());
            factory.setHostContextFactory(new DefaultHostContextFactory());
        }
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

    private record Scenario(DefaultHttpClientFactory factory, Workload workload) {
    }

    private Scenario scenario(String name) {
        return switch (name) {
            case "burst-pipelined" -> new Scenario(factory(true, true, 10), burst(DiscardProcessor::getInstance));
            case "burst-default" -> new Scenario(factory(true, false, 10), burst(BodyAsStringProcessor::new));
            case "burst-oio" -> new Scenario(factory(false, false, 10), burst(DiscardProcessor::getInstance));
            case "async-pipelined" -> new Scenario(factory(true, true, 10), asyncBounded());
            case "sequential" -> new Scenario(factory(true, false, 1), synchronousCallers(1));
            case "concurrent" -> new Scenario(factory(true, false, 16), synchronousCallers(CONCURRENT_CALLERS));
            default -> throw new IllegalArgumentException("Unknown scenario: " + name);
        };
    }

    private String run(String label, String scenarioName, int warmupSeconds, int measureSeconds) throws Exception {
        Scenario scenario = this.scenario(scenarioName);
        HttpClient client = scenario.factory().getClient();
        if (!client.init()) {
            throw new IllegalStateException("Client failed to initialise");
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
            client.terminate();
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
