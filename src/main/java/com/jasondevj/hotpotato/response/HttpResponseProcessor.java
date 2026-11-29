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
 * HTTP response body consumer.
 * <p/>
 * A {@code HttpResponseProcessor} is a class the is fed with the contents of the HTTP response body and returns the
 * result of converting that body into an object.
 * <p/>
 * A response processor is given the choice to decide whether it wants to process the response body for a given request
 * by having its {@link #willProcessResponse(io.netty.handler.codec.http.HttpResponse)} called prior to any of
 * the data appending methods.
 * <p/>
 * An example would be a processor that only wants to consume the body if the content type is 'text/plain'.
 * <p/>
 * <pre class="code">
 * boolean willProcessResponse(HttpResponse response) {
 *     if ("text/plain".equals(response.headers().get(HttpHeaderNames.CONTENT_TYPE))) {
 *         return true;
 *      }
 *      return false;
 * }</pre>
 * Processors may also choose to perform some kind of setup when {@link
 * #willProcessResponse(io.netty.handler.codec.http.HttpResponse)} is called:
 * <pre class="code">
 * boolean willProcessResponse(HttpResponse response) {
 *     if ("text/plain".equals(response.headers().get(HttpHeaderNames.CONTENT_TYPE))) {
 *         this.processPlainText = true;
 *         return true;
 *      }
 *     if ("text/html".equals(response.headers().get(HttpHeaderNames.CONTENT_TYPE))) {
 *         this.processPlainText = false;
 *         return true;
 *      }
 *      return false;
 * }</pre>
 * <p/>
 * Since the body can be split into {@code io.netty.handler.codec.http.HttpContent}s, methods {@link
 * #addData(io.netty.buffer.ByteBuf)} and {@link #addLastData(io.netty.buffer.ByteBuf)}
 * provide a simple way to append data that is not fully available when the request headers are read.
 * <p/>
 * The {@link io.netty.buffer.ByteBuf}s handed to those methods are pooled and released as soon as the method returns:
 * copy or decode what you need inside the call and never keep a reference to the buffer itself. All methods of a
 * processor are invoked from the same I/O thread.
 * <div class="note">
 * <div class="header">Note:</div>
 * A {@code HttpResponseProcessor} is tipically stateful. Unless you're using a completely stateless response processor
 * such as {@link DiscardProcessor}, you <strong>must</strong> provide a different instance for each {@link
 * com.jasondevj.hotpotato.client.HttpClient#execute(String, int, io.netty.handler.codec.http.HttpRequest,
 * HttpResponseProcessor)} call.
 * </div>
 *
 * @see DiscardProcessor
 * @see BodyAsStringProcessor
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public interface HttpResponseProcessor<T> {

    /**
     * Query to determine if this processor has the necessary conditions to process this response.
     * <p/>
     * More complex stateful response processors may use some of the information on the headers to determine how they
     * will parse the data provided.
     *
     * @param response The HTTP response received.
     *
     * @return {@code true} if this processor will process the provided response, {@code false} otherwise.
     *
     * @throws Exception Thrown on underlying processing exception.
     */
    boolean willProcessResponse(HttpResponse response) throws Exception;

    /**
     * Append data to the processor's buffer.
     *
     * @param content Data received as part of the HTTP response body.
     *
     * @throws Exception Thrown on underlying processing exception.
     */
    void addData(ByteBuf content) throws Exception;

    /**
     * Append the last piece of data to the processor's buffer.
     * <p/>
     * The processor may choose to perform its operations on the buffer and transforming it the object to return once
     * this last piece of data is received. Alternatively, it can also perform that operation only when {@link
     * #getProcessedResponse()} is called.
     *
     * @param content Data received as part of the HTTP response body.
     *
     * @throws Exception Thrown on underlying processing exception.
     */
    void addLastData(ByteBuf content) throws Exception;

    /**
     * Returns the result of processing the HTTP response body. Result varies according to implementation.
     * <p/>
     * <div class="note"> <div class="header">Note:</div Implementations may choose to return non-{@code null} results
     * when no data is consumed so {@link com.jasondevj.hotpotato.request.HttpRequestFuture#setSuccess(Object,
     * io.netty.handler.codec.http.HttpResponse)} should always be called with {@code getProcessedResponse()}
     * rather than {@code null}. </div>
     *
     * @return The result of processing the HTTP response body or some default value in case of failure (can be {@code
     *         null}).
     */
    T getProcessedResponse();
}
