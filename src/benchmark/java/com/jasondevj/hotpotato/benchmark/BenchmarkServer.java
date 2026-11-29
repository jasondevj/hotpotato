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

package com.jasondevj.hotpotato.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Minimal HTTP/1.1 server used as a fixed target when benchmarking the client. It has no dependency on hotpotato or
 * Netty so that every client version is measured against exactly the same server.
 * <p/>
 * One platform thread per connection, keep-alive and pipelining aware: responses for pipelined requests are coalesced
 * and flushed only once the input buffer has been drained.
 *
 * @author Jason
 */
public final class BenchmarkServer {

    private final int port;
    private final byte[] keepAliveResponse;
    private final byte[] closeResponse;

    public BenchmarkServer(int port, int bodySize, boolean chunked) {
        this.port = port;
        byte[] body = new byte[bodySize];
        Arrays.fill(body, (byte) 'x');
        this.keepAliveResponse = response(body, false, chunked);
        this.closeResponse = response(body, true, chunked);
    }

    /**
     * With {@code chunked}, the body is sent as two chunks plus the terminating chunk, to exercise clients' chunked
     * decoding; otherwise with a Content-Length.
     */
    private static byte[] response(byte[] body, boolean close, boolean chunked) {
        String framing;
        String encodedBody;
        String text = new String(body, StandardCharsets.US_ASCII);
        if (chunked) {
            int half = body.length / 2;
            framing = "Transfer-Encoding: chunked\r\n";
            encodedBody = Integer.toHexString(half) + "\r\n" + text.substring(0, half) + "\r\n" +
                          Integer.toHexString(body.length - half) + "\r\n" + text.substring(half) + "\r\n" +
                          "0\r\n\r\n";
        } else {
            framing = "Content-Length: " + body.length + "\r\n";
            encodedBody = text;
        }
        String full = "HTTP/1.1 200 OK\r\n" +
                      "Content-Type: text/plain\r\n" +
                      framing +
                      (close ? "Connection: close\r\n" : "") +
                      "\r\n" + encodedBody;
        return full.getBytes(StandardCharsets.US_ASCII);
    }

    public void run() throws IOException {
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", this.port), 1024);
            System.out.println("BenchmarkServer listening on 127.0.0.1:" + this.port);
            System.out.flush();
            for (;;) {
                Socket socket = server.accept();
                socket.setTcpNoDelay(true);
                Thread.ofPlatform().daemon().start(() -> this.serve(socket));
            }
        }
    }

    private void serve(Socket socket) {
        try (socket; InputStream in = socket.getInputStream(); OutputStream out = socket.getOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            byte[] outBuf = new byte[256 * 1024];
            int outLen = 0;
            int start = 0;
            int end = 0;
            for (;;) {
                int headerEnd = indexOfHeaderEnd(buf, start, end);
                if (headerEnd < 0) {
                    if (outLen > 0) {
                        out.write(outBuf, 0, outLen);
                        outLen = 0;
                    }
                    if (start > 0) {
                        System.arraycopy(buf, start, buf, 0, end - start);
                        end -= start;
                        start = 0;
                    }
                    if (end == buf.length) {
                        return;
                    }
                    int read = in.read(buf, end, buf.length - end);
                    if (read < 0) {
                        return;
                    }
                    end += read;
                    continue;
                }

                boolean http10 = regionContains(buf, start, headerEnd, "HTTP/1.0\r\n");
                boolean close = regionContainsIgnoreCase(buf, start, headerEnd, "\nconnection: close") ||
                                (http10 && !regionContainsIgnoreCase(buf, start, headerEnd, "\nconnection: keep-alive"));
                long contentLength = contentLength(buf, start, headerEnd);
                start = headerEnd;

                long remainingBody = contentLength;
                while (remainingBody > 0) {
                    if (start == end) {
                        start = 0;
                        end = in.read(buf, 0, buf.length);
                        if (end < 0) {
                            return;
                        }
                    }
                    int consumed = (int) Math.min(remainingBody, end - start);
                    start += consumed;
                    remainingBody -= consumed;
                }

                byte[] response = close ? this.closeResponse : this.keepAliveResponse;
                if (outLen + response.length > outBuf.length) {
                    out.write(outBuf, 0, outLen);
                    outLen = 0;
                }
                System.arraycopy(response, 0, outBuf, outLen, response.length);
                outLen += response.length;

                if (close) {
                    out.write(outBuf, 0, outLen);
                    out.flush();
                    return;
                }
                if (start == end) {
                    out.write(outBuf, 0, outLen);
                    outLen = 0;
                    start = 0;
                    end = 0;
                }
            }
        } catch (IOException ignored) {
            // Client went away; nothing to clean up beyond the try-with-resources.
        }
    }

    private static int indexOfHeaderEnd(byte[] buf, int from, int to) {
        for (int i = from; i + 3 < to; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private static boolean regionContains(byte[] buf, int from, int to, String needle) {
        return indexOf(buf, from, to, needle, false) >= 0;
    }

    private static boolean regionContainsIgnoreCase(byte[] buf, int from, int to, String needle) {
        return indexOf(buf, from, to, needle, true) >= 0;
    }

    private static int indexOf(byte[] buf, int from, int to, String needle, boolean ignoreCase) {
        int n = needle.length();
        outer:
        for (int i = from; i + n <= to; i++) {
            for (int j = 0; j < n; j++) {
                int a = buf[i + j];
                int b = needle.charAt(j);
                if (ignoreCase) {
                    a = Character.toLowerCase(a);
                }
                if (a != b) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static long contentLength(byte[] buf, int from, int to) {
        int idx = indexOf(buf, from, to, "\ncontent-length:", true);
        if (idx < 0) {
            return 0;
        }
        int i = idx + "\ncontent-length:".length();
        while (i < to && buf[i] == ' ') {
            i++;
        }
        long value = 0;
        while (i < to && buf[i] >= '0' && buf[i] <= '9') {
            value = value * 10 + (buf[i] - '0');
            i++;
        }
        return value;
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        int bodySize = args.length > 1 ? Integer.parseInt(args[1]) : 1024;
        boolean chunked = (args.length > 2) && "chunked".equals(args[2]);
        new BenchmarkServer(port, bodySize, chunked).run();
    }
}
