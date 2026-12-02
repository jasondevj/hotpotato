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
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;

/**
 * A request submitted with {@code execute()}, from the moment it is queued until the client is done with it. It is
 * also the future handed back to the caller, so a request costs one object rather than two.
 * <p/>
 * Everything a connection needs on its hot path (keep-alive, idempotency) is resolved here, on the submitting thread.
 * A future may be completed while a connection still holds it: nobody can submit it again.
 *
 * @author Jason
 */
final class PendingRequest extends DefaultHttpRequestFuture<Object> implements ClientCall {

    private final HttpRequest request;
    private final HttpResponseProcessor<Object> processor;
    private final long timeoutNanos;
    private final boolean keepAlive;
    private final boolean idempotent;
    // Null when the client doesn't limit unfinished requests.
    private final RequestLimiter limiter;

    // Only touched by the event loop of the connection currently holding the request.
    private long deadlineNanos;
    private int attempts;

    @SuppressWarnings({"unchecked"})
    PendingRequest(HttpRequest request, HttpResponseProcessor<?> processor, int timeoutMillis, long spinNanos,
                   RequestLimiter limiter) {
        super(true, spinNanos);
        this.request = request;
        this.processor = (HttpResponseProcessor<Object>) processor;
        this.timeoutNanos = timeoutMillis > 0 ? timeoutMillis * 1_000_000L : 0;
        this.limiter = limiter;
        this.keepAlive = isKeepAlive(request);
        HttpMethod method = request.method();
        this.idempotent = !(HttpMethod.POST.equals(method) || HttpMethod.PATCH.equals(method) ||
                            HttpMethod.CONNECT.equals(method));
    }

    /**
     * Releases the request's slot in the client's queue limit before anyone can see the request complete: a caller
     * that awaits a future and immediately submits again must find the slot free.
     */
    @Override
    protected void onCompletion() {
        if (this.limiter != null) {
            this.limiter.release();
        }
    }

    // ClientCall -----------------------------------------------------------------------------------------------------

    @Override
    public HttpRequest request() {
        return this.request;
    }

    @Override
    public long timeoutNanos() {
        return this.timeoutNanos;
    }

    @Override
    public boolean keepAlive() {
        return this.keepAlive;
    }

    @Override
    public boolean idempotent() {
        return this.idempotent;
    }

    @Override
    public int attempts() {
        return this.attempts;
    }

    @Override
    public long deadlineNanos() {
        return this.deadlineNanos;
    }

    @Override
    public void markWritten(long nanoTime) {
        this.attempts++;
        this.markExecutionStart(nanoTime);
        if (this.timeoutNanos > 0) {
            this.deadlineNanos = nanoTime + this.timeoutNanos;
        }
    }

    @Override
    public boolean fail(HttpResponse response, Throwable cause) {
        return this.setFailure(response, cause);
    }

    @Override
    public boolean markFailed(HttpResponse response, Throwable cause) {
        return this.setFailure(response, cause);
    }

    @Override
    public void released() {
    }

    @Override
    public boolean keepsResponse() {
        return true;
    }

    @Override
    public boolean head(HttpResponse response) throws Exception {
        if (this.processor.willProcessResponse(response)) {
            return true;
        }
        this.setSuccess(this.processor.getProcessedResponse(), response);
        return false;
    }

    @Override
    public void body(ByteBuf buffer, int index, int length) throws Exception {
        this.processor.addData(view(buffer, index, length));
    }

    @Override
    public void lastBody(ByteBuf buffer, int index, int length) throws Exception {
        this.processor.addLastData(view(buffer, index, length));
    }

    @Override
    public void succeed(HttpResponse response) {
        Object result;
        try {
            result = this.processor.getProcessedResponse();
        } catch (Exception e) {
            this.setFailure(response, e);
            return;
        }
        this.setSuccess(result, response);
    }

    /**
     * Processors get a buffer whose readable bytes are the piece: the buffer itself when it is exactly that, a slice
     * otherwise.
     */
    private static ByteBuf view(ByteBuf buffer, int index, int length) {
        if ((index == buffer.readerIndex()) && (length == buffer.readableBytes())) {
            return buffer;
        }
        return buffer.slice(index, length);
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
}
