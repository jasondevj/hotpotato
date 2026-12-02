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
import com.jasondevj.hotpotato.util.DummyHttpServer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class HttpClientFunctionalTest {

    private static final String BODY = "0123456789abcdefghijklmnopqrstuvwxyz".repeat(30);

    private DummyHttpServer server;
    private DefaultHttpClient client;

    @Before
    public void setUp() {
        this.server = new DummyHttpServer("127.0.0.1", 0);
        this.server.setContent(BODY);
    }

    @After
    public void tearDown() {
        if (this.client != null) {
            this.client.terminate();
        }
        this.server.terminate();
    }

    private void start(Consumer<DefaultHttpClient> configure) {
        assertTrue(this.server.init());
        this.client = new DefaultHttpClient();
        configure.accept(this.client);
        assertTrue(this.client.init());
    }

    private static FullHttpRequest get() {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    }

    private List<HttpRequestFuture<String>> executeStrings(int count, HttpRequest request) {
        List<HttpRequestFuture<String>> futures = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            futures.add(this.client.execute("127.0.0.1", this.server.getPort(), request, new BodyAsStringProcessor()));
        }
        return futures;
    }

    private static void assertAllSucceedWithBody(List<HttpRequestFuture<String>> futures) {
        for (HttpRequestFuture<String> future : futures) {
            assertTrue("request did not complete", future.awaitUninterruptibly(10000));
            assertTrue("request failed: " + future.getCause(), future.isSuccess());
            assertEquals(202, future.getResponseStatusCode());
            assertEquals(BODY, future.getProcessedResult());
        }
    }

    @Test
    public void testKeepAliveRequestsSucceed() {
        this.start(c -> c.setMaxConnectionsPerHost(4));
        assertAllSucceedWithBody(this.executeStrings(2000, get()));
    }

    @Test
    public void testPipelinedRequestsSucceed() {
        this.start(c -> {
            c.setMaxConnectionsPerHost(4);
            c.setPipelining(true);
        });
        assertAllSucceedWithBody(this.executeStrings(5000, get()));
    }

    @Test
    public void testHeadersOnlyRequestIsSentWithEmptyBody() {
        this.start(c -> {});
        assertAllSucceedWithBody(this.executeStrings(50, new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                                                                                "/")));
    }

    @Test
    public void testChunkedResponses() {
        this.server.setChunkedResponses(true);
        this.start(c -> c.setPipelining(true));
        assertAllSucceedWithBody(this.executeStrings(500, get()));
    }

    @Test
    public void testAggregatedChunkedResponses() {
        this.server.setChunkedResponses(true);
        this.start(c -> c.setAggregateResponseChunks(true));
        assertAllSucceedWithBody(this.executeStrings(200, get()));
    }

    @Test
    public void testInformationalResponsesAreSkipped() {
        this.server.setSendInformationalResponse(true);
        this.start(c -> c.setPipelining(true));
        assertAllSucceedWithBody(this.executeStrings(300, get()));
    }

    @Test
    public void testServerClosingAfterEveryResponse() {
        this.server.setCloseAfterResponses(1);
        this.start(c -> c.setMaxConnectionsPerHost(4));
        assertAllSucceedWithBody(this.executeStrings(300, get()));
    }

    @Test
    public void testPipelinedRequestsAreRetriedWhenServerClosesMidPipeline() {
        // Like a server's keep-alive request limit: everything pipelined past the limit goes unanswered.
        this.server.setCloseAfterResponses(50);
        this.start(c -> {
            c.setPipelining(true);
            c.setMaxConnectionsPerHost(3);
            c.setMaxRequestRetries(20);
        });
        assertAllSucceedWithBody(this.executeStrings(3000, get()));
    }

    @Test
    public void testShallowPipelineAgainstServerThatClosesOften() {
        this.server.setCloseAfterResponses(7);
        this.start(c -> {
            c.setPipelining(true);
            c.setMaxRequestsInPipeline(5);
            c.setMaxConnectionsPerHost(3);
            c.setMaxRequestRetries(10);
        });
        assertAllSucceedWithBody(this.executeStrings(1000, get()));
    }

    @Test
    public void testHttp10RequestsCloseTheirConnection() {
        this.start(c -> {});
        assertAllSucceedWithBody(this.executeStrings(100, new DefaultFullHttpRequest(HttpVersion.HTTP_1_0,
                                                                                    HttpMethod.GET, "/")));
    }

    @Test
    public void testRequestWithBodyCanBeSharedAndIsNeverReleased() {
        this.start(c -> {
            c.setPipelining(true);
            c.setRestoreNonIdempotentOperations(true);
        });
        ByteBuf content = Unpooled.copiedBuffer("some form data", StandardCharsets.UTF_8);
        FullHttpRequest post = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/", content);
        HttpUtil.setContentLength(post, content.readableBytes());

        assertAllSucceedWithBody(this.executeStrings(200, post));
        assertEquals(1, post.refCnt());
        assertEquals("some form data", post.content().toString(StandardCharsets.UTF_8));
        post.release();
    }

    @Test
    public void testRequestTimeout() {
        this.server.setResponseLatency(1000);
        this.start(c -> {});

        long start = System.nanoTime();
        HttpRequestFuture<Object> future = this.client.execute("127.0.0.1", this.server.getPort(), 50, get(),
                                                               DiscardProcessor.getInstance());
        assertTrue(future.awaitUninterruptibly(5000));
        long elapsedMillis = (System.nanoTime() - start) / 1000000;

        assertFalse(future.isSuccess());
        assertEquals(HttpRequestFuture.TIMED_OUT, future.getCause());
        assertTrue("timed out after " + elapsedMillis + "ms", elapsedMillis < 900);
    }

    @Test
    public void testConnectionRefused() {
        assertTrue(this.server.init());
        int port = this.server.getPort();
        this.server.terminate();

        this.client = new DefaultHttpClient();
        assertTrue(this.client.init());
        HttpRequestFuture<Object> future = this.client.execute("127.0.0.1", port, get(),
                                                               DiscardProcessor.getInstance());

        assertTrue(future.awaitUninterruptibly(5000));
        assertEquals(HttpRequestFuture.CANNOT_CONNECT, future.getCause());
    }

    @Test
    public void testUnknownHost() {
        this.start(c -> {});
        HttpRequestFuture<Object> future = this.client.execute("no-such-host.invalid", 80, get(),
                                                               DiscardProcessor.getInstance());

        assertTrue(future.awaitUninterruptibly(10000));
        assertEquals(HttpRequestFuture.CANNOT_CONNECT, future.getCause());
    }

    @Test
    public void testCancellingQueuedRequest() {
        this.server.setResponseLatency(200);
        this.start(c -> c.setMaxConnectionsPerHost(1));

        HttpRequestFuture<String> first = this.client.execute("127.0.0.1", this.server.getPort(), get(),
                                                              new BodyAsStringProcessor());
        HttpRequestFuture<String> second = this.client.execute("127.0.0.1", this.server.getPort(), get(),
                                                               new BodyAsStringProcessor());
        assertTrue(second.cancel());

        assertTrue(first.awaitUninterruptibly(5000));
        assertTrue(first.isSuccess());
        assertTrue(second.isCancelled());
    }

    @Test(expected = CannotExecuteRequestException.class)
    public void testQueueLimit() {
        this.server.setResponseLatency(500);
        this.start(c -> c.setMaxQueuedRequests(2));
        this.executeStrings(3, get());
    }

    @Test
    public void testQueueLimitIsReleasedAsRequestsComplete() {
        this.start(c -> c.setMaxQueuedRequests(10));
        for (int round = 0; round < 20; round++) {
            assertAllSucceedWithBody(this.executeStrings(10, get()));
        }
    }

    @Test
    public void testBusyPollingRunsOnEveryTransportButIoUring() {
        assertTrue(this.server.init());
        for (Transport transport : List.of(Transport.AUTO, Transport.NIO)) {
            this.client = new DefaultHttpClient();
            this.client.setTransport(transport);
            this.client.setBusyPollIo(true);
            this.client.setIoThreads(1);
            assertTrue(this.client.init());
            assertAllSucceedWithBody(this.executeStrings(500, get()));
            this.client.terminate();
        }

        this.client = new DefaultHttpClient();
        this.client.setTransport(Transport.IO_URING);
        this.client.setBusyPollIo(true);
        assertThrows(IllegalStateException.class, this.client::init);
        this.client = null;
    }

    @Test
    public void testCompletedRequestHasFreedItsQueueSlot() {
        this.start(c -> c.setMaxQueuedRequests(1));
        for (int i = 0; i < 3000; i++) {
            HttpRequestFuture<String> future = this.client.execute("127.0.0.1", this.server.getPort(), get(),
                                                                   new BodyAsStringProcessor());
            assertTrue(future.awaitUninterruptibly(5000));
            assertTrue(future.isSuccess());
        }
    }

    @Test
    public void testUnlimitedQueue() {
        this.start(c -> c.setMaxQueuedRequests(Integer.MAX_VALUE));
        assertAllSucceedWithBody(this.executeStrings(3000, get()));
    }

    @Test
    public void testTerminateFailsEverythingPending() {
        this.server.setResponseLatency(50);
        this.start(c -> {});

        List<HttpRequestFuture<String>> futures = this.executeStrings(1000, get());
        sleep(150);
        this.client.terminate();

        int completed = 0;
        for (HttpRequestFuture<String> future : futures) {
            assertTrue(future.isDone());
            if (future.isSuccess()) {
                completed++;
            } else {
                assertEquals(HttpRequestFuture.SHUTTING_DOWN, future.getCause());
            }
        }
        assertTrue(completed < 1000);
    }

    @Test
    public void testTerminateFailsEverythingPendingWhilePipelining() {
        this.server.setResponseLatency(50);
        this.start(c -> c.setPipelining(true));

        List<HttpRequestFuture<String>> futures = this.executeStrings(1000, get());
        sleep(150);
        this.client.terminate();

        for (HttpRequestFuture<String> future : futures) {
            assertTrue(future.isDone());
            if (!future.isSuccess()) {
                assertEquals(HttpRequestFuture.SHUTTING_DOWN, future.getCause());
            }
        }
    }

    @Test(expected = CannotExecuteRequestException.class)
    public void testExecuteAfterTerminate() {
        this.start(c -> {});
        this.client.terminate();
        this.executeStrings(1, get());
    }

    @Test
    public void testFlakyServer() {
        this.server.setFailureProbability(0.05f);
        this.start(c -> {
            c.setMaxConnectionsPerHost(4);
            c.setMaxRequestRetries(10);
        });

        List<HttpRequestFuture<String>> futures = this.executeStrings(1000, get());
        int succeeded = 0;
        for (HttpRequestFuture<String> future : futures) {
            assertTrue(future.awaitUninterruptibly(10000));
            if (future.isSuccess()) {
                succeeded++;
                assertEquals(BODY, future.getProcessedResult());
            } else {
                assertEquals(HttpRequestFuture.CONNECTION_LOST, future.getCause());
            }
        }
        assertTrue("only " + succeeded + " succeeded", succeeded > 950);
        assertTrue(this.server.getErrors() > 0);
    }

    @Test
    public void testInactiveHostsAreCleanedUp() {
        this.server.setCloseAfterResponses(1);
        this.start(c -> c.setPoolSweepIntervalMillis(50));

        assertAllSucceedWithBody(this.executeStrings(1, get()));
        long deadline = System.nanoTime() + 5_000_000_000L;
        while ((this.client.getHostCount() > 0) && (System.nanoTime() < deadline)) {
            sleep(20);
        }
        assertEquals(0, this.client.getHostCount());

        assertAllSucceedWithBody(this.executeStrings(5, get()));
    }

    @Test
    public void testInactiveHostsAreKeptWhenCleanupIsDisabled() {
        this.server.setCloseAfterResponses(1);
        this.start(c -> {
            c.setCleanupInactiveHostContexts(false);
            c.setPoolSweepIntervalMillis(50);
        });

        assertAllSucceedWithBody(this.executeStrings(1, get()));
        sleep(300);
        assertEquals(1, this.client.getHostCount());
    }

    /**
     * Each chain issues its next request from the previous one's listener, i.e. on an I/O thread, which takes the
     * connection-affinity path instead of the host queue.
     */
    private List<HttpRequestFuture<String>> runChains(int chains, int perChain) throws InterruptedException {
        List<HttpRequestFuture<String>> all = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(chains);
        for (int i = 0; i < chains; i++) {
            this.chain(perChain, all, done);
        }
        assertTrue("chains did not finish", done.await(30, java.util.concurrent.TimeUnit.SECONDS));
        return new ArrayList<>(all);
    }

    private void chain(int remaining, List<HttpRequestFuture<String>> all, java.util.concurrent.CountDownLatch done) {
        HttpRequestFuture<String> future;
        try {
            future = this.client.execute("127.0.0.1", this.server.getPort(), get(), new BodyAsStringProcessor());
        } catch (CannotExecuteRequestException e) {
            done.countDown();
            return;
        }
        all.add(future);
        future.addListener(f -> {
            if ((remaining > 1) && f.isSuccess()) {
                this.chain(remaining - 1, all, done);
            } else {
                done.countDown();
            }
        });
    }

    @Test
    public void testRequestsChainedFromListeners() throws Exception {
        this.start(c -> c.setMaxConnectionsPerHost(8));
        List<HttpRequestFuture<String>> futures = this.runChains(50, 40);
        assertEquals(2000, futures.size());
        assertAllSucceedWithBody(futures);
    }

    @Test
    public void testPipelinedRequestsChainedFromListeners() throws Exception {
        this.start(c -> {
            c.setMaxConnectionsPerHost(4);
            c.setPipelining(true);
        });
        List<HttpRequestFuture<String>> futures = this.runChains(300, 20);
        assertEquals(6000, futures.size());
        assertAllSucceedWithBody(futures);
    }

    @Test
    public void testChainedRequestsSurviveServerClosingConnections() throws Exception {
        this.server.setCloseAfterResponses(13);
        this.start(c -> {
            c.setMaxConnectionsPerHost(4);
            c.setPipelining(true);
            c.setMaxRequestsInPipeline(10);
            c.setMaxRequestRetries(20);
        });
        List<HttpRequestFuture<String>> futures = this.runChains(60, 25);
        assertEquals(1500, futures.size());
        assertAllSucceedWithBody(futures);
    }

    @Test
    public void testTerminateWhileRequestsAreBeingChained() throws Exception {
        this.server.setResponseLatency(5);
        this.start(c -> c.setPipelining(true));
        List<HttpRequestFuture<String>> all = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(100);
        for (int i = 0; i < 100; i++) {
            this.chain(1000, all, done);
        }
        sleep(200);
        this.client.terminate();

        assertTrue("chains did not stop", done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        for (HttpRequestFuture<String> future : new ArrayList<>(all)) {
            assertTrue(future.isDone());
            if (!future.isSuccess()) {
                assertEquals(HttpRequestFuture.SHUTTING_DOWN, future.getCause());
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
