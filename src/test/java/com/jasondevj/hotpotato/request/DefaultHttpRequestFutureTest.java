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

package com.jasondevj.hotpotato.request;

import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class DefaultHttpRequestFutureTest {

    private static final HttpResponse OK = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);

    private static HttpRequestFutureListener<String> recording(List<String> calls, String name) {
        return future -> calls.add(name);
    }

    @Test
    public void testListenersAreNotifiedInRegistrationOrder() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        List<String> calls = new ArrayList<>();
        future.addListener(recording(calls, "first"));
        future.addListener(recording(calls, "second"));
        future.addListener(recording(calls, "third"));

        assertTrue(future.setSuccess("body", OK));

        assertEquals(List.of("first", "second", "third"), calls);
    }

    @Test
    public void testListenerAddedAfterCompletionIsNotifiedImmediately() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        future.setFailure(HttpRequestFuture.TIMED_OUT);
        List<String> calls = new ArrayList<>();

        future.addListener(recording(calls, "late"));

        assertEquals(List.of("late"), calls);
    }

    @Test
    public void testRemovingFirstListenerKeepsTheOthers() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        List<String> calls = new ArrayList<>();
        HttpRequestFutureListener<String> first = recording(calls, "first");
        future.addListener(first);
        future.addListener(recording(calls, "second"));
        future.addListener(recording(calls, "third"));

        future.removeListener(first);
        future.setSuccess("body", OK);

        assertEquals(List.of("second", "third"), calls);
    }

    @Test
    public void testRemovingOnlyListener() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        List<String> calls = new ArrayList<>();
        HttpRequestFutureListener<String> only = recording(calls, "only");
        future.addListener(only);

        future.removeListener(only);
        future.setSuccess("body", OK);

        assertTrue(calls.isEmpty());
    }

    @Test
    public void testCompletesOnlyOnce() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);

        assertTrue(future.setSuccess("body", OK));
        assertFalse(future.setFailure(HttpRequestFuture.TIMED_OUT));
        assertFalse(future.cancel());

        assertTrue(future.isSuccess());
        assertNull(future.getCause());
        assertEquals("body", future.getProcessedResult());
    }

    @Test
    public void testThrowingListenerDoesNotPreventOthers() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        List<String> calls = new ArrayList<>();
        future.addListener(f -> {
            throw new IllegalStateException("boom");
        });
        future.addListener(recording(calls, "second"));

        future.setSuccess("body", OK);

        assertEquals(List.of("second"), calls);
    }

    @Test
    public void testAwaitReturnsWhenCompletedFromAnotherThread() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicBoolean sawResult = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            waiting.countDown();
            future.awaitUninterruptibly();
            sawResult.set("body".equals(future.getProcessedResult()) && future.isSuccess());
        });

        assertTrue(waiting.await(1, TimeUnit.SECONDS));
        future.setSuccess("body", OK);
        waiter.join(TimeUnit.SECONDS.toMillis(5));

        assertFalse(waiter.isAlive());
        assertTrue(sawResult.get());
    }

    @Test
    public void testTimedAwaitOnCompletedFutureReturnsImmediately() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        future.setFailure(HttpRequestFuture.CANNOT_CONNECT);

        assertTrue(future.await(0, TimeUnit.MILLISECONDS));
        assertTrue(future.awaitUninterruptibly(0));
    }

    @Test
    public void testTimedAwaitTimesOut() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);

        assertFalse(future.await(20, TimeUnit.MILLISECONDS));
        assertFalse(future.isDone());
    }

    @Test
    public void testFailureWithResponseIsNotASuccess() {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        IllegalStateException cause = new IllegalStateException("processor blew up");

        assertTrue(future.setFailure(OK, cause));

        assertFalse(future.isSuccess());
        assertSame(cause, future.getCause());
        assertSame(OK, future.getResponse());
    }

    @Test
    public void testExactlyOneConcurrentCompletionWins() throws Exception {
        for (int round = 0; round < 200; round++) {
            DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
            int threads = 8;
            CyclicBarrier start = new CyclicBarrier(threads);
            AtomicInteger winners = new AtomicInteger();
            Thread[] racers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                int id = t;
                racers[t] = Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    boolean won = switch (id % 3) {
                        case 0 -> future.setSuccess("body", OK);
                        case 1 -> future.setFailure(HttpRequestFuture.TIMED_OUT);
                        default -> future.cancel();
                    };
                    if (won) {
                        winners.incrementAndGet();
                    }
                });
            }
            for (Thread racer : racers) {
                racer.join();
            }
            assertEquals(1, winners.get());
            assertTrue(future.isDone());
        }
    }

    @Test
    public void testListenersRacingWithCompletionRunExactlyOnce() throws Exception {
        for (int round = 0; round < 2000; round++) {
            DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
            AtomicInteger calls = new AtomicInteger();
            CyclicBarrier start = new CyclicBarrier(2);
            Thread adder = Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                for (int i = 0; i < 5; i++) {
                    future.addListener(f -> calls.incrementAndGet());
                }
            });
            start.await();
            future.setSuccess("body", OK);
            adder.join();
            assertEquals(5, calls.get());
        }
    }

    @Test
    public void testAllWaitersAreReleased() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        int waiters = 16;
        CountDownLatch parked = new CountDownLatch(waiters);
        CountDownLatch released = new CountDownLatch(waiters);
        for (int i = 0; i < waiters; i++) {
            boolean timed = (i % 2) == 0;
            Thread.ofPlatform().start(() -> {
                parked.countDown();
                if (timed) {
                    future.awaitUninterruptibly(10, TimeUnit.SECONDS);
                } else {
                    future.awaitUninterruptibly();
                }
                released.countDown();
            });
        }

        assertTrue(parked.await(1, TimeUnit.SECONDS));
        Thread.sleep(50);
        future.setFailure(HttpRequestFuture.CONNECTION_LOST);

        assertTrue(released.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void testInterruptedAwaitThrows() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread waiter = Thread.ofPlatform().start(() -> {
            try {
                future.await();
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });

        Thread.sleep(50);
        waiter.interrupt();
        waiter.join(5000);

        assertTrue(interrupted.get());
        assertFalse(future.isDone());
    }

    @Test
    public void testSpinningAwaitSeesCompletionDuringSpin() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true, TimeUnit.SECONDS.toNanos(5));
        Thread.ofPlatform().start(() -> {
            sleepQuietly(5);
            future.setSuccess("body", OK);
        });

        long start = System.nanoTime();
        future.awaitUninterruptibly();

        assertTrue(future.isSuccess());
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
    }

    @Test
    public void testSpinningTimedAwaitRespectsShorterTimeout() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true, TimeUnit.SECONDS.toNanos(5));

        long start = System.nanoTime();
        assertFalse(future.await(20, TimeUnit.MILLISECONDS));

        assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(500));
    }

    @Test
    public void testSpinningAwaitParksAfterSpinBudget() throws Exception {
        DefaultHttpRequestFuture<String> future = new DefaultHttpRequestFuture<>(true, TimeUnit.MILLISECONDS.toNanos(1));
        Thread.ofPlatform().start(() -> {
            sleepQuietly(100);
            future.setSuccess("body", OK);
        });

        assertTrue(future.await(5, TimeUnit.SECONDS));
        assertTrue(future.isSuccess());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
