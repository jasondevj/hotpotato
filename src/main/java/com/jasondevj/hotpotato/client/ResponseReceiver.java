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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.TooLongHttpContentException;

/**
 * Hands one response to its call: decompression ({@link DefaultHttpClient#setAutoInflate}), aggregation
 * ({@link DefaultHttpClient#setAggregateResponseChunks}) and the call's callbacks. Code of the call's owner that throws
 * fails that call, not the connection. Used by both connection types: HTTP/1.1 connections reuse one for every
 * response, HTTP/2 connections have one per stream.
 *
 * @author Jason
 */
final class ResponseReceiver {

    static final int MAX_AGGREGATED_RESPONSE_BYTES = 1048576;

    private final DefaultHttpClient client;
    private final ByteBufAllocator alloc;

    private ClientCall call;
    private HttpResponse response;
    private boolean discarding;
    private ContentInflater inflater;
    private ByteBuf aggregated;

    ResponseReceiver(DefaultHttpClient client, ByteBufAllocator alloc) {
        this.client = client;
        this.alloc = alloc;
    }

    /**
     * @return whether the body should be passed to {@link #body} and {@link #finish}.
     */
    boolean begin(ClientCall call, HttpResponse response) {
        this.call = call;
        this.response = response;
        this.discarding = false;
        if (call.isDone()) {
            this.discarding = true;
            return false;
        }

        if (this.client.isAutoInflate()) {
            this.inflater = ContentInflater.forResponse(response);
        }
        if (this.client.isAggregateResponseChunks()) {
            // The call sees the response once the whole body is in, as with Netty's HttpObjectAggregator.
            if (HttpUtil.getContentLength(response, -1L) > MAX_AGGREGATED_RESPONSE_BYTES) {
                throw tooLarge(response);
            }
            this.aggregated = this.alloc.buffer();
            return true;
        }
        return this.accept();
    }

    void body(ByteBuf buffer, int index, int length) throws Exception {
        if (this.discarding) {
            return;
        }
        if (this.inflater != null) {
            this.inflater.inflate(buffer, index, length, this);
        } else {
            this.deliver(buffer, index, length);
        }
    }

    /**
     * Hands over the last piece of the body. The call is completed separately, by {@link #complete()}, once the
     * connection has dropped it.
     */
    void finish(ByteBuf buffer, int index, int length) throws Exception {
        try {
            if (this.discarding) {
                return;
            }
            ByteBuf last = buffer;
            int lastIndex = index;
            int lastLength = length;
            if (this.inflater != null) {
                this.inflater.inflate(buffer, index, length, this);
                this.inflater.finish(this);
                last = Unpooled.EMPTY_BUFFER;
                lastIndex = 0;
                lastLength = 0;
            }
            if (this.aggregated != null) {
                this.deliver(last, lastIndex, lastLength);
                HttpUtil.setTransferEncodingChunked(this.response, false);
                if (!HttpUtil.isContentLengthSet(this.response)) {
                    this.response.headers().set(HttpHeaderNames.CONTENT_LENGTH,
                                                String.valueOf(this.aggregated.readableBytes()));
                }
                if (this.accept()) {
                    this.lastBody(this.aggregated, this.aggregated.readerIndex(), this.aggregated.readableBytes());
                }
            } else {
                this.lastBody(last, lastIndex, lastLength);
            }
        } finally {
            this.releaseBodyState();
        }
    }

    /**
     * Completes the call with the response, unless it already finished (failed, or a processor declined the body); the
     * connection has dropped it by now.
     */
    void complete() {
        ClientCall completed = this.call;
        HttpResponse received = this.response;
        this.call = null;
        this.response = null;
        if (completed.isDone()) {
            completed.released();
        } else {
            completed.succeed(received);
        }
    }

    /**
     * Fails the call whose response this receiver has started on, if any; the connection still holds it.
     *
     * @return whether there was such a call.
     */
    boolean failHeld(Throwable cause) {
        ClientCall failed = this.call;
        HttpResponse received = this.response;
        this.release();
        if (failed == null) {
            return false;
        }
        failed.markFailed(received, cause);
        return true;
    }

    HttpResponse response() {
        return this.response;
    }

    void release() {
        this.releaseBodyState();
        this.call = null;
        this.response = null;
    }

    /**
     * Hands decoded body bytes to the aggregation buffer or the call. Also called by the inflater.
     */
    void deliver(ByteBuf buffer, int index, int length) {
        if (this.discarding) {
            return;
        }
        if (this.aggregated != null) {
            if (this.aggregated.readableBytes() + length > MAX_AGGREGATED_RESPONSE_BYTES) {
                throw tooLarge(this.response);
            }
            this.aggregated.writeBytes(buffer, index, length);
            return;
        }
        try {
            this.call.body(buffer, index, length);
        } catch (Exception e) {
            this.call.markFailed(this.response, e);
            this.discarding = true;
        }
    }

    /**
     * Asks the call whether it wants the body.
     */
    private boolean accept() {
        try {
            if (this.call.head(this.response)) {
                return true;
            }
        } catch (Exception e) {
            this.call.markFailed(this.response, e);
        }
        this.discarding = true;
        return false;
    }

    private void lastBody(ByteBuf buffer, int index, int length) {
        try {
            this.call.lastBody(buffer, index, length);
        } catch (Exception e) {
            this.call.markFailed(this.response, e);
            this.discarding = true;
        }
    }

    private void releaseBodyState() {
        if (this.inflater != null) {
            this.inflater.release();
            this.inflater = null;
        }
        if (this.aggregated != null) {
            this.aggregated.release();
            this.aggregated = null;
        }
    }

    private static TooLongHttpContentException tooLarge(HttpResponse response) {
        return new TooLongHttpContentException("Response entity too large: " + response);
    }
}
