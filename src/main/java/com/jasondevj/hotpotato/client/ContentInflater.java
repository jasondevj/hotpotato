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
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.Brotli;
import io.netty.handler.codec.compression.BrotliDecoder;
import io.netty.handler.codec.compression.SnappyFrameDecoder;
import io.netty.handler.codec.compression.ZlibCodecFactory;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.codec.compression.Zstd;
import io.netty.handler.codec.compression.ZstdDecoder;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;

/**
 * Decompresses one response body, with the codings and header rewrites of Netty's {@code HttpContentDecompressor}.
 *
 * @author Jason
 */
final class ContentInflater {

    private final EmbeddedChannel decoder;

    private ContentInflater(EmbeddedChannel decoder) {
        this.decoder = decoder;
    }

    /**
     * @return an inflater for the response's content coding, or {@code null} if its body is not compressed (or uses a
     *         coding that isn't supported). When one is returned, the response's headers have been updated to describe
     *         the decompressed body.
     */
    static ContentInflater forResponse(HttpResponse response) {
        HttpHeaders headers = response.headers();
        String coding = headers.get(HttpHeaderNames.CONTENT_ENCODING);
        if (coding != null) {
            coding = coding.trim();
        } else {
            String transferEncoding = headers.get(HttpHeaderNames.TRANSFER_ENCODING);
            if (transferEncoding == null) {
                return null;
            }
            int comma = transferEncoding.indexOf(',');
            coding = (comma != -1 ? transferEncoding.substring(0, comma) : transferEncoding).trim();
        }

        ChannelHandler handler = decoderFor(coding);
        if (handler == null) {
            return null;
        }
        if (headers.contains(HttpHeaderNames.CONTENT_LENGTH)) {
            headers.remove(HttpHeaderNames.CONTENT_LENGTH);
            headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        }
        headers.remove(HttpHeaderNames.CONTENT_ENCODING);
        return new ContentInflater(new EmbeddedChannel(handler));
    }

    private static ChannelHandler decoderFor(String coding) {
        if (HttpHeaderValues.GZIP.contentEqualsIgnoreCase(coding) ||
            HttpHeaderValues.X_GZIP.contentEqualsIgnoreCase(coding)) {
            return ZlibCodecFactory.newZlibDecoder(ZlibWrapper.GZIP, 0);
        }
        if (HttpHeaderValues.DEFLATE.contentEqualsIgnoreCase(coding) ||
            HttpHeaderValues.X_DEFLATE.contentEqualsIgnoreCase(coding)) {
            // Strictly 'deflate' means zlib, but some servers send raw deflate.
            return ZlibCodecFactory.newZlibDecoder(ZlibWrapper.ZLIB_OR_NONE, 0);
        }
        if (Brotli.isAvailable() && HttpHeaderValues.BR.contentEqualsIgnoreCase(coding)) {
            return BrotliDecoder.newDecoderWithMaxAllocation(0);
        }
        if (HttpHeaderValues.SNAPPY.contentEqualsIgnoreCase(coding)) {
            return new SnappyFrameDecoder();
        }
        if (Zstd.isAvailable() && HttpHeaderValues.ZSTD.contentEqualsIgnoreCase(coding)) {
            return new ZstdDecoder(0);
        }
        return null;
    }

    /**
     * Feeds compressed bytes in and hands whatever they decompress to on to the connection.
     */
    void inflate(ByteBuf compressed, int index, int length, ResponseReceiver sink) throws Exception {
        if (length > 0) {
            this.decoder.writeInbound(compressed.retainedSlice(index, length));
        }
        this.drainTo(sink);
    }

    void finish(ResponseReceiver sink) throws Exception {
        this.decoder.finish();
        this.drainTo(sink);
    }

    void release() {
        this.decoder.finishAndReleaseAll();
    }

    private void drainTo(ResponseReceiver sink) throws Exception {
        ByteBuf inflated;
        while ((inflated = this.decoder.readInbound()) != null) {
            try {
                if (inflated.isReadable()) {
                    sink.deliver(inflated, inflated.readerIndex(), inflated.readableBytes());
                }
            } finally {
                inflated.release();
            }
        }
    }
}
