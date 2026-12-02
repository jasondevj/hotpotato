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
import com.jasondevj.hotpotato.response.BodyAsStringProcessor;
import com.jasondevj.hotpotato.response.DiscardProcessor;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

/**
 * Exact bytes on the wire: a raw socket server answers each request head with whatever the test scripts, optionally one
 * byte per write, so the client's parser and connection handling see what real servers send, split anywhere.
 */
public class HttpClientWireTest {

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

    private HttpRequestFuture<String> execute(HttpRequest request) {
        return this.client.execute("127.0.0.1", this.server.port(), request, new BodyAsStringProcessor());
    }

    private static HttpRequest request(HttpMethod method) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, "/");
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static <T> HttpRequestFuture<T> await(HttpRequestFuture<T> future) {
        assertTrue("request did not complete", future.awaitUninterruptibly(5000));
        return future;
    }

    @Test
    public void testResponsesSplitIntoSingleBytes() throws Exception {
        this.start(head -> head.startsWith("GET /chunked") ?
                           ascii("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nX-A: 1\r\n\r\n" +
                                 "3;ext=1\r\nabc\r\n2\r\nde\r\n0\r\nX-Trailer: t\r\n\r\n") :
                           ascii("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nX-A: 2\r\n\r\nwxyz"),
                   c -> c.setPipelining(true));
        this.server.byteAtATime = true;
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String path = (i % 2) == 0 ? "/chunked" : "/length";
            futures.add(this.execute(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path)));
        }
        for (int i = 0; i < futures.size(); i++) {
            HttpRequestFuture<String> future = futures.get(i);
            assertTrue(String.valueOf(await(future).getCause()), future.isSuccess());
            assertEquals((i % 2) == 0 ? "abcde" : "wxyz", future.getProcessedResult());
            assertEquals((i % 2) == 0 ? "1" : "2", future.getResponse().headers().get("x-a"));
        }
    }

    @Test
    public void testMalformedResponseFailsTheRequest() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: abc\r\n\r\n"), c -> {});
        HttpRequestFuture<String> future = await(this.execute(request(HttpMethod.GET)));
        assertFalse(future.isSuccess());
        assertTrue(String.valueOf(future.getCause()), future.getCause() instanceof IllegalArgumentException);
    }

    @Test
    public void testHeadResponseHasNoBody() throws Exception {
        this.start(head -> head.startsWith("HEAD") ?
                           ascii("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n") :
                           ascii("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"),
                   c -> c.setMaxConnectionsPerHost(1));
        HttpRequestFuture<String> head = await(this.execute(request(HttpMethod.HEAD)));
        HttpRequestFuture<String> get = await(this.execute(request(HttpMethod.GET)));
        assertTrue(String.valueOf(head.getCause()), head.isSuccess());
        assertEquals("1000", head.getResponse().headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertEquals("ok", get.getProcessedResult());
        assertEquals(1, this.server.accepted.get());
    }

    @Test
    public void testBodyUntilConnectionClose() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\n\r\nuntil the end"), c -> {});
        this.server.closeAfterResponse = true;
        HttpRequestFuture<String> future = await(this.execute(request(HttpMethod.GET)));
        assertTrue(String.valueOf(future.getCause()), future.isSuccess());
        assertEquals("until the end", future.getProcessedResult());
    }

    @Test
    public void testGzipResponsesAreInflated() throws Exception {
        byte[] compressed = gzip("compressed body ".repeat(100));
        this.start(head -> {
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            response.writeBytes(ascii("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " +
                                      compressed.length + "\r\n\r\n"));
            response.writeBytes(compressed);
            return response.toByteArray();
        }, c -> c.setAutoInflate(true));
        HttpRequestFuture<String> future = await(this.execute(request(HttpMethod.GET)));
        assertTrue(String.valueOf(future.getCause()), future.isSuccess());
        assertEquals("compressed body ".repeat(100), future.getProcessedResult());
        assertNull(future.getResponse().headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertTrue(this.server.heads.get(0).toLowerCase().contains("accept-encoding: gzip,deflate"));
    }

    @Test
    public void testAggregatedResponseSeesItsLength() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n"),
                   c -> c.setAggregateResponseChunks(true));
        HttpRequestFuture<String> future = await(this.execute(request(HttpMethod.GET)));
        assertEquals("abcde", future.getProcessedResult());
        assertEquals("5", future.getResponse().headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertNull(future.getResponse().headers().get(HttpHeaderNames.TRANSFER_ENCODING));
    }

    @Test
    public void testIdleConnectionsAreClosed() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"),
                   c -> c.setIdleConnectionTimeoutInMillis(200));
        assertTrue(await(this.execute(request(HttpMethod.GET))).isSuccess());
        assertTrue("idle connection was not closed", this.server.awaitClientCloses(1, 2000));
        assertTrue(await(this.execute(request(HttpMethod.GET))).isSuccess());
        assertEquals(2, this.server.accepted.get());
    }

    @Test
    public void testBusyConnectionsAreNotClosedAsIdle() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"),
                   c -> c.setIdleConnectionTimeoutInMillis(200));
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(800);
        while (System.nanoTime() < end) {
            assertTrue(await(this.execute(request(HttpMethod.GET))).isSuccess());
            Thread.sleep(20);
        }
        assertEquals(1, this.server.accepted.get());
        assertEquals(0, this.server.clientCloses.get());
    }

    @Test
    public void testServerKeepAliveTimeoutShortensTheIdleTimeout() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nKeep-Alive: timeout=1, max=100\r\nContent-Length: 0\r\n\r\n"),
                   c -> c.setIdleConnectionTimeoutInMillis(60000));
        long start = System.nanoTime();
        assertTrue(await(this.execute(request(HttpMethod.GET))).isSuccess());
        assertTrue("connection was not closed before the server's keep-alive timeout",
                   this.server.awaitClientCloses(1, 1000));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("closed after " + elapsedMillis + "ms", elapsedMillis >= 400);
    }

    @Test
    public void testIdleTimeoutCanBeDisabled() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"),
                   c -> c.setIdleConnectionTimeoutInMillis(0));
        assertTrue(await(this.execute(request(HttpMethod.GET))).isSuccess());
        assertFalse(this.server.awaitClientCloses(1, 500));
    }

    @Test
    public void testUnsolicitedResponseClosesTheConnection() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\na" +
                                 "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nb"),
                   c -> c.setMaxConnectionsPerHost(1));
        HttpRequestFuture<String> first = await(this.execute(request(HttpMethod.GET)));
        assertEquals("a", first.getProcessedResult());
        assertTrue("connection with an unsolicited response was kept", this.server.awaitClientCloses(1, 2000));
        assertEquals("a", await(this.execute(request(HttpMethod.GET))).getProcessedResult());
        assertEquals(2, this.server.accepted.get());
    }

    @Test
    public void testDiscardedResponsesKeepTheConnectionUsable() throws Exception {
        this.start(head -> ascii("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n0123456789"),
                   c -> c.setMaxConnectionsPerHost(1));
        for (int i = 0; i < 50; i++) {
            HttpRequestFuture<?> future = this.client.execute("127.0.0.1", this.server.port(), request(HttpMethod.GET),
                                                              DiscardProcessor.getInstance());
            assertTrue(await(future).isSuccess());
        }
        assertEquals(1, this.server.accepted.get());
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }
}
