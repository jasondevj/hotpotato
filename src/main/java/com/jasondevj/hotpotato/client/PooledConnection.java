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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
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
 *
 * @author Jason
 */
final class PooledConnection extends ChannelInboundHandlerAdapter implements Runnable {

    private static final Logger LOG = Logger.getLogger(PooledConnection.class);

    private final HostPool pool;
    private final DefaultHttpClient client;
    private final boolean tls;
    private final int capacity;
    private final ArrayDeque<PendingRequest> inFlight;
    // Requests handed over directly by this event loop (see acceptLocal), not written yet.
    private final ArrayDeque<PendingRequest> unsent = new ArrayDeque<>();
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final AtomicBoolean listedIdle = new AtomicBoolean();
    private volatile boolean closed;

    private ChannelHandlerContext ctx;
    private EventLoop loop;
    private boolean ready;
    private boolean reading;
    private boolean willClose;
    // A non-idempotent request is in flight and nothing may be pipelined behind it.
    private boolean exclusive;
    private ScheduledFuture<?> timeoutCheck;

    private HttpResponse currentResponse;
    private boolean discarding;
    private boolean informational;

    PooledConnection(HostPool pool, DefaultHttpClient client, boolean tls, int capacity) {
        this.pool = pool;
        this.client = client;
        this.tls = tls;
        this.capacity = capacity;
        this.inFlight = new ArrayDeque<>(Math.min(capacity, 64));
    }

    // cross-thread entry points --------------------------------------------------------------------------------------

