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
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.StringUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Map;

/**
 * A response received over HTTP/2, presented as the {@link HttpResponse} the client's API deals in. Its
 * {@linkplain #protocolVersion() version} is HTTP/2.0; the HTTP/2 header block is converted to {@link HttpHeaders} the
 * first time {@link #headers()} is called (pseudo-headers dropped, cookie fields joined as RFC 9113 section 8.2.3
 * requires).
 *
 * @author Jason
 */
final class Http2Response implements HttpResponse {

    static final HttpVersion HTTP_2 = new HttpVersion("HTTP", 2, 0, true);

    private static final VarHandle HEADERS;

    static {
        try {
            HEADERS = MethodHandles.lookup().findVarHandle(Http2Response.class, "headers", HttpHeaders.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Http2Headers source;
    private HttpVersion version = HTTP_2;
    private HttpResponseStatus status;
    private DecoderResult decoderResult = DecoderResult.SUCCESS;
    @SuppressWarnings("unused") // accessed through HEADERS
    private HttpHeaders headers;

    Http2Response(HttpResponseStatus status, Http2Headers source) {
        this.status = status;
        this.source = source;
    }

    @Override
    public HttpHeaders headers() {
        HttpHeaders current = (HttpHeaders) HEADERS.getAcquire(this);
        if (current != null) {
            return current;
        }
        HttpHeaders built = DefaultHttpHeadersFactory.headersFactory().newHeaders();
        StringBuilder cookies = null;
        for (Map.Entry<CharSequence, CharSequence> header : this.source) {
            CharSequence name = header.getKey();
            if ((name.length() > 0) && (name.charAt(0) == ':')) {
                continue;
            }
            if (HttpHeaderNames.COOKIE.contentEqualsIgnoreCase(name)) {
                cookies = (cookies == null ? new StringBuilder() : cookies.append("; ")).append(header.getValue());
                continue;
            }
            built.add(AsciiString.of(name), header.getValue());
        }
        if (cookies != null) {
            built.add(HttpHeaderNames.COOKIE, cookies.toString());
        }
        HttpHeaders witness = (HttpHeaders) HEADERS.compareAndExchangeRelease(this, null, built);
        return witness == null ? built : witness;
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
