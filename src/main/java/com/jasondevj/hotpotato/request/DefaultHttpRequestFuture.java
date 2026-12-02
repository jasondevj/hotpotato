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

package com.jasondevj.hotpotato.request;

import com.jasondevj.hotpotato.client.HttpClient;
import com.jasondevj.hotpotato.logging.Logger;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Default implementation of {@link HttpRequestFuture}.
 * <p/>
 * <em>This class's synchronization and wait logic is heavily based on Netty's
 * <a href="https://netty.io/4.2/api/io/netty/util/concurrent/DefaultPromise.html">
 *   {@code DefaultPromise}
 * </a>.</em>
 *
 * <h3>Post request routines</h3>
 * Since you'll often need to execute some post-request code, either in case of success or failure, you can either make
 * an explicit call to one of the variants of {@link #await()}/{@link #awaitUninterruptibly()} (thus causing that
 * thread to lie dormant until either the wait period times out or the request completes somehow) or you can add an
 * asynchronous listener that will execute upon receiving a completion notification.
 *
 * <h3>Synchronous usage</h3>
 * This is the simplest form of using the {@link HttpRequestFuture} API. You {@linkplain
 * com.jasondevj.hotpotato.client.HttpClient#execute(String, int, io.netty.handler.codec.http.HttpRequest,
 * com.jasondevj.hotpotato.response.HttpResponseProcessor) sumit a request execution} and receive an instance of
 * {@link HttpRequestFuture}. You then call one of the wait methods available:
 *
 * <pre class="code">
 * HttpRequestFuture&lt;Object&gt; future = client.execute(...);
 * future.awaitUninterruptibly();
 * if (future.isSuccessful()) {
 *     // successful handling code
 * } else {
 *     // failure handling code
 * }</pre>
 *
 * This is useful in the cases you need to execute multiple sequential requests and each of them depends on the
 * previous one's result. If you're used to Apache HttpClient's blocking calls, this will be the most familiar way to
 * interact with Hotpotato.
 *
 * <h3>Asynchronous usage</h3>
 * When requests need not be chained (fire and forget with post request treatment) and only a simple routine needs to
 * be performed once they are complete, the most elegant solution is using the listeners:
 *
 * <pre class="code">
 * HttpRequestFuture&lt;Object&gt; future = client.execute(...);
 * future.addListener(new HttpRequestFutureListener&lt;Object&gt;() {
 *     void operationComplete(HttpRequestFuture&lt;T&gt; future) throws Exception {
 *        // post completion routines
 *     }
 * });</pre>
 *
 * This will liberate the thread calling execute from having to wait in a blocking call.
 *
 * <div class="note">
 * <div class="header">IMPORTANT NOTE:</div>
 * Never ever execute non CPU-bound operations inside the listener's {@code operationComplete()} method.<br />
 * This includes database accesses, reading/writing to files, anything with I/O...
 * <p/>
 * The {@code operationComplete()} method in your listener will called from one of Netty's threads! The longer Netty's
 * threads take executing your code, the longer they'll take to return to what they were meant to do.
 * </div>
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class DefaultHttpRequestFuture<T> implements HttpRequestFuture<T> {

    // constants ------------------------------------------------------------------------------------------------------

    private static final Logger LOG = Logger.getLogger(DefaultHttpRequestFuture.class);

    private static final int PENDING = 0;
    private static final int COMPLETING = 1;
    private static final int DONE = 2;

    // Replaces the stack once completion has drained it; anything arriving after that runs immediately.
    private static final Node CLOSED = new Node(null, null);

    private static final VarHandle STATE;
    private static final VarHandle STACK;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            STATE = lookup.findVarHandle(DefaultHttpRequestFuture.class, "state", int.class);
            STACK = lookup.findVarHandle(DefaultHttpRequestFuture.class, "stack", Node.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // configuration --------------------------------------------------------------------------------------------------

    private final boolean cancellable;
    private final long spinNanos;

    // internal vars --------------------------------------------------------------------------------------------------

    private volatile int state;
    // Lock-free (Treiber) stack of listeners and parked waiters, so completing a future never takes a monitor.
    private volatile Node stack;
    // Written before the volatile write of state = DONE, which publishes them.
    private T result;
    private HttpResponse response;
    private Throwable cause;
    private long executionEnd;
    // Written by the I/O thread before completion, which publishes it.
    private long executionStart;
    private volatile Object attachment;
    private volatile HttpClient httpClient;
    private final long creation;

    // constructors ---------------------------------------------------------------------------------------------------

    public DefaultHttpRequestFuture() {
        this(false);
    }

    public DefaultHttpRequestFuture(boolean cancellable) {
        this(cancellable, 0);
    }

    /**
     * @param spinNanos how long a waiting thread busy-spins before parking. Waking a parked thread costs a few
     *                  microseconds of latency and two syscalls, so spinning pays off when responses are expected
     *                  within that window, at the cost of a busy core per waiter.
     */
    public DefaultHttpRequestFuture(boolean cancellable, long spinNanos) {
        this.cancellable = cancellable;
        this.spinNanos = Math.max(0, spinNanos);
        this.creation = System.nanoTime();
        this.executionStart = -1;
    }

    // HttpRequestFuture ----------------------------------------------------------------------------------------------

    @Override
    public T getProcessedResult() {
        return this.state == DONE ? this.result : null;
    }

    @Override
    public HttpResponse getResponse() {
        return this.state == DONE ? this.response : null;
    }

    @Override
    public HttpResponseStatus getStatus() {
        HttpResponse current = this.getResponse();
        return current == null ? null : current.status();
    }

    @Override
    public int getResponseStatusCode() {
        HttpResponse current = this.getResponse();
        return current == null ? -1 : current.status().code();
    }

    @Override
    public boolean isSuccessfulResponse() {
        int code = this.getResponseStatusCode();
        return (code >= 200) && (code <= 299);
    }

    @Override
    public void markExecutionStart() {
        this.executionStart = System.nanoTime();
    }

    /**
     * {@link #markExecutionStart()} with a {@link System#nanoTime()} reading the caller already has.
     */
    protected void markExecutionStart(long nanoTime) {
        this.executionStart = nanoTime;
    }

    @Override
    public long getExecutionTime() {
        if (this.state != DONE) {
            return -1;
        }
        long start = this.executionStart;
        return start == -1 ? 0 : (this.executionEnd - start) / 1000000;
    }

    @Override
    public long getExistenceTime() {
        long end = this.state == DONE ? this.executionEnd : System.nanoTime();
        return (end - this.creation) / 1000000;
    }

    @Override
    public boolean isDone() {
        return this.state == DONE;
    }

    @Override
    public boolean isSuccess() {
        return (this.state == DONE) && (this.cause == null);
    }

    @Override
    public boolean isCancelled() {
        return (this.state == DONE) && (this.cause == CANCELLED);
    }

    @Override
    public Throwable getCause() {
        return this.state == DONE ? this.cause : null;
    }

    @Override
    public boolean cancel() {
        return this.cancellable && this.complete(null, null, CANCELLED);
    }

    @Override
    public boolean setSuccess(T processedResponse, HttpResponse response) {
        return this.complete(processedResponse, response, null);
    }

    @Override
    public boolean setFailure(Throwable cause) {
        return this.complete(null, null, cause);
    }

    @Override
    public boolean setFailure(HttpResponse response, Throwable cause) {
        return this.complete(null, response, cause);
    }

    @Override
    public void addListener(HttpRequestFutureListener<T> listener) {
        if (!this.push(new Node(null, listener))) {
            this.notifyListener(listener);
        }
    }

    @Override
    public void removeListener(HttpRequestFutureListener<T> listener) {
        for (Node node = this.stack; (node != null) && (node != CLOSED); node = node.next) {
            if (node.listener == listener) {
                node.listener = null;
                return;
            }
        }
    }

    @Override
    public Object getAttachment() {
        return this.attachment;
    }

    @Override
    public void setAttachment(Object attachment) {
        this.attachment = attachment;
    }

    @Override
    public HttpRequestFuture<T> await() throws InterruptedException {
        this.await0(0, false, true);
        return this;
    }

    @Override
    public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
        return this.await0(unit.toNanos(timeout), true, true);
    }

    @Override
    public boolean await(long timeoutMillis) throws InterruptedException {
        return this.await0(TimeUnit.MILLISECONDS.toNanos(timeoutMillis), true, true);
    }

    @Override
    public HttpRequestFuture<T> awaitUninterruptibly() {
        this.awaitUninterruptibly0(0, false);
        return this;
    }

    @Override
    public boolean awaitUninterruptibly(long timeout, TimeUnit unit) {
        return this.awaitUninterruptibly0(unit.toNanos(timeout), true);
    }

    @Override
    public boolean awaitUninterruptibly(long timeoutMillis) {
        return this.awaitUninterruptibly0(TimeUnit.MILLISECONDS.toNanos(timeoutMillis), true);
    }

    @Override
    public HttpClient getClient() {
        return this.httpClient;
    }

    @Override
    public void setClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    // private helpers ------------------------------------------------------------------------------------------------

    private boolean complete(T result, HttpResponse response, Throwable cause) {
        if (!STATE.compareAndSet(this, PENDING, COMPLETING)) {
            return false;
        }

        this.executionEnd = System.nanoTime();
        this.result = result;
        this.response = response;
        this.cause = cause;
        try {
            this.onCompletion();
        } catch (Throwable t) {
            LOG.warn("Completion hook of {} failed.", t, this);
        }
        this.state = DONE;

        Node head = (Node) STACK.getAndSet(this, CLOSED);
        int listeners = 0;
        for (Node node = head; node != null; node = node.next) {
            Thread waiter = node.waiter;
            if (waiter != null) {
                LockSupport.unpark(waiter);
            } else if (node.listener != null) {
                listeners++;
            }
        }
        if (listeners > 0) {
            this.notifyInRegistrationOrder(head, listeners);
        }
        return true;
    }

    /**
     * Runs exactly once, on the completing thread, after the outcome is set and before any waiter or listener can
     * observe it.
     */
    protected void onCompletion() {
    }

    @SuppressWarnings({"unchecked"})
    private void notifyInRegistrationOrder(Node head, int listeners) {
        if (listeners == 1) {
            for (Node node = head; node != null; node = node.next) {
                HttpRequestFutureListener<T> listener = (HttpRequestFutureListener<T>) node.listener;
                if (listener != null) {
                    this.notifyListener(listener);
                    return;
                }
            }
        }

        HttpRequestFutureListener<T>[] ordered = new HttpRequestFutureListener[listeners];
        int index = listeners;
        for (Node node = head; (node != null) && (index > 0); node = node.next) {
            HttpRequestFutureListener<T> listener = (HttpRequestFutureListener<T>) node.listener;
            if (listener != null) {
                ordered[--index] = listener;
            }
        }
        for (int i = index; i < listeners; i++) {
            this.notifyListener(ordered[i]);
        }
    }

    private boolean push(Node node) {
        for (;;) {
            Node head = this.stack;
            if (head == CLOSED) {
                return false;
            }
            // A waiter that gave up (timed out) at the head would otherwise pile up under repeated timed awaits.
            if ((head != null) && head.isAbandoned() && STACK.compareAndSet(this, head, head.next)) {
                continue;
            }
            node.next = head;
            if (STACK.compareAndSet(this, head, node)) {
                return true;
            }
        }
    }

    private void notifyListener(HttpRequestFutureListener<T> listener) {
        try {
            listener.operationComplete(this);
        } catch (Throwable t) {
            LOG.warn("An exception was thrown by an instance of {}.", t, listener.getClass().getSimpleName());
        }
    }

    private boolean awaitUninterruptibly0(long timeoutNanos, boolean timed) {
        try {
            return this.await0(timeoutNanos, timed, false);
        } catch (InterruptedException e) {
            throw new IllegalStateException("Uninterruptible wait was interrupted", e);
        }
    }

    private boolean await0(long timeoutNanos, boolean timed, boolean interruptible) throws InterruptedException {
        if (this.state == DONE) {
            return true;
        }
        if (interruptible && Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (timed && (timeoutNanos <= 0)) {
            return false;
        }

        long start = System.nanoTime();
        if ((this.spinNanos > 0) && this.spinUntilDone(start, timed ? Math.min(this.spinNanos, timeoutNanos) :
                                                              this.spinNanos)) {
            return true;
        }

        Node node = new Node(Thread.currentThread(), null);
        if (!this.push(node)) {
            return true;
        }

        long deadline = timed ? start + timeoutNanos : 0;
        boolean interrupted = false;
        try {
            while (this.state != DONE) {
                if (timed) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    LockSupport.parkNanos(this, remaining);
                } else {
                    LockSupport.park(this);
                }
                if (Thread.interrupted()) {
                    if (interruptible) {
                        throw new InterruptedException();
                    }
                    interrupted = true;
                }
            }
            return true;
        } finally {
            node.waiter = null;
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean spinUntilDone(long start, long budgetNanos) {
        for (int i = 1; ; i++) {
            if (this.state == DONE) {
                return true;
            }
            Thread.onSpinWait();
            if (((i & 63) == 0) && ((System.nanoTime() - start) >= budgetNanos)) {
                return this.state == DONE;
            }
        }
    }

    // private classes ------------------------------------------------------------------------------------------------

    private static final class Node {

        volatile Thread waiter;
        volatile HttpRequestFutureListener<?> listener;
        Node next;

        Node(Thread waiter, HttpRequestFutureListener<?> listener) {
            this.waiter = waiter;
            this.listener = listener;
        }

        boolean isAbandoned() {
            return (this.waiter == null) && (this.listener == null) && (this != CLOSED);
        }
    }

    // low level overrides --------------------------------------------------------------------------------------------

    @Override
    public String toString() {
        StringBuilder builder = new StringBuilder()
                .append("HttpRequestFuture{")
                .append("existenceTime=").append(this.getExistenceTime())
                .append(", executionTime=").append(this.getExecutionTime());
        if (!this.isDone()) {
            builder.append(", inProgress");
        } else if (this.isSuccess()) {
            builder.append(", succeeded (code ").append(this.getResponseStatusCode()).append(')');
        } else {
            builder.append(", failed (").append(this.cause).append(')');
        }
        return builder.append('}').toString();
    }
}
