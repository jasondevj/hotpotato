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
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpDecoderConfig;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The parser must accept and reject exactly what Netty's HttpClientCodec did with the client's configuration, and
 * produce the same responses (status, version, headers in order, body), however the input is split into reads.
 */
public class ResponseParserTest {

    private static final HttpMethod[] GETS = {HttpMethod.GET, HttpMethod.GET, HttpMethod.GET, HttpMethod.GET};

    private record Case(String name, String input, boolean endOfInput, HttpMethod... methods) {
        Case(String name, String input, HttpMethod... methods) {
            this(name, input, false, methods.length == 0 ? GETS : methods);
        }
    }

    private static final List<Case> VALID = List.of(
            new Case("content-length", "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nhello"),
            new Case("pipelined", "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\na" +
                                  "HTTP/1.1 404 Not Found\r\nContent-Length: 2\r\n\r\nbb" +
                                  "HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n"),
            new Case("chunked", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n" +
                                "0\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"),
            new Case("chunked, upper case size", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nA\r\n" +
                                                 "0123456789\r\n0\r\n\r\n"),
            new Case("chunk extensions", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;foo=bar\r\nhello\r\n" +
                                         "3 ;a=\"q\\\"x\" ; b\r\nabc\r\n0;last\r\n\r\n"),
            new Case("trailers", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nhi\r\n0\r\n" +
                                 "X-Checksum: abc\r\nX-Other: 1\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n"),
            new Case("gzip, chunked", "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip, chunked\r\n\r\n1\r\nx\r\n0\r\n\r\n"),
            new Case("no content", "HTTP/1.1 204 No Content\r\nContent-Length: 10\r\n\r\n" +
                                   "HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n" +
                                   "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nz"),
            new Case("head", "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc",
                     HttpMethod.HEAD, HttpMethod.GET),
            new Case("head, chunked", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nX: y\r\n\r\n" +
                                      "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nq", HttpMethod.HEAD, HttpMethod.GET),
            new Case("100 continue", "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"),
            new Case("103 early hints", "HTTP/1.1 103 Early Hints\r\nLink: </s.css>\r\n\r\n" +
                                        "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n"),
            new Case("http/1.0", "HTTP/1.0 200 OK\r\nContent-Length: 4\r\nConnection: keep-alive\r\n\r\nabcd"),
            new Case("until close", "HTTP/1.1 200 OK\r\nX: 1\r\n\r\nall of this is the body", true, GETS),
            new Case("until close, http/1.0", "HTTP/1.0 200 OK\r\n\r\nbody", true, GETS),
            new Case("folded header", "HTTP/1.1 200 OK\r\nX-Folded: a\r\n  b \r\n\tc\r\nContent-Length: 0\r\n\r\n"),
            new Case("space before colon", "HTTP/1.1 200 OK\r\nContent-Length : 2\r\n\r\nab"),
            new Case("mixed case", "HTTP/1.1 200 OK\r\ncontent-LENGTH: 3\r\nTRANSFER-encoding: identity\r\n\r\nabc",
                     true, GETS),
            new Case("custom reason", "HTTP/1.1 200 Fine\r\nContent-Length: 0\r\n\r\n"),
            new Case("empty reason", "HTTP/1.1 200 \r\nContent-Length: 0\r\n\r\n"),
            new Case("no reason", "HTTP/1.1 404\r\nContent-Length: 0\r\n\r\n"),
            new Case("unknown status", "HTTP/1.1 299 Whatever\r\nContent-Length: 0\r\n\r\n" +
                                       "HTTP/1.1 599 \r\nContent-Length: 0\r\n\r\n"),
            new Case("leading empty lines", "\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"),
            new Case("obs-text value", "HTTP/1.1 200 OK\r\nX-Latin: café ÿ\r\nContent-Length: 0\r\n\r\n"),
            new Case("empty value", "HTTP/1.1 200 OK\r\nX-Empty:\r\nX-Spaces:   \r\nContent-Length: 0\r\n\r\n"),
            new Case("tabs around value", "HTTP/1.1 200 OK\r\nX:\t v \t\r\nContent-Length: 0\r\n\r\n"),
            new Case("zero length", "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"),
            new Case("leading zeros", "HTTP/1.1 200 OK\r\nContent-Length: 003\r\n\r\nabc"),
            new Case("switching protocols", "HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\n\r\n"),
            new Case("quote in extension name", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
                                                "5;\"x\r\nhello\r\n0\r\n\r\n"),
            new Case("connect", "HTTP/1.1 200 Connection Established\r\n\r\n", HttpMethod.CONNECT),
            new Case("keep-alive header", "HTTP/1.1 200 OK\r\nKeep-Alive: timeout=5, max=100\r\nContent-Length: 0\r\n\r\n"),
            new Case("connection close", "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok"),
            new Case("big body", "HTTP/1.1 200 OK\r\nContent-Length: 300\r\n\r\n" + "x".repeat(300)),
            new Case("long values", "HTTP/1.1 200 OK\r\nX-Long: " + "abcdefgh".repeat(9) + "\r\nX-Tab: 0123456789\t0123456789 \r\n" +
                                    "X-Latin: 0123456789\u00e9\u00ff0123456789\r\nX-Spaces: a       b\r\n" +
                                    "Content-Length: 0\r\n\r\n"),
            new Case("value length 8", "HTTP/1.1 200 OK\r\nA: 12345678\r\nB: 1234567\r\nC: 123456789\r\nContent-Length: 0\r\n\r\n"),
            new Case("big chunk", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n12c\r\n" + "y".repeat(300) +
                                  "\r\n0\r\n\r\n"));

