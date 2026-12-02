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
import io.netty.handler.codec.http.ContentLengthNotAllowedException;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.InvalidChunkExtensionException;
import io.netty.handler.codec.http.InvalidChunkTerminationException;
import io.netty.handler.codec.http.InvalidLineSeparatorException;
import io.netty.handler.codec.http.TooLongHttpHeaderException;
import io.netty.handler.codec.http.TooLongHttpLineException;
import io.netty.handler.codec.http.TransferEncodingNotAllowedException;
import io.netty.util.internal.PlatformDependent;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Incremental HTTP/1.1 response parser working directly on a connection's inbound buffers: no intermediate message
 * objects, the header block kept as bytes (see {@link ParsedHttpResponse}), and body bytes handed over as slices of
 * the buffer they arrived in.
 * <p/>
 * It accepts and rejects what Netty's {@code HttpClientCodec} does with its default configuration: strict CRLF line
 * endings, the same line and header size limits, a single Content-Length, Transfer-Encoding only in HTTP/1.1 with
 * chunked as the final coding and no Content-Length next to it, validated chunk extensions. Two differences, both
 * stricter: a header line must be a token, optional whitespace and a colon (Netty skips anything up to the first
 * colon), and a malformed message is reported by throwing rather than by a failed decoder result.
 *
 * @author Jason
 */
final class ResponseParser {

    interface Listener {

        /**
         * Method of the request the next final response answers, or {@code null} if there is none: a response then is
         * unsolicited.
         */
        HttpMethod pendingMethod();

        /**
         * Whether the next response head must outlive its callbacks. If not, the parser hands over a head it reuses
         * for the next response, and allocates nothing for it.
         */
        boolean keepsHead();

        /**
         * @return whether the body should be handed to {@link #onBody} and {@link #onEnd}.
         */
        boolean onHead(ParsedHttpResponse response) throws Exception;

        /**
         * A piece of the body: {@code length} bytes of {@code buffer} from {@code index}. Only valid during the call.
         */
        void onBody(ByteBuf buffer, int index, int length) throws Exception;

        /**
         * The response is complete.
         *
         * @param buffer    holds the final piece of the body (possibly empty, and always empty when the body isn't
         *                  wanted) from {@code index}. Only valid during the call.
         * @param keepAlive whether the connection can carry another response after this one.
         */
        void onEnd(ByteBuf buffer, int index, int length, boolean keepAlive) throws Exception;
    }

    private static final byte CR = '\r';
    private static final byte LF = '\n';

    private static final int HEAD = 0;
    private static final int FIXED_LENGTH_BODY = 1;
    private static final int BODY_UNTIL_CLOSE = 2;
    private static final int CHUNK_SIZE = 3;
    private static final int CHUNK_DATA = 4;
    private static final int CHUNK_END = 5;
    private static final int TRAILERS = 6;
    // After a response that ends the connection (or switched it to another protocol): input is ignored.
    private static final int DISCARD = 7;

    private static final byte[] HTTP_1_1 = "HTTP/1.1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HTTP_1_0 = "HTTP/1.0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_LENGTH = "content-length".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TRANSFER_ENCODING = "transfer-encoding".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONNECTION = "connection".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEEP_ALIVE = "keep-alive".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHUNKED = "chunked".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CLOSE = "close".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TIMEOUT = "timeout".getBytes(StandardCharsets.US_ASCII);

    // Bytes of a new read copied behind an incomplete line so it can be parsed in one piece; grows if not enough.
    private static final int INITIAL_BRIDGE_BYTES = 512;
    private static final int MIN_HEAD_WINDOW = 256;
    private static final boolean UNSAFE_COPIES = PlatformDependent.hasUnsafe();
    private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final int OTHER_HEADER = 0;
    private static final int CONTENT_LENGTH_HEADER = 1;
    private static final int TRANSFER_ENCODING_HEADER = 2;
    private static final int CONNECTION_HEADER = 3;
    private static final int KEEP_ALIVE_HEADER = 4;

    private static final boolean[] TOKEN = new boolean[256];
    // Netty's lenient separators in the status line (RFC 9112 section 4 allows SP only).
    private static final boolean[] SP_LENIENT = new boolean[256];
    private static final boolean[] WHITESPACE = new boolean[256];
    private static final byte[] HEX_VALUE = new byte[256];
    private static final HttpResponseStatus[] KNOWN_STATUSES = new HttpResponseStatus[1000];
    private static final byte[][] KNOWN_REASONS = new byte[1000][];

    static {
        for (int c = '0'; c <= '9'; c++) {
            TOKEN[c] = true;
        }
        for (int c = 'a'; c <= 'z'; c++) {
            TOKEN[c] = true;
            TOKEN[c - 32] = true;
        }
        for (char c : "!#$%&'*+-.^_`|~".toCharArray()) {
            TOKEN[c] = true;
        }
        for (int c : new int[]{' ', 0x09, 0x0B, 0x0C, 0x0D}) {
            SP_LENIENT[c] = true;
        }
        for (int c = 0; c < 256; c++) {
            WHITESPACE[c] = Character.isWhitespace((char) c) && (c < 0x80);
            HEX_VALUE[c] = (byte) ((c < 0x80) ? Character.digit(c, 16) : -1);
        }
        for (int code = 100; code < 1000; code++) {
            HttpResponseStatus status = HttpResponseStatus.valueOf(code);
            if (status == HttpResponseStatus.valueOf(code)) {
                KNOWN_STATUSES[code] = status;
                KNOWN_REASONS[code] = status.reasonPhrase().getBytes(StandardCharsets.ISO_8859_1);
            }
        }
    }

