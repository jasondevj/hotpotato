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

import com.jasondevj.hotpotato.request.HttpRequestFuture;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Requests and connections for one host:port.
 * <p/>
 * There is no dispatcher thread: callers enqueue into {@link #pending} and wake an idle connection, and connections
 * pull from {@link #pending} on their own event loop. A connection that just read responses writes the next requests
 * itself, without any thread hand-off, taking as many as it has room for and flushing once.
 * <p/>
 * Only HTTP/1.1 connections with nothing in flight are listed in {@link #idle}: a connection still waiting for
 * responses drains the queue when they arrive anyway. Waking busy pipelining connections for every request instead
 * spreads requests thinly over all connections, one write per request, and halved pipelined throughput in benchmarks.
 * HTTP/2 connections list themselves whenever they have room for another stream, since a request waiting for a
 * response on another stream would add latency for nothing. Connections are woken most-recently-listed first, which
 * keeps traffic on as few, already warm, connections as possible.
 * <p/>
 * Lost wake-ups are ruled out by a Dekker-style handshake on two sequentially consistent collections: a caller offers
 * to {@link #pending} and then polls {@link #idle}, while a connection that runs out of work pushes itself onto
 * {@link #idle} and then re-checks {@link #pending}. At least one side always sees the other.
 *
 * @author Jason
 */
final class HostPool {

    final DefaultHttpClient client;
    final String host;
    final int port;

    final ConcurrentLinkedDeque<ClientCall> pending = new ConcurrentLinkedDeque<>();
    // Used as a LIFO stack.
    final ConcurrentLinkedDeque<HostConnection> idle = new ConcurrentLinkedDeque<>();
    final Set<HostConnection> connections = ConcurrentHashMap.newKeySet();
    // Open plus still connecting.
    final AtomicInteger connectionCount = new AtomicInteger();

    volatile boolean retired;
    // Only touched by the client's sweeper.
    int idleSweeps;

    HostPool(DefaultHttpClient client, String host, int port) {
        this.client = client;
        this.host = host;
        this.port = port;
    }

    /**
     * @return {@code false} if this pool was retired before the request could be handed over; the caller must then
     *         submit it again (to a fresh pool, or fail it if the client is terminating).
     */
    boolean submit(ClientCall request) {
        this.pending.offer(request);
        if (this.retired) {
            // Whoever retired the pool drains pending afterwards; exactly one of us gets the request back.
            return !this.pending.removeFirstOccurrence(request);
        }
        this.dispatch();
        return true;
    }

    void dispatch() {
        HostConnection connection;
        while ((connection = this.idle.poll()) != null) {
            connection.unlistIdle();
            if (connection.wake()) {
                return;
            }
        }

        int max = this.client.getMaxConnectionsPerHost();
        for (;;) {
            int current = this.connectionCount.get();
            if (current >= max) {
                return;
            }
            if (this.connectionCount.compareAndSet(current, current + 1)) {
                this.client.openConnection(this);
                return;
            }
        }
    }

    /**
     * @return {@code false} if the pool was retired while the connection was being established.
     */
    boolean connectionReady(HostConnection connection) {
        this.connections.add(connection);
        return !this.retired;
    }

    void connectFailed() {
        if (this.connectionCount.decrementAndGet() == 0) {
            // Nothing else is open or connecting that could ever serve what is queued.
            this.failPending(this.client.isTerminating() ? HttpRequestFuture.SHUTTING_DOWN :
                             HttpRequestFuture.CANNOT_CONNECT);
        }
    }

    /**
     * @param inFlight  requests that were written to the connection but had not completed, in write order.
     * @param neverSent requests handed to the connection that it never wrote, in submission order.
     */
    void connectionClosed(HostConnection connection, List<ClientCall> inFlight, List<ClientCall> neverSent) {
        this.connections.remove(connection);
        this.connectionCount.decrementAndGet();

        List<ClientCall> requeue = new ArrayList<>(inFlight.size() + neverSent.size());
        for (ClientCall request : inFlight) {
            if (request.isDone()) {
                request.released();
            } else if (this.client.isTerminating()) {
                request.fail(HttpRequestFuture.SHUTTING_DOWN);
            } else if (this.client.canRetry(request)) {
                requeue.add(request);
            } else {
                request.fail(HttpRequestFuture.CONNECTION_LOST);
            }
        }
        for (ClientCall request : neverSent) {
            if (request.isDone()) {
                request.released();
            } else if (this.client.isTerminating()) {
                request.fail(HttpRequestFuture.SHUTTING_DOWN);
            } else {
                requeue.add(request);
            }
        }

        if (this.retired) {
            // Nothing drains a retired pool any more; hand the requests to whatever pool is current for this host.
            for (ClientCall request : requeue) {
                this.client.resubmit(this, request);
            }
            return;
        }
        for (int i = requeue.size() - 1; i >= 0; i--) {
            this.pending.offerFirst(requeue.get(i));
        }

        if (this.client.isTerminating()) {
            this.failPending(HttpRequestFuture.SHUTTING_DOWN);
        } else if (!this.pending.isEmpty()) {
            this.dispatch();
        }
    }

    void failPending(Throwable cause) {
        ClientCall request;
        while ((request = this.pending.poll()) != null) {
            request.fail(cause);
        }
    }

    boolean isInactive() {
        return (this.connectionCount.get() == 0) && this.pending.isEmpty();
    }
}
