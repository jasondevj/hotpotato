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

import com.jasondevj.hotpotato.request.DefaultHttpRequestFuture;
import com.jasondevj.hotpotato.response.HttpResponseProcessor;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A request submitted to a {@link DefaultHttpClient}, from the moment it is queued until the client is done with it.
 * It is also the future handed back to the caller, so a request costs one object rather than two.
 * <p/>
 * Everything a connection needs on its hot path (keep-alive, idempotency) is resolved here, on the submitting thread.
 *
 * @author Jason
 */
final class PendingRequest extends DefaultHttpRequestFuture<Object> {

    private static final VarHandle FINISHED;

    static {
        try {
            FINISHED = MethodHandles.lookup().findVarHandle(PendingRequest.class, "finished", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final HttpRequest request;
    final HttpResponseProcessor<Object> processor;
    final long timeoutNanos;
    final boolean keepAlive;
    final boolean idempotent;
    final boolean hasBody;

    // Only touched by the event loop of the connection currently holding the request.
    long deadlineNanos;
    int attempts;

    private volatile int finished;

    @SuppressWarnings({"unchecked"})
    PendingRequest(HttpRequest request, HttpResponseProcessor<?> processor, int timeoutMillis, long spinNanos) {
        super(true, spinNanos);
        this.request = request;
        this.processor = (HttpResponseProcessor<Object>) processor;
        this.timeoutNanos = timeoutMillis > 0 ? timeoutMillis * 1_000_000L : 0;
        this.keepAlive = isKeepAlive(request);
        HttpMethod method = request.method();
        this.idempotent = !(HttpMethod.POST.equals(method) || HttpMethod.PATCH.equals(method) ||
                            HttpMethod.CONNECT.equals(method));
        this.hasBody = (request instanceof FullHttpRequest full) && full.content().isReadable();
    }

    /**
     * The message to hand to the channel for one write: the encoder releases what it writes and consumes the
     * content's reader index, so every write gets its own retained view and the caller's request stays untouched.
     */
    Object nextWrite() {
        if (this.request instanceof FullHttpRequest full) {
            return this.hasBody ? full.retainedDuplicate() : full.retain();
        }
        return this.request;
    }

    boolean needsLastContent() {
        return !(this.request instanceof FullHttpRequest);
    }

    /**
     * Same answer as {@link HttpUtil#isKeepAlive(HttpMessage)}, which allocates a list of header values on every call;
     * without a Connection header (the usual case) the protocol version alone decides.
     */
    static boolean isKeepAlive(HttpMessage message) {
        if (!message.headers().contains(HttpHeaderNames.CONNECTION)) {
            return message.protocolVersion().isKeepAliveDefault();
        }
        return HttpUtil.isKeepAlive(message);
    }

    /**
     * @return {@code true} the first time it is called; the client's queued-request accounting relies on it.
     */
    boolean markFinished() {
        return FINISHED.compareAndSet(this, 0, 1);
    }
}
