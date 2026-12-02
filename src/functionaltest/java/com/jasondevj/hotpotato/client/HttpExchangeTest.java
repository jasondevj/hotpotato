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
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.Assert.*;

public class HttpExchangeTest {

    private ScriptedServer server;
    private DefaultHttpClient client;

    @After
    public void tearDown() throws IOException {
        if (this.client != null) {
            this.client.terminate();
        }
        if (this.server != null) {
            this.server.close();
        }
    }

    private void start(Function<String, byte[]> responder, Consumer<DefaultHttpClient> configure) throws IOException {
        this.server = new ScriptedServer(responder);
        this.client = new DefaultHttpClient();
        configure.accept(this.client);
        assertTrue(this.client.init());
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static HttpRequest get(String path) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
    }

    /**
     * Records what an exchange went through, sends itself again until it has done {@code rounds} requests, and counts
     * down when it is done.
     */
    private class Recorder extends HttpExchange {

        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        final StringBuilder body = new StringBuilder();
        final HttpRequest request;
        int rounds;
        boolean wantBody = true;
        RuntimeException throwFromBody;

        Recorder(HttpRequest request, int rounds) {
            this.request = request;
            this.rounds = rounds;
        }

        void send() {
            HttpExchangeTest.this.client.send("127.0.0.1", HttpExchangeTest.this.server.port(), this.request, this);
        }

        @Override
        protected boolean onHead(HttpResponse head) {
            this.events.add("head " + head.status().code());
            this.body.setLength(0);
            return this.wantBody;
        }

        @Override
        protected void onBody(ByteBuf buffer, int index, int length) {
            if (this.throwFromBody != null) {
                throw this.throwFromBody;
            }
            this.body.append(buffer.toString(index, length, StandardCharsets.ISO_8859_1));
        }

        @Override
        protected void onComplete(HttpResponse response) {
            this.events.add("complete " + response.status().code() + " " + this.body);
            this.next();
        }

        @Override
        protected void onFailure(Throwable cause) {
            this.events.add("failure " + cause);
            this.next();
        }

        private void next() {
            if (--this.rounds > 0) {
                this.send();
            } else {
                this.done.countDown();
            }
        }

        void await() throws InterruptedException {
            assertTrue("exchange did not finish: " + this.events, this.done.await(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testCompletesWithHeadAndBody() throws Exception {
        this.start(head -> ascii("HTTP/1.1 201 Created\r\nContent-Length: 5\r\n\r\nhello"), c -> {});
        Recorder exchange = new Recorder(get("/"), 1);
        exchange.send();
        exchange.await();
        assertEquals(List.of("head 201", "complete 201 hello"), exchange.events);
        assertFalse(exchange.isInFlight());
    }

    @Test
    public void testResendingFromTheCallbackReusesTheConnection() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n1\r\nc\r\n0\r\n\r\n"),
                   c -> c.setMaxConnectionsPerHost(1));
        Recorder exchange = new Recorder(get("/"), 200);
        exchange.send();
        exchange.await();
        assertEquals(400, exchange.events.size());
        for (int i = 0; i < 400; i += 2) {
            assertEquals("head 200", exchange.events.get(i));
            assertEquals("complete 200 abc", exchange.events.get(i + 1));
        }
        assertEquals(1, this.server.accepted.get());
    }

    @Test
    public void testManyExchangesOverPipelinedConnections() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: " + (head.length() % 7) + "\r\n\r\n" +
                                 "x".repeat(head.length() % 7)),
                   c -> {
                       c.setPipelining(true);
                       c.setMaxConnectionsPerHost(3);
                   });
        List<Recorder> exchanges = new java.util.ArrayList<>();
        for (int i = 0; i < 50; i++) {
            exchanges.add(new Recorder(get("/path/" + i), 40));
        }
        exchanges.forEach(Recorder::send);
        for (Recorder exchange : exchanges) {
            exchange.await();
            assertEquals(80, exchange.events.size());
            assertTrue(exchange.events.stream().noneMatch(e -> e.startsWith("failure")));
        }
    }

    @Test
    public void testSkippedBodyStillCompletesAfterTheWholeResponse() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc"), c -> c.setMaxConnectionsPerHost(1));
        Recorder exchange = new Recorder(get("/"), 3);
        exchange.wantBody = false;
        exchange.send();
        exchange.await();
        assertEquals(List.of("head 200", "complete 200 ", "head 200", "complete 200 ", "head 200", "complete 200 "),
                     exchange.events);
    }

    /**
     * The exchange times out while its connection still holds it, and is sent again from its failure callback. It must
     * not be told twice, nor be queued twice.
     */
    @Test
    public void testTimeoutThenResendFromTheFailureCallback() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        this.start(head -> requests.incrementAndGet() == 1 ? new byte[0] :
                           ascii("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"),
                   c -> {
                       c.setRequestTimeoutInMillis(200);
                       c.setMaxConnectionsPerHost(1);
                   });
        Recorder exchange = new Recorder(get("/"), 3);
        exchange.send();
        exchange.await();
        assertEquals(List.of("failure " + HttpRequestFuture.TIMED_OUT, "head 200", "complete 200 ok", "head 200",
                             "complete 200 ok"), exchange.events);
        assertEquals(3, requests.get());
    }

    @Test
    public void testThrowingFromOnBodyFailsOnlyThatExchange() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"), c -> c.setMaxConnectionsPerHost(1));
        Recorder broken = new Recorder(get("/"), 1);
        broken.throwFromBody = new IllegalStateException("boom");
        broken.send();
        broken.await();
        assertEquals(List.of("head 200", "failure java.lang.IllegalStateException: boom"), broken.events);

        Recorder fine = new Recorder(get("/"), 2);
        fine.send();
        fine.await();
        assertEquals(List.of("head 200", "complete 200 ok", "head 200", "complete 200 ok"), fine.events);
        assertEquals(1, this.server.accepted.get());
    }

    @Test
    public void testLostConnectionsAreRetried() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"), c -> {});
        this.server.closeAfterResponse = true;
        Recorder exchange = new Recorder(get("/"), 20);
        exchange.send();
        exchange.await();
        assertTrue(exchange.events.stream().noneMatch(e -> e.startsWith("failure")));
        assertEquals(20, this.server.accepted.get());
    }

    @Test
    public void testSendingWhileInFlightIsRefused() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        this.start(head -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ascii("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        }, c -> {});
        Recorder exchange = new Recorder(get("/"), 1);
        exchange.send();
        assertTrue(exchange.isInFlight());
        assertThrows(IllegalStateException.class, exchange::send);
        release.countDown();
        exchange.await();
        assertEquals(List.of("head 200", "complete 200 "), exchange.events);
    }

    @Test
    public void testQueueLimitLeavesTheExchangeReusable() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        this.start(head -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ascii("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        }, c -> c.setMaxQueuedRequests(1));
        Recorder first = new Recorder(get("/"), 1);
        Recorder second = new Recorder(get("/"), 1);
        first.send();
        assertThrows(CannotExecuteRequestException.class, second::send);
        assertFalse(second.isInFlight());
        release.countDown();
        first.await();
        second.send();
        second.await();
        assertEquals(List.of("head 200", "complete 200 "), second.events);
    }

    @Test
    public void testFailsWhenTheClientTerminates() throws Exception {
        this.start(head -> new byte[0], c -> c.setRequestTimeoutInMillis(60000));
        Recorder exchange = new Recorder(get("/"), 1);
        exchange.send();
        this.client.terminate();
        exchange.await();
        assertEquals(List.of("failure " + HttpRequestFuture.SHUTTING_DOWN), exchange.events);
        this.client = null;
    }
}
