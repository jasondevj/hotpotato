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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One HTTP/1.1 connection. Every field except the two wake-up flags and {@link #closed} is confined to the channel's
 * event loop, so request bookkeeping needs no locks.
 * <p/>
 * With a capacity of 1 this is a plain keep-alive connection; with a larger capacity it pipelines up to that many
 * requests. Responses are matched to requests in write order.
 * <p/>
 * The connection is the only handler after TLS: it encodes requests itself ({@link RequestEncoder}) and parses
 * responses straight out of the inbound buffers ({@link ResponseParser}), so there are no HTTP message objects in
 * between, and with them none of the per-message pipeline hops and allocations.
 *
 * @author Jason
 */
final class PooledConnection extends ChannelInboundHandlerAdapter
        implements HostConnection, Runnable, ResponseParser.Listener {

    private static final Logger LOG = Logger.getLogger(PooledConnection.class);
    // An idle connection is closed after this many consecutive checks found it idle, spread over the idle timeout.
    private static final int IDLE_CHECKS = 4;

    private final HostPool pool;
    private final DefaultHttpClient client;
    // Usable once the TLS handshake completes rather than as soon as the channel is active.
    private final boolean awaitHandshake;
    private final int capacity;
    private final ArrayDeque<ClientCall> inFlight;
    // Requests handed over directly by this event loop (see acceptLocal), not written yet.
    private final ArrayDeque<ClientCall> unsent = new ArrayDeque<>();
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final AtomicBoolean listedIdle = new AtomicBoolean();
    private final ResponseParser parser;
    private final RequestEncoder encoder = new RequestEncoder();
    private final Runnable timeoutCheckTask = this::checkTimeouts;
    private final Runnable idleCheckTask = this::checkIdle;
    private volatile boolean closed;

    private ChannelHandlerContext ctx;
    private EventLoop loop;
    private ResponseReceiver receiver;
    private boolean ready;
    private boolean reading;
    private boolean willClose;
    // Between a response's head and its end.
    private boolean receiving;
    // A non-idempotent request is in flight and nothing may be pipelined behind it.
    private boolean exclusive;
    private ScheduledFuture<?> timeoutCheck;

    private long idleTimeoutMillis;
    private ScheduledFuture<?> idleCheck;
    // Requests written plus responses completed: unchanged between two idle checks means nothing happened.
    private int activity;
    private int activityAtLastCheck;
    private int quietChecks;
    private boolean keepAliveHeaderSeen;

    PooledConnection(HostPool pool, DefaultHttpClient client, boolean awaitHandshake, int capacity) {
        this.pool = pool;
        this.client = client;
        this.awaitHandshake = awaitHandshake;
        this.capacity = capacity;
        this.inFlight = new ArrayDeque<>(Math.min(capacity, 64));
        this.parser = new ResponseParser(this, DefaultHttpClient.MAX_INITIAL_LINE_LENGTH,
                                         DefaultHttpClient.MAX_HEADER_SIZE, client.getRequestChunkSize());
        this.idleTimeoutMillis = client.getIdleConnectionTimeoutInMillis();
    }

    // cross-thread entry points --------------------------------------------------------------------------------------

    /**
     * Ask the connection to pull pending requests. Wake-ups are coalesced: at most one drain task is queued at a time.
     *
     * @return {@code false} if the connection is closed and the caller should try another one.
     */
    @Override
    public boolean wake() {
        if (this.closed) {
            return false;
        }
        if (this.drainScheduled.compareAndSet(false, true)) {
            try {
                this.loop.execute(this);
            } catch (RejectedExecutionException e) {
                // Event loop is shutting down with the client; terminate() fails whatever is left queued.
                return false;
            }
        }
        return true;
    }

    @Override
    public void unlistIdle() {
        this.listedIdle.set(false);
    }

    /**
     * Takes a request submitted from this connection's own event loop, bypassing the host queue. Written at the end of
     * the current read batch, or by a drain task queued on this loop (no wake-up needed: we are on it).
     *
     * @return {@code false} if the connection can't take it right now; the caller then uses the host queue.
     */
    @Override
    public boolean acceptLocal(ClientCall request) {
        // The response being received frees its slot before anything here is written: a processor that declines the
        // body completes its request at the head, and a listener chaining from there must not find the connection full.
        int taken = this.inFlight.size() + this.unsent.size() - (this.receiving ? 1 : 0);
        if (!this.ready || this.closed || this.willClose || this.exclusive || (taken >= this.capacity) ||
            (!request.idempotent() && (this.capacity > 1) && !this.client.isAllowNonIdempotentPipelining())) {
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
        return this.ready && !this.closed && !this.willClose && (this.loop != null) && this.loop.inEventLoop();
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
        this.drain();
    }

    // ChannelInboundHandler ------------------------------------------------------------------------------------------

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        this.loop = ctx.channel().eventLoop();
        this.receiver = new ResponseReceiver(this.client, ctx.alloc());
        if (!this.awaitHandshake && ctx.channel().isActive()) {
            // Added after protocol negotiation: the connection is already up.
            this.becomeReady();
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        if (!this.awaitHandshake) {
            this.becomeReady();
        }
        ctx.fireChannelActive();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (event instanceof SslHandshakeCompletionEvent handshake) {
            if (handshake.isSuccess()) {
                this.becomeReady();
            } else {
                LOG.debug("TLS handshake with {}:{} failed.", handshake.cause(), this.pool.host, this.pool.port);
                ctx.close();
            }
        }
        ctx.fireUserEventTriggered(event);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        this.closed = true;
        cancel(this.timeoutCheck);
        this.timeoutCheck = null;
        cancel(this.idleCheck);
        this.idleCheck = null;
        if (this.listedIdle.getAndSet(false)) {
            this.pool.idle.remove(this);
        }

        if (!this.ready) {
            // Never got to carry a request (refused TLS, closed straight away): same as failing to connect.
            this.releaseBuffers();
            this.pool.connectFailed();
            return;
        }

        try {
            // A body delimited by the end of the connection is complete now.
            this.parser.endOfInput();
        } catch (Exception e) {
            this.failCurrent(e);
        }
        this.releaseBuffers();

        if (Thread.currentThread() instanceof IoThread io) {
            io.unregister(this.pool, this);
        }
        List<ClientCall> unanswered = new ArrayList<>(this.inFlight);
        List<ClientCall> neverSent = new ArrayList<>(this.unsent);
        this.inFlight.clear();
        this.unsent.clear();
        this.pool.connectionClosed(this, unanswered, neverSent);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("Closing connection to {}:{} after exception.", cause, this.pool.host, this.pool.port);
        // I/O errors (reset, broken pipe) just mean the connection is gone and its requests get retried. Anything
        // else (a TLS record that isn't one, say) fails the request being answered instead of retrying it.
        if (!(cause instanceof IOException)) {
            this.failCurrent(cause);
        }
        this.parser.discardFurtherInput();
        this.willClose = true;
        ctx.close();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof ByteBuf data)) {
            ReferenceCountUtil.release(msg);
            return;
        }
        this.reading = true;
        IoThread io = Thread.currentThread() instanceof IoThread thread ? thread : null;
        if (io != null) {
            io.current = this;
        }
        try {
            this.parser.feed(data, ctx.alloc());
        } catch (Exception e) {
            this.protocolError(e);
        } finally {
            if (io != null) {
                io.current = null;
            }
            data.release();
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        // Pull more work once per read batch, so pipelined requests freed by several responses go out in one flush.
        this.reading = false;
        this.drain();
        ctx.fireChannelReadComplete();
    }

    // event-loop internals -------------------------------------------------------------------------------------------

    private void becomeReady() {
        if (this.ready || this.closed) {
            return;
        }
        this.ready = true;
        if (!this.pool.connectionReady(this)) {
            this.willClose = true;
            this.ctx.close();
            return;
        }
        if (Thread.currentThread() instanceof IoThread io) {
            io.register(this.pool, this);
        }
        this.scheduleIdleCheck();
        this.drain();
    }

    private void drain() {
        if (!this.ready || this.closed || this.willClose || this.exclusive) {
            return;
        }

        boolean wrote = false;
        boolean handedBack = false;
        while (this.inFlight.size() < this.capacity) {
            ClientCall request = this.unsent.poll();
            if (request == null) {
                request = this.pool.pending.poll();
            }
            if (request == null) {
                break;
            }
            if (request.isDone()) {
                // Cancelled while queued.
                request.released();
                continue;
            }
            if (!request.idempotent() && (this.capacity > 1) && !this.client.isAllowNonIdempotentPipelining()) {
                if (!this.inFlight.isEmpty()) {
                    // Must go out alone: hand it back and take it once this connection has drained.
                    this.pool.pending.offerFirst(request);
                    handedBack = true;
                    break;
                }
                this.exclusive = true;
            }

            if (!this.write(request)) {
                break;
            }
            wrote = true;
            if (!request.keepAlive()) {
                this.willClose = true;
                break;
            }
            if (this.exclusive) {
                break;
            }
        }

        if (wrote) {
            this.encoder.writePending(this.ctx);
            this.ctx.flush();
        }
        if (!handedBack && this.inFlight.isEmpty() && this.unsent.isEmpty() && !this.willClose && !this.exclusive) {
            this.listIdle();
        }
    }

    private void listIdle() {
        if (this.listedIdle.compareAndSet(false, true)) {
            this.pool.idle.push(this);
        }
        // Closes the window where a request was queued after our last poll but saw no idle connection.
        if (!this.pool.pending.isEmpty()) {
            this.wake();
        }
    }

    /**
     * @return {@code false} if the request could not be encoded; it is failed and the connection closed, since part
     *         of it may already be in the outbound buffer.
     */
    private boolean write(ClientCall request) {
        try {
            this.encoder.encode(this.ctx, request.request());
        } catch (Exception e) {
            LOG.debug("Failed to encode request to {}:{}.", e, this.pool.host, this.pool.port);
            this.encoder.release();
            this.willClose = true;
            this.ctx.close();
            request.fail(e);
            return false;
        }
        request.markWritten(System.nanoTime());
        if ((request.timeoutNanos() > 0) && (this.timeoutCheck == null)) {
            this.scheduleTimeoutCheck();
        }
        this.inFlight.add(request);
        this.activity++;
        return true;
    }

    // ResponseParser.Listener ----------------------------------------------------------------------------------------

    @Override
    public HttpMethod pendingMethod() {
        ClientCall request = this.inFlight.peek();
        return request == null ? null : request.request().method();
    }

    @Override
    public boolean keepsHead() {
        return this.inFlight.peek().keepsResponse();
    }

    @Override
    public boolean onHead(ParsedHttpResponse response) {
        if (!this.keepAliveHeaderSeen) {
            this.applyServerKeepAliveTimeout();
        }
        this.receiving = true;
        return this.receiver.begin(this.inFlight.peek(), response);
    }

    @Override
    public void onBody(ByteBuf buffer, int index, int length) throws Exception {
        this.receiver.body(buffer, index, length);
    }

    @Override
    public void onEnd(ByteBuf buffer, int index, int length, boolean keepAlive) throws Exception {
        this.receiver.finish(buffer, index, length);

        // Bookkeeping first: a listener chaining its next request must see the capacity this response freed.
        this.receiving = false;
        this.inFlight.poll();
        this.exclusive = false;
        this.activity++;
        boolean close = !keepAlive || (this.willClose && this.inFlight.isEmpty());
        if (close) {
            this.willClose = true;
        }

        this.receiver.complete();
        if (close) {
            this.ctx.close();
        }
    }

    private void protocolError(Exception cause) {
        if (cause instanceof ResponseParser.UnsolicitedResponseException) {
            LOG.debug("Unsolicited response from {}:{}, closing connection.", this.pool.host, this.pool.port);
        } else {
            LOG.debug("Closing connection to {}:{} after an invalid response.", cause, this.pool.host,
                      this.pool.port);
            this.failCurrent(cause);
        }
        this.parser.discardFurtherInput();
        this.willClose = true;
        this.ctx.close();
    }

    /**
     * Fails the request being answered: the one whose response is in progress, or else the next one due.
     */
    private void failCurrent(Throwable cause) {
        ClientCall current = this.inFlight.peek();
        if ((this.receiver == null) || !this.receiver.failHeld(cause)) {
            if (current != null) {
                current.markFailed(null, cause);
            }
        }
    }

    private void releaseBuffers() {
        if (this.receiver != null) {
            this.receiver.release();
        }
        this.encoder.release();
        this.parser.release();
    }

    // timeouts -------------------------------------------------------------------------------------------------------

    private void scheduleTimeoutCheck() {
        this.timeoutCheck = this.loop.schedule(this.timeoutCheckTask, this.client.getTimeoutResolutionMillis(),
                                               TimeUnit.MILLISECONDS);
    }

    private void checkTimeouts() {
        this.timeoutCheck = null;
        if (this.closed || this.inFlight.isEmpty()) {
            return;
        }

        long now = System.nanoTime();
        boolean expired = false;
        for (ClientCall request : this.inFlight) {
            if ((request.timeoutNanos() > 0) && (now - request.deadlineNanos() >= 0) &&
                request.markFailed(null, HttpRequestFuture.TIMED_OUT)) {
                expired = true;
            }
        }

        if (expired) {
            // A late response would be matched to the wrong request, so the connection can't be reused; whatever
            // is still in flight behind the expired request is retried elsewhere.
            this.parser.discardFurtherInput();
            this.willClose = true;
            this.ctx.close();
        } else {
            this.scheduleTimeoutCheck();
        }
    }

    /**
     * A Keep-Alive header's timeout is how long the server keeps an idle connection open. Closing well before that
     * avoids sending a request just as the server closes the connection, which would fail it if it can't be retried.
     */
    private void applyServerKeepAliveTimeout() {
        int seconds = this.parser.keepAliveTimeoutSeconds();
        if (seconds <= 0) {
            return;
        }
        this.keepAliveHeaderSeen = true;
        long serverLimitMillis = seconds * 500L;
        if ((this.idleTimeoutMillis <= 0) || (serverLimitMillis < this.idleTimeoutMillis)) {
            this.idleTimeoutMillis = serverLimitMillis;
            cancel(this.idleCheck);
            this.quietChecks = 0;
            this.scheduleIdleCheck();
        }
    }

    private void scheduleIdleCheck() {
        if ((this.idleTimeoutMillis > 0) && !this.closed) {
            this.idleCheck = this.loop.schedule(this.idleCheckTask, Math.max(1, this.idleTimeoutMillis / IDLE_CHECKS),
                                                TimeUnit.MILLISECONDS);
        }
    }

    private void checkIdle() {
        this.idleCheck = null;
        if (this.closed || this.willClose) {
            return;
        }
        boolean idle = this.inFlight.isEmpty() && this.unsent.isEmpty() && (this.activity == this.activityAtLastCheck);
        this.activityAtLastCheck = this.activity;
        if (!idle) {
            this.quietChecks = 0;
        } else if (++this.quietChecks >= IDLE_CHECKS) {
            LOG.debug("Closing connection to {}:{}, idle for {}ms.", this.pool.host, this.pool.port,
                      this.idleTimeoutMillis);
            // Callers polling the idle list must skip it from now on.
            this.closed = true;
            this.willClose = true;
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
}
