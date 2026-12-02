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

package com.jasondevj.hotpotato.client;

import com.jasondevj.hotpotato.logging.Logger;
import com.jasondevj.hotpotato.request.HttpRequestFuture;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http2.AbstractHttp2ConnectionHandlerBuilder;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2ConnectionAdapter;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameAdapter;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.util.AsciiString;
import io.netty.util.collection.IntObjectHashMap;
import io.netty.util.collection.IntObjectMap;
import io.netty.util.concurrent.ScheduledFuture;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One HTTP/2 connection: requests are multiplexed as streams, up to the server's limit on concurrent streams, and
 * complete in whatever order the server answers them.
 * <p/>
 * It works with the {@link HostPool} the way an HTTP/1.1 {@link PooledConnection} does (it pulls queued requests on its
 * own event loop, and requests chained from listeners on that loop go straight to it), except that it lists itself as
 * available whenever it has room for another stream, not only when idle. A request that times out or is cancelled only
 * resets its stream; the connection carries on.
 * <p/>
 * Requests the server never processed (streams it refused, or above the last one a GOAWAY acknowledged) are retried
 * whatever their method, as RFC 9113 section 8.7 allows.
 *
 * @author Jason
 */
final class Http2ClientConnection extends Http2ConnectionHandler implements HostConnection, Runnable {

    private static final Logger LOG = Logger.getLogger(Http2ClientConnection.class);

    private static final int STREAM_WINDOW = 1 << 20;
    private static final int CONNECTION_WINDOW = 16 << 20;
    // Used when the server sets no limit (RFC 9113 makes it unlimited, which is never what one wants).
    private static final int MAX_STREAMS = 1000;
    private static final int IDLE_CHECKS = 4;
    private static final AsciiString HTTPS = AsciiString.cached("https");
    private static final AsciiString HTTP = AsciiString.cached("http");

    private final HostPool pool;
    private final DefaultHttpClient client;
    private final boolean tls;
    private final IntObjectMap<Stream> exchanges = new IntObjectHashMap<>();
    // Requests handed over directly by this event loop (see acceptLocal), not written yet.
    private final ArrayDeque<ClientCall> unsent = new ArrayDeque<>();
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final AtomicBoolean listed = new AtomicBoolean();
    private final Runnable timeoutCheckTask = this::checkTimeouts;
    private final Runnable idleCheckTask = this::checkIdle;
    private volatile boolean closed;

    private ChannelHandlerContext ctx;
    private EventLoop loop;
    private boolean ready;
    private boolean reading;
    // No new streams: the server sent GOAWAY or the stream ids ran out.
    private boolean goingAway;
    private int goAwayLastStreamId = Integer.MAX_VALUE;
    private ScheduledFuture<?> timeoutCheck;
    private ScheduledFuture<?> idleCheck;
    private int activity;
    private int activityAtLastCheck;
    private int quietChecks;

    private Http2ClientConnection(Http2ConnectionDecoder decoder, Http2ConnectionEncoder encoder,
                                  Http2Settings initialSettings, HostPool pool, DefaultHttpClient client,
                                  boolean tls) {
        super(decoder, encoder, initialSettings);
        this.pool = pool;
        this.client = client;
        this.tls = tls;
        decoder.frameListener(new FrameListener());
        this.connection().addListener(new Http2ConnectionAdapter() {
            @Override
            public void onGoAwayReceived(int lastStreamId, long errorCode, ByteBuf debugData) {
                Http2ClientConnection.this.onGoAway(lastStreamId);
            }

            @Override
            public void onStreamClosed(Http2Stream stream) {
                Http2ClientConnection.this.onStreamClosed(stream.id());
            }
        });
    }

    static Http2ClientConnection create(HostPool pool, DefaultHttpClient client, boolean tls) {
        return new Builder(pool, client, tls).build();
    }

    // HostConnection -------------------------------------------------------------------------------------------------

