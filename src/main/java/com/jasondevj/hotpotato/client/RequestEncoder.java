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
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AsciiString;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

/**
 * Encodes HTTP/1.1 requests into the bytes Netty's {@code HttpRequestEncoder} would produce, appending every request
 * of a write batch to one buffer so a pipelined batch goes out as a single message.
 * <p/>
 * The caller's request is only read, never retained or released: requests are often shared by threads, and their
 * reference count was the most contended cache line in the client. Bodies of up to {@value #COPY_BODY_LIMIT} bytes
 * are copied into the batch; larger ones are written as a retained duplicate of their own.
 * <p/>
 * Confined to one connection's event loop.
 *
 * @author Jason
 */
final class RequestEncoder {

    static final int COPY_BODY_LIMIT = 8192;

    private static final byte[] HTTP_1_1 = "HTTP/1.1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HTTP_1_0 = "HTTP/1.0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TRANSFER_ENCODING = "transfer-encoding".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHUNKED = "chunked".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final int INITIAL_BATCH_CAPACITY = 1024;

    private byte[] scratch = new byte[256];
    private int length;
    private ByteBuf batch;
    private boolean chunked;

    /**
     * Appends the request to the pending batch. Nothing is written until {@link #writePending} unless the request has
     * a large body, which goes out right away after the batch so far.
     */
    void encode(ChannelHandlerContext ctx, HttpRequest request) {
        this.length = 0;
        this.chunked = false;
        this.encodeHead(request);

        if (request instanceof FullHttpRequest full) {
            ByteBuf content = full.content();
            int size = content.readableBytes();
            if (this.chunked) {
                if (size > 0) {
                    this.putHex(size);
                    this.putCrlf();
                    this.appendBody(ctx, content, size);
                    this.putCrlf();
                }
                this.put((byte) '0');
                this.putCrlf();
                this.putHeaders(full.trailingHeaders(), false);
                this.putCrlf();
            } else if (size > 0) {
                this.appendBody(ctx, content, size);
            }
        } else if (this.chunked) {
            this.put((byte) '0');
            this.putCrlf();
            this.putCrlf();
        }
        this.flushScratch(ctx);
    }

    void writePending(ChannelHandlerContext ctx) {
        ByteBuf pending = this.batch;
        if (pending != null) {
            this.batch = null;
            ctx.write(pending, ctx.voidPromise());
        }
    }

    void release() {
        if (this.batch != null) {
            this.batch.release();
            this.batch = null;
        }
    }

    private void encodeHead(HttpRequest request) {
        AsciiString method = request.method().asciiName();
        int methodLength = method.length();
        this.ensure(methodLength);
        method.copy(0, this.scratch, this.length, methodLength);
        this.length += methodLength;

        String uri = request.uri();
        if (uri.isEmpty()) {
            this.put((byte) ' ');
            this.put((byte) '/');
            this.put((byte) ' ');
        } else {
            this.put((byte) ' ');
            this.putUri(uri);
            this.put((byte) ' ');
        }

        HttpVersion version = request.protocolVersion();
        if (version == HttpVersion.HTTP_1_1) {
            this.put(HTTP_1_1);
        } else if (version == HttpVersion.HTTP_1_0) {
            this.put(HTTP_1_0);
        } else {
            this.putLatin1(version.text());
        }
        this.putCrlf();
        this.putHeaders(request.headers(), true);
        this.putCrlf();
    }

    /**
     * Netty inserts the slash an absolute URI without a path needs (http://host?query becomes http://host/?query).
     */
    private void putUri(String uri) {
        int schemeEnd = uri.indexOf("://");
        if ((schemeEnd != -1) && (uri.charAt(0) != '/')) {
            int authorityStart = schemeEnd + 3;
            int query = uri.indexOf('?', authorityStart);
            if (query == -1) {
                if (uri.lastIndexOf('/') < authorityStart) {
                    this.putUtf8(uri);
                    this.put((byte) '/');
                    return;
                }
            } else if (uri.lastIndexOf('/', query) < authorityStart) {
                this.putUtf8(new StringBuilder(uri).insert(query, '/').toString());
                return;
            }
        }
        this.putUtf8(uri);
    }