    private static final List<Case> INVALID = List.of(
            new Case("bare LF", "HTTP/1.1 200 OK\nContent-Length: 0\n\n"),
            new Case("bare LF in headers", "HTTP/1.1 200 OK\r\nContent-Length: 0\n\r\n"),
            new Case("two content-lengths", "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\nhello"),
            new Case("content-length list", "HTTP/1.1 200 OK\r\nContent-Length: 5, 5\r\n\r\nhello"),
            new Case("content-length text", "HTTP/1.1 200 OK\r\nContent-Length: abc\r\n\r\n"),
            new Case("content-length plus", "HTTP/1.1 200 OK\r\nContent-Length: +5\r\n\r\nhello"),
            new Case("content-length minus", "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n"),
            new Case("content-length suffix", "HTTP/1.1 200 OK\r\nContent-Length: 5x\r\n\r\nhello"),
            new Case("chunked and length", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n" +
                                           "5\r\nhello\r\n0\r\n\r\n"),
            new Case("chunked in 1.0", "HTTP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"),
            new Case("chunked not last", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n"),
            new Case("chunked twice", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n" +
                                      "\r\n0\r\n\r\n"),
            new Case("bad chunk size", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n"),
            new Case("chunk size trailing space", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5 \r\nhello\r\n"),
            new Case("empty chunk size", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\n"),
            new Case("bad chunk extension", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;a=(x\r\nhello\r\n"),
            new Case("folded content-length", "HTTP/1.1 200 OK\r\nContent-Length:\r\n 2\r\n\r\nab"),
            new Case("unterminated quoted extension", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
                                                      "5;a=\"x\r\nhello\r\n"),
            new Case("chunk without CRLF", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhelloXX0\r\n\r\n"),
            new Case("chunk size bare LF", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\nhello\r\n"),
            new Case("chunk size overflow", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nffffffffff\r\n"),
            new Case("no colon", "HTTP/1.1 200 OK\r\nBogus\r\n\r\n"),
            new Case("bad header name", "HTTP/1.1 200 OK\r\nBad@Name: x\r\n\r\n"),
            new Case("control char in value", "HTTP/1.1 200 OK\r\nX: a\u0001b\r\n\r\n"),
            new Case("CR in value", "HTTP/1.1 200 OK\r\nX: a\rb\r\nContent-Length: 0\r\n\r\n"),
            new Case("control char deep in long value", "HTTP/1.1 200 OK\r\nX: 0123456789abcdef\u0001xyz\r\n\r\n"),
            new Case("DEL deep in long value", "HTTP/1.1 200 OK\r\nX: 0123456789abcdefghijklmn\u007f\r\n\r\n"),
            new Case("CR deep in long value", "HTTP/1.1 200 OK\r\nX: 0123456789abcdefg\rhijk\r\nContent-Length: 0\r\n\r\n"),
            new Case("bare LF after long value", "HTTP/1.1 200 OK\r\nX: 0123456789abcdefghij\nContent-Length: 0\r\n\r\n"),
            new Case("DEL in value", "HTTP/1.1 200 OK\r\nX: a\u007fb\r\n\r\n"),
            new Case("fold first", "HTTP/1.1 200 OK\r\n folded: x\r\n\r\n"),
            new Case("not a status line", "FOO\r\n\r\n"),
            new Case("bad status code", "HTTP/1.1 abc OK\r\n\r\n"),
            new Case("control char ends status line", "HTTP/1.1 200 OK\u0001\r\n\r\n"),
            new Case("control char starts", "\u0001HTTP/1.1 200 OK\r\n\r\n"),
            new Case("status line too long", "HTTP/1.1 200 " + "x".repeat(5000) + "\r\n\r\n"),
            new Case("headers too large", "HTTP/1.1 200 OK\r\nX: " + "x".repeat(9000) + "\r\n\r\n"),
            new Case("trailer without colon", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nBad\r\n\r\n"));

    // tests ----------------------------------------------------------------------------------------------------------

    @Test
    public void testValidResponsesMatchNetty() {
        List<String> mismatches = new ArrayList<>();
        for (Case c : VALID) {
            Outcome expected = netty(c, 8192);
            Outcome actual = ours(c, 8192, wholeRead(c));
            if (expected.failed || !expected.equals(actual)) {
                mismatches.add(c.name() + ": netty " + expected + " / ours " + actual);
            }
        }
        assertEquals(List.of(), mismatches);
    }

    @Test
    public void testInvalidResponsesFailLikeNetty() {
        List<String> mismatches = new ArrayList<>();
        for (Case c : INVALID) {
            Outcome expected = netty(c, 8192);
            Outcome actual = ours(c, 8192, wholeRead(c));
            if (!expected.failed || !expected.equals(actual)) {
                mismatches.add(c.name() + ": netty " + expected + " / ours " + actual);
            }
        }
        assertEquals(List.of(), mismatches);
    }

    @Test
    public void testReusedHeadsGiveTheSameResult() {
        List<Case> all = new ArrayList<>(VALID);
        all.addAll(INVALID);
        for (Case c : all) {
            assertEquals(c.name(), ours(c, 8192, wholeRead(c)), ours(c, 8192, wholeRead(c), false));
            if (c.input().length() < 1000) {
                for (int split = 1; split < c.input().length(); split++) {
                    assertEquals(c.name() + " split at " + split, ours(c, 8192, wholeRead(c)),
                                 ours(c, 8192, new int[]{split}, false));
                }
            }
        }
    }

    @Test
    public void testEverySplitPointGivesTheSameResult() throws Exception {
        List<Case> all = new ArrayList<>(VALID);
        all.addAll(INVALID);
        for (Case c : all) {
            if (c.input().length() > 1000) {
                continue;
            }
            Outcome expected = ours(c, 8192, wholeRead(c));
            for (int split = 1; split < c.input().length(); split++) {
                assertEquals(c.name() + " split at " + split, expected, ours(c, 8192, new int[]{split}));
            }
        }
    }

    @Test
    public void testRandomFragmentationGivesTheSameResult() throws Exception {
        Random random = new Random(42);
        List<Case> all = new ArrayList<>(VALID);
        all.addAll(INVALID);
        for (Case c : all) {
            Outcome expected = ours(c, 8192, wholeRead(c));
            for (int round = 0; round < 50; round++) {
                int[] cuts = random.ints(1 + random.nextInt(8), 1, Math.max(2, c.input().length())).sorted().distinct()
                                   .toArray();
                assertEquals(c.name() + " cut at " + Arrays.toString(cuts), expected, ours(c, 8192, cuts));
            }
        }
    }

    @Test
    public void testBodyPiecesRespectMaxChunkSize() {
        List<String> mismatches = new ArrayList<>();
        for (Case c : VALID) {
            Outcome expected = netty(c, 16);
            Outcome actual = ours(c, 16, wholeRead(c));
            if (!expected.equals(actual) || (actual.largestPiece > 16)) {
                mismatches.add(c.name() + ": netty " + expected + " / ours " + actual + " largest piece " +
                               actual.largestPiece);
            }
        }
        assertEquals(List.of(), mismatches);
    }

    @Test
    public void testKeepAlive() throws Exception {
        assertEquals(List.of(true), keepAlive("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(List.of(false), keepAlive("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(List.of(false), keepAlive("HTTP/1.1 200 OK\r\nConnection: Upgrade, CLOSE\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(List.of(false), keepAlive("HTTP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(List.of(true), keepAlive("HTTP/1.0 200 OK\r\nConnection: Keep-Alive\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(List.of(false), keepAlive("HTTP/1.1 101 Switching Protocols\r\n\r\n"));
    }

    @Test
    public void testNothingIsParsedAfterAResponseThatEndsTheConnection() throws Exception {
        Recorder recorder = new Recorder(GETS);
        ResponseParser parser = new ResponseParser(recorder, 4096, 8192, 8192);
        parser.feed(bytes("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\ngarbage that is not HTTP"),
                    ByteBufAllocator.DEFAULT);
        assertEquals(1, recorder.completed.size());
    }

    @Test
    public void testKeepAliveTimeout() throws Exception {
        assertEquals(5, keepAliveTimeout("HTTP/1.1 200 OK\r\nKeep-Alive: timeout=5, max=100\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(7, keepAliveTimeout("HTTP/1.1 200 OK\r\nKeep-Alive: max=3, Timeout = 7\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(-1, keepAliveTimeout("HTTP/1.1 200 OK\r\nKeep-Alive: max=3\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(-1, keepAliveTimeout("HTTP/1.1 200 OK\r\nKeep-Alive: timeout=x\r\nContent-Length: 0\r\n\r\n"));
        assertEquals(-1, keepAliveTimeout("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"));
    }

    @Test(expected = ResponseParser.UnsolicitedResponseException.class)
    public void testUnsolicitedResponse() throws Exception {
        new ResponseParser(new Recorder(), 4096, 8192, 8192)
                .feed(bytes("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"), ByteBufAllocator.DEFAULT);
    }

    @Test
    public void testHeadersAreBuiltOnceAndShared() throws Exception {
        Recorder recorder = new Recorder(GETS);
        new ResponseParser(recorder, 4096, 8192, 8192)
                .feed(bytes("HTTP/1.1 200 OK\r\nA: 1\r\nContent-Length: 0\r\n\r\n"), ByteBufAllocator.DEFAULT);
        HttpResponse response = recorder.heads.get(0);
        assertTrue(response.headers() == response.headers());
        assertEquals("1", response.headers().get("a"));
        response.headers().set("B", "2");
        assertEquals("2", response.headers().get("b"));
    }

    // harness --------------------------------------------------------------------------------------------------------

    private static final class Outcome {
        final List<String> responses = new ArrayList<>();
        boolean failed;
        int largestPiece;

        @Override
        public boolean equals(Object o) {
            return (o instanceof Outcome other) && other.responses.equals(this.responses) &&
                   (other.failed == this.failed);
        }

        @Override
        public int hashCode() {
            return this.responses.hashCode();
        }

        @Override
        public String toString() {
            return (this.failed ? "FAILED after " : "") + this.responses;
        }
    }

    private static String describe(HttpResponse response, byte[] body) {
        StringBuilder text = new StringBuilder().append(response.protocolVersion().text()).append(' ')
                                                .append(response.status().code()).append(" '")
                                                .append(response.status().reasonPhrase()).append("' ");
        for (Map.Entry<String, String> header : response.headers()) {
            text.append('[').append(header.getKey()).append(": ").append(header.getValue()).append(']');
        }
        return text.append(" body=").append(new String(body, StandardCharsets.ISO_8859_1)).toString();
    }

    private static Outcome netty(Case c, int maxChunkSize) {
        HttpDecoderConfig config = new HttpDecoderConfig().setMaxInitialLineLength(4096).setMaxHeaderSize(8192)
                                                          .setMaxChunkSize(maxChunkSize);
        EmbeddedChannel channel = new EmbeddedChannel(new HttpClientCodec(config, false, false));
        for (HttpMethod method : c.methods()) {
            channel.writeOutbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, "/"));
        }
        channel.releaseOutbound();
        channel.writeInbound(bytes(c.input()));
        if (c.endOfInput()) {
            channel.finish();
        }

        Outcome outcome = new Outcome();
        HttpResponse current = null;
        boolean informational = false;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Object message;
        while ((message = channel.readInbound()) != null) {
            try {
                if ((message instanceof HttpObject object) && object.decoderResult().isFailure()) {
                    outcome.failed = true;
                    break;
                }
                if (message instanceof HttpResponse response) {
                    int code = response.status().code();
                    informational = (code >= 100) && (code < 200) && (code != 101);
                    if (!informational) {
                        current = response;
                        body.reset();
                    }
                }
                if ((message instanceof HttpContent content) && !informational && (current != null)) {
                    ByteBuf data = content.content();
                    outcome.largestPiece = Math.max(outcome.largestPiece, data.readableBytes());
                    data.getBytes(data.readerIndex(), body, data.readableBytes());
                    if (message instanceof LastHttpContent) {
                        outcome.responses.add(describe(current, body.toByteArray()));
                        current = null;
                    }
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                ReferenceCountUtil.release(message);
            }
        }
        channel.finishAndReleaseAll();
        return outcome;
    }

    private static int[] wholeRead(Case c) {
        return new int[0];
    }

    private static Outcome ours(Case c, int maxChunkSize, int[] cuts) {
        return ours(c, maxChunkSize, cuts, true);
    }

    private static Outcome ours(Case c, int maxChunkSize, int[] cuts, boolean keepHeads) {
        Recorder recorder = new Recorder(c.methods());
        recorder.keepHeads = keepHeads;
        ResponseParser parser = new ResponseParser(recorder, 4096, 8192, maxChunkSize);
        byte[] input = c.input().getBytes(StandardCharsets.ISO_8859_1);
        int from = 0;
        try {
            for (int i = 0; i <= cuts.length; i++) {
                int to = i < cuts.length ? cuts[i] : input.length;
                ByteBuf read = Unpooled.wrappedBuffer(Arrays.copyOfRange(input, from, to));
                try {
                    parser.feed(read, ByteBufAllocator.DEFAULT);
                } finally {
                    read.release();
                }
                from = to;
            }
            if (c.endOfInput()) {
                parser.endOfInput();
            }
        } catch (Exception e) {
            recorder.outcome.failed = true;
        } finally {
            parser.release();
        }
        return recorder.outcome;
    }

    private static List<Boolean> keepAlive(String input) throws Exception {
        Recorder recorder = new Recorder(GETS);
        new ResponseParser(recorder, 4096, 8192, 8192).feed(bytes(input), ByteBufAllocator.DEFAULT);
        return recorder.keepAlive;
    }

    private static int keepAliveTimeout(String input) throws Exception {
        Recorder recorder = new Recorder(GETS);
        ResponseParser parser = new ResponseParser(recorder, 4096, 8192, 8192);
        parser.feed(bytes(input), ByteBufAllocator.DEFAULT);
        return parser.keepAliveTimeoutSeconds();
    }

    private static ByteBuf bytes(String text) {
        return Unpooled.wrappedBuffer(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static final class Recorder implements ResponseParser.Listener {

        final ArrayDeque<HttpMethod> methods;
        boolean keepHeads = true;
        final Outcome outcome = new Outcome();
        final List<HttpResponse> heads = new ArrayList<>();
        final List<String> completed = outcome.responses;
        final List<Boolean> keepAlive = new ArrayList<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private HttpResponse current;

        Recorder(HttpMethod... methods) {
            this.methods = new ArrayDeque<>(List.of(methods));
        }

        @Override
        public HttpMethod pendingMethod() {
            return this.methods.peek();
        }

        @Override
        public boolean keepsHead() {
            return this.keepHeads;
        }

        @Override
        public boolean onHead(ParsedHttpResponse response) {
            this.current = response;
            this.heads.add(response);
            this.body.reset();
            return true;
        }

        @Override
        public void onBody(ByteBuf buffer, int index, int length) {
            this.append(buffer, index, length);
        }

        @Override
        public void onEnd(ByteBuf buffer, int index, int length, boolean keepAlive) {
            this.append(buffer, index, length);
            this.completed.add(describe(this.current, this.body.toByteArray()));
            this.keepAlive.add(keepAlive);
            this.methods.poll();
        }

        private void append(ByteBuf buffer, int index, int length) {
            this.outcome.largestPiece = Math.max(this.outcome.largestPiece, length);
            byte[] bytes = new byte[length];
            buffer.getBytes(index, bytes);
            this.body.writeBytes(bytes);
        }
    }
}
