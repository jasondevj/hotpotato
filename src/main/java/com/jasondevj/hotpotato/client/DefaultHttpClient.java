/*
 * Copyright 2010 Bruno de Carvalho
 * Copyright 2026 Jason (modifications)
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

package com.jasondevj.hotpotato.client;

import com.jasondevj.hotpotato.logging.Logger;
import com.jasondevj.hotpotato.request.HttpRequestFuture;
import com.jasondevj.hotpotato.response.DiscardProcessor;
import com.jasondevj.hotpotato.response.HttpResponseProcessor;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContentDecompressor;
import io.netty.handler.codec.http.HttpDecoderConfig;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.resolver.NoopAddressResolverGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Default {@link HttpClient}: a thread-safe, Netty 4 based HTTP/1.1 client with keep-alive connection pooling and
 * optional pipelining.
 * <p/>
 * <h3>Threading</h3> There is no dispatcher thread and no lock on the request path. Each host:port gets a lock-free
 * request queue; {@code execute()} enqueues on the caller's thread and wakes an idle connection if there is one.
 * Connections live on Netty event loops and pull requests themselves whenever they have room, so under load a
 * connection that has just received a response writes the next request straight away, without any thread hand-off.
 * Response processors and future listeners run on those event loop threads: never block in them.
 * <p/>
 * <h3>Order</h3> Requests to the same host are handed to connections in the order {@code execute()} was called. Their
 * responses may complete in any order across connections.
 * <p/>
 * <h3>Timeouts</h3> Each request's timeout starts when it is written. Expired requests fail with
 * {@link HttpRequestFuture#TIMED_OUT} and the connection they were on is closed (a late response could otherwise be
 * matched to the wrong request); idempotent requests still in flight on it are retried on another connection.
 * <p/>
 * <div class="note">
 * <div class="header">Note:</div>
 * With {@linkplain #setAutoInflate(boolean) auto-inflation} turned on, an 'Accept-Encoding: gzip, deflate' header is
 * set on every request passed to {@code execute()}.
 * </div>
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class DefaultHttpClient implements HttpClient {

    // constants ------------------------------------------------------------------------------------------------------

    private static final Logger LOG = Logger.getLogger(DefaultHttpClient.class);

    private static final int MAX_AGGREGATED_RESPONSE_BYTES = 1048576;
    private static final long POOL_SWEEP_INTERVAL_MILLIS = 5000;

    // configuration defaults -----------------------------------------------------------------------------------------

    protected static final boolean USE_SSL = false;
    protected static final boolean VERIFY_HOSTNAME = true;
    protected static final boolean AUTO_INFLATE = false;
    protected static final int REQUEST_CHUNK_SIZE = 8192;
    protected static final boolean AGGREGATE_RESPONSE_CHUNKS = false;
    protected static final int CONNECTION_TIMEOUT_IN_MILLIS = 2000;
    protected static final int REQUEST_TIMEOUT_IN_MILLIS = 2000;
    protected static final int TIMEOUT_RESOLUTION_IN_MILLIS = 10;
    protected static final int MAX_CONNECTIONS_PER_HOST = 3;
    protected static final int MAX_QUEUED_REQUESTS = Short.MAX_VALUE;
    protected static final boolean PIPELINING = false;
    protected static final int MAX_REQUESTS_IN_PIPELINE = 50;
    protected static final boolean ALLOW_NON_IDEMPOTENT_PIPELINING = false;
    protected static final boolean RESTORE_NON_IDEMPOTENT_OPERATIONS = false;
    protected static final int MAX_REQUEST_RETRIES = 3;
    protected static final int IO_THREADS = 0;
    protected static final Transport TRANSPORT =
            Transport.valueOf(System.getProperty("hotpotato.transport", Transport.AUTO.name()));
    protected static final boolean CLEANUP_INACTIVE_HOST_CONTEXTS = true;
    protected static final int AWAIT_SPIN_MICROS = 0;
    protected static final boolean BUSY_POLL_IO = Boolean.getBoolean("hotpotato.busyPollIo");

    // configuration --------------------------------------------------------------------------------------------------

    private boolean useSsl = USE_SSL;
    private SslContext sslContext;
    private boolean verifyHostname = VERIFY_HOSTNAME;
    private boolean autoInflate = AUTO_INFLATE;
    private int requestChunkSize = REQUEST_CHUNK_SIZE;
    private boolean aggregateResponseChunks = AGGREGATE_RESPONSE_CHUNKS;
    private int connectionTimeoutInMillis = CONNECTION_TIMEOUT_IN_MILLIS;
    private int requestTimeoutInMillis = REQUEST_TIMEOUT_IN_MILLIS;
    private int timeoutResolutionInMillis = TIMEOUT_RESOLUTION_IN_MILLIS;
    private int maxConnectionsPerHost = MAX_CONNECTIONS_PER_HOST;
    private int maxQueuedRequests = MAX_QUEUED_REQUESTS;
    private boolean pipelining = PIPELINING;
    private int maxRequestsInPipeline = MAX_REQUESTS_IN_PIPELINE;
    private boolean allowNonIdempotentPipelining = ALLOW_NON_IDEMPOTENT_PIPELINING;
    private boolean restoreNonIdempotentOperations = RESTORE_NON_IDEMPOTENT_OPERATIONS;
    private int maxRequestRetries = MAX_REQUEST_RETRIES;
    private int ioThreads = IO_THREADS;
    private Transport transport = TRANSPORT;
    private boolean cleanupInactiveHostContexts = CLEANUP_INACTIVE_HOST_CONTEXTS;
    private int awaitSpinMicros = AWAIT_SPIN_MICROS;
    private boolean busyPollIo = BUSY_POLL_IO;

    // internal vars --------------------------------------------------------------------------------------------------

    private final Map<HostKey, HostPool> pools = new ConcurrentHashMap<>();
    private final AtomicInteger queuedRequests = new AtomicInteger();
    // Fixed at init(); an unlimited queue skips the shared counter, which every I/O thread would otherwise hit twice
    // per request.
    private boolean countQueuedRequests;
    private volatile boolean initialised;
    private volatile boolean terminating;
    private EventLoopGroup group;
    private Bootstrap bootstrap;
    private HttpDecoderConfig decoderConfig;
    // Blocking DNS lookups run here, never on an event loop.
    private ExecutorService resolver;
    private ScheduledFuture<?> poolSweeper;
    private long poolSweepIntervalMillis = POOL_SWEEP_INTERVAL_MILLIS;

    // HttpClient -----------------------------------------------------------------------------------------------------

    @Override
    public synchronized boolean init() {
        if (this.initialised) {
            return true;
        }

        if (this.useSsl && (this.sslContext == null)) {
            try {
                this.sslContext = SslContextBuilder.forClient().build();
            } catch (SSLException e) {
                LOG.error("Failed to create the default TLS context.", e);
                return false;
            }
        }

        Transport resolved = this.busyPollIo ? this.transport.resolveForBusyPolling() : this.transport.resolve();
        DefaultHttpClient owner = this;
        DefaultThreadFactory threads = new DefaultThreadFactory("hotpotato-io") {
            @Override
            protected Thread newThread(Runnable task, String name) {
                return new IoThread(this.threadGroup, task, name, owner);
            }
        };
        this.group = new MultiThreadIoEventLoopGroup(this.ioThreads, threads,
                                                     resolved.ioHandlerFactory(this.busyPollIo));
        this.bootstrap = new Bootstrap()
                .group(this.group)
                .channel(resolved.socketChannelClass())
                .resolver(NoopAddressResolverGroup.INSTANCE)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, this.connectionTimeoutInMillis);
        this.decoderConfig = new HttpDecoderConfig()
                .setMaxInitialLineLength(4096)
                .setMaxHeaderSize(8192)
                .setMaxChunkSize(this.requestChunkSize);
        this.resolver = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("hotpotato-resolver-", 0).factory());
        if (this.cleanupInactiveHostContexts) {
            this.poolSweeper = this.group.next().scheduleWithFixedDelay(this::sweepInactivePools,
                                                                        this.poolSweepIntervalMillis,
                                                                        this.poolSweepIntervalMillis,
                                                                        TimeUnit.MILLISECONDS);
        }

        this.countQueuedRequests = this.maxQueuedRequests != Integer.MAX_VALUE;
        LOG.debug("{} initialised with {} transport.", this, resolved);
        this.initialised = true;
        return true;
    }

    @Override
    public synchronized void terminate() {
        if (!this.initialised || this.terminating) {
            return;
        }

        this.terminating = true;
        if (this.poolSweeper != null) {
            this.poolSweeper.cancel(false);
        }

        for (HostPool pool : this.pools.values()) {
            pool.retired = true;
            pool.failPending(HttpRequestFuture.SHUTTING_DOWN);
            for (PooledConnection connection : pool.connections) {
                connection.close();
            }
        }

        this.resolver.shutdownNow();
        // Runs every channelInactive (failing in-flight requests) and closes connections still being established.
        this.group.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(10, TimeUnit.SECONDS);

        for (HostPool pool : this.pools.values()) {
            pool.failPending(HttpRequestFuture.SHUTTING_DOWN);
        }
        this.pools.clear();
    }

    @Override
    public <T> HttpRequestFuture<T> execute(String host, int port, HttpRequest request,
                                            HttpResponseProcessor<T> processor)
            throws CannotExecuteRequestException {
        return this.execute(host, port, this.requestTimeoutInMillis, request, processor);
    }

    @Override
    public HttpRequestFuture execute(String host, int port, HttpRequest request) throws CannotExecuteRequestException {
        return this.execute(host, port, request, DiscardProcessor.getInstance());
    }

    @Override
    public <T> HttpRequestFuture<T> execute(String host, int port, int timeout, HttpRequest request,
                                            HttpResponseProcessor<T> processor)
            throws CannotExecuteRequestException {
        if (!this.initialised) {
            throw new CannotExecuteRequestException(this.getClass().getSimpleName() + " was not initialised");
        }
        if (this.terminating) {
            throw new CannotExecuteRequestException(this.getClass().getSimpleName() + " was terminated");
        }
        if (host == null) {
            throw new IllegalArgumentException("Host cannot be null");
        }
        if ((port <= 0) || (port > 65535)) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }
        if (request == null) {
            throw new IllegalArgumentException("HttpRequest cannot be null");
        }
        if (processor == null) {
            throw new IllegalArgumentException("HttpResponseProcessor cannot be null");
        }

        if (this.countQueuedRequests && (this.queuedRequests.incrementAndGet() > this.maxQueuedRequests)) {
            this.queuedRequests.decrementAndGet();
            throw new CannotExecuteRequestException("Request queue is full");
        }

        if (this.autoInflate) {
            request.headers().set(HttpHeaderNames.ACCEPT_ENCODING, HttpHeaderValues.GZIP_DEFLATE);
        }

        PendingRequest pending = new PendingRequest(request, processor, timeout, this.awaitSpinMicros * 1000L);
        this.submit(new HostKey(host, port), pending);
        @SuppressWarnings({"unchecked"})
        HttpRequestFuture<T> future = (HttpRequestFuture<T>) (HttpRequestFuture<?>) pending;
        return future;
    }

    @Override
    public boolean isHttps() {
        return this.useSsl;
    }

    // package-private (used by HostPool and PooledConnection) --------------------------------------------------------

    void openConnection(HostPool pool) {
        try {
            this.resolver.execute(() -> this.connect(pool));
        } catch (RejectedExecutionException e) {
            pool.connectFailed();
        }
    }

    /**
     * Releases the request's slot in the queue limit. Call it before completing the request's future: a caller that
     * awaits a future and immediately submits again must find the slot free.
     */
    void finished(PendingRequest request) {
        if (this.countQueuedRequests && request.markFinished()) {
            this.queuedRequests.decrementAndGet();
        }
    }

    void fail(PendingRequest request, Throwable cause) {
        this.finished(request);
        request.setFailure(cause);
    }

    boolean canRetry(PendingRequest request) {
        return (request.idempotent || this.restoreNonIdempotentOperations) &&
               (request.attempts <= this.maxRequestRetries);
    }

    boolean isTerminating() {
        return this.terminating;
    }

    // private helpers ------------------------------------------------------------------------------------------------

    void resubmit(HostPool retired, PendingRequest request) {
        this.submit(new HostKey(retired.host, retired.port), request);
    }

    private void submit(HostKey key, PendingRequest request) {
        for (;;) {
            HostPool pool = this.pools.get(key);
            if (pool == null) {
                pool = this.pools.computeIfAbsent(key, k -> new HostPool(this, k.host(), k.port()));
            }
            if ((Thread.currentThread() instanceof IoThread io) && (io.owner == this) && !pool.retired) {
                PooledConnection local = io.connectionFor(pool);
                if ((local != null) && local.acceptLocal(request)) {
                    return;
                }
            }
            if (pool.submit(request)) {
                return;
            }
            if (this.terminating) {
                this.fail(request, HttpRequestFuture.SHUTTING_DOWN);
                return;
            }
        }
    }

    private void connect(HostPool pool) {
        InetSocketAddress address;
        try {
            address = new InetSocketAddress(InetAddress.getByName(pool.host), pool.port);
        } catch (UnknownHostException e) {
            LOG.debug("Cannot resolve {}.", e, pool.host);
            pool.connectFailed();
            return;
        }

        PooledConnection connection = new PooledConnection(pool, this, this.useSsl,
                                                           this.pipelining ? this.maxRequestsInPipeline : 1);
        try {
            this.bootstrap.clone()
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            DefaultHttpClient.this.initPipeline(channel, pool, connection);
                        }
                    })
                    .connect(address)
                    .addListener((ChannelFuture future) -> {
                        if (!future.isSuccess()) {
                            LOG.debug("Failed to connect to {}:{}.", future.cause(), pool.host, pool.port);
                            pool.connectFailed();
                        }
                    });
        } catch (RejectedExecutionException e) {
            pool.connectFailed();
        }
    }

    private void initPipeline(SocketChannel channel, HostPool pool, PooledConnection connection) {
        ChannelPipeline pipeline = channel.pipeline();
        if (this.useSsl) {
            SslHandler ssl = this.sslContext.newHandler(channel.alloc(), pool.host, pool.port);
            if (this.verifyHostname) {
                SSLEngine engine = ssl.engine();
                SSLParameters parameters = engine.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                engine.setSSLParameters(parameters);
            }
            pipeline.addLast("ssl", ssl);
        }
        pipeline.addLast("codec", new HttpClientCodec(this.decoderConfig, false, false));
        if (this.autoInflate) {
            pipeline.addLast("inflater", new HttpContentDecompressor(0));
        }
        if (this.aggregateResponseChunks) {
            pipeline.addLast("aggregator", new HttpObjectAggregator(MAX_AGGREGATED_RESPONSE_BYTES));
        }
        pipeline.addLast("handler", connection);
    }

    private void sweepInactivePools() {
        for (Map.Entry<HostKey, HostPool> entry : this.pools.entrySet()) {
            HostPool pool = entry.getValue();
            if (!pool.isInactive()) {
                pool.idleSweeps = 0;
                continue;
            }
            if (++pool.idleSweeps < 2) {
                continue;
            }

            this.pools.remove(entry.getKey(), pool);
            pool.retired = true;
            // Submissions that raced with the retirement and lost go to a fresh pool.
            PendingRequest request;
            while ((request = pool.pending.poll()) != null) {
                this.submit(entry.getKey(), request);
            }
            for (PooledConnection connection : pool.connections) {
                connection.close();
            }
        }
    }

    void setPoolSweepIntervalMillis(long poolSweepIntervalMillis) {
        this.ensureNotInitialised();
        this.poolSweepIntervalMillis = poolSweepIntervalMillis;
    }

    private void ensureNotInitialised() {
        if (this.initialised) {
            throw new IllegalStateException("Cannot modify property after initialization");
        }
    }

    private record HostKey(String host, int port) {
    }

    // getters & setters ----------------------------------------------------------------------------------------------

    /**
     * Number of host:port pools currently held; inactive ones are reaped when
     * {@linkplain #setCleanupInactiveHostContexts(boolean) cleanup} is enabled.
     */
    public int getHostCount() {
        return this.pools.size();
    }

    public boolean isUseSsl() {
        return this.useSsl;
    }

    /**
     * Whether this client should create TLS (HTTPS) connections. All connections are affected by this flag.
     * <p/>
     * Defaults to {@code false}.
     */
    public void setUseSsl(boolean useSsl) {
        this.ensureNotInitialised();
        this.useSsl = useSsl;
    }

    public SslContext getSslContext() {
        return this.sslContext;
    }

    /**
     * TLS context used when {@linkplain #setUseSsl(boolean) SSL is on}. Defaults to a client context that trusts the
     * JDK's default trust store.
     */
    public void setSslContext(SslContext sslContext) {
        this.ensureNotInitialised();
        if ((sslContext != null) && !sslContext.isClient()) {
            throw new IllegalArgumentException("SslContext must be a client context");
        }
        this.sslContext = sslContext;
    }

    public boolean isVerifyHostname() {
        return this.verifyHostname;
    }

    /**
     * Whether the server certificate must match the host name (RFC 2818). Defaults to {@code true}.
     */
    public void setVerifyHostname(boolean verifyHostname) {
        this.ensureNotInitialised();
        this.verifyHostname = verifyHostname;
    }

    public boolean isAutoInflate() {
        return this.autoInflate;
    }

    /**
     * Whether gzip/deflate responses should be transparently decompressed. Defaults to {@code false}.
     */
    public void setAutoInflate(boolean autoInflate) {
        this.ensureNotInitialised();
        this.autoInflate = autoInflate;
    }

    public int getRequestChunkSize() {
        return this.requestChunkSize;
    }

    /**
     * Maximum size of the response body pieces handed to {@link HttpResponseProcessor#addData}. Defaults to 8192.
     */
    public void setRequestChunkSize(int requestChunkSize) {
        if (requestChunkSize < 128) {
            throw new IllegalArgumentException("Minimum accepted chunk size is 128b");
        }
        this.ensureNotInitialised();
        this.requestChunkSize = requestChunkSize;
    }

    public boolean isAggregateResponseChunks() {
        return this.aggregateResponseChunks;
    }

    /**
     * Whether chunked response bodies (up to 1MB) should be aggregated and handed to the processor in a single
     * {@link HttpResponseProcessor#addLastData} call. Defaults to {@code false}.
     */
    public void setAggregateResponseChunks(boolean aggregateResponseChunks) {
        this.ensureNotInitialised();
        this.aggregateResponseChunks = aggregateResponseChunks;
    }

    public int getMaxConnectionsPerHost() {
        return this.maxConnectionsPerHost;
    }

    /**
     * Maximum number of connections (open plus connecting) per host:port. Defaults to 3.
     */
    public void setMaxConnectionsPerHost(int maxConnectionsPerHost) {
        if (maxConnectionsPerHost < 1) {
            throw new IllegalArgumentException("MaxConnectionsPerHost must be >= 1");
        }
        this.ensureNotInitialised();
        this.maxConnectionsPerHost = maxConnectionsPerHost;
    }

    public int getMaxQueuedRequests() {
        return this.maxQueuedRequests;
    }

    /**
     * Maximum number of unfinished requests (queued or in flight) across all hosts; beyond it {@code execute()} throws
     * {@link CannotExecuteRequestException}. Defaults to {@link Short#MAX_VALUE}.
     * <p/>
     * {@link Integer#MAX_VALUE} means no limit, and also skips the bookkeeping the limit needs: a counter shared by
     * every thread, updated twice per request. Use it when something upstream already bounds the load.
     */
    public void setMaxQueuedRequests(int maxQueuedRequests) {
        if (maxQueuedRequests < 1) {
            throw new IllegalArgumentException("MaxQueuedRequests must be >= 1");
        }
        this.ensureNotInitialised();
        this.maxQueuedRequests = maxQueuedRequests;
    }

    public int getConnectionTimeoutInMillis() {
        return this.connectionTimeoutInMillis;
    }

    /**
     * Connection establishment timeout, in milliseconds (0 means no timeout). Defaults to 2000.
     */
    public void setConnectionTimeoutInMillis(int connectionTimeoutInMillis) {
        if (connectionTimeoutInMillis < 0) {
            throw new IllegalArgumentException("ConnectionTimeoutInMillis must be >= 0 (0 means infinite)");
        }
        this.ensureNotInitialised();
        this.connectionTimeoutInMillis = connectionTimeoutInMillis;
    }

    public int getRequestTimeoutInMillis() {
        return this.requestTimeoutInMillis;
    }

    /**
     * Default request timeout, in milliseconds, used by the {@code execute()} variants without an explicit timeout.
     * Defaults to 2000.
     */
    public void setRequestTimeoutInMillis(int requestTimeoutInMillis) {
        if (requestTimeoutInMillis <= 0) {
            throw new IllegalArgumentException("RequestTimeoutInMillis must be > 0");
        }
        this.ensureNotInitialised();
        this.requestTimeoutInMillis = requestTimeoutInMillis;
    }

    public int getTimeoutResolutionMillis() {
        return this.timeoutResolutionInMillis;
    }

    /**
     * How often each busy connection checks its in-flight requests for expired timeouts, so a request fails at most
     * this long after its timeout. Defaults to 10.
     */
    public void setTimeoutResolutionMillis(int timeoutResolutionInMillis) {
        if (timeoutResolutionInMillis < 1) {
            throw new IllegalArgumentException("TimeoutResolutionMillis must be >= 1");
        }
        this.ensureNotInitialised();
        this.timeoutResolutionInMillis = timeoutResolutionInMillis;
    }

    public boolean isPipelining() {
        return this.pipelining;
    }

    /**
     * Whether to use HTTP/1.1 pipelining. Only enable it for servers known to implement it correctly.
     * <p/>
     * Defaults to {@code false}.
     *
     * @see #setMaxRequestsInPipeline(int)
     * @see #setAllowNonIdempotentPipelining(boolean)
     */
    public void setPipelining(boolean pipelining) {
        this.ensureNotInitialised();
        this.pipelining = pipelining;
    }

    public int getMaxRequestsInPipeline() {
        return this.maxRequestsInPipeline;
    }

    /**
     * Maximum number of requests in flight on a single pipelining connection. Defaults to 50.
     */
    public void setMaxRequestsInPipeline(int maxRequestsInPipeline) {
        if (maxRequestsInPipeline < 1) {
            throw new IllegalArgumentException("MaxRequestsInPipeline must be >= 1");
        }
        this.ensureNotInitialised();
        this.maxRequestsInPipeline = maxRequestsInPipeline;
    }

    public boolean isAllowNonIdempotentPipelining() {
        return this.allowNonIdempotentPipelining;
    }

    /**
     * When pipelining, whether non-idempotent requests (POST, PATCH, CONNECT) may share the pipeline with others.
     * When {@code false} (the default) such a request waits for a connection with nothing in flight and nothing is
     * pipelined behind it until it completes.
     */
    public void setAllowNonIdempotentPipelining(boolean allowNonIdempotentPipelining) {
        this.ensureNotInitialised();
        this.allowNonIdempotentPipelining = allowNonIdempotentPipelining;
    }

    public boolean isRestoreNonIdempotentOperations() {
        return this.restoreNonIdempotentOperations;
    }

    /**
     * Whether non-idempotent requests that were in flight on a connection that went down are retried on another one.
     * There is no guarantee they did not reach the server, so this defaults to {@code false} and they fail with
     * {@link HttpRequestFuture#CONNECTION_LOST}.
     */
    public void setRestoreNonIdempotentOperations(boolean restoreNonIdempotentOperations) {
        this.ensureNotInitialised();
        this.restoreNonIdempotentOperations = restoreNonIdempotentOperations;
    }

    public int getMaxRequestRetries() {
        return this.maxRequestRetries;
    }

    /**
     * How many times a request may be re-sent after the connection carrying it went down. Defaults to 3.
     */
    public void setMaxRequestRetries(int maxRequestRetries) {
        if (maxRequestRetries < 0) {
            throw new IllegalArgumentException("MaxRequestRetries must be >= 0");
        }
        this.ensureNotInitialised();
        this.maxRequestRetries = maxRequestRetries;
    }

    public int getIoThreads() {
        return this.ioThreads;
    }

    /**
     * Number of event loop (I/O) threads; 0 (the default) uses Netty's default of twice the number of cores.
     */
    public void setIoThreads(int ioThreads) {
        if (ioThreads < 0) {
            throw new IllegalArgumentException("IoThreads must be >= 0");
        }
        this.ensureNotInitialised();
        this.ioThreads = ioThreads;
    }

    public Transport getTransport() {
        return this.transport;
    }

    /**
     * Network transport. Defaults to {@link Transport#AUTO}, the fastest native transport available, unless the
     * {@code hotpotato.transport} system property names another one.
     */
    public void setTransport(Transport transport) {
        if (transport == null) {
            throw new IllegalArgumentException("Transport cannot be null");
        }
        this.ensureNotInitialised();
        this.transport = transport;
    }

    public boolean isCleanupInactiveHostContexts() {
        return this.cleanupInactiveHostContexts;
    }

    /**
     * Whether the per host:port state of hosts with no connections and no queued requests is periodically reaped.
     * Disable it if the client only ever talks to a handful of hosts. Defaults to {@code true}.
     */
    public void setCleanupInactiveHostContexts(boolean cleanupInactiveHostContexts) {
        this.ensureNotInitialised();
        this.cleanupInactiveHostContexts = cleanupInactiveHostContexts;
    }

    public int getAwaitSpinMicros() {
        return this.awaitSpinMicros;
    }

    /**
     * Low-latency option: how long a thread blocked in one of the futures' {@code await} methods busy-spins before
     * parking. Set it a little above the typical response time to save the thread wake-up on every request, at the
     * cost of a busy core per waiting thread. Only worth it while spinning callers plus I/O threads stay below the
     * number of idle cores: oversubscribed, spinning makes tail latency far worse. Defaults to 0 (park immediately).
     */
    public void setAwaitSpinMicros(int awaitSpinMicros) {
        if (awaitSpinMicros < 0) {
            throw new IllegalArgumentException("AwaitSpinMicros must be >= 0");
        }
        this.ensureNotInitialised();
        this.awaitSpinMicros = awaitSpinMicros;
    }

    public boolean isBusyPollIo() {
        return this.busyPollIo;
    }

    /**
     * Low-latency option, Linux only: I/O threads spin in epoll instead of sleeping, so neither a submitted request nor
     * an arriving response has to wake a thread up. Every I/O thread then uses a full core even when idle, so combine
     * it with a small {@link #setIoThreads(int)} and keep spinning threads below the number of spare cores; on an
     * oversubscribed machine it is several times slower. Requires the {@link Transport#EPOLL} transport
     * ({@link Transport#AUTO} picks it): {@link #init()} throws {@link IllegalStateException} otherwise. Defaults to
     * {@code false}, or to the {@code hotpotato.busyPollIo} system property.
     */
    public void setBusyPollIo(boolean busyPollIo) {
        this.ensureNotInitialised();
        this.busyPollIo = busyPollIo;
    }

    // low level overrides --------------------------------------------------------------------------------------------

    @Override
    public String toString() {
        return this.getClass().getSimpleName() + '@' + Integer.toHexString(this.hashCode());
    }
}
