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

import io.netty.util.concurrent.FastThreadLocalThread;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Event loop thread of a {@link DefaultHttpClient}. Remembers, per host, one ready connection living on this thread,
 * so a request submitted from this thread (typically from a response listener chaining the next call) can be handed
 * to that connection directly instead of going through the host's shared queue and a cross-thread wake-up.
 *
 * @author Jason
 */
final class IoThread extends FastThreadLocalThread {

    final DefaultHttpClient owner;
    // Only ever touched by this thread.
    private final Map<HostPool, HostConnection> affinity = new IdentityHashMap<>();
    // Pool of the last host this thread submitted to: chained requests usually go to the same host, and checking it
    // first skips the client's map lookup and its key allocation. Only ever touched by this thread.
    HostPool lastPool;
    // Queue limit slots this thread took from the client's RequestLimiter and hasn't used yet.
    int slots;
    // The connection whose input this thread is processing, if any: a request a callback sends from here can go to it,
    // since the response just delivered freed room on it. Only ever touched by this thread.
    HostConnection current;

    IoThread(ThreadGroup group, Runnable task, String name, DefaultHttpClient owner) {
        super(group, task, name);
        this.owner = owner;
    }

    HostConnection connectionFor(HostPool pool) {
        return this.affinity.get(pool);
    }

    void register(HostPool pool, HostConnection connection) {
        this.affinity.putIfAbsent(pool, connection);
    }

    void unregister(HostPool pool, HostConnection connection) {
        if (!this.affinity.remove(pool, connection)) {
            return;
        }
        for (HostConnection other : pool.connections) {
            if ((other != connection) && other.isUsableFromCurrentThread()) {
                this.affinity.put(pool, other);
                return;
            }
        }
    }
}
