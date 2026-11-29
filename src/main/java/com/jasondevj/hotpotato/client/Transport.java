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

import io.netty.channel.IoHandlerFactory;
import io.netty.channel.SelectStrategy;
import io.netty.channel.SelectStrategyFactory;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringSocketChannel;

/**
 * Network transport used by {@link DefaultHttpClient}.
 * <p/>
 * {@link #AUTO} (the default) picks the fastest one available on the running platform: io_uring, then epoll on Linux,
 * kqueue on macOS/BSD and plain Java NIO everywhere else.
 *
 * @author Jason
 */
public enum Transport {

    AUTO,
    IO_URING,
    EPOLL,
    KQUEUE,
    NIO;

    /**
     * Resolves {@link #AUTO} to a concrete transport and fails fast when an explicitly requested one is unavailable.
     */
    public Transport resolve() {
        if (this == AUTO) {
            if (IoUring.isAvailable()) {
                return IO_URING;
            }
            if (Epoll.isAvailable()) {
                return EPOLL;
            }
            if (KQueue.isAvailable()) {
                return KQUEUE;
            }
            return NIO;
        }

        Throwable unavailability = switch (this) {
            case IO_URING -> IoUring.unavailabilityCause();
            case EPOLL -> Epoll.unavailabilityCause();
            case KQUEUE -> KQueue.unavailabilityCause();
            default -> null;
        };
        if (unavailability != null) {
            throw new IllegalStateException("Transport " + this + " is not available on this platform", unavailability);
        }
        return this;
    }

    /**
     * Like {@link #resolve()}, for {@linkplain DefaultHttpClient#setBusyPollIo(boolean) busy polling}, which only
     * epoll supports: {@link #AUTO} then picks epoll over io_uring.
     */
    public Transport resolveForBusyPolling() {
        Transport resolved = ((this == AUTO) && Epoll.isAvailable()) ? EPOLL : this.resolve();
        if (resolved != EPOLL) {
            throw new IllegalStateException("Busy polling needs the epoll transport (Linux), not " + resolved);
        }
        return resolved;
    }

    // Spins in native code (epoll_wait with a zero timeout) instead of sleeping in the kernel.
    private static final SelectStrategyFactory BUSY_WAIT = () -> (select, hasTasks) -> SelectStrategy.BUSY_WAIT;

    IoHandlerFactory ioHandlerFactory(boolean busyPoll) {
        if (busyPoll) {
            return EpollIoHandler.newFactory(0, BUSY_WAIT);
        }
        return this.ioHandlerFactory();
    }

    IoHandlerFactory ioHandlerFactory() {
        return switch (this.resolve()) {
            case IO_URING -> IoUringIoHandler.newFactory();
            case EPOLL -> EpollIoHandler.newFactory();
            case KQUEUE -> KQueueIoHandler.newFactory();
            default -> NioIoHandler.newFactory();
        };
    }

    Class<? extends SocketChannel> socketChannelClass() {
        return switch (this.resolve()) {
            case IO_URING -> IoUringSocketChannel.class;
            case EPOLL -> EpollSocketChannel.class;
            case KQUEUE -> KQueueSocketChannel.class;
            default -> NioSocketChannel.class;
        };
    }
}
