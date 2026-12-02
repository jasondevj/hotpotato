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
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;

/**
 * One submitted request as pools and connections see it, whichever API submitted it: a {@link PendingRequest} (the
 * future returned by {@code execute()}) or an {@link HttpExchange} (reused by its owner from one request to the next).
 * <p/>
 * Because an exchange can be sent again as soon as its owner is told it finished, the owner must not be told while a
 * connection still holds it. A connection that fails a call it still holds uses {@link #markFailed}, and whoever
 * drops a finished call calls {@link #released()}, which is when an exchange tells its owner.
 *
 * @author Jason
 */
interface ClientCall {

    HttpRequest request();

    long timeoutNanos();

    boolean keepAlive();

    boolean idempotent();

    int attempts();

    long deadlineNanos();

    /**
     * Counts an attempt and starts the timeout.
     */
    void markWritten(long nanoTime);

    boolean isDone();

    /**
     * Fails the call, which no pool or connection holds any more.
     *
     * @return {@code false} if it had already finished.
     */
    boolean fail(HttpResponse response, Throwable cause);

    /**
     * Fails a call that a connection still holds. The connection calls {@link #released()} when it drops it.
     *
     * @return {@code false} if it had already finished.
     */
    boolean markFailed(HttpResponse response, Throwable cause);

    /**
     * The last holder dropped a call that {@linkplain #isDone() finished} while it was held.
     */
    void released();

    /**
     * Whether the response head must outlive the response's callbacks, as a future keeps it. If not, the parser can
     * hand over a head that is only valid until the next one is parsed.
     */
    boolean keepsResponse();

    /**
     * @return whether the body is wanted. A {@link PendingRequest} whose processor declines it completes right away.
     * @throws Exception from the owner's code: the call then fails.
     */
    boolean head(HttpResponse response) throws Exception;

    /**
     * A piece of the body: {@code length} bytes of {@code buffer} from {@code index}, only valid during the call.
     */
    void body(ByteBuf buffer, int index, int length) throws Exception;

    /**
     * The last piece of the body (possibly empty).
     */
    void lastBody(ByteBuf buffer, int index, int length) throws Exception;

    /**
     * Completes the call with its response, once the connection no longer holds it.
     */
    void succeed(HttpResponse response);

    default boolean fail(Throwable cause) {
        return this.fail(null, cause);
    }
}