    @Override
    public boolean wake() {
        if (this.closed) {
            return false;
        }
        if (this.drainScheduled.compareAndSet(false, true)) {
            try {
                this.loop.execute(this);
            } catch (RejectedExecutionException e) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void unlistIdle() {
        this.listed.set(false);
    }

    @Override
    public boolean acceptLocal(ClientCall request) {
        if (!this.ready || this.closed || this.goingAway ||
            (this.exchanges.size() + this.unsent.size() >= this.capacity())) {
            return false;
        }
        this.unsent.add(request);
        if (!this.reading && this.drainScheduled.compareAndSet(false, true)) {
            this.loop.execute(this);
        }
        return true;
    }

    @Override
    public boolean isUsableFromCurrentThread() {
        return this.ready && !this.closed && !this.goingAway && (this.loop != null) && this.loop.inEventLoop();
    }

    @Override
    public HostPool pool() {
        return this.pool;
    }

    @Override
    public void close() {
        if (this.ctx != null) {
            this.ctx.channel().close();
        }
    }

    @Override
    public void run() {
        this.drainScheduled.set(false);
        this.drain(true);
    }

    // channel events -------------------------------------------------------------------------------------------------

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        this.ctx = ctx;
        this.loop = ctx.channel().eventLoop();
        super.handlerAdded(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        this.reading = true;
        IoThread io = Thread.currentThread() instanceof IoThread thread ? thread : null;
        if (io != null) {
            io.current = this;
        }
        try {
            super.channelRead(ctx, msg);
        } finally {
            if (io != null) {
                io.current = null;
            }
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        this.reading = false;
        // The handler flushes at the end of every read, so whatever this writes goes out with it.
        this.drain(false);
        super.channelReadComplete(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        this.closed = true;
        cancel(this.timeoutCheck);
        this.timeoutCheck = null;
        cancel(this.idleCheck);
        this.idleCheck = null;
        if (this.listed.getAndSet(false)) {
            this.pool.idle.remove(this);
        }

        List<ClientCall> unanswered = new ArrayList<>(this.exchanges.size());
        List<ClientCall> unprocessed = new ArrayList<>(this.unsent);
        for (IntObjectMap.PrimitiveEntry<Stream> entry : this.exchanges.entries()) {
            Stream stream = entry.value();
            stream.receiver.release();
            if ((entry.key() <= this.goAwayLastStreamId) || stream.call.isDone()) {
                unanswered.add(stream.call);
            } else if (stream.call.attempts() <= this.client.getMaxRequestRetries()) {
                unprocessed.add(stream.call);
            } else {
                stream.call.fail(HttpRequestFuture.CONNECTION_LOST);
            }
        }
        this.exchanges.clear();
        this.unsent.clear();
        super.channelInactive(ctx);

        if (!this.ready) {
            this.pool.connectFailed();
            return;
        }
        if (Thread.currentThread() instanceof IoThread io) {
            io.unregister(this.pool, this);
        }
        this.pool.connectionClosed(this, unanswered, unprocessed);
    }

    @Override
    protected void onStreamError(ChannelHandlerContext ctx, boolean outbound, Throwable cause,
                                 Http2Exception.StreamException http2Ex) {
        super.onStreamError(ctx, outbound, cause, http2Ex);
        Stream stream = this.exchanges.remove(http2Ex.streamId());
        if (stream == null) {
            return;
        }
        if (outbound && (http2Ex.error() == Http2Error.REFUSED_STREAM)) {
            // We exceeded a limit the server lowered meanwhile: nothing reached it.
            stream.receiver.release();
            this.retry(stream.call);
        } else {
            stream.drop(cause);
        }
    }

    // sending --------------------------------------------------------------------------------------------------------

    private int capacity() {
        return Math.min(this.connection().local().maxActiveStreams(), MAX_STREAMS);
    }

    private void becomeReady() {
        if (this.ready || this.closed) {
            return;
        }
        this.ready = true;
        if (!this.pool.connectionReady(this)) {
            this.goingAway = true;
            this.ctx.close();
            return;
        }
        try {
            this.connection().local().flowController()
                .incrementWindowSize(this.connection().connectionStream(), CONNECTION_WINDOW - STREAM_WINDOW);
        } catch (Http2Exception e) {
            LOG.debug("Could not enlarge the connection window of {}:{}.", e, this.pool.host, this.pool.port);
        }
        if (Thread.currentThread() instanceof IoThread io) {
            io.register(this.pool, this);
        }
        this.scheduleIdleCheck();
        this.drain(true);
    }

    private void drain(boolean flush) {
        if (!this.ready || this.closed || this.goingAway) {
            return;
        }
        int capacity = this.capacity();
        boolean wrote = false;
        while (this.exchanges.size() < capacity) {
            ClientCall request = this.unsent.poll();
            if (request == null) {
                request = this.pool.pending.poll();
            }
            if (request == null) {
                break;
            }
            if (request.isDone()) {
                request.released();
                continue;
            }
            if (!this.write(request)) {
                break;
            }
            wrote = true;
        }
        if (wrote && flush) {
            this.flush(this.ctx);
        }
        if (!this.goingAway && (this.exchanges.size() + this.unsent.size() < capacity)) {
            this.listAvailable();
        }
    }

    private void listAvailable() {
        if (this.listed.compareAndSet(false, true)) {
            this.pool.idle.push(this);
        }
        // Closes the window where a request was queued after our last poll but saw no available connection.
        if (!this.pool.pending.isEmpty()) {
            this.wake();
        }
    }

    /**
     * @return {@code false} if no stream can be opened any more; the request is handed back to the pool.
     */
    private boolean write(ClientCall request) {
        HttpRequest message = request.request();
        Http2Headers headers;
        try {
            headers = this.headersOf(message);
        } catch (Exception e) {
            request.fail(e);
            return true;
        }

        int streamId = this.connection().local().incrementAndGetNextStreamId();
        if (streamId < 0) {
            // Stream ids are exhausted: finish what is in flight and let a new connection take over.
            this.pool.pending.offerFirst(request);
            this.startGoingAway();
            return false;
        }

        ByteBuf content = null;
        HttpHeaders trailers = null;
        if (message instanceof FullHttpRequest full) {
            if (full.content().isReadable()) {
                content = full.content();
            }
            if (!full.trailingHeaders().isEmpty()) {
                trailers = full.trailingHeaders();
            }
        }

        this.exchanges.put(streamId, new Stream(request, new ResponseReceiver(this.client, this.ctx.alloc())));
        request.markWritten(System.nanoTime());
        this.activity++;
        if ((request.timeoutNanos() > 0) && (this.timeoutCheck == null)) {
            this.scheduleTimeoutCheck();
        }

        Http2ConnectionEncoder encoder = this.encoder();
        encoder.writeHeaders(this.ctx, streamId, headers, 0, (content == null) && (trailers == null),
                             this.ctx.newPromise());
        if (content != null) {
            encoder.writeData(this.ctx, streamId, content.retainedDuplicate(), 0, trailers == null,
                              this.ctx.newPromise());
        }
        if (trailers != null) {
            Http2Headers trailerBlock = new DefaultHttp2Headers();
            HttpConversionUtil.toHttp2Headers(trailers, trailerBlock);
            encoder.writeHeaders(this.ctx, streamId, trailerBlock, 0, true, this.ctx.newPromise());
        }
        return true;
    }

    /**
     * The request's header block: pseudo-headers from the request line (scheme from the connection, authority from
     * the Host header or the connection's host:port), then its headers minus the connection-specific ones HTTP/2
     * forbids.
     */
    private Http2Headers headersOf(HttpRequest request) {
        HttpHeaders in = request.headers();
        Http2Headers out = new DefaultHttp2Headers(true, in.size() + 4);
        out.method(request.method().asciiName());
        out.scheme(this.tls ? HTTPS : HTTP);

        String uri = request.uri();
        String authority = in.get(HttpHeaderNames.HOST);
        if (uri.isEmpty()) {
            out.path("/");
        } else if ((uri.charAt(0) == '/') || "*".equals(uri)) {
            out.path(uri);
        } else {
            URI absolute = URI.create(uri);
            String path = absolute.getRawPath();
            String query = absolute.getRawQuery();
            out.path(((path == null) || path.isEmpty() ? "/" : path) + (query == null ? "" : '?' + query));
            if ((authority == null) || authority.isEmpty()) {
                authority = absolute.getRawAuthority();
            }
        }
        if ((authority == null) || authority.isEmpty()) {
            authority = this.defaultAuthority();
        }
        out.authority(authority);
        HttpConversionUtil.toHttp2Headers(in, out);
        return out;
    }

    private String defaultAuthority() {
        String host = this.pool.host.indexOf(':') >= 0 ? '[' + this.pool.host + ']' : this.pool.host;
        int defaultPort = this.tls ? 443 : 80;
        return this.pool.port == defaultPort ? host : host + ':' + this.pool.port;
    }

    // receiving ------------------------------------------------------------------------------------------------------

    private void onHeaders(int streamId, Http2Headers headers, boolean endOfStream) {
        Stream stream = this.exchanges.get(streamId);
        if (stream == null) {
            return;
        }
        try {
            if (!stream.headersReceived) {
                HttpResponseStatus status = HttpResponseStatus.parseLine(headers.status());
                if ((status.codeClass() == HttpStatusClass.INFORMATIONAL) && !endOfStream) {
                    return;
                }
                stream.headersReceived = true;
                stream.receiver.begin(stream.call, new Http2Response(status, headers));
            }
            if (endOfStream) {
                this.complete(streamId, stream, Unpooled.EMPTY_BUFFER);
            }
        } catch (Exception e) {
            this.failStream(streamId, stream, e);
        }
    }

    private int onData(int streamId, ByteBuf data, int padding, boolean endOfStream) {
        int processed = data.readableBytes() + padding;
        Stream stream = this.exchanges.get(streamId);
        if ((stream == null) || !stream.headersReceived) {
            return processed;
        }
        try {
            if (endOfStream) {
                this.complete(streamId, stream, data);
            } else {
                stream.receiver.body(data, data.readerIndex(), data.readableBytes());
            }
        } catch (Exception e) {
            this.failStream(streamId, stream, e);
        }
        return processed;
    }

    private void complete(int streamId, Stream stream, ByteBuf lastContent) throws Exception {
        stream.receiver.finish(lastContent, lastContent.readerIndex(), lastContent.readableBytes());
        this.exchanges.remove(streamId);
        this.activity++;
        stream.receiver.complete();
        this.closeIfDone();
    }

    private void onReset(int streamId, long errorCode) {
        Stream stream = this.exchanges.remove(streamId);
        if (stream == null) {
            return;
        }
        if (errorCode == Http2Error.REFUSED_STREAM.code()) {
            stream.receiver.release();
            this.retry(stream.call);
        } else {
            Http2Error error = Http2Error.valueOf(errorCode);
            stream.drop(Http2Exception.streamError(
                    streamId, error != null ? error : Http2Error.INTERNAL_ERROR,
                    "Stream %d reset by the server: %s", streamId, error != null ? error : errorCode));
        }
        this.closeIfDone();
    }

    private void onGoAway(int lastStreamId) {
        this.goAwayLastStreamId = lastStreamId;
        this.startGoingAway();
    }

    /**
     * Streams closed by Netty rather than by a response, a reset or an error we saw: those above the last stream a
     * GOAWAY acknowledged were never processed and are retried. The rest are left to channelInactive.
     */
    private void onStreamClosed(int streamId) {
        if (streamId <= this.goAwayLastStreamId) {
            return;
        }
        Stream stream = this.exchanges.remove(streamId);
        if (stream != null) {
            stream.receiver.release();
            this.retry(stream.call);
            this.closeIfDone();
        }
    }

    private void retry(ClientCall request) {
        if (request.isDone()) {
            request.released();
            return;
        }
        if (request.attempts() > this.client.getMaxRequestRetries()) {
            request.fail(HttpRequestFuture.CONNECTION_LOST);
            return;
        }
        this.pool.pending.offerFirst(request);
        this.pool.dispatch();
    }

    private void failStream(int streamId, Stream stream, Exception cause) {
        LOG.debug("Resetting stream {} to {}:{} after a failure.", cause, streamId, this.pool.host, this.pool.port);
        this.exchanges.remove(streamId);
        stream.drop(cause);
        this.resetStream(this.ctx, streamId, Http2Error.CANCEL.code(), this.ctx.newPromise());
        this.closeIfDone();
    }

    private void startGoingAway() {
        this.goingAway = true;
        if (this.listed.getAndSet(false)) {
            this.pool.idle.remove(this);
        }
        this.closeIfDone();
    }

    private void closeIfDone() {
        if (this.goingAway && this.exchanges.isEmpty()) {
            this.ctx.close();
        }
    }

    // timeouts -------------------------------------------------------------------------------------------------------

    private void scheduleTimeoutCheck() {
        this.timeoutCheck = this.loop.schedule(this.timeoutCheckTask, this.client.getTimeoutResolutionMillis(),
                                               TimeUnit.MILLISECONDS);
    }

    /**
     * Expired and cancelled requests only cost their stream: it is reset and the connection carries on.
     */
    private void checkTimeouts() {
        this.timeoutCheck = null;
        if (this.closed || this.exchanges.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        List<Integer> abandoned = null;
        for (IntObjectMap.PrimitiveEntry<Stream> entry : this.exchanges.entries()) {
            ClientCall call = entry.value().call;
            if (call.isDone() || ((call.timeoutNanos() > 0) && (now - call.deadlineNanos() >= 0))) {
                if (abandoned == null) {
                    abandoned = new ArrayList<>();
                }
                abandoned.add(entry.key());
            }
        }
        if (abandoned != null) {
            for (int streamId : abandoned) {
                // Dropped before its owner hears about it: an exchange may be sent again from its callback.
                this.exchanges.remove(streamId).drop(HttpRequestFuture.TIMED_OUT);
                this.resetStream(this.ctx, streamId, Http2Error.CANCEL.code(), this.ctx.newPromise());
            }
            this.flush(this.ctx);
            this.closeIfDone();
        }
        if (!this.exchanges.isEmpty() && !this.closed) {
            this.scheduleTimeoutCheck();
        }
    }

    private void scheduleIdleCheck() {
        long timeout = this.client.getIdleConnectionTimeoutInMillis();
        if ((timeout > 0) && !this.closed) {
            this.idleCheck = this.loop.schedule(this.idleCheckTask, Math.max(1, timeout / IDLE_CHECKS),
                                                TimeUnit.MILLISECONDS);
        }
    }

    private void checkIdle() {
        this.idleCheck = null;
        if (this.closed || this.goingAway) {
            return;
        }
        boolean idle = this.exchanges.isEmpty() && this.unsent.isEmpty() && (this.activity == this.activityAtLastCheck);
        this.activityAtLastCheck = this.activity;
        if (!idle) {
            this.quietChecks = 0;
        } else if (++this.quietChecks >= IDLE_CHECKS) {
            LOG.debug("Closing HTTP/2 connection to {}:{}, idle.", this.pool.host, this.pool.port);
            this.closed = true;
            this.goingAway = true;
            this.ctx.close();
            return;
        }
        this.scheduleIdleCheck();
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    // helpers --------------------------------------------------------------------------------------------------------

    private static final class Stream {

        final ClientCall call;
        final ResponseReceiver receiver;
        boolean headersReceived;

        Stream(ClientCall call, ResponseReceiver receiver) {
            this.call = call;
            this.receiver = receiver;
        }

        /**
         * The connection dropped the stream: its call learns how it ended.
         *
         * @param cause why it failed, or {@code null} if it finished on its own (failed or completed while held).
         */
        void drop(Throwable cause) {
            HttpResponse response = this.receiver.response();
            this.receiver.release();
            if (this.call.isDone()) {
                this.call.released();
            } else if (cause != null) {
                this.call.fail(response, cause);
            }
        }
    }

    private final class FrameListener extends Http2FrameAdapter {

        @Override
        public void onSettingsRead(ChannelHandlerContext ctx, Http2Settings settings) {
            Http2ClientConnection.this.becomeReady();
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding,
                                  boolean endOfStream) {
            Http2ClientConnection.this.onHeaders(streamId, headers, endOfStream);
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int streamDependency,
                                  short weight, boolean exclusive, int padding, boolean endOfStream) {
            Http2ClientConnection.this.onHeaders(streamId, headers, endOfStream);
        }

        @Override
        public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding,
                              boolean endOfStream) {
            return Http2ClientConnection.this.onData(streamId, data, padding, endOfStream);
        }

        @Override
        public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode) {
            Http2ClientConnection.this.onReset(streamId, errorCode);
        }
    }

    private static final class Builder
            extends AbstractHttp2ConnectionHandlerBuilder<Http2ClientConnection, Builder> {

        private final HostPool pool;
        private final DefaultHttpClient client;
        private final boolean tls;

        Builder(HostPool pool, DefaultHttpClient client, boolean tls) {
            this.pool = pool;
            this.client = client;
            this.tls = tls;
            this.server(false);
            this.initialSettings(new Http2Settings().pushEnabled(false).initialWindowSize(STREAM_WINDOW));
            this.frameListener(new Http2FrameAdapter());
        }

        @Override
        protected Http2ClientConnection build() {
            return super.build();
        }

        @Override
        protected Http2ClientConnection build(Http2ConnectionDecoder decoder, Http2ConnectionEncoder encoder,
                                              Http2Settings initialSettings) {
            return new Http2ClientConnection(decoder, encoder, initialSettings, this.pool, this.client, this.tls);
        }
    }
}
