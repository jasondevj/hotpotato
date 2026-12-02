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
import com.jasondevj.hotpotato.request.HttpRequestFutureListener;
import com.jasondevj.hotpotato.response.BodyAsStringProcessor;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class Http2FunctionalTest {

    private static final X509Bundle CERTIFICATE;

    static {
        try {
            CERTIFICATE = new CertificateBuilder().subject("CN=localhost").addSanDnsName("localhost").ecp256()
                                                  .setIsCertificateAuthority(true).buildSelfSigned();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private TestServer server;
    private DefaultHttpClient client;

    @After
    public void tearDown() {
        if (this.client != null) {
            this.client.terminate();
        }
        if (this.server != null) {
            this.server.close();
        }
    }

    private void start(TestServer server, Consumer<DefaultHttpClient> configure) {
        this.server = server;
        this.client = new DefaultHttpClient();
        configure.accept(this.client);
        assertTrue(this.client.init());
    }

    private static Consumer<DefaultHttpClient> tls(Http2Mode mode, Consumer<DefaultHttpClient> more) {
        return c -> {
            try {
                c.setUseSsl(true);
                c.setVerifyHostname(false);
                c.setHttp2Mode(mode);
                String[] protocols = mode == Http2Mode.PRIOR_KNOWLEDGE ?
                        new String[]{ApplicationProtocolNames.HTTP_2} :
                        new String[]{ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1};
                c.setSslContext(SslContextBuilder.forClient().trustManager(CERTIFICATE.toTrustManagerFactory())
                        .applicationProtocolConfig(new ApplicationProtocolConfig(
                                ApplicationProtocolConfig.Protocol.ALPN,
                                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT, protocols))
                        .build());
                more.accept(c);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
    }

    private HttpRequestFuture<String> execute(FullHttpRequest request) {
        return this.client.execute("127.0.0.1", this.server.port(), request, new BodyAsStringProcessor());
    }

    private static FullHttpRequest get(String path) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
    }

    private static <T> HttpRequestFuture<T> await(HttpRequestFuture<T> future) {
        assertTrue("request did not complete", future.awaitUninterruptibly(10000));
        return future;
    }

    private static void assertOk(HttpRequestFuture<String> future, String body) {
        await(future);
        assertTrue("request failed: " + future.getCause(), future.isSuccess());
        assertEquals(200, future.getResponseStatusCode());
        assertEquals(body, future.getProcessedResult());
        assertEquals(2, future.getResponse().protocolVersion().majorVersion());
    }

    @Test
    public void testPriorKnowledgeMultiplexesOneConnection() {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
        });
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            futures.add(this.execute(get("/echo/" + i)));
        }
        for (int i = 0; i < futures.size(); i++) {
            assertOk(futures.get(i), "GET /echo/" + i);
        }
        assertEquals(1, this.server.connections.get());
    }

    @Test
    public void testStreamsAreConcurrent() {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
        });
        // The server answers none of these until all 50 are open at once.
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            futures.add(this.execute(get("/gather/50")));
        }
        for (HttpRequestFuture<String> future : futures) {
            assertOk(future, "GET /gather/50");
        }
        assertEquals(1, this.server.connections.get());
    }

    @Test
    public void testHttp11OverTlsChecksTheHostNameUnlessToldNotTo() {
        this.start(TestServer.http11Only(), c -> {
            try {
                c.setUseSsl(true);
                c.setSslContext(SslContextBuilder.forClient().trustManager(CERTIFICATE.toTrustManagerFactory()).build());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        // The certificate is for "localhost", the client connects to 127.0.0.1.
        HttpRequestFuture<String> verified = await(this.execute(get("/checked")));
        assertSame(HttpRequestFuture.CANNOT_CONNECT, verified.getCause());
        this.client.terminate();

        this.client = new DefaultHttpClient();
        this.client.setUseSsl(true);
        this.client.setVerifyHostname(false);
        try {
            this.client.setSslContext(SslContextBuilder.forClient().trustManager(CERTIFICATE.toTrustManagerFactory())
                                                       .build());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertTrue(this.client.init());
        HttpRequestFuture<String> unverified = await(this.execute(get("/unchecked")));
        assertTrue(String.valueOf(unverified.getCause()), unverified.isSuccess());
        assertEquals("HTTP/1.1 GET /unchecked", unverified.getProcessedResult());
    }

    @Test
    public void testNegotiatedOverTls() {
        this.start(new TestServer(true, 100), tls(Http2Mode.NEGOTIATED, c -> c.setMaxConnectionsPerHost(1)));
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            futures.add(this.execute(get("/tls/" + i)));
        }
        for (int i = 0; i < futures.size(); i++) {
            assertOk(futures.get(i), "GET /tls/" + i);
        }
        assertEquals(1, this.server.connections.get());
    }

    @Test
    public void testNegotiationFallsBackToHttp11() {
        this.start(TestServer.http11Only(), tls(Http2Mode.NEGOTIATED, c -> {}));
        HttpRequestFuture<String> future = await(this.execute(get("/old")));
        assertTrue(String.valueOf(future.getCause()), future.isSuccess());
        assertEquals("HTTP/1.1 GET /old", future.getProcessedResult());
        assertEquals(1, future.getResponse().protocolVersion().majorVersion());
    }

    @Test
    public void testPriorKnowledgeOverTlsRefusesHttp11() {
        this.start(TestServer.http11Only(), tls(Http2Mode.PRIOR_KNOWLEDGE, c -> {}));
        HttpRequestFuture<String> future = await(this.execute(get("/old")));
        assertFalse(future.isSuccess());
    }

    @Test
    public void testPostBodyAndHeaders() {
        this.start(new TestServer(false, 100), c -> c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE));
        FullHttpRequest post = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/submit",
                Unpooled.copiedBuffer("payload", StandardCharsets.UTF_8));
        post.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain").set(HttpHeaderNames.CONNECTION, "keep-alive")
            .set("X-Custom", "yes");
        HttpRequestFuture<String> future = await(this.execute(post));
        assertOk(future, "POST /submit payload x-custom=yes connection=null");
        assertEquals("h2-test", future.getResponse().headers().get("server"));
        assertEquals(1, post.refCnt());
        assertEquals(0, post.content().readerIndex());
    }

    @Test
    public void testLargeBodiesAreFlowControlled() {
        this.start(new TestServer(false, 100), c -> c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE));
        String big = "b".repeat(5 * 1024 * 1024);
        FullHttpRequest post = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/size",
                Unpooled.copiedBuffer(big, StandardCharsets.UTF_8));
        assertOk(this.execute(post), String.valueOf(big.length()));
        assertOk(this.execute(get("/big/" + (3 * 1024 * 1024))), "x".repeat(3 * 1024 * 1024));
    }

    @Test
    public void testTimeoutResetsOnlyItsStream() throws Exception {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
            c.setRequestTimeoutInMillis(300);
        });
        HttpRequestFuture<String> slow = this.execute(get("/never"));
        assertOk(this.execute(get("/echo/1")), "GET /echo/1");
        await(slow);
        assertSame(HttpRequestFuture.TIMED_OUT, slow.getCause());
        assertOk(this.execute(get("/echo/2")), "GET /echo/2");
        assertEquals(1, this.server.connections.get());
        assertTrue("server never saw the reset", this.server.awaitResets(1, 2000));
    }

    @Test
    public void testRefusedStreamsAreRetriedEvenForPost() {
        this.start(new TestServer(false, 100), c -> c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE));
        this.server.refuseFirst.set(3);
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            futures.add(this.execute(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/r" + i,
                    Unpooled.copiedBuffer("x", StandardCharsets.UTF_8))));
        }
        for (int i = 0; i < futures.size(); i++) {
            assertOk(futures.get(i), "POST /r" + i + " x x-custom=null connection=null");
        }
    }

    @Test
    public void testGoAwayMovesUnprocessedRequestsToANewConnection() {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
        });
        this.server.goAwayAfter.set(5);
        List<HttpRequestFuture<String>> futures = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            futures.add(this.execute(get("/g/" + i)));
        }
        for (int i = 0; i < futures.size(); i++) {
            assertOk(futures.get(i), "GET /g/" + i);
        }
        assertTrue(this.server.connections.get() >= 2);
    }

    @Test
    public void testRequestsChainedFromListeners() throws Exception {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
        });
        int chains = 50;
        int perChain = 40;
        CountDownLatch done = new CountDownLatch(chains);
        AtomicInteger failures = new AtomicInteger();
        for (int i = 0; i < chains; i++) {
            HttpRequestFutureListener<String> listener = new HttpRequestFutureListener<>() {
                int remaining = perChain;

                @Override
                public void operationComplete(HttpRequestFuture<String> future) {
                    if (!future.isSuccess()) {
                        failures.incrementAndGet();
                    }
                    if (--this.remaining == 0) {
                        done.countDown();
                    } else {
                        Http2FunctionalTest.this.execute(get("/chain")).addListener(this);
                    }
                }
            };
            this.execute(get("/chain")).addListener(listener);
        }
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertEquals(0, failures.get());
        assertEquals(1, this.server.connections.get());
    }

    @Test
    public void testExchangesOverHttp2() throws Exception {
        this.start(new TestServer(false, 100), c -> {
            c.setHttp2Mode(Http2Mode.PRIOR_KNOWLEDGE);
            c.setMaxConnectionsPerHost(1);
            c.setRequestTimeoutInMillis(300);
        });
        int chains = 20;
        CountDownLatch done = new CountDownLatch(chains);
        List<String> problems = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (int i = 0; i < chains; i++) {
            String path = (i == 0) ? "/never" : "/echo/" + i;
            new HttpExchange() {
                int remaining = 30;
                final StringBuilder body = new StringBuilder();

                void send(String target) {
                    Http2FunctionalTest.this.client.send("127.0.0.1", Http2FunctionalTest.this.server.port(),
                                                         get(target), this);
                }

                @Override
                protected boolean onHead(io.netty.handler.codec.http.HttpResponse head) {
                    this.body.setLength(0);
                    return true;
                }

                @Override
                protected void onBody(ByteBuf buffer, int index, int length) {
                    this.body.append(buffer.toString(index, length, StandardCharsets.UTF_8));
                }

                @Override
                protected void onComplete(io.netty.handler.codec.http.HttpResponse response) {
                    if ((response.protocolVersion().majorVersion() != 2) || !this.body.toString().startsWith("GET ")) {
                        problems.add("unexpected " + response + " " + this.body);
                    }
                    this.next();
                }

                @Override
                protected void onFailure(Throwable cause) {
                    if (cause != HttpRequestFuture.TIMED_OUT) {
                        problems.add(String.valueOf(cause));
                    }
                    this.next();
                }

                private void next() {
                    if (--this.remaining > 0) {
                        this.send(this.remaining % 10 == 0 ? "/never" : "/echo/x");
                    } else {
                        done.countDown();
                    }
                }
            }.send(path);
        }
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertEquals(List.of(), problems);
        assertEquals(1, this.server.connections.get());
    }

    // server ---------------------------------------------------------------------------------------------------------

    /**
     * HTTP/2 server on Netty's frame codec. Paths: /echo/... answers "METHOD /path", /big/N answers N bytes, /size
     * answers the request body's length, /never never answers. It can refuse streams and send GOAWAY on demand.
     */
    private static final class TestServer {

        final AtomicInteger connections = new AtomicInteger();
        final AtomicInteger resets = new AtomicInteger();
        final AtomicInteger refuseFirst = new AtomicInteger();
        final AtomicInteger goAwayAfter = new AtomicInteger(-1);
        private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        private final Channel channel;

        TestServer(boolean tls, int maxStreams) {
            this(tls, maxStreams, false);
        }

        static TestServer http11Only() {
            return new TestServer(true, 100, true);
        }

        private TestServer(boolean tls, int maxStreams, boolean http11Only) {
            SslContext ssl = null;
            if (tls) {
                try {
                    ssl = SslContextBuilder.forServer(CERTIFICATE.getKeyPair().getPrivate(), CERTIFICATE.getCertificate())
                            .applicationProtocolConfig(new ApplicationProtocolConfig(
                                    ApplicationProtocolConfig.Protocol.ALPN,
                                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                                    http11Only ? new String[]{ApplicationProtocolNames.HTTP_1_1} :
                                    new String[]{ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1}))
                            .build();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            SslContext sslContext = ssl;
            this.channel = new ServerBootstrap().group(this.group).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            TestServer.this.connections.incrementAndGet();
                            if (sslContext == null) {
                                TestServer.this.addHttp2(ch, maxStreams);
                                return;
                            }
                            ch.pipeline().addLast(sslContext.newHandler(ch.alloc()));
                            ch.pipeline().addLast(new ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1) {
                                @Override
                                protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
                                    if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                                        TestServer.this.addHttp2((SocketChannel) ctx.channel(), maxStreams);
                                    } else {
                                        ctx.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(1 << 20),
                                                               new Http11Handler());
                                    }
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0)).syncUninterruptibly().channel();
        }

        int port() {
            return ((InetSocketAddress) this.channel.localAddress()).getPort();
        }

        boolean awaitResets(int count, long millis) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while ((this.resets.get() < count) && (System.nanoTime() < end)) {
                Thread.sleep(10);
            }
            return this.resets.get() >= count;
        }

        void close() {
            this.channel.close().syncUninterruptibly();
            this.group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }

        private void addHttp2(SocketChannel ch, int maxStreams) {
            ch.pipeline().addLast(Http2FrameCodecBuilder.forServer()
                                          .initialSettings(Http2Settings.defaultSettings().maxConcurrentStreams(maxStreams))
                                          .build(),
                                  new Http2Handler());
        }

        private final class Http2Handler extends ChannelDuplexHandler {

            private final Map<Http2FrameStream, String> requests = new HashMap<>();
            private final Map<Http2FrameStream, ByteArrayOutputStream> bodies = new HashMap<>();
            private final List<Http2FrameStream> gathered = new ArrayList<>();
            private int served;

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                try {
                    if (msg instanceof Http2HeadersFrame headers) {
                        Http2FrameStream stream = headers.stream();
                        if (TestServer.this.refuseFirst.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                            ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM).stream(stream));
                            return;
                        }
                        CharSequence custom = headers.headers().get("x-custom");
                        CharSequence connection = headers.headers().get("connection");
                        this.requests.put(stream, headers.headers().method() + " " + headers.headers().path() + "|" +
                                                  "x-custom=" + custom + " connection=" + connection);
                        this.bodies.put(stream, new ByteArrayOutputStream());
                        if (headers.isEndStream()) {
                            this.respond(ctx, stream);
                        }
                    } else if (msg instanceof Http2DataFrame data) {
                        Http2FrameStream stream = data.stream();
                        ByteArrayOutputStream body = this.bodies.get(stream);
                        if (body != null) {
                            byte[] bytes = new byte[data.content().readableBytes()];
                            data.content().getBytes(data.content().readerIndex(), bytes);
                            body.writeBytes(bytes);
                        }
                        if (data.initialFlowControlledBytes() > 0) {
                            ctx.write(new DefaultHttp2WindowUpdateFrame(data.initialFlowControlledBytes()).stream(stream));
                        }
                        if (data.isEndStream() && (body != null)) {
                            this.respond(ctx, stream);
                        } else {
                            ctx.flush();
                        }
                    } else if (msg instanceof io.netty.handler.codec.http2.Http2ResetFrame) {
                        TestServer.this.resets.incrementAndGet();
                    }
                } finally {
                    ReferenceCountUtil.release(msg);
                }
            }

            private void respond(ChannelHandlerContext ctx, Http2FrameStream stream) {
                String[] request = this.requests.remove(stream).split("\\|");
                String requestLine = request[0];
                byte[] received = this.bodies.remove(stream).toByteArray();
                String path = requestLine.substring(requestLine.indexOf(' ') + 1);
                if (path.equals("/never")) {
                    return;
                }
                if (path.startsWith("/gather/")) {
                    this.gathered.add(stream);
                    if (this.gathered.size() < Integer.parseInt(path.substring(8))) {
                        return;
                    }
                    for (Http2FrameStream waiting : this.gathered) {
                        this.send(ctx, waiting, requestLine);
                    }
                    this.gathered.clear();
                    ctx.flush();
                    return;
                }
                String body;
                if (path.startsWith("/big/")) {
                    body = "x".repeat(Integer.parseInt(path.substring(5)));
                } else if (path.equals("/size")) {
                    body = String.valueOf(received.length);
                } else if (requestLine.startsWith("POST")) {
                    body = requestLine + " " + new String(received, StandardCharsets.UTF_8) + " " + request[1];
                } else {
                    body = requestLine;
                }
                this.send(ctx, stream, body);
                this.served++;
                if ((this.served == TestServer.this.goAwayAfter.get()) &&
                    TestServer.this.goAwayAfter.compareAndSet(this.served, -1)) {
                    ctx.write(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR));
                }
                ctx.flush();
            }

            private void send(ChannelHandlerContext ctx, Http2FrameStream stream, String body) {
                ctx.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("200").add("server", "h2-test"))
                                  .stream(stream));
                ctx.write(new DefaultHttp2DataFrame(Unpooled.copiedBuffer(body, StandardCharsets.UTF_8), true)
                                  .stream(stream));
            }
        }

        private static final class Http11Handler extends ChannelDuplexHandler {

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                FullHttpRequest request = (FullHttpRequest) msg;
                try {
                    ByteBuf body = Unpooled.copiedBuffer("HTTP/1.1 " + request.method() + " " + request.uri(),
                                                         StandardCharsets.UTF_8);
                    DefaultFullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                                                                   HttpResponseStatus.OK, body);
                    HttpUtil.setContentLength(response, body.readableBytes());
                    ctx.writeAndFlush(response);
                } finally {
                    request.release();
                }
            }
        }
    }
}
