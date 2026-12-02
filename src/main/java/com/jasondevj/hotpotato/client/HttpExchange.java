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
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A reusable request/response exchange, for {@link DefaultHttpClient#send(String, int, HttpRequest, HttpExchange)}:
 * the allocation-free alternative to {@code execute()} and its future.
 * <p/>
 * An exchange carries one request at a time and is reused for the next one, typically sent again from
 * {@link #onComplete} so that, like a listener chaining requests, it goes straight to a connection on the same I/O
 * thread. Over HTTP/1.1 such a loop allocates nothing per request: there is no future, the response head is parsed
 * into an object the connection reuses, and body bytes are handed over in the buffer they arrived in.
 * <p/>
 * The price is that whatever the callbacks receive is only valid during the call: the response head is overwritten by
 * the next response on the connection and the buffers are recycled. Copy what you need to keep.
 * <p/>
 * Callbacks run on an I/O thread: never block in them. An exception thrown by {@link #onHead} or {@link #onBody}
 * fails the exchange; one thrown by {@link #onComplete} or {@link #onFailure} is logged.
 *
 * @author Jason
 */
public abstract class HttpExchange {

    private static final Logger LOG = Logger.getLogger(HttpExchange.class);

    final Call call = new Call();

    /**
     * The response head arrived. Only valid during the call (and, for the same response, during {@link #onBody} and
     * {@link #onComplete}).
     *
     * @return whether to receive the body through {@link #onBody}. {@link #onComplete} follows the whole response
     *         either way.
     */
    protected boolean onHead(HttpResponse head) throws Exception {
        return true;
    }

    /**
     * A piece of the body: {@code length} bytes of {@code buffer} starting at {@code index}. Read them with the
     * absolute {@code get} methods; the buffer and its contents are only valid during the call.
     */
    protected void onBody(ByteBuf buffer, int index, int length) throws Exception {
    }

    /**
     * The whole response was received. {@code response} is the head {@link #onHead} got, still only valid during the
     * call. The exchange can be sent again from here.
     */
    protected abstract void onComplete(HttpResponse response);

    /**
     * The exchange failed: timed out, lost its connection, the client is shutting down, the response was malformed,
     * or a callback threw. The exchange can be sent again from here.
     */
    protected abstract void onFailure(Throwable cause);

    /**
     * @return whether a request is on its way and the exchange can't be sent yet.
     */
    public final boolean isInFlight() {
        return this.call.state() != Call.IDLE;
    }

    /**
     * The exchange's state, as pools and connections see it. One per exchange, reused for every request it sends.
     */
    final class Call implements ClientCall {

        static final int IDLE = 0;
        static final int IN_FLIGHT = 1;
        // Failed while a connection held it: the owner is told once it is released.
        static final int FAILED = 2;
        // Finishing: only the thread that got here touches the fields until the state goes back to IDLE.
        static final int COMPLETING = 3;

        private static final VarHandle STATE;

        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Call.class, "state", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        @SuppressWarnings("unused") // accessed through STATE
        private volatile int state;
        private HttpRequest request;
        private long timeoutNanos;
        private boolean keepAlive;
        private boolean idempotent;
        private RequestLimiter limiter;
        private volatile Throwable failure;

        // Only touched by the event loop of the connection currently holding the call.
        private int attempts;
        private long deadlineNanos;

        int state() {
            return (int) STATE.getVolatile(this);
        }

        /**
         * @throws IllegalStateException if the exchange is already in flight.
         */
        void start(HttpRequest request, int timeoutMillis, RequestLimiter limiter) {
            if (!STATE.compareAndSet(this, IDLE, IN_FLIGHT)) {
                throw new IllegalStateException("The exchange is already in flight");
            }
            this.request = request;
            this.timeoutNanos = timeoutMillis > 0 ? timeoutMillis * 1_000_000L : 0;
            this.limiter = limiter;
            this.keepAlive = PendingRequest.isKeepAlive(request);
            HttpMethod method = request.method();
            this.idempotent = !(HttpMethod.POST.equals(method) || HttpMethod.PATCH.equals(method) ||
                                HttpMethod.CONNECT.equals(method));
            this.attempts = 0;
            this.failure = null;
        }

        /**
         * Undoes {@link #start} for a request the client refused to send.
         */
        void abort() {
            this.request = null;
            STATE.setVolatile(this, IDLE);
        }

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
            if (this.timeoutNanos > 0) {
                this.deadlineNanos = nanoTime + this.timeoutNanos;
            }
        }

        @Override
        public boolean isDone() {
            return this.state() != IN_FLIGHT;
        }

        @Override
        public boolean fail(HttpResponse response, Throwable cause) {
            if (!this.finish(IN_FLIGHT)) {
                return false;
            }
            this.notifyFailure(cause);
            return true;
        }

        @Override
        public boolean markFailed(HttpResponse response, Throwable cause) {
            if (this.state() != IN_FLIGHT) {
                return false;
            }
            // Set before the state changes, so that whoever releases the call sees it.
            this.failure = cause;
            return STATE.compareAndSet(this, IN_FLIGHT, FAILED);
        }

        @Override
        public void released() {
            Throwable cause = this.failure;
            if (this.finish(FAILED)) {
                this.notifyFailure(cause);
            }
        }

        @Override
        public boolean keepsResponse() {
            return false;
        }

        @Override
        public boolean head(HttpResponse response) throws Exception {
            return HttpExchange.this.onHead(response);
        }

        @Override
        public void body(ByteBuf buffer, int index, int length) throws Exception {
            if (length > 0) {
                HttpExchange.this.onBody(buffer, index, length);
            }
        }

        @Override
        public void lastBody(ByteBuf buffer, int index, int length) throws Exception {
            this.body(buffer, index, length);
        }

        @Override
        public void succeed(HttpResponse response) {
            if (!this.finish(IN_FLIGHT)) {
                return;
            }
            try {
                HttpExchange.this.onComplete(response);
            } catch (Throwable t) {
                LOG.warn("onComplete of {} threw.", t, HttpExchange.this.getClass().getSimpleName());
            }
        }

        /**
         * Ends the request that was sent, freeing its queue-limit slot before the owner hears about it so that it can
         * send again straight away.
         *
         * @return {@code false} if the call was not in state {@code from} (someone else finished it).
         */
        private boolean finish(int from) {
            if (!STATE.compareAndSet(this, from, COMPLETING)) {
                return false;
            }
            RequestLimiter slot = this.limiter;
            this.limiter = null;
            this.failure = null;
            if (slot != null) {
                slot.release();
            }
            STATE.setRelease(this, IDLE);
            return true;
        }

        private void notifyFailure(Throwable cause) {
            try {
                HttpExchange.this.onFailure(cause);
            } catch (Throwable t) {
                LOG.warn("onFailure of {} threw.", t, HttpExchange.this.getClass().getSimpleName());
            }
        }
    }
}
