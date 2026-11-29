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

package com.jasondevj.hotpotato.session;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Special purpose {@link HttpRequest} implementation to be used by {@link HttpSession} implementations.
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class RecursiveAwareHttpRequest extends DefaultFullHttpRequest {

    // internal vars --------------------------------------------------------------------------------------------------

    private final AtomicInteger redirects;
    private boolean failedAuth;

    // constructors ---------------------------------------------------------------------------------------------------

    public RecursiveAwareHttpRequest(HttpRequest request) {
        this(request, 0);
    }

    public RecursiveAwareHttpRequest(HttpRequest request, int redirects) {
        // Shares (does not copy or retain) the original body: the client only ever writes retained duplicates of it.
        super(request.protocolVersion(), request.method(), request.uri(),
              request instanceof FullHttpRequest full ? full.content() : Unpooled.EMPTY_BUFFER);
        this.headers().set(request.headers());
        this.redirects = new AtomicInteger(redirects);
    }

    public RecursiveAwareHttpRequest(HttpVersion httpVersion, HttpMethod method, String uri) {
        this(httpVersion, method, uri, 0);
    }

    public RecursiveAwareHttpRequest(HttpVersion httpVersion, HttpMethod method, String uri, int redirects) {
        super(httpVersion, method, uri);
        this.redirects = new AtomicInteger(redirects);
    }

    // public methods -------------------------------------------------------------------------------------------------

    public int incrementRedirects() {
        return this.redirects.incrementAndGet();
    }

    public void failedAuth() {
        this.failedAuth = true;
    }

    // getters & setters ----------------------------------------------------------------------------------------------

    public int getRedirects() {
        return redirects.get();
    }

    public boolean isFailedAuth() {
        return failedAuth;
    }
}
