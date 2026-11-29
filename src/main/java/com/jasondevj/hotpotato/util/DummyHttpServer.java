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

package com.jasondevj.hotpotato.util;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.GlobalEventExecutor;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small HTTP/1.1 server for tests and examples. Responds to every request with a fixed body and can misbehave on
 * purpose: random connection drops, response latency, chunked bodies, 1xx interim responses and closing connections
 * after a number of responses.
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class DummyHttpServer {

    // configuration defaults -----------------------------------------------------------------------------------------

    private static final float FAILURE_PROBABILITY = 0.0f;
    private static final long RESPONSE_LATENCY = 0;
    private static final String CONTENT =
            "<breakfast_menu> \n" +
            "\t<food> \n" +
            "\t\t<name>Belgian Waffles</name> \n" +
            "\t\t<price>$5.95</price> \n" +
            "\t\t<description>two of our famous Belgian Waffles with plenty of real maple syrup</description> \n" +
            "\t\t<calories>650</calories> \n" +
            "\t</food> \n" +
            "\t<food> \n" +
            "\t\t<name>Strawberry Belgian Waffles</name> \n" +
            "\t\t<price>$7.95</price> \n" +
            "\t\t<description>light Belgian waffles covered with strawberries and whipped cream</description> \n" +
            "\t\t<calories>900</calories> \n" +
            "\t</food> \n" +
            "\t<food> \n" +
            "\t\t<name>Berry-Berry Belgian Waffles</name> \n" +
            "\t\t<price>$8.95</price> \n" +
            "\t\t<description>light Belgian waffles covered with an assortment of fresh berries and " +
            "whipped cream</description> \n" +
            "\t\t<calories>900</calories> \n" +
            "\t</food> \n" +
            "\t<food> \n" +
            "\t\t<name>French Toast</name> \n" +
            "\t\t<price>$4.50</price> \n" +
            "\t\t<description>thick slices made from our homemade sourdough bread</description> \n" +
            "\t\t<calories>600</calories> \n" +
            "\t</food> \n" +
            "\t<food> \n" +
            "\t\t<name>Homestyle Breakfast</name> \n" +
            "\t\t<price>$6.95</price> \n" +
            "\t\t<description>two eggs, bacon or sausage, toast, and our ever-popular hash browns</description> \n" +
            "\t\t<calories>950</calories> \n" +
            "\t</food> \n" +
            "</breakfast_menu> ";

    // configuration --------------------------------------------------------------------------------------------------

    private final String host;
    private final int port;
    private float failureProbability = FAILURE_PROBABILITY;
    private long responseLatency = RESPONSE_LATENCY;
    private String content = CONTENT;
    private boolean chunkedResponses;
    private boolean sendInformationalResponse;
    private int closeAfterResponses;

    // internal vars --------------------------------------------------------------------------------------------------

    private EventLoopGroup group;
    private ChannelGroup channels;
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicInteger requestsReceived = new AtomicInteger();
    private volatile boolean running;
    private volatile int boundPort;

    // constructors ---------------------------------------------------------------------------------------------------

    public DummyHttpServer(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public DummyHttpServer(int port) {
        this(null, port);
    }

    // public methods -------------------------------------------------------------------------------------------------

    public boolean init() {
        this.group = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
        this.channels = new DefaultChannelGroup("hotpotato-http-server-" + Integer.toHexString(this.hashCode()),
                                                GlobalEventExecutor.INSTANCE);
        byte[] body = this.content.getBytes(StandardCharsets.UTF_8);

        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(this.group)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline()
                                .addLast("codec", new HttpServerCodec())
                                .addLast("aggregator", new HttpObjectAggregator(5242880))
                                .addLast("handler", new RequestHandler(body));
                    }
                });

        InetSocketAddress address = this.host == null ? new InetSocketAddress(this.port) :
                                    new InetSocketAddress(this.host, this.port);
        try {
            Channel serverChannel = bootstrap.bind(address).sync().channel();
            this.channels.add(serverChannel);
            this.boundPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
            this.running = serverChannel.isActive();
        } catch (Exception e) {
            this.group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            this.running = false;
        }
        return this.running;
    }

    public void terminate() {
        if (!this.running) {
            return;
        }

        this.running = false;
        this.channels.close().awaitUninterruptibly();
        this.group.shutdownGracefully(0, 1, TimeUnit.SECONDS).awaitUninterruptibly();
    }

    // getters & setters ----------------------------------------------------------------------------------------------

    /**
     * The port actually bound, useful when the server was created with port 0 (any free port).
     */
    public int getPort() {
        return this.boundPort == 0 ? this.port : this.boundPort;
    }

    public float getFailureProbability() {
        return this.failureProbability;
    }

    /**
     * Probability (0 to 1) of closing the connection instead of answering a request.
     */
    public void setFailureProbability(float failureProbability) {
        this.failureProbability = Math.max(0, Math.min(1, failureProbability));
    }

    public long getResponseLatency() {
        return this.responseLatency;
    }

    public void setResponseLatency(long responseLatency) {
        this.responseLatency = responseLatency;
    }

    public String getContent() {
        return this.content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public boolean isChunkedResponses() {
        return this.chunkedResponses;
    }

    /**
     * Whether bodies are sent with chunked transfer-encoding (in two chunks) instead of a Content-Length.
     */
    public void setChunkedResponses(boolean chunkedResponses) {
        this.chunkedResponses = chunkedResponses;
    }

    public boolean isSendInformationalResponse() {
        return this.sendInformationalResponse;
    }

    /**
     * Whether every response is preceded by a {@code 102 Processing} interim response.
     */
    public void setSendInformationalResponse(boolean sendInformationalResponse) {
        this.sendInformationalResponse = sendInformationalResponse;
    }

    public int getCloseAfterResponses() {
        return this.closeAfterResponses;
    }

    /**
     * Close each connection (with {@code Connection: close}) after this many responses; 0 never closes. Pipelined
     * requests sent after that response are left unanswered, like a server hitting its keep-alive request limit.
     */
    public void setCloseAfterResponses(int closeAfterResponses) {
        this.closeAfterResponses = closeAfterResponses;
    }

    public int getErrors() {
        return this.errors.get();
    }

    public int getRequestsReceived() {
        return this.requestsReceived.get();
    }

    public boolean isRunning() {
        return this.running;
    }

    // private classes ------------------------------------------------------------------------------------------------

    private final class RequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

        private final byte[] body;
        private int responses;
        private boolean closing;

        private RequestHandler(byte[] body) {
            this.body = body;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            channels.add(ctx.channel());
            ctx.fireChannelActive();
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
            requestsReceived.incrementAndGet();
            if (this.closing) {
                return;
            }
            if (ThreadLocalRandom.current().nextFloat() < failureProbability) {
                errors.incrementAndGet();
                this.closing = true;
                ctx.close();
                return;
            }

            boolean keepAlive = HttpUtil.isKeepAlive(request);
            this.responses++;
            boolean close = !keepAlive || ((closeAfterResponses > 0) && (this.responses >= closeAfterResponses));
            this.closing = close;
            HttpVersion version = request.protocolVersion();
            if (responseLatency > 0) {
                ctx.executor().schedule(() -> this.respond(ctx, version, close), responseLatency,
                                        TimeUnit.MILLISECONDS);
            } else {
                this.respond(ctx, version, close);
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }

        private void respond(ChannelHandlerContext ctx, HttpVersion version, boolean close) {
            if (sendInformationalResponse) {
                ctx.write(new DefaultFullHttpResponse(version, HttpResponseStatus.PROCESSING));
            }

            HttpResponseStatus status = HttpResponseStatus.ACCEPTED;
            if (chunkedResponses) {
                HttpResponse response = new DefaultHttpResponse(version, status);
                response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/xml; charset=UTF-8");
                HttpUtil.setTransferEncodingChunked(response, true);
                this.closeHeader(response, close);
                int half = this.body.length / 2;
                ctx.write(response);
                ctx.write(new DefaultHttpContent(Unpooled.wrappedBuffer(this.body, 0, half)));
                this.finish(ctx.writeAndFlush(new DefaultLastHttpContent(
                        Unpooled.wrappedBuffer(this.body, half, this.body.length - half))), close);
            } else {
                ByteBuf content = Unpooled.wrappedBuffer(this.body);
                FullHttpResponse response = new DefaultFullHttpResponse(version, status, content);
                response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/xml; charset=UTF-8");
                HttpUtil.setContentLength(response, this.body.length);
                this.closeHeader(response, close);
                this.finish(ctx.writeAndFlush(response), close);
            }
        }

        private void closeHeader(HttpResponse response, boolean close) {
            if (close) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            }
        }

        private void finish(ChannelFuture write, boolean close) {
            if (close) {
                write.addListener(ChannelFutureListener.CLOSE);
            }
        }
    }

    // main -----------------------------------------------------------------------------------------------------------

    public static void main(String[] args) {
        String host = args.length >= 1 ? args[0] : null;
        int port = args.length >= 2 ? Integer.parseInt(args[1]) : 80;
        float failureProbability = args.length >= 3 ? Float.parseFloat(args[2]) : 0.0f;

        DummyHttpServer server = new DummyHttpServer(host, port);
        server.setFailureProbability(failureProbability);
        if (!server.init()) {
            System.err.println("Failed to bind server to " + (host == null ? '*' : host) + ":" + port);
            return;
        }
        System.out.println("Server bound to " + (host == null ? '*' : host) + ":" + port +
                           " (FP: " + failureProbability + ")");
        Runtime.getRuntime().addShutdownHook(new Thread(server::terminate));
    }
}