    /**
     * Ask the connection to pull pending requests. Wake-ups are coalesced: at most one drain task is queued at a time.
     *
     * @return {@code false} if the connection is closed and the caller should try another one.
     */
    boolean wake() {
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

    void unlistIdle() {
        this.listedIdle.set(false);
    }

    /**
     * Takes a request submitted from this connection's own event loop, bypassing the host queue. Written at the end of
     * the current read batch, or by a drain task queued on this loop (no wake-up needed: we are on it).
     *
     * @return {@code false} if the connection can't take it right now; the caller then uses the host queue.
     */
    boolean acceptLocal(PendingRequest request) {
        if (!this.ready || this.closed || this.willClose || this.exclusive ||
            (this.inFlight.size() + this.unsent.size() >= this.capacity) ||
            (!request.idempotent && (this.capacity > 1) && !this.client.isAllowNonIdempotentPipelining())) {
            return false;
        }
        this.unsent.add(request);
        if (!this.reading && this.drainScheduled.compareAndSet(false, true)) {
            this.loop.execute(this);
        }
        return true;
    }

    boolean isUsableFromCurrentThread() {
        return this.ready && !this.closed && !this.willClose && (this.loop != null) && this.loop.inEventLoop();
    }

    void close() {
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
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        if (!this.tls) {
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
        if (this.timeoutCheck != null) {
            this.timeoutCheck.cancel(false);
            this.timeoutCheck = null;
        }

        if (!this.ready) {
            // Never got to carry a request (refused TLS, closed straight away): same as failing to connect.
            this.pool.connectFailed();
            return;
        }

        if (Thread.currentThread() instanceof IoThread io) {
            io.unregister(this.pool, this);
        }
        List<PendingRequest> unanswered = new ArrayList<>(this.inFlight);
        List<PendingRequest> neverSent = new ArrayList<>(this.unsent);
        this.inFlight.clear();
        this.unsent.clear();
        this.currentResponse = null;
        this.pool.connectionClosed(this, unanswered, neverSent);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("Closing connection to {}:{} after exception.", cause, this.pool.host, this.pool.port);
        // I/O errors (reset, broken pipe) just mean the connection is gone and its requests get retried. Anything
        // else, typically a malformed response, fails the request being answered instead of retrying it.
        if (!(cause instanceof IOException)) {
            PendingRequest current = this.inFlight.peek();
            if (current != null) {
                this.client.finished(current);
                current.setFailure(this.currentResponse, cause);
            }
        }
        this.willClose = true;
        ctx.close();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        this.reading = true;
        try {
            if (msg instanceof HttpResponse response) {
                this.onResponse(response);
            }
            if (msg instanceof HttpContent content) {
                this.onContent(content);
            }
        } finally {
            ReferenceCountUtil.release(msg);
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
        this.drain();
    }

    private void drain() {
        if (!this.ready || this.closed || this.willClose || this.exclusive) {
            return;
        }

        boolean wrote = false;
        while (this.inFlight.size() < this.capacity) {
            PendingRequest request = this.unsent.poll();
            if (request == null) {
                request = this.pool.pending.poll();
            }
            if (request == null) {
                break;
            }
            if (request.isDone()) {
                // Cancelled while queued.
                this.client.finished(request);
                continue;
            }
            if (!request.idempotent && (this.capacity > 1) && !this.client.isAllowNonIdempotentPipelining()) {
                if (!this.inFlight.isEmpty()) {
                    // Must go out alone: hand it back and take it once this connection has drained.
                    this.pool.pending.offerFirst(request);
                    if (wrote) {
                        this.ctx.flush();
                    }
                    return;
                }
                this.exclusive = true;
            }

            this.write(request);
            wrote = true;
            if (!request.keepAlive) {
                this.willClose = true;
                break;
            }
            if (this.exclusive) {
                break;
            }
        }

        if (wrote) {
            this.ctx.flush();
        }
        if (this.inFlight.isEmpty() && this.unsent.isEmpty() && !this.willClose && !this.exclusive) {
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

    private void write(PendingRequest request) {
        request.attempts++;
        request.markExecutionStart();
        if (request.timeoutNanos > 0) {
            request.deadlineNanos = System.nanoTime() + request.timeoutNanos;
            if (this.timeoutCheck == null) {
                this.scheduleTimeoutCheck();
            }
        }
        this.inFlight.add(request);

        this.ctx.write(request.nextWrite(), this.ctx.voidPromise());
        if (request.needsLastContent()) {
            this.ctx.write(LastHttpContent.EMPTY_LAST_CONTENT, this.ctx.voidPromise());
        }
    }

    private void onResponse(HttpResponse response) {
        PendingRequest request = this.inFlight.peek();
        if (request == null) {
            LOG.debug("Unsolicited response from {}:{}, closing connection.", this.pool.host, this.pool.port);
            this.ctx.close();
            return;
        }

        int code = response.status().code();
        if ((code >= 100) && (code < 200) && (code != 101)) {
            // 1xx informational responses precede the real one (RFC 9110 15.2); the decoder ends them with an empty
            // last content that must not complete the request.
            this.informational = true;
            return;
        }

        // An aggregated response's body is released after this read; the future keeps status and headers only.
        this.currentResponse = response instanceof FullHttpResponse ?
                               new DefaultHttpResponse(response.protocolVersion(), response.status(), response.headers()) :
                               response;
        this.discarding = false;
        try {
            if (!request.processor.willProcessResponse(response)) {
                this.client.finished(request);
                request.setSuccess(request.processor.getProcessedResponse(), this.currentResponse);
                this.discarding = true;
            }
        } catch (Exception e) {
            this.client.finished(request);
            request.setFailure(this.currentResponse, e);
            this.discarding = true;
        }
    }

    private void onContent(HttpContent content) {
        boolean last = content instanceof LastHttpContent;
        if (this.informational) {
            if (last) {
                this.informational = false;
            }
            return;
        }

        PendingRequest request = this.inFlight.peek();
        if ((request == null) || (this.currentResponse == null)) {
            return;
        }

        if (!this.discarding && !request.isDone()) {
            try {
                if (last) {
                    request.processor.addLastData(content.content());
                } else {
                    request.processor.addData(content.content());
                }
            } catch (Exception e) {
                this.client.finished(request);
                request.setFailure(this.currentResponse, e);
                this.discarding = true;
            }
        }

        if (last) {
            this.responseComplete(request);
        }
    }

    private void responseComplete(PendingRequest request) {
        HttpResponse response = this.currentResponse;
        boolean close = !PendingRequest.isKeepAlive(response) || (this.willClose && (this.inFlight.size() == 1));
        this.inFlight.poll();
        this.currentResponse = null;
        this.exclusive = false;
        if (close) {
            this.willClose = true;
        }

        // Bookkeeping first: a listener chaining its next request must see the capacity this response freed.
        this.client.finished(request);
        if (!this.discarding) {
            request.setSuccess(request.processor.getProcessedResponse(), response);
        }

        if (close) {
            this.ctx.close();
        }
    }

    private void scheduleTimeoutCheck() {
        this.timeoutCheck = this.loop.schedule(this::checkTimeouts, this.client.getTimeoutResolutionMillis(),
                                               TimeUnit.MILLISECONDS);
    }

    private void checkTimeouts() {
        this.timeoutCheck = null;
        if (this.closed || this.inFlight.isEmpty()) {
            return;
        }

        long now = System.nanoTime();
        boolean expired = false;
        for (PendingRequest request : this.inFlight) {
            if ((request.timeoutNanos > 0) && (now - request.deadlineNanos >= 0) && !request.isDone()) {
                this.client.finished(request);
                if (request.setFailure(HttpRequestFuture.TIMED_OUT)) {
                    expired = true;
                }
            }
        }

        if (expired) {
            // A late response would be matched to the wrong request, so the connection can't be reused; whatever
            // is still in flight behind the expired request is retried elsewhere.
            this.willClose = true;
            this.ctx.close();
        } else {
            this.scheduleTimeoutCheck();
        }
    }
}
