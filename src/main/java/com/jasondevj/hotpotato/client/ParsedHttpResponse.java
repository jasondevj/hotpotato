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

import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AsciiString;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.StringUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A response head read by {@link ResponseParser}. The header block stays as the bytes it arrived in until someone calls
 * {@link #headers()}: most responses are consumed without their headers ever being looked at, and building Netty's
 * header map was the largest allocation per request.
 * <p/>
 * A head handed to an {@link HttpExchange} is one object per connection, {@linkplain #reset reset} for each response
 * over a reused byte array, so it allocates nothing; heads kept by futures own their bytes.
 *
 * @author Jason
 */
final class ParsedHttpResponse implements HttpResponse {

    private static final VarHandle HEADERS;

    static {
        try {
            HEADERS = MethodHandles.lookup().findVarHandle(ParsedHttpResponse.class, "headers", HttpHeaders.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private byte[] head;
    private int headersStart;
    private HttpVersion version;
    private HttpResponseStatus status;
    private DecoderResult decoderResult = DecoderResult.SUCCESS;
    @SuppressWarnings("unused") // accessed through HEADERS
    private HttpHeaders headers;

    /**
     * @param head         the status line and header lines, each ending with CRLF, followed by the empty line; already
     *                     validated by the parser.
     * @param headersStart index of the first header line in {@code head}.
     */
    ParsedHttpResponse(HttpVersion version, HttpResponseStatus status, byte[] head, int headersStart) {
        this.version = version;
        this.status = status;
        this.head = head;
        this.headersStart = headersStart;
    }

    ParsedHttpResponse reset(HttpVersion version, HttpResponseStatus status, byte[] head, int headersStart) {
        this.version = version;
        this.status = status;
        this.head = head;
        this.headersStart = headersStart;
        this.decoderResult = DecoderResult.SUCCESS;
        HEADERS.setRelease(this, null);
        return this;
    }

    @Override
    public HttpHeaders headers() {
        HttpHeaders current = (HttpHeaders) HEADERS.getAcquire(this);
        if (current != null) {
            return current;
        }
        HttpHeaders built = this.buildHeaders();
        HttpHeaders witness = (HttpHeaders) HEADERS.compareAndExchangeRelease(this, null, built);
        return witness == null ? built : witness;
    }

    private HttpHeaders buildHeaders() {
        HttpHeaders built = DefaultHttpHeadersFactory.headersFactory().newHeaders();
        byte[] bytes = this.head;
        AsciiString name = null;
        String value = null;
        int lineStart = this.headersStart;
        for (;;) {
            int lineEnd = lineStart;
            while (bytes[lineEnd] != '\r') {
                lineEnd++;
            }
            if (lineEnd == lineStart) {
                break;
            }
            if ((bytes[lineStart] == ' ') || (bytes[lineStart] == '\t')) {
                value = value + ' ' + new String(bytes, lineStart, lineEnd - lineStart, StandardCharsets.ISO_8859_1).trim();
            } else {
                if (name != null) {
                    built.add(name, value);
                }
                int nameEnd = lineStart;
                while ((bytes[nameEnd] != ':') && (bytes[nameEnd] != ' ') && (bytes[nameEnd] != '\t')) {
                    nameEnd++;
                }
                name = new AsciiString(bytes, lineStart, nameEnd - lineStart, true);
                int valueStart = nameEnd;
                while (bytes[valueStart] != ':') {
                    valueStart++;
                }
                valueStart++;
                while ((valueStart < lineEnd) && ResponseParser.isOws(bytes[valueStart])) {
                    valueStart++;
                }
                int valueEnd = lineEnd;
                while ((valueEnd > valueStart) && ResponseParser.isOws(bytes[valueEnd - 1])) {
                    valueEnd--;
                }
                value = new String(bytes, valueStart, valueEnd - valueStart, StandardCharsets.ISO_8859_1);
            }
            lineStart = lineEnd + 2;
        }
        if (name != null) {
            built.add(name, value);
        }
        return built;
    }

    @Override
    @Deprecated
    public HttpResponseStatus getStatus() {
        return this.status;
    }

    @Override
    public HttpResponseStatus status() {
        return this.status;
    }

    @Override
    public HttpResponse setStatus(HttpResponseStatus status) {
        this.status = ObjectUtil.checkNotNull(status, "status");
        return this;
    }

    @Override
    @Deprecated
    public HttpVersion getProtocolVersion() {
        return this.version;
    }

    @Override
    public HttpVersion protocolVersion() {
        return this.version;
    }

    @Override
    public HttpResponse setProtocolVersion(HttpVersion version) {
        this.version = ObjectUtil.checkNotNull(version, "version");
        return this;
    }

    @Override
    @Deprecated
    public DecoderResult getDecoderResult() {
        return this.decoderResult;
    }

    @Override
    public DecoderResult decoderResult() {
        return this.decoderResult;
    }

    @Override
    public void setDecoderResult(DecoderResult result) {
        this.decoderResult = ObjectUtil.checkNotNull(result, "decoderResult");
    }

    @Override
    public String toString() {
        StringBuilder builder = new StringBuilder()
                .append(StringUtil.simpleClassName(this))
                .append("(decodeResult: ").append(this.decoderResult)
                .append(", version: ").append(this.version).append(')').append(StringUtil.NEWLINE)
                .append(this.version).append(' ').append(this.status);
        for (Map.Entry<String, String> header : this.headers()) {
            builder.append(StringUtil.NEWLINE).append(header.getKey()).append(": ").append(header.getValue());
        }
        return builder.toString();
    }
}
