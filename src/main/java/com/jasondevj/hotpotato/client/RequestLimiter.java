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

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Enforces {@link DefaultHttpClient#setMaxQueuedRequests(int)}: at most {@code max} unfinished requests.
 * <p/>
 * A single counter updated twice per request by every thread was the most contended cache line left in the client
 * (a quarter of the CPU per request when pipelining). I/O threads therefore take slots from it in batches and keep
 * the slots their own completions free, so most requests submitted from a listener cost no shared write at all. The
 * counter still bounds what is in use, so the limit is never exceeded; the price is that slots held by I/O threads
 * (at most twice the batch each) are unavailable to other threads, so near the limit {@code execute()} may refuse a
 * little early. The batch is sized to keep that under about 3% of the limit, and is 1 (no batching, an exact count)
 * when the limit is too small for that.
 *
 * @author Jason
 */
final class RequestLimiter {

    private static final int MAX_BATCH = 32;

    private final DefaultHttpClient client;
    private final int max;
    private final int batch;
    // Slots in use plus slots held by I/O threads.
    private final AtomicInteger taken = new AtomicInteger();

    RequestLimiter(DefaultHttpClient client, int max, int ioThreads) {
        this.client = client;
        this.max = max;
        this.batch = Math.clamp(max / (64L * Math.max(1, ioThreads)), 1, MAX_BATCH);
    }

    boolean tryAcquire() {
        if ((this.batch > 1) && (Thread.currentThread() instanceof IoThread io) && (io.owner == this.client)) {
            if (io.slots > 0) {
                io.slots--;
                return true;
            }
            if (this.take(this.batch)) {
                io.slots = this.batch - 1;
                return true;
            }
        }
        return this.take(1);
    }

    void release() {
        if ((this.batch > 1) && (Thread.currentThread() instanceof IoThread io) && (io.owner == this.client)) {
            if (++io.slots > 2 * this.batch) {
                io.slots -= this.batch;
                this.taken.addAndGet(-this.batch);
            }
            return;
        }
        this.taken.decrementAndGet();
    }

    int batch() {
        return this.batch;
    }

    private boolean take(int slots) {
        for (;;) {
            int current = this.taken.get();
            if (current + slots > this.max) {
                return false;
            }
            if (this.taken.compareAndSet(current, current + slots)) {
                return true;
            }
        }
    }
}