    private final Listener listener;
    private final int maxInitialLineLength;
    private final int maxHeaderSize;
    private final int maxChunkSize;

    private int state = HEAD;
    // Unparsed tail of the previous read: an incomplete line.
    private ByteBuf cumulation;
    // The head is scanned in a copy of the first bytes of a read; this many, from the size of the previous head.
    private int headWindow = MIN_HEAD_WINDOW;
    private HttpVersion version;
    private HttpResponseStatus status;
    private int headersStart;
    // Holds the head being scanned, and stays the storage of the reused head object until the next head.
    private byte[] scratch = new byte[256];
    private final ParsedHttpResponse reusedHead = new ParsedHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                                                         this.scratch, 0);
    private boolean deliver;
    private boolean keepAlive;
    private long remaining;
    // Header bytes of the current message so far: trailers share the headers' budget, as in Netty.
    private int headerBytes;

    // Framing information of the head being parsed.
    private long contentLength;
    private boolean hasTransferEncoding;
    private boolean chunkedSeen;
    private boolean lastCodingChunked;
    private boolean chunkedTwice;
    private boolean connectionClose;
    private boolean connectionKeepAlive;
    private int keepAliveTimeoutSeconds;
    private int tokenStart;
    private int tokenEnd;
    private boolean trailerContinuable;

    ResponseParser(Listener listener, int maxInitialLineLength, int maxHeaderSize, int maxChunkSize) {
        this.listener = listener;
        this.maxInitialLineLength = maxInitialLineLength;
        this.maxHeaderSize = maxHeaderSize;
        this.maxChunkSize = maxChunkSize;
    }

    /**
     * Parses one read from the connection. An incomplete line at its end is kept (copied) and completed by the next
     * read. The caller keeps ownership of {@code data}.
     *
     * @throws Exception for a malformed or unsolicited response, or whatever the listener throws. The parser is then
     *                   unusable: the connection must be closed.
     */
    void feed(ByteBuf data, ByteBufAllocator alloc) throws Exception {
        if ((this.cumulation == null) || this.bridge(data)) {
            this.parse(data);
        }
        if (data.isReadable() && (this.state != DISCARD)) {
            this.cumulation = alloc.buffer(data.readableBytes()).writeBytes(data);
        }
    }

    void release() {
        if (this.cumulation != null) {
            this.cumulation.release();
            this.cumulation = null;
        }
    }

    /**
     * Completes the incomplete line kept from the previous read with the first bytes of {@code data}, parsing from a
     * small copy instead of copying the whole read behind it (one partial line per read is the norm when pipelining).
     *
     * @return whether parsing should continue in {@code data}, whose reader index has been moved past whatever was
     *         parsed from the copy.
     */
    private boolean bridge(ByteBuf data) throws Exception {
        ByteBuf joined = this.cumulation;
        this.cumulation = null;
        try {
            int carried = joined.readableBytes();
            int start = joined.readerIndex();
            int copied = 0;
            int want = INITIAL_BRIDGE_BYTES;
            for (;;) {
                int take = Math.min(data.readableBytes(), want) - copied;
                joined.writeBytes(data, data.readerIndex() + copied, take);
                copied += take;
                this.parse(joined);
                int consumed = joined.readerIndex() - start;
                if (consumed > carried) {
                    // The carried line is complete: whatever was parsed beyond it came from data.
                    data.skipBytes(consumed - carried);
                    return true;
                }
                if ((copied == data.readableBytes()) || (this.state == DISCARD)) {
                    data.skipBytes(copied);
                    if (this.state != DISCARD) {
                        this.cumulation = joined;
                        joined = null;
                    }
                    return false;
                }
                want *= 4;
            }
        } finally {
            if (joined != null) {
                joined.release();
            }
        }
    }

    /**
     * Consumes as much of {@code in} as it can. What is left unread is an incomplete line, which needs more bytes.
     */
    private void parse(ByteBuf in) throws Exception {
        for (;;) {
            boolean progress = switch (this.state) {
                case HEAD -> this.readHead(in);
                case FIXED_LENGTH_BODY -> this.readFixedLengthBody(in);
                case BODY_UNTIL_CLOSE -> this.readBodyUntilClose(in);
                case CHUNK_SIZE -> this.readChunkSize(in);
                case CHUNK_DATA -> this.readChunkData(in);
                case CHUNK_END -> this.readChunkEnd(in);
                case TRAILERS -> this.readTrailers(in);
                default -> {
                    in.skipBytes(in.readableBytes());
                    yield false;
                }
            };
            if (!progress) {
                return;
            }
        }
    }

    /**
     * The connection is closed. A response whose body runs until the connection closes is complete; any other
     * response in progress is not and is abandoned.
     *
     * @return whether a response was completed.
     */
    boolean endOfInput() throws Exception {
        if (this.state == BODY_UNTIL_CLOSE) {
            this.end(Unpooled.EMPTY_BUFFER, 0, 0);
            return true;
        }
        this.state = DISCARD;
        return false;
    }

    void discardFurtherInput() {
        this.state = DISCARD;
    }

    /**
     * {@code timeout} parameter of the Keep-Alive header of the last response head, in seconds, or -1.
     */
    int keepAliveTimeoutSeconds() {
        return this.keepAliveTimeoutSeconds;
    }

    // head -----------------------------------------------------------------------------------------------------------

    private boolean readHead(ByteBuf in) throws Exception {
        int end = in.writerIndex();
        int start = in.readerIndex();
        // RFC 9112 section 2.2: empty lines before the status line are ignored.
        while ((start < end) && isCrOrLf(in.getByte(start))) {
            start++;
        }
        in.readerIndex(start);
        if (start == end) {
            return false;
        }
        if (Character.isISOControl(in.getByte(start) & 0xFF)) {
            throw new InvalidLineSeparatorException();
        }

        HttpMethod method = this.listener.pendingMethod();
        if (method == null) {
            throw new UnsolicitedResponseException();
        }

        int available = end - start;
        int window = Math.min(available, this.headWindow);
        int headEnd;
        for (;;) {
            if (this.scratch.length < window) {
                this.scratch = new byte[Math.max(window, this.scratch.length * 2)];
            }
            copy(in, start, this.scratch, window);
            headEnd = this.scanHead(this.scratch, window);
            if (headEnd >= 0) {
                break;
            }
            if (window == available) {
                return false;
            }
            window = (int) Math.min(available, window * 4L);
        }
        in.readerIndex(start + headEnd);
        this.headWindow = Math.max(MIN_HEAD_WINDOW, headEnd + (headEnd >>> 1));
        ParsedHttpResponse response = this.listener.keepsHead() ?
                new ParsedHttpResponse(this.version, this.status, Arrays.copyOf(this.scratch, headEnd),
                                       this.headersStart) :
                this.reusedHead.reset(this.version, this.status, this.scratch, this.headersStart);

        int code = response.status().code();
        if ((code >= 100) && (code < 200) && (code != 101)) {
            // Informational (RFC 9110 section 15.2): the final response follows.
            return true;
        }

        HttpVersion version = response.protocolVersion();
        this.keepAlive = !this.connectionClose && (version.isKeepAliveDefault() || this.connectionKeepAlive);
        boolean tunnel = (code == 101) || (((code / 100) == 2) && HttpMethod.CONNECT.equals(method));
        if (tunnel || (code == 204) || (code == 304) || HttpMethod.HEAD.equals(method)) {
            if (this.hasTransferEncoding) {
                HttpUtil.setTransferEncodingChunked(response, false);
            }
            if (tunnel) {
                // Whatever follows is not HTTP/1.1 any more.
                this.keepAlive = false;
            }
            this.deliver = this.listener.onHead(response);
            this.end(Unpooled.EMPTY_BUFFER, 0, 0);
            return true;
        }

        if (this.hasTransferEncoding && (version != HttpVersion.HTTP_1_1)) {
            throw new TransferEncodingNotAllowedException(
                    "The Transfer-Encoding header is only allowed in HTTP/1.1 or newer");
        }
        if (this.chunkedSeen) {
            if (this.chunkedTwice) {
                throw new IllegalArgumentException("chunked transfer coding must not be applied more than once");
            }
            if (!this.lastCodingChunked) {
                throw new IllegalArgumentException(
                        "chunked must be the last encoding present in the Transfer-Encoding header");
            }
            if (this.contentLength >= 0) {
                throw new ContentLengthNotAllowedException(
                        "Content-Length are not allowed in HTTP/1.1 messages that contains a Transfer-Encoding header.");
            }
            this.state = CHUNK_SIZE;
        } else if (this.contentLength >= 0) {
            this.state = FIXED_LENGTH_BODY;
            this.remaining = this.contentLength;
        } else {
            this.state = BODY_UNTIL_CLOSE;
            this.keepAlive = false;
        }

        this.deliver = this.listener.onHead(response);
        if ((this.state == FIXED_LENGTH_BODY) && (this.remaining == 0)) {
            this.end(Unpooled.EMPTY_BUFFER, 0, 0);
        }
        return true;
    }

    /**
     * Scans the response head at the start of {@code b} in one pass: finds its lines, checks the limits and the
     * syntax, reads the status line and the framing headers. Leading empty lines are already skipped.
     *
     * @return the length of the head, or -1 if its end is not within the first {@code n} bytes.
     */
    private int scanHead(byte[] b, int n) {
        int limit = this.maxInitialLineLength;
        int lf = indexOfLf(b, 0, (int) Math.min(n, limit + 2L));
        if (lf < 0) {
            if (n > limit + 1) {
                throw this.lineTooLong();
            }
            return -1;
        }
        if ((lf == 0) || (b[lf - 1] != CR)) {
            throw new InvalidLineSeparatorException();
        }
        if (lf - 1 > limit) {
            throw this.lineTooLong();
        }
        this.parseStatusLine(b, lf - 1);
        this.contentLength = -1;
        this.hasTransferEncoding = false;
        this.chunkedSeen = false;
        this.lastCodingChunked = false;
        this.chunkedTwice = false;
        this.connectionClose = false;
        this.connectionKeepAlive = false;
        this.keepAliveTimeoutSeconds = -1;

        int headers = 0;
        int kind = -1;
        int valueStart = 0;
        int valueEnd = 0;
        byte[] folded = null;
        int p = lf + 1;
        this.headersStart = p;
        for (;;) {
            if (p >= n) {
                return -1;
            }
            byte first = b[p];
            if (first == CR) {
                if (p + 1 >= n) {
                    return -1;
                }
                if (b[p + 1] == LF) {
                    if (kind > OTHER_HEADER) {
                        this.onFramingHeader(kind, folded != null ? folded : b, folded != null ? 0 : valueStart,
                                             folded != null ? folded.length : valueEnd);
                    }
                    this.headerBytes = headers;
                    return p + 2;
                }
            } else if (first == LF) {
                throw new InvalidLineSeparatorException();
            }

            int budget = this.maxHeaderSize - headers;
            int searchEnd = (int) Math.min(n, p + (long) budget + 2);
            int lineEnd;
            boolean continuation = isOws(first);
            int nameEnd = p;
            int contentStart;
            if (continuation) {
                // obs-fold (RFC 9112 section 5.2): the line continues the previous header's value.
                if (kind < 0) {
                    throw new IllegalArgumentException("empty headers are not allowed []");
                }
                contentStart = p;
                while ((contentStart < searchEnd) && isOws(b[contentStart])) {
                    contentStart++;
                }
                lineEnd = scanValue(b, contentStart, searchEnd);
            } else {
                while ((nameEnd < searchEnd) && TOKEN[b[nameEnd] & 0xFF]) {
                    nameEnd++;
                }
                int colon = nameEnd;
                while ((colon < searchEnd) && isOws(b[colon])) {
                    colon++;
                }
                if (colon == searchEnd) {
                    lineEnd = -1;
                    contentStart = colon;
                } else {
                    if ((nameEnd == p) || (b[colon] != ':')) {
                        throw new IllegalArgumentException("Invalid header line starting " +
                                new String(b, p, Math.min(colon + 1, n) - p, StandardCharsets.ISO_8859_1));
                    }
                    contentStart = colon + 1;
                    while ((contentStart < searchEnd) && isOws(b[contentStart])) {
                        contentStart++;
                    }
                    lineEnd = scanValue(b, contentStart, searchEnd);
                }
            }
            if (lineEnd < 0) {
                if (n - p > budget + 1) {
                    throw this.headerTooLong();
                }
                return -1;
            }
            if (b[lineEnd - 1] != CR) {
                throw new InvalidLineSeparatorException();
            }
            headers += lineEnd - 1 - p;
            if (headers > this.maxHeaderSize) {
                throw this.headerTooLong();
            }
            int contentEnd = Math.max(contentStart, lineEnd - 1);
            while ((contentEnd > contentStart) && isOws(b[contentEnd - 1])) {
                contentEnd--;
            }

            if (continuation) {
                if (kind != OTHER_HEADER) {
                    byte[] previous = folded != null ? folded : Arrays.copyOfRange(b, valueStart, valueEnd);
                    folded = new byte[previous.length + 1 + (contentEnd - contentStart)];
                    System.arraycopy(previous, 0, folded, 0, previous.length);
                    folded[previous.length] = ' ';
                    System.arraycopy(b, contentStart, folded, previous.length + 1, contentEnd - contentStart);
                }
            } else {
                if (kind > OTHER_HEADER) {
                    this.onFramingHeader(kind, folded != null ? folded : b, folded != null ? 0 : valueStart,
                                         folded != null ? folded.length : valueEnd);
                }
                folded = null;
                valueStart = contentStart;
                valueEnd = contentEnd;
                kind = headerKind(b, p, nameEnd - p);
            }
            p = lineEnd + 1;
        }
    }

    private void parseStatusLine(byte[] b, int end) {
        byte last = b[end - 1];
        if ((last >= 0) && (Character.isISOControl(last) || WHITESPACE[last]) && !isOws(last)) {
            throw new IllegalArgumentException("Illegal character in status line: 0x" + Integer.toHexString(last));
        }
        int versionStart = findNonSpLenient(b, 0, end);
        int versionEnd = findSpLenient(b, versionStart, end);
        int codeStart = findNonSpLenient(b, versionEnd, end);
        int codeEnd = findSpLenient(b, codeStart, end);
        int reasonStart = findNonSpLenient(b, codeEnd, end);
        int reasonEnd = end;
        while ((reasonEnd > reasonStart) && isOws(b[reasonEnd - 1])) {
            reasonEnd--;
        }
        this.version = parseVersion(b, versionStart, versionEnd);
        this.status = parseStatus(b, codeStart, codeEnd, reasonStart, reasonEnd);
    }

    /**
     * Scans a field value (RFC 9110 section 5.5: visible characters, obs-text, SP and HTAB) up to its line feed,
     * eight bytes at a time while none of them is a control character or DEL. A CR is only allowed right before the
     * line feed.
     *
     * @return the index of the line feed, or -1 if there is none before {@code end}.
     */
    private static int scanValue(byte[] b, int start, int end) {
        int i = start;
        while (i + 8 <= end) {
            long word = (long) LONG_LE.get(b, i);
            long controls = (word - 0x2020202020202020L) & ~word & 0x8080808080808080L;
            long del = word ^ 0x7F7F7F7F7F7F7F7FL;
            del = (del - 0x0101010101010101L) & ~del & 0x8080808080808080L;
            if ((controls | del) != 0) {
                break;
            }
            i += 8;
        }
        for (; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c >= 0x20) {
                if (c == 0x7F) {
                    throw invalidValueCharacter(c);
                }
                continue;
            }
            if (c == LF) {
                return i;
            }
            if (c == CR) {
                if (i + 1 == end) {
                    return -1;
                }
                if (b[i + 1] != LF) {
                    throw invalidValueCharacter(c);
                }
            } else if (c != 0x09) {
                throw invalidValueCharacter(c);
            }
        }
        return -1;
    }

    /**
     * {@code ByteBuf.getBytes(int, byte[], ...)} on a direct buffer allocates a {@code ByteBuffer} duplicate per call
     * when Netty can't use {@code sun.misc.Unsafe} (its default on Java 25), unless the JIT happens to optimise it
     * away. The buffer's internal NIO view is created at most once per buffer instead; with Unsafe the copy allocates
     * nothing.
     */
    private static void copy(ByteBuf in, int index, byte[] dst, int length) {
        if (UNSAFE_COPIES) {
            in.getBytes(index, dst, 0, length);
        } else if (in.hasArray()) {
            System.arraycopy(in.array(), in.arrayOffset() + index, dst, 0, length);
        } else if (in.nioBufferCount() == 1) {
            in.internalNioBuffer(index, length).get(dst, 0, length);
        } else {
            in.getBytes(index, dst, 0, length);
        }
    }

    private static IllegalArgumentException invalidValueCharacter(int c) {
        return new IllegalArgumentException("a header value contains prohibited character 0x" +
                                            Integer.toHexString(c));
    }

    private static int indexOfLf(byte[] b, int start, int end) {
        for (int i = start; i < end; i++) {
            if (b[i] == LF) {
                return i;
            }
        }
        return -1;
    }

    private void onFramingHeader(int kind, byte[] value, int start, int end) {
        switch (kind) {
            case CONTENT_LENGTH_HEADER -> this.onContentLength(value, start, end);
            case TRANSFER_ENCODING_HEADER -> {
                this.hasTransferEncoding = true;
                for (int next = start; (next = this.nextToken(value, next, end)) >= 0; ) {
                    this.lastCodingChunked = this.tokenEquals(value, CHUNKED);
                    if (this.lastCodingChunked) {
                        if (this.chunkedSeen) {
                            this.chunkedTwice = true;
                        }
                        this.chunkedSeen = true;
                    }
                }
            }
            case CONNECTION_HEADER -> {
                for (int next = start; (next = this.nextToken(value, next, end)) >= 0; ) {
                    if (this.tokenEquals(value, CLOSE)) {
                        this.connectionClose = true;
                    } else if (this.tokenEquals(value, KEEP_ALIVE)) {
                        this.connectionKeepAlive = true;
                    }
                }
            }
            case KEEP_ALIVE_HEADER -> {
                for (int next = start; (next = this.nextToken(value, next, end)) >= 0; ) {
                    this.onKeepAliveParameter(value, this.tokenStart, this.tokenEnd);
                }
            }
            default -> {
            }
        }
    }

    private void onKeepAliveParameter(byte[] value, int from, int to) {
        int equals = from;
        while ((equals < to) && (value[equals] != '=')) {
            equals++;
        }
        int nameEnd = equals;
        while ((nameEnd > from) && isOws(value[nameEnd - 1])) {
            nameEnd--;
        }
        if ((equals < to) && equalsIgnoreCase(value, from, nameEnd - from, TIMEOUT)) {
            int digits = equals + 1;
            while ((digits < to) && isOws(value[digits])) {
                digits++;
            }
            long seconds = parseDigits(value, digits, to);
            if ((seconds >= 0) && (seconds <= Integer.MAX_VALUE)) {
                this.keepAliveTimeoutSeconds = (int) seconds;
            }
        }
    }

    /**
     * Finds the next comma separated, OWS trimmed, non-empty element of a header value at or after {@code from} and
     * stores its bounds in {@link #tokenStart}/{@link #tokenEnd}.
     *
     * @return where to continue the search, or -1 if there are no more elements.
     */
    private int nextToken(byte[] value, int from, int end) {
        while (from <= end) {
            int comma = from;
            while ((comma < end) && (value[comma] != ',')) {
                comma++;
            }
            int start = from;
            int stop = comma;
            while ((start < stop) && isOws(value[start])) {
                start++;
            }
            while ((stop > start) && isOws(value[stop - 1])) {
                stop--;
            }
            from = comma + 1;
            if (start < stop) {
                this.tokenStart = start;
                this.tokenEnd = stop;
                return from;
            }
        }
        return -1;
    }

    private boolean tokenEquals(byte[] value, byte[] lowerCase) {
        return equalsIgnoreCase(value, this.tokenStart, this.tokenEnd - this.tokenStart, lowerCase);
    }

    private void onContentLength(byte[] value, int start, int end) {
        if (this.contentLength >= 0) {
            throw new IllegalArgumentException("Multiple Content-Length values found");
        }
        for (int i = start; i < end; i++) {
            if (value[i] == ',') {
                throw new IllegalArgumentException("Multiple Content-Length values found");
            }
        }
        long length = parseDigits(value, start, end);
        if (length < 0) {
            throw new IllegalArgumentException("Content-Length value is not a number: " +
                                               new String(value, start, end - start, StandardCharsets.ISO_8859_1));
        }
        this.contentLength = length;
    }

    private static HttpVersion parseVersion(byte[] head, int start, int end) {
        int length = end - start;
        if ((length == 8) && regionEquals(head, start, HTTP_1_1)) {
            return HttpVersion.HTTP_1_1;
        }
        if ((length == 8) && regionEquals(head, start, HTTP_1_0)) {
            return HttpVersion.HTTP_1_0;
        }
        return HttpVersion.valueOf(new String(head, start, length, StandardCharsets.ISO_8859_1));
    }

    private static HttpResponseStatus parseStatus(byte[] head, int codeStart, int codeEnd, int reasonStart,
                                                  int reasonEnd) {
        if ((codeEnd == codeStart) || (codeEnd - codeStart > 9)) {
            throw new NumberFormatException("Invalid status code");
        }
        int code = (int) parseDigits(head, codeStart, codeEnd);
        if (code < 0) {
            throw new NumberFormatException("Invalid status code");
        }
        if (code < KNOWN_STATUSES.length) {
            byte[] reason = KNOWN_REASONS[code];
            if ((reason != null) && (reason.length == reasonEnd - reasonStart) &&
                regionEquals(head, reasonStart, reason)) {
                return KNOWN_STATUSES[code];
            }
        }
        return new HttpResponseStatus(code, reasonEnd > reasonStart ?
                new String(head, reasonStart, reasonEnd - reasonStart, StandardCharsets.ISO_8859_1) : "");
    }

    private static int headerKind(byte[] head, int start, int length) {
        return switch (length) {
            case 10 -> equalsIgnoreCase(head, start, length, CONNECTION) ? CONNECTION_HEADER :
                       equalsIgnoreCase(head, start, length, KEEP_ALIVE) ? KEEP_ALIVE_HEADER : OTHER_HEADER;
            case 14 -> equalsIgnoreCase(head, start, length, CONTENT_LENGTH) ? CONTENT_LENGTH_HEADER : OTHER_HEADER;
            case 17 -> equalsIgnoreCase(head, start, length, TRANSFER_ENCODING) ? TRANSFER_ENCODING_HEADER :
                       OTHER_HEADER;
            default -> OTHER_HEADER;
        };
    }

    // body -----------------------------------------------------------------------------------------------------------

    private boolean readFixedLengthBody(ByteBuf in) throws Exception {
        int readable = in.readableBytes();
        if (readable == 0) {
            return false;
        }
        int length = (int) Math.min(this.deliver ? Math.min(readable, this.maxChunkSize) : readable, this.remaining);
        int index = in.readerIndex();
        in.readerIndex(index + length);
        this.remaining -= length;
        if (this.remaining == 0) {
            if (this.deliver) {
                this.end(in, index, length);
            } else {
                this.end(Unpooled.EMPTY_BUFFER, 0, 0);
            }
        } else if (this.deliver) {
            this.listener.onBody(in, index, length);
        }
        return true;
    }

    private boolean readBodyUntilClose(ByteBuf in) throws Exception {
        int readable = in.readableBytes();
        if (!this.deliver) {
            in.skipBytes(readable);
            return false;
        }
        while (readable > 0) {
            int length = Math.min(readable, this.maxChunkSize);
            int index = in.readerIndex();
            in.readerIndex(index + length);
            readable -= length;
            this.listener.onBody(in, index, length);
        }
        return false;
    }

    private boolean readChunkSize(ByteBuf in) {
        int start = in.readerIndex();
        int end = in.writerIndex();
        if (start == end) {
            return false;
        }
        int limit = this.maxInitialLineLength;
        int lf = in.indexOf(start, (int) Math.min(end, start + (long) limit + 2), LF);
        if (lf < 0) {
            if (end - start > limit + 1) {
                throw this.lineTooLong();
            }
            return false;
        }
        if ((lf == start) || (in.getByte(lf - 1) != CR)) {
            throw new InvalidChunkExtensionException();
        }
        int lineEnd = lf - 1;
        if (lineEnd - start > limit) {
            throw this.lineTooLong();
        }
        long size = parseChunkSize(in, start, lineEnd);
        in.readerIndex(lf + 1);
        if (size == 0) {
            this.state = TRAILERS;
        } else {
            this.remaining = size;
            this.state = CHUNK_DATA;
        }
        return true;
    }

    private boolean readChunkData(ByteBuf in) throws Exception {
        int readable = in.readableBytes();
        if (readable == 0) {
            return false;
        }
        int length = (int) Math.min(this.deliver ? Math.min(readable, this.maxChunkSize) : readable, this.remaining);
        int index = in.readerIndex();
        in.readerIndex(index + length);
        this.remaining -= length;
        if (this.remaining == 0) {
            this.state = CHUNK_END;
        }
        if (this.deliver) {
            this.listener.onBody(in, index, length);
        }
        return true;
    }

    private boolean readChunkEnd(ByteBuf in) {
        if (in.readableBytes() < 2) {
            return false;
        }
        int index = in.readerIndex();
        if ((in.getByte(index) != CR) || (in.getByte(index + 1) != LF)) {
            throw new InvalidChunkTerminationException();
        }
        in.readerIndex(index + 2);
        this.state = CHUNK_SIZE;
        return true;
    }

    private boolean readTrailers(ByteBuf in) throws Exception {
        for (;;) {
            int start = in.readerIndex();
            int end = in.writerIndex();
            if (start == end) {
                return false;
            }
            int limit = this.maxHeaderSize - this.headerBytes;
            int lf = in.indexOf(start, (int) Math.min(end, start + (long) limit + 2), LF);
            if (lf < 0) {
                if (end - start > limit + 1) {
                    throw this.headerTooLong();
                }
                return false;
            }
            if ((lf == start) || (in.getByte(lf - 1) != CR)) {
                throw new InvalidLineSeparatorException();
            }
            int length = lf - 1 - start;
            if (length == 0) {
                in.readerIndex(lf + 1);
                this.trailerContinuable = false;
                this.end(Unpooled.EMPTY_BUFFER, 0, 0);
                return true;
            }
            this.headerBytes += length;
            if (this.headerBytes > this.maxHeaderSize) {
                throw this.headerTooLong();
            }
            byte[] line = new byte[length];
            in.getBytes(start, line);
            this.trailerContinuable = validateTrailer(line, this.trailerContinuable);
            in.readerIndex(lf + 1);
        }
    }

    /**
     * Trailers are checked like headers and dropped: hotpotato has no API to hand them over.
     *
     * @return whether the next line may be a continuation (obs-fold) of this one.
     */
    private static boolean validateTrailer(byte[] line, boolean continuable) {
        int end = line.length;
        if (isOws(line[0])) {
            if (!continuable) {
                throw new IllegalArgumentException("empty headers are not allowed []");
            }
            int start = 0;
            while ((start < end) && isOws(line[start])) {
                start++;
            }
            int valueEnd = end;
            while ((valueEnd > start) && isOws(line[valueEnd - 1])) {
                valueEnd--;
            }
            validateValue(line, start, valueEnd);
            return true;
        }
        int nameEnd = 0;
        while ((nameEnd < end) && TOKEN[line[nameEnd] & 0xFF]) {
            nameEnd++;
        }
        int colon = nameEnd;
        while ((colon < end) && isOws(line[colon])) {
            colon++;
        }
        if ((nameEnd == 0) || (colon == end) || (line[colon] != ':')) {
            throw new IllegalArgumentException("Invalid trailer line: " +
                                               new String(line, StandardCharsets.ISO_8859_1));
        }
        int valueStart = colon + 1;
        while ((valueStart < end) && isOws(line[valueStart])) {
            valueStart++;
        }
        int valueEnd = end;
        while ((valueEnd > valueStart) && isOws(line[valueEnd - 1])) {
            valueEnd--;
        }
        validateValue(line, valueStart, valueEnd);
        return true;
    }

    private void end(ByteBuf buffer, int index, int length) throws Exception {
        this.state = this.keepAlive ? HEAD : DISCARD;
        this.listener.onEnd(buffer, index, length, this.keepAlive);
    }

    // chunk size line ------------------------------------------------------------------------------------------------

    private static final int EXT_SIZE = 0;
    private static final int EXT_NAME = 1;
    private static final int EXT_VALUE_START = 2;
    private static final int EXT_VALUE_QUOTED = 3;
    private static final int EXT_VALUE_QUOTED_ESCAPE = 4;
    private static final int EXT_VALUE_QUOTED_END = 5;
    private static final int EXT_VALUE_TOKEN = 6;

    private static long parseChunkSize(ByteBuf in, int start, int end) {
        if (start == end) {
            throw new NumberFormatException("Empty chunk size");
        }
        if (in.indexOf(start, end, (byte) ';') >= 0) {
            validateChunkExtensions(in, start, end);
        }
        long size = 0;
        for (int i = start; i < end; i++) {
            byte b = in.getByte(i);
            int digit = HEX_VALUE[b & 0xFF];
            if (digit < 0) {
                int j = i;
                while ((b == ' ') || (b == '\t')) {
                    if (++j >= end) {
                        throw new NumberFormatException("Invalid chunk size; expected extensions");
                    }
                    b = in.getByte(j);
                }
                if (b == ';') {
                    if (i == start) {
                        throw new NumberFormatException("Empty chunk size");
                    }
                    return size;
                }
                throw new NumberFormatException("Invalid character in chunk size");
            }
            size = size * 16 + digit;
            if (size > Integer.MAX_VALUE) {
                throw new NumberFormatException("Chunk size overflow: " + size);
            }
        }
        return size;
    }

    /**
     * Same grammar as Netty's chunk line validator: {@code size [BWS] *( ";" [BWS] name [ "=" ( token /
     * quoted-string ) ] )}, with Netty's leniency around whitespace.
     */
    private static void validateChunkExtensions(ByteBuf in, int start, int end) {
        int state = EXT_SIZE;
        for (int i = start; i < end; i++) {
            int c = in.getByte(i) & 0xFF;
            state = switch (state) {
                case EXT_SIZE -> {
                    if (HEX_VALUE[c] >= 0 || c == ' ' || c == '\t') {
                        yield EXT_SIZE;
                    }
                    if (c == ';') {
                        yield EXT_NAME;
                    }
                    throw new NumberFormatException("Invalid chunk size");
                }
                case EXT_NAME -> {
                    if (((c >= 0x21 && c <= 0x7E) && !isDelimiter(c)) || c == ' ' || c == '\t') {
                        yield EXT_NAME;
                    }
                    if (c == '=') {
                        yield EXT_VALUE_START;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
                case EXT_VALUE_START -> {
                    if (c == ' ' || c == '\t') {
                        yield EXT_VALUE_START;
                    }
                    if (c == '"') {
                        yield EXT_VALUE_QUOTED;
                    }
                    if ((c >= 0x21 && c <= 0x7E) && !isDelimiter(c) && c != '"') {
                        yield EXT_VALUE_TOKEN;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
                case EXT_VALUE_QUOTED -> {
                    if (c == '\\') {
                        yield EXT_VALUE_QUOTED_ESCAPE;
                    }
                    if (c == '"') {
                        yield EXT_VALUE_QUOTED_END;
                    }
                    if (c == '\t' || c == ' ' || c == '!' || (c >= 0x23 && c <= 0x5B) || (c >= 0x5D && c <= 0x7E) ||
                        c >= 0x80) {
                        yield EXT_VALUE_QUOTED;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
                case EXT_VALUE_QUOTED_ESCAPE -> {
                    if (c == '\t' || c == ' ' || (c >= 0x21 && c <= 0x7E) || c >= 0x80) {
                        yield EXT_VALUE_QUOTED;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
                case EXT_VALUE_QUOTED_END -> {
                    if (c == '\t' || c == ' ') {
                        yield EXT_VALUE_QUOTED_END;
                    }
                    if (c == ';') {
                        yield EXT_NAME;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
                default -> {
                    if ((c >= 0x21 && c <= 0x7E) && !isDelimiter(c) && c != ';') {
                        yield EXT_VALUE_TOKEN;
                    }
                    if (c == ';') {
                        yield EXT_NAME;
                    }
                    throw new InvalidChunkExtensionException("Invalid chunk extension");
                }
            };
        }
        if ((state == EXT_VALUE_QUOTED) || (state == EXT_VALUE_QUOTED_ESCAPE) || (state == EXT_VALUE_START)) {
            throw new InvalidChunkExtensionException("Invalid chunk extension");
        }
    }

    private static boolean isDelimiter(int c) {
        return "(),/:<=>?@[\\]{}".indexOf(c) >= 0;
    }

    // helpers --------------------------------------------------------------------------------------------------------

    /**
     * Field-content of RFC 9110 section 5.5: visible characters, obs-text, and SP/HTAB inside. The ends are already
     * trimmed of whitespace, so any other control character, or DEL, is invalid.
     */
    private static void validateValue(byte[] value, int start, int end) {
        for (int i = start; i < end; i++) {
            int c = value[i] & 0xFF;
            if (((c < 0x20) && (c != 0x09)) || (c == 0x7F)) {
                throw new IllegalArgumentException("a header value contains prohibited character 0x" +
                                                   Integer.toHexString(c) + " at index " + (i - start) + '.');
            }
        }
    }

    /**
     * @return the non-negative decimal number, or -1 if the range is empty, not all digits, or overflows.
     */
    private static long parseDigits(byte[] bytes, int start, int end) {
        if (start == end) {
            return -1;
        }
        long value = 0;
        for (int i = start; i < end; i++) {
            int digit = bytes[i] - '0';
            if ((digit < 0) || (digit > 9) || (value > (Long.MAX_VALUE - digit) / 10)) {
                return -1;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    private static boolean equalsIgnoreCase(byte[] bytes, int start, int length, byte[] lowerCase) {
        if (length != lowerCase.length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            byte b = bytes[start + i];
            if ((b != lowerCase[i]) && (((b | 0x20) != lowerCase[i]) || (b < 'A') || (b > 'Z'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean regionEquals(byte[] bytes, int start, byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            if (bytes[start + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static int findNonSpLenient(byte[] bytes, int start, int end) {
        for (int i = start; i < end; i++) {
            int c = bytes[i] & 0xFF;
            if (SP_LENIENT[c]) {
                continue;
            }
            if (WHITESPACE[c]) {
                throw new IllegalArgumentException("Invalid separator");
            }
            return i;
        }
        return end;
    }

    private static int findSpLenient(byte[] bytes, int start, int end) {
        for (int i = start; i < end; i++) {
            if (SP_LENIENT[bytes[i] & 0xFF]) {
                return i;
            }
        }
        return end;
    }

    static boolean isOws(byte b) {
        return (b == ' ') || (b == '\t');
    }

    private static boolean isCrOrLf(byte b) {
        return (b == CR) || (b == LF);
    }

    private TooLongHttpLineException lineTooLong() {
        return new TooLongHttpLineException("An HTTP line is larger than " + this.maxInitialLineLength + " bytes.");
    }

    private TooLongHttpHeaderException headerTooLong() {
        return new TooLongHttpHeaderException("HTTP header is larger than " + this.maxHeaderSize + " bytes.");
    }

    /**
     * Bytes arrived while no request was waiting for a response.
     */
    static final class UnsolicitedResponseException extends IllegalStateException {

        UnsolicitedResponseException() {
            super("Unsolicited response");
        }
    }
}