    private void putHeaders(HttpHeaders headers, boolean detectChunked) {
        if (headers.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<CharSequence, CharSequence>> iterator = headers.iteratorCharSequence();
        while (iterator.hasNext()) {
            Map.Entry<CharSequence, CharSequence> header = iterator.next();
            CharSequence name = header.getKey();
            CharSequence value = header.getValue();
            int nameStart = this.length;
            this.putLatin1(name);
            if (detectChunked && (this.length - nameStart == TRANSFER_ENCODING.length) &&
                regionEqualsIgnoreCase(this.scratch, nameStart, TRANSFER_ENCODING)) {
                int valueStart = this.length + 2;
                this.put((byte) ':');
                this.put((byte) ' ');
                this.putLatin1(value);
                this.chunked |= containsChunkedToken(this.scratch, valueStart, this.length);
            } else {
                this.put((byte) ':');
                this.put((byte) ' ');
                this.putLatin1(value);
            }
            this.putCrlf();
        }
    }

    private void appendBody(ChannelHandlerContext ctx, ByteBuf content, int size) {
        if (size <= COPY_BODY_LIMIT) {
            this.flushScratch(ctx);
            this.batch(ctx, size).writeBytes(content, content.readerIndex(), size);
            return;
        }
        this.flushScratch(ctx);
        this.writePending(ctx);
        ctx.write(content.retainedDuplicate(), ctx.voidPromise());
    }

    private void flushScratch(ChannelHandlerContext ctx) {
        if (this.length > 0) {
            this.batch(ctx, this.length).writeBytes(this.scratch, 0, this.length);
            this.length = 0;
        }
    }

    private ByteBuf batch(ChannelHandlerContext ctx, int needed) {
        ByteBuf current = this.batch;
        if (current == null) {
            current = this.batch = ctx.alloc().directBuffer(Math.max(INITIAL_BATCH_CAPACITY, needed));
        }
        return current;
    }

    // scratch writers ------------------------------------------------------------------------------------------------

    private void ensure(int extra) {
        if (this.length + extra > this.scratch.length) {
            this.scratch = Arrays.copyOf(this.scratch, Math.max(this.scratch.length * 2, this.length + extra));
        }
    }

    private void put(byte b) {
        this.ensure(1);
        this.scratch[this.length++] = b;
    }

    private void put(byte[] bytes) {
        this.ensure(bytes.length);
        System.arraycopy(bytes, 0, this.scratch, this.length, bytes.length);
        this.length += bytes.length;
    }

    private void putCrlf() {
        this.ensure(2);
        this.scratch[this.length++] = '\r';
        this.scratch[this.length++] = '\n';
    }

    /**
     * Like Netty's header encoder: AsciiStrings are copied as they are, other characters are written as one byte each,
     * with anything above 0xFF replaced by '?'.
     */
    private void putLatin1(CharSequence text) {
        int size = text.length();
        this.ensure(size);
        byte[] bytes = this.scratch;
        int position = this.length;
        if (text instanceof AsciiString ascii) {
            ascii.copy(0, bytes, position, size);
        } else {
            for (int i = 0; i < size; i++) {
                char c = text.charAt(i);
                bytes[position + i] = c > 0xFF ? (byte) '?' : (byte) c;
            }
        }
        this.length = position + size;
    }

    private void putUtf8(String text) {
        int size = text.length();
        this.ensure(size);
        byte[] bytes = this.scratch;
        int position = this.length;
        for (int i = 0; i < size; i++) {
            char c = text.charAt(i);
            if (c >= 0x80) {
                this.put(text.getBytes(StandardCharsets.UTF_8));
                return;
            }
            bytes[position + i] = (byte) c;
        }
        this.length = position + size;
    }

    private void putHex(int value) {
        int digits = Math.max(1, (Integer.SIZE - Integer.numberOfLeadingZeros(value) + 3) >>> 2);
        this.ensure(digits);
        for (int shift = (digits - 1) << 2; shift >= 0; shift -= 4) {
            this.scratch[this.length++] = HEX[(value >>> shift) & 0xF];
        }
    }

    // helpers --------------------------------------------------------------------------------------------------------

    private static boolean regionEqualsIgnoreCase(byte[] bytes, int start, byte[] lowerCase) {
        for (int i = 0; i < lowerCase.length; i++) {
            byte b = bytes[start + i];
            if ((b != lowerCase[i]) && (((b | 0x20) != lowerCase[i]) || (b < 'A') || (b > 'Z'))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Same test as {@code HttpUtil.isTransferEncodingChunked}: one of the comma separated, trimmed values is
     * "chunked", ignoring case.
     */
    private static boolean containsChunkedToken(byte[] bytes, int start, int end) {
        int from = start;
        while (from <= end) {
            int comma = from;
            while ((comma < end) && (bytes[comma] != ',')) {
                comma++;
            }
            int tokenStart = from;
            int tokenEnd = comma;
            while ((tokenStart < tokenEnd) && ((bytes[tokenStart] & 0xFF) <= ' ')) {
                tokenStart++;
            }
            while ((tokenEnd > tokenStart) && ((bytes[tokenEnd - 1] & 0xFF) <= ' ')) {
                tokenEnd--;
            }
            if ((tokenEnd - tokenStart == CHUNKED.length) && regionEqualsIgnoreCase(bytes, tokenStart, CHUNKED)) {
                return true;
            }
            from = comma + 1;
        }
        return false;
    }
}
