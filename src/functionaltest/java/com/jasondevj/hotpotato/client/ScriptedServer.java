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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Blocking server: one thread per connection, reads request heads (requests in these tests have no body) and
 * writes the scripted response to each.
 */
final class ScriptedServer implements AutoCloseable {

    final AtomicInteger accepted = new AtomicInteger();
    final AtomicInteger clientCloses = new AtomicInteger();
    final List<String> heads = new CopyOnWriteArrayList<>();
    volatile boolean byteAtATime;
    volatile boolean closeAfterResponse;
    private final ServerSocket socket;
    private final Function<String, byte[]> responder;
    private final List<Socket> connections = new CopyOnWriteArrayList<>();

    ScriptedServer(Function<String, byte[]> responder) throws IOException {
        this.responder = responder;
        this.socket = new ServerSocket();
        this.socket.bind(new InetSocketAddress("127.0.0.1", 0));
        Thread.ofPlatform().daemon().start(this::acceptLoop);
    }

    int port() {
        return this.socket.getLocalPort();
    }

    boolean awaitClientCloses(int count, long millis) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < end) {
            if (this.clientCloses.get() >= count) {
                return true;
            }
            Thread.sleep(10);
        }
        return this.clientCloses.get() >= count;
    }

    private void acceptLoop() {
        try {
            for (;;) {
                Socket connection = this.socket.accept();
                connection.setTcpNoDelay(true);
                this.accepted.incrementAndGet();
                this.connections.add(connection);
                Thread.ofPlatform().daemon().start(() -> this.serve(connection));
            }
        } catch (IOException e) {
            // closed
        }
    }

    private void serve(Socket connection) {
        try (connection; InputStream in = connection.getInputStream(); OutputStream out = connection.getOutputStream()) {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) >= 0) {
                head.write(b);
                byte[] seen = head.toByteArray();
                int n = seen.length;
                if ((n >= 4) && (seen[n - 4] == '\r') && (seen[n - 3] == '\n') && (seen[n - 2] == '\r') &&
                    (seen[n - 1] == '\n')) {
                    String text = head.toString(StandardCharsets.ISO_8859_1);
                    head.reset();
                    this.heads.add(text);
                    byte[] response = this.responder.apply(text);
                    if (this.byteAtATime) {
                        for (byte single : response) {
                            out.write(single);
                            out.flush();
                        }
                    } else {
                        out.write(response);
                        out.flush();
                    }
                    if (this.closeAfterResponse) {
                        return;
                    }
                }
            }
            this.clientCloses.incrementAndGet();
        } catch (IOException e) {
            this.clientCloses.incrementAndGet();
        }
    }

    @Override
    public void close() throws IOException {
        this.socket.close();
        for (Socket connection : this.connections) {
            connection.close();
        }
    }
}
