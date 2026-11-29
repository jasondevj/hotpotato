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

package com.jasondevj.hotpotato.response;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpResponse;

/**
 * {@link HttpResponseProcessor} implementation that always discards the response body
 * ({@link #willProcessResponse(io.netty.handler.codec.http.HttpResponse)} always returns {@code false}).
 * <p/>
 * Always returns {@code null} when  {@link #getProcessedResponse()} is called and performs no action when
 * {@link #addData(io.netty.buffer.ByteBuf)} or {@link #addLastData(io.netty.buffer.ByteBuf)}
 * are called.
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class DiscardProcessor implements HttpResponseProcessor<Object> {

    // constants ------------------------------------------------------------------------------------------------------

    private static final DiscardProcessor CACHE = new DiscardProcessor();

    // public static methods ------------------------------------------------------------------------------------------

    public static DiscardProcessor getInstance() {
        return CACHE;
    }

    // HttpResponseProcessor ------------------------------------------------------------------------------------------

    @Override
    public boolean willProcessResponse(HttpResponse response) {
        return false;
    }

    @Override
    public void addData(ByteBuf content) throws Exception {
    }

    @Override
    public void addLastData(ByteBuf content) throws Exception {
    }

    @Override
    public Object getProcessedResponse() {
        return null;
    }
}
