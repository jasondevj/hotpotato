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
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.resolver.NoopAddressResolverGroup;
import io.netty.util.NettyRuntime;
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

/**
 * Default {@link HttpClient}: a thread-safe, Netty 4 based HTTP/1.1 client with keep-alive connection pooling and
 * optional pipelining, and optionally HTTP/2 ({@link #setHttp2Mode(Http2Mode)}).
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
 * {@link HttpRequestFuture#TIMED_OUT}. Over HTTP/1.1 the connection they were on is closed (a late response could
 * otherwise be matched to the wrong request) and idempotent requests still in flight on it are retried on another
 * connection; over HTTP/2 only the request's stream is reset. Connections left idle for
 * {@linkplain #setIdleConnectionTimeoutInMillis(int) a while} are closed.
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

    static final int MAX_INITIAL_LINE_LENGTH = 4096;
    static final int MAX_HEADER_SIZE = 8192;
    private static final long POOL_SWEEP_INTERVAL_MILLIS = 5000;

    // configuration defaults -----------------------------------------------------------------------------------------

    protected static final boolean USE_SSL = false;
    protected static final boolean VERIFY_HOSTNAME = true;
    protected static final boolean AUTO_INFLATE = false;
    protected static final int REQUEST_CHUNK_SIZE = 8192;
    protected static final int MAX_READ_SIZE = 262144;
    protected static final boolean AGGREGATE_RESPONSE_CHUNKS = false;
    protected static final int CONNECTION_TIMEOUT_IN_MILLIS = 2000;
    protected static final int IDLE_CONNECTION_TIMEOUT_IN_MILLIS = 30000;
    protected static final int REQUEST_TIMEOUT_IN_MILLIS = 2000;
    protected static final int TIMEOUT_RESOLUTION_IN_MILLIS = 10;
    protected static final int MAX_CONNECTIONS_PER_HOST = 3;
    protected static final int MAX_QUEUED_REQUESTS = Short.MAX_VALUE;
    protected static final boolean PIPELINING = false;
    protected static final Http2Mode HTTP2_MODE = Http2Mode.DISABLED;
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
    private int maxReadSize = MAX_READ_SIZE;
    private boolean aggregateResponseChunks = AGGREGATE_RESPONSE_CHUNKS;
    private int connectionTimeoutInMillis = CONNECTION_TIMEOUT_IN_MILLIS;
    private int idleConnectionTimeoutInMillis = IDLE_CONNECTION_TIMEOUT_IN_MILLIS;
    private int requestTimeoutInMillis = REQUEST_TIMEOUT_IN_MILLIS;
    private int timeoutResolutionInMillis = TIMEOUT_RESOLUTION_IN_MILLIS;
    private int maxConnectionsPerHost = MAX_CONNECTIONS_PER_HOST;
    private int maxQueuedRequests = MAX_QUEUED_REQUESTS;
    private boolean pipelining = PIPELINING;
    private Http2Mode http2Mode = HTTP2_MODE;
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
    // Null when unfinished requests are not limited (fixed at init()).
    private RequestLimiter limiter;
    private volatile boolean initialised;
    private volatile boolean terminating;
    private EventLoopGroup group;
    private Bootstrap bootstrap;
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
                SslContextBuilder builder = SslContextBuilder.forClient();
                if (this.http2Mode != Http2Mode.DISABLED) {
                    String[] protocols = this.http2Mode == Http2Mode.PRIOR_KNOWLEDGE ?
                            new String[]{ApplicationProtocolNames.HTTP_2} :
                            new String[]{ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1};
                    builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                            ApplicationProtocolConfig.Protocol.ALPN,
                            ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                            ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT, protocols));
                }
                this.sslContext = builder.build();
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
        int threadCount = this.ioThreads > 0 ? this.ioThreads :
                          Integer.getInteger("io.netty.eventLoopThreads", NettyRuntime.availableProcessors());
        this.group = new MultiThreadIoEventLoopGroup(threadCount, threads, resolved.ioHandlerFactory(this.busyPollIo));
        this.bootstrap = new Bootstrap()
                .group(this.group)
                .channel(resolved.socketChannelClass())
                .resolver(NoopAddressResolverGroup.INSTANCE)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, this.connectionTimeoutInMillis)
                // Up to 16 reads per readiness event, like the channel's own default allocator (a new one reads once).
                .option(ChannelOption.RECVBUF_ALLOCATOR,
                        new AdaptiveRecvByteBufAllocator(64, Math.min(2048, this.maxReadSize), this.maxReadSize)
                                .maxMessagesPerRead(16));
        this.resolver = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("hotpotato-resolver-", 0).factory());
        if (this.cleanupInactiveHostContexts) {
            this.poolSweeper = this.group.next().scheduleWithFixedDelay(this::sweepInactivePools,
                                                                        this.poolSweepIntervalMillis,
                                                                        this.poolSweepIntervalMillis,
                                                                        TimeUnit.MILLISECONDS);
        }

        this.limiter = this.maxQueuedRequests != Integer.MAX_VALUE ?
                       new RequestLimiter(this, this.maxQueuedRequests,
                                          ((MultiThreadIoEventLoopGroup) this.group).executorCount()) : null;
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
            for (HostConnection connection : pool.connections) {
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
        this.checkCanSend(host, port, request);
        if (processor == null) {
            throw new IllegalArgumentException("HttpResponseProcessor cannot be null");
        }

        RequestLimiter limiter = this.limiter;
        if ((limiter != null) && !limiter.tryAcquire()) {
            throw new CannotExecuteRequestException("Request queue is full");
        }

        if (this.autoInflate) {
            request.headers().set(HttpHeaderNames.ACCEPT_ENCODING, HttpHeaderValues.GZIP_DEFLATE);
        }

        PendingRequest pending = new PendingRequest(request, processor, timeout, this.awaitSpinMicros * 1000L,
                                                    limiter);
        this.submit(host, port, pending);
        @SuppressWarnings({"unchecked"})
        HttpRequestFuture<T> future = (HttpRequestFuture<T>) (HttpRequestFuture<?>) pending;
        return future;
    }

    /**
     * Sends a request on a reusable {@link HttpExchange}, with the {@linkplain #setRequestTimeoutInMillis(int) default
     * timeout}. See {@link #send(String, int, int, HttpRequest, HttpExchange)}.
     */
    public void send(String host, int port, HttpRequest request, HttpExchange exchange)
            throws CannotExecuteRequestException {
        this.send(host, port, this.requestTimeoutInMillis, request, exchange);
    }

    /**
     * The allocation-free alternative to {@code execute()}: the response is handed to the exchange's callbacks on an
     * I/O thread, and the exchange is reused for the next request instead of a new future being created for each.
     * Sent from an exchange's own {@link HttpExchange#onComplete} over HTTP/1.1, a request allocates nothing.
     *
     * @param timeout request timeout in milliseconds, 0 for none.
     * @throws IllegalStateException         if the exchange is still in flight.
     * @throws CannotExecuteRequestException if the client is not running or its queue limit is reached.
     */
    public void send(String host, int port, int timeout, HttpRequest request, HttpExchange exchange)
            throws CannotExecuteRequestException {
        this.checkCanSend(host, port, request);
        if (exchange == null) {
            throw new IllegalArgumentException("HttpExchange cannot be null");
        }
        HttpExchange.Call call = exchange.call;
        call.start(request, timeout, this.limiter);
        RequestLimiter limiter = this.limiter;
        if ((limiter != null) && !limiter.tryAcquire()) {
            call.abort();
            throw new CannotExecuteRequestException("Request queue is full");
        }
        if (this.autoInflate) {
            request.headers().set(HttpHeaderNames.ACCEPT_ENCODING, HttpHeaderValues.GZIP_DEFLATE);
        }
        this.submit(host, port, call);
    }

    @Override
    public boolean isHttps() {
        return this.useSsl;
    }

    private void checkCanSend(String host, int port, HttpRequest request) throws CannotExecuteRequestException {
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
    }

    // package-private (used by HostPool and PooledConnection) --------------------------------------------------------

    void openConnection(HostPool pool) {
        try {
            this.resolver.execute(() -> this.connect(pool));
        } catch (RejectedExecutionException e) {
            pool.connectFailed();
        }
    }

    boolean canRetry(ClientCall request) {
        return (request.idempotent() || this.restoreNonIdempotentOperations) &&
               (request.attempts() <= this.maxRequestRetries);
    }

    boolean isTerminating() {
        return this.terminating;
    }

    // private helpers ------------------------------------------------------------------------------------------------

    void resubmit(HostPool retired, ClientCall request) {
        this.submit(retired.host, retired.port, request);
    }

    private void submit(String host, int port, ClientCall request) {
        IoThread io = (Thread.currentThread() instanceof IoThread thread) && (thread.owner == this) ? thread : null;
        for (;;) {
            HostPool pool;
            if (io != null) {
                pool = io.lastPool;
                if ((pool == null) || (pool.port != port) || pool.retired || !pool.host.equals(host)) {
                    pool = io.lastPool = this.pool(host, port);
                }
                if (!pool.retired) {
                    HostConnection current = io.current;
                    if ((current != null) && (current.pool() == pool) && current.acceptLocal(request)) {
                        return;
                    }
                    HostConnection local = io.connectionFor(pool);
                    if ((local != null) && (local != current) && local.acceptLocal(request)) {
                        return;
                    }
                }
            } else {
                pool = this.pool(host, port);
            }
            if (pool.submit(request)) {
                return;
            }
            if (this.terminating) {
                request.fail(HttpRequestFuture.SHUTTING_DOWN);
                return;
            }
        }
    }

    private HostPool pool(String host, int port) {
        HostKey key = new HostKey(host, port);
        HostPool pool = this.pools.get(key);
        return pool != null ? pool : this.pools.computeIfAbsent(key, k -> new HostPool(this, k.host, k.port));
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

        try {
            this.bootstrap.clone()
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            DefaultHttpClient.this.initPipeline(channel, pool);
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

    private void initPipeline(SocketChannel channel, HostPool pool) {
        ChannelPipeline pipeline = channel.pipeline();
        if (this.useSsl) {
            SslHandler ssl = this.sslContext.newHandler(channel.alloc(), pool.host, pool.port);
            // Netty 4.2 client contexts verify host names by default, so turning it off must be explicit too; the JDK
            // ignores a null algorithm here, an empty one disables the check.
            SSLEngine engine = ssl.engine();
            SSLParameters parameters = engine.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm(this.verifyHostname ? "HTTPS" : "");
            engine.setSSLParameters(parameters);
            pipeline.addLast("ssl", ssl);
            if (this.http2Mode == Http2Mode.DISABLED) {
                pipeline.addLast("handler", this.newHttp1Connection(pool, true));
            } else {
                pipeline.addLast("negotiator", new ProtocolNegotiator(this, pool));
            }
        } else if (this.http2Mode == Http2Mode.PRIOR_KNOWLEDGE) {
            pipeline.addLast("handler", Http2ClientConnection.create(pool, this, false));
        } else {
            pipeline.addLast("handler", this.newHttp1Connection(pool, false));
        }
    }

    PooledConnection newHttp1Connection(HostPool pool, boolean awaitHandshake) {
        return new PooledConnection(pool, this, awaitHandshake, this.pipelining ? this.maxRequestsInPipeline : 1);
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
            ClientCall request;
            while ((request = pool.pending.poll()) != null) {
                this.submit(pool.host, pool.port, request);
            }
            for (HostConnection connection : pool.connections) {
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

    private static final class HostKey {

        final String host;
        final int port;
        private final int hash;

        HostKey(String host, int port) {
            this.host = host;
            this.port = port;
            this.hash = (host.hashCode() * 31) + port;
        }

        @Override
        public boolean equals(Object other) {
            return (other instanceof HostKey key) && (key.port == this.port) && key.host.equals(this.host);
        }

        @Override
        public int hashCode() {
            return this.hash;
        }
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

    public int getMaxReadSize() {
        return this.maxReadSize;
    }

    /**
     * Largest buffer a single read from a connection fills, in bytes; reads grow towards it while connections keep
     * them full. Every read costs a system call and a pass of parsing, callbacks and writing the requests they free,
     * so when responses stream in faster than that (deep pipelines, large bodies), bigger reads cost less per response:
     * with 200 requests in flight per connection, 256 KB reads gave a third more throughput than Netty's default of
     * 64 KB. Read buffers are pooled and only grow while reads fill them. Defaults to 262144.
     */
    public void setMaxReadSize(int maxReadSize) {
        if (maxReadSize < 1024) {
            throw new IllegalArgumentException("MaxReadSize must be >= 1024");
        }
        this.ensureNotInitialised();
        this.maxReadSize = maxReadSize;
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
     * The limit is never exceeded, but for limits of 128 per I/O thread or more, I/O threads reserve slots in small
     * batches to keep the shared count off the hot path, so within about 3% of the limit a request may be refused a
     * little early. {@link Integer#MAX_VALUE} means no limit and skips the bookkeeping altogether; use it when
     * something upstream already bounds the load.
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

    public int getIdleConnectionTimeoutInMillis() {
        return this.idleConnectionTimeoutInMillis;
    }

    /**
     * How long a connection may sit unused in the pool before it is closed, in milliseconds; 0 keeps idle connections
     * open until the server closes them. Defaults to 30000.
     * <p/>
     * Servers, load balancers and NAT devices drop idle connections, often silently; a request sent on one of those
     * only fails (or times out) once it is too late to send it elsewhere. Keep this below the shortest idle limit on
     * the way to the server. A server's {@code Keep-Alive: timeout=N} response header lowers it for that connection
     * to half of N seconds.
     */
    public void setIdleConnectionTimeoutInMillis(int idleConnectionTimeoutInMillis) {
        if (idleConnectionTimeoutInMillis < 0) {
            throw new IllegalArgumentException("IdleConnectionTimeoutInMillis must be >= 0 (0 means no timeout)");
        }
        this.ensureNotInitialised();
        this.idleConnectionTimeoutInMillis = idleConnectionTimeoutInMillis;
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

    public Http2Mode getHttp2Mode() {
        return this.http2Mode;
    }

    /**
     * Whether to use HTTP/2, and how to agree on it with servers. Defaults to {@link Http2Mode#DISABLED}.
     * <p/>
     * Over HTTP/2 each host gets multiplexed connections (each carrying as many concurrent requests as the server
     * allows), {@linkplain #setPipelining(boolean) pipelining} settings don't apply, and a request that times out
     * only resets its own stream.
     */
    public void setHttp2Mode(Http2Mode http2Mode) {
        if (http2Mode == null) {
            throw new IllegalArgumentException("Http2Mode cannot be null");
        }
        this.ensureNotInitialised();
        this.http2Mode = http2Mode;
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
     * Number of event loop (I/O) threads. 0, the default, means one per core (or the {@code io.netty.eventLoopThreads}
     * system property): Netty's own default of two per core was no faster and up to 10% slower in our measurements.
     * <p/>
     * Each connection lives on one thread. On Linux, keep at least one thread per connection, up to the number of cores:
     * threads shared by several busy connections cut throughput by half or more. On macOS the opposite held when
     * pipelining: two connections per thread gave the most throughput, and fewer threads the least CPU per request.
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
     * Low-latency option: I/O threads poll for events without ever sleeping, so neither a submitted request nor an
     * arriving response has to wake a thread up. Every I/O thread then uses a full core even when idle, so combine it
     * with a small {@link #setIoThreads(int)} and keep spinning threads below the number of spare cores; on an
     * oversubscribed machine it is several times slower. Works with epoll (which {@link Transport#AUTO} then picks
     * over io_uring), kqueue and NIO; with {@link Transport#IO_URING}, {@link #init()} throws
     * {@link IllegalStateException}. Defaults to {@code false}, or to the {@code hotpotato.busyPollIo} system property.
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
