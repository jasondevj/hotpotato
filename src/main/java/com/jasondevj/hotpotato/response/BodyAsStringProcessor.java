/*
 * Copyright 2010 Bruno de Carvalho
 * Copyright 2026 Jason (modifications)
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

package com.jasondevj.hotpotato.response;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@link HttpResponseProcessor} that consumes a body and transforms it into a UTF8 string.
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class BodyAsStringProcessor implements HttpResponseProcessor<String> {

    // constants ------------------------------------------------------------------------------------------------------

    private static final int UNKNOWN_LENGTH_INITIAL_CAPACITY = 2048;

    // internal vars --------------------------------------------------------------------------------------------------

    private final List<Integer> acceptedCodes;
    private byte[] body;
    private int length;
    private boolean finished;
    private String result;

    // constructors ---------------------------------------------------------------------------------------------------

    public BodyAsStringProcessor() {
        this.acceptedCodes = null;
    }

    public BodyAsStringProcessor(List<Integer> acceptedCodes) {
        this.acceptedCodes = acceptedCodes;
    }

    public BodyAsStringProcessor(int... acceptedCodes) {
        this.acceptedCodes = new ArrayList<>(acceptedCodes.length);
        for (int acceptedCode : acceptedCodes) {
            this.acceptedCodes.add(acceptedCode);
        }
    }

    // HttpResponseProcessor ------------------------------------------------------------------------------------------

    @Override
    public boolean willProcessResponse(HttpResponse response) {
        if ((this.acceptedCodes != null) && !this.acceptedCodes.contains(response.status().code())) {
            return false;
        }

        long contentLength = HttpUtil.getContentLength(response, -1L);
        if ((contentLength == 0) || (contentLength > Integer.MAX_VALUE)) {
            this.finished = true;
            return false;
        }

        // When content is gzipped and auto-inflated, Content-Length is the compressed size, so it is only a hint.
        this.body = new byte[contentLength > 0 ? (int) contentLength : UNKNOWN_LENGTH_INITIAL_CAPACITY];
        return true;
    }

    @Override
    public void addData(ByteBuf content) throws Exception {
        if (!this.finished) {
            this.append(content);
        }
    }

    @Override
    public void addLastData(ByteBuf content) throws Exception {
        if (this.finished) {
            return;
        }

        if (this.length == 0) {
            this.result = content.toString(StandardCharsets.UTF_8);
        } else {
            this.append(content);
            this.result = new String(this.body, 0, this.length, StandardCharsets.UTF_8);
        }
        this.body = null;
        this.finished = true;
    }

    @Override
    public String getProcessedResponse() {
        return this.result;
    }

    // private helpers ------------------------------------------------------------------------------------------------

    private void append(ByteBuf content) {
        int readable = content.readableBytes();
        if (readable == 0) {
            return;
        }
        if (this.length + readable > this.body.length) {
            this.body = Arrays.copyOf(this.body, Math.max(this.body.length * 2, this.length + readable));
        }
        content.getBytes(content.readerIndex(), this.body, this.length, readable);
        this.length += readable;
    }
}
