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

import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class PendingRequestTest {

    private static HttpResponse response(HttpVersion version, List<String> connectionHeaders) {
        HttpResponse response = new DefaultHttpResponse(version, HttpResponseStatus.OK);
        for (String value : connectionHeaders) {
            response.headers().add(HttpHeaderNames.CONNECTION, value);
        }
        return response;
    }

    @Test
    public void testKeepAliveMatchesNetty() {
        List<List<String>> headerCases = List.of(
                List.of(), List.of("close"), List.of("Close"), List.of("keep-alive"), List.of("Keep-Alive"),
                List.of("upgrade, close"), List.of("keep-alive, upgrade"), List.of("upgrade"),
                List.of("keep-alive", "close"));
        for (HttpVersion version : List.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_1_0)) {
            for (List<String> headers : headerCases) {
                HttpResponse response = response(version, headers);
                assertEquals(version + " " + headers, HttpUtil.isKeepAlive(response),
                             PendingRequest.isKeepAlive(response));
            }
        }
    }
}
