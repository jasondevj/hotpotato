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
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpRequestEncoder;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.AsciiString;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;

/**
 * The encoder must put exactly the bytes on the wire that Netty's HttpRequestEncoder did, and leave the caller's
 * request untouched.
 */
public class RequestEncoderTest {

    private record Case(String name, Supplier<HttpRequest> request) {
    }

    private static FullHttpRequest full(HttpMethod method, String uri, String body) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        request.headers().set(HttpHeaderNames.HOST, "example.com");
        return request;
    }

    private static final List<Case> CASES = List.of(
            new Case("get", () -> full(HttpMethod.GET, "/", "")),
            new Case("headers", () -> {
                FullHttpRequest request = full(HttpMethod.GET, "/path?q=1&r=2", "");
                request.headers().add("X-String", "value").add(new AsciiString("X-Ascii"), new AsciiString("ascii"))
                       .add("X-Number", 42).add("X-Multi", "a").add("X-Multi", "b")
                       .add(HttpHeaderNames.ACCEPT_ENCODING, HttpHeaderValues.GZIP_DEFLATE);
                return request;
            }),
            new Case("post body", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/submit", "a=1&b=2");
                request.headers().set(HttpHeaderNames.CONTENT_LENGTH, 7);
                return request;
            }),
            new Case("large body", () -> {
                FullHttpRequest request = full(HttpMethod.PUT, "/big", "z".repeat(RequestEncoder.COPY_BODY_LIMIT + 1));
                request.headers().set(HttpHeaderNames.CONTENT_LENGTH, RequestEncoder.COPY_BODY_LIMIT + 1);
                return request;
            }),
            new Case("chunked body", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/c", "hello chunked");
                request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                return request;
            }),
            new Case("chunked, mixed case, list", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/c", "x");
                request.headers().set("transfer-ENCODING", "gzip, Chunked");
                return request;
            }),
            new Case("chunked with trailers", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/c", "data");
                request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                request.trailingHeaders().set("X-Checksum", "abc");
                return request;
            }),
            new Case("chunked, empty body", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/c", "");
                request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                return request;
            }),
            new Case("large chunked body", () -> {
                FullHttpRequest request = full(HttpMethod.POST, "/c", "q".repeat(20000));
                request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                return request;
            }),
            new Case("headers only", () -> {
                HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/h");
                request.headers().set(HttpHeaderNames.HOST, "h");
                return request;
            }),
            new Case("headers only, chunked", () -> {
                HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/h");
                request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                return request;
            }),
            new Case("http/1.0", () -> new DefaultFullHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/old")),
            new Case("empty uri", () -> new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "")),
            new Case("absolute uri", () -> full(HttpMethod.GET, "http://example.com", "")),
            new Case("absolute uri with path", () -> full(HttpMethod.GET, "http://example.com/a/b", "")),
            new Case("absolute uri with query", () -> full(HttpMethod.GET, "http://example.com?x=/y", "")),
            new Case("absolute uri with path and query", () -> full(HttpMethod.GET, "http://example.com/p?x=1", "")),
            new Case("non-ascii uri", () -> full(HttpMethod.GET, "/café/日本", "")),
            new Case("latin-1 header value", () -> {
                FullHttpRequest request = full(HttpMethod.GET, "/", "");
                request.headers().set("X-Latin", "café");
                return request;
            }),
            new Case("custom method", () -> full(HttpMethod.valueOf("PURGE"), "/cache", "")),
            new Case("options *", () -> new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.OPTIONS, "*")));

    @Test
    public void testEncodesLikeNetty() {
        List<String> mismatches = new ArrayList<>();
        for (Case c : CASES) {
            String expected = netty(c.request().get());
            String actual = ours(List.of(c.request().get()));
            if (!expected.equals(actual)) {
                mismatches.add(c.name() + "\n  netty: " + expected + "\n  ours:  " + actual);
            }
        }
        assertEquals("", String.join("\n", mismatches));
    }

    @Test
    public void testBatchIsTheConcatenationOfItsRequests() {
        List<HttpRequest> requests = new ArrayList<>();
        StringBuilder expected = new StringBuilder();
        for (Case c : CASES) {
            requests.add(c.request().get());
            expected.append(netty(c.request().get()));
        }
        assertEquals(expected.toString(), ours(requests));
    }

    @Test
    public void testLeavesTheRequestUntouched() {
        FullHttpRequest request = full(HttpMethod.POST, "/p", "body");
        int readerIndex = request.content().readerIndex();
        int refCnt = request.refCnt();
        ours(List.of(request, request, request));
        assertEquals(readerIndex, request.content().readerIndex());
        assertEquals(refCnt, request.refCnt());

        FullHttpRequest large = full(HttpMethod.POST, "/p", "L".repeat(RequestEncoder.COPY_BODY_LIMIT * 2));
        ours(List.of(large, large));
        assertEquals(1, large.refCnt());
        assertEquals(0, large.content().readerIndex());
    }

    // harness --------------------------------------------------------------------------------------------------------

    private static String netty(HttpRequest request) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestEncoder());
        channel.writeOutbound(request);
        if (!(request instanceof FullHttpRequest)) {
            channel.writeOutbound(LastHttpContent.EMPTY_LAST_CONTENT);
        }
        return drain(channel);
    }

    private static String ours(List<HttpRequest> requests) {
        ContextCapture capture = new ContextCapture();
        EmbeddedChannel channel = new EmbeddedChannel(capture);
        RequestEncoder encoder = new RequestEncoder();
        for (HttpRequest request : requests) {
            encoder.encode(capture.ctx, request);
        }
        encoder.writePending(capture.ctx);
        capture.ctx.flush();
        return drain(channel);
    }

    private static String drain(EmbeddedChannel channel) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ByteBuf buf;
        while ((buf = channel.readOutbound()) != null) {
            byte[] chunk = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), chunk);
            bytes.writeBytes(chunk);
            buf.release();
        }
        channel.finishAndReleaseAll();
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    private static final class ContextCapture extends ChannelInboundHandlerAdapter {

        ChannelHandlerContext ctx;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }
    }
}
