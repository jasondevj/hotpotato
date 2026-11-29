/*
 * Copyright 2011-2026 Jason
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

/*
 *   (C) Copyright 2010-2011 hSenid Software International (Pvt) Limited.
 *   All Rights Reserved.
 *
 *   These materials are unpublished, proprietary, confidential source code of
 *   hSenid Software International (Pvt) Limited and constitute a TRADE SECRET
 *   of hSenid Software International (Pvt) Limited.
 *
 *   hSenid Software International (Pvt) Limited retains all title to and intellectual
 *   property rights in these materials.
 *
 */
package com.jasondevj.hotpotato.client.manager;

import com.jasondevj.hotpotato.client.HttpClient;
import com.jasondevj.hotpotato.client.factory.HttpClientFactory;
import com.jasondevj.hotpotato.request.HttpRequestFuture;
import com.jasondevj.hotpotato.response.HttpResponseProcessor;
import io.netty.handler.codec.http.HttpRequest;

import java.net.URISyntaxException;

/**
 * $LastChangedDate$
 * $LastChangedBy$
 * $LastChangedRevision$
 *
 * @author Jason
 */
public interface HttpClientManager {

    HttpRequestFuture execute(HttpRequest request);

    void setHttpClientFactory(HttpClientFactory defaultHttpClientFactory);

    void setHttpResponseProcessor(HttpResponseProcessor httpResponseProcessor);

    void setHostUri(String hostUri) throws URISyntaxException;

    HttpRequestFuture execute(HttpRequest request, HttpResponseProcessor httpResponseProcessor);

    HttpClient createNewClient();

    HttpClient getDefaultHttpClient();

    HttpRequestFuture execute(String host, int port, HttpRequest request, HttpResponseProcessor httpResponseProcessor);

    void setNumberOfClients(int numberOfClients);

    void init();

    void terminate();
}
