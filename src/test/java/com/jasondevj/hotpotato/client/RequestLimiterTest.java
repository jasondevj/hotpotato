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

import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RequestLimiterTest {

    private final DefaultHttpClient client = new DefaultHttpClient();

    private void onIoThread(Runnable task) throws Throwable {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new IoThread(Thread.currentThread().getThreadGroup(), () -> {
            try {
                task.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "test-io", this.client);
        thread.start();
        thread.join();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    private static int acquireAll(RequestLimiter limiter) {
        int acquired = 0;
        while (limiter.tryAcquire()) {
            acquired++;
        }
        return acquired;
    }

    @Test
    public void testSmallLimitsAreCountedExactly() throws Throwable {
        RequestLimiter limiter = new RequestLimiter(this.client, 100, 4);
        assertEquals(1, limiter.batch());
        this.onIoThread(() -> {
            assertEquals(100, acquireAll(limiter));
            limiter.release();
            assertTrue(limiter.tryAcquire());
        });
        assertFalse(limiter.tryAcquire());
    }

    @Test
    public void testIoThreadsNeverExceedTheLimit() throws Throwable {
        RequestLimiter limiter = new RequestLimiter(this.client, 1000, 1);
        assertTrue(limiter.batch() > 1);
        this.onIoThread(() -> assertEquals(1000, acquireAll(limiter)));
        assertFalse(limiter.tryAcquire());
    }

    @Test
    public void testSlotsHeldByAnIoThreadAreBoundedAndComeBack() throws Throwable {
        RequestLimiter limiter = new RequestLimiter(this.client, 1000, 1);
        int batch = limiter.batch();
        this.onIoThread(() -> {
            assertEquals(1000, acquireAll(limiter));
            for (int i = 0; i < 1000; i++) {
                limiter.release();
            }
        });
        // The I/O thread keeps at most twice the batch for itself; everything else is free for other threads.
        int free = acquireAll(limiter);
        assertTrue("free " + free, free >= 1000 - 2 * batch);
        assertTrue("free " + free, free < 1000);
    }

    @Test
    public void testReleasesFromOtherThreadsGoBackToTheSharedCount() throws Throwable {
        RequestLimiter limiter = new RequestLimiter(this.client, 1000, 1);
        this.onIoThread(() -> assertEquals(1000, acquireAll(limiter)));
        for (int i = 0; i < 10; i++) {
            limiter.release();
        }
        assertEquals(10, acquireAll(limiter));
    }
}
