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

/**
 * What a {@link HostPool} and the I/O threads need from a connection, whatever its protocol: an HTTP/1.1
 * {@link PooledConnection} or an {@link Http2Connection}.
 *
 * @author Jason
 */
interface HostConnection {

    /**
     * Ask the connection to pull pending requests from its pool. Wake-ups are coalesced.
     *
     * @return {@code false} if the connection is closed and the caller should try another one.
     */
    boolean wake();

    /**
     * Called by the pool when it takes the connection off its list of connections with room for more requests.
     */
    void unlistIdle();

    /**
     * Takes a request submitted from the connection's own event loop, bypassing the pool's queue.
     *
     * @return {@code false} if the connection can't take it right now; the caller then uses the pool's queue.
     */
    boolean acceptLocal(ClientCall request);

    boolean isUsableFromCurrentThread();

    HostPool pool();

    void close();
}
