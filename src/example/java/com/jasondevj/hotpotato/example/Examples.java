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

package com.jasondevj.hotpotato.example;

import com.jasondevj.hotpotato.client.DefaultHttpClient;
import com.jasondevj.hotpotato.client.HttpClient;
import com.jasondevj.hotpotato.request.HttpRequestFuture;
import com.jasondevj.hotpotato.request.HttpRequestFutureListener;
import com.jasondevj.hotpotato.response.BodyAsStringProcessor;
import com.jasondevj.hotpotato.session.DefaultHttpSession;
import com.jasondevj.hotpotato.session.handler.CookieStoringResponseHandler;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;

import java.util.Map;
import java.util.concurrent.CountDownLatch;

public class Examples {

    public static void example1() {
        // Create & initialise the client
        HttpClient client = new DefaultHttpClient();
        client.init();

        // Setup the request
        HttpRequest request =
                new DefaultHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/");

        // Execute the request
        HttpRequestFuture future = client.execute("hotpotato.biasedbit.com", 80, request);
        future.awaitUninterruptibly();
        System.out.println(future);

        // Cleanup
        client.terminate();
    }

    public static void example2() {
        // Create & initialise the client
        HttpClient client = new DefaultHttpClient();
        client.init();

        // Setup the request
        HttpRequest request =
                new DefaultHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/");

        // Execute the request, turning the result into a String
        HttpRequestFuture future = client.execute("hotpotato.biasedbit.com", 80, request,
                                                  new BodyAsStringProcessor());
        future.awaitUninterruptibly();
        // Print some details about the request
        System.out.println(future);

        // If response was >= 200 and <= 299, print the body
        if (future.isSuccessfulResponse()) {
            System.out.println(future.getProcessedResult());
        }

        // Cleanup
        client.terminate();
    }

    public static void example3() {
        // Create & initialise the client
        final HttpClient client = new DefaultHttpClient();
        client.init();

        // Setup the request
        HttpRequest request =
                new DefaultHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/");

        // Execute the request
        HttpRequestFuture<String> future =
                client.execute("hotpotato.biasedbit.com", 80, request,
                               new BodyAsStringProcessor());
        future.addListener(new HttpRequestFutureListener<String>() {
            @Override
            public void operationComplete(HttpRequestFuture future) throws Exception {
                System.out.println(future);
                if (future.isSuccessfulResponse()) {
                    System.out.println(future.getProcessedResult());
                }
                client.terminate();
            }
        });
    }

    public static void example4() {
        final DefaultHttpClient client = new DefaultHttpClient();
        client.setRequestTimeoutInMillis(5000);
        client.init();

        final CountDownLatch latch = new CountDownLatch(3);

        HttpRequest request;
        HttpRequestFuture<String> future;

        request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
        request.headers().add(HttpHeaderNames.HOST, "hotpotato.biasedbit.com");
        future = client.execute("hotpotato.biasedbit.com", 80, request, new BodyAsStringProcessor());
        future.addListener(new HttpRequestFutureListener<String>() {
            @Override
            public void operationComplete(HttpRequestFuture<String> future) throws Exception {
                System.out.println("\nHotpotato request: " + future);
                if (future.isSuccess()) {
                    System.out.println(future.getResponse());
                } else {
                    System.out.println(future.getResponse());
                    future.getCause().printStackTrace();
                }
                if (future.isSuccessfulResponse()) {
                    System.out.println(future.getProcessedResult());
                }
                latch.countDown();
            }
        });

        request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                                         "http://www.google.pt/webhp?hl=pt-PT&tab=iw");
        request.headers().add(HttpHeaderNames.HOST, "www.google.pt");
        future = client.execute("www.google.pt", 80, request, new BodyAsStringProcessor());
        future.addListener(new HttpRequestFutureListener<String>() {
            @Override
            public void operationComplete(HttpRequestFuture<String> future) throws Exception {
                System.out.println("\nGoogle request: " + future);
                if (future.isSuccess()) {
                    System.out.println(future.getResponse());
                } else {
                    System.out.println(future.getResponse());
                    future.getCause().printStackTrace();
                }
                if (future.isSuccessfulResponse()) {
                    System.out.println(future.getProcessedResult());
                }
                latch.countDown();
            }
        });

        request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                                         "http://twitter.com/");
        future = client.execute("twitter.com", 80, request, new BodyAsStringProcessor());
        request.headers().add(HttpHeaderNames.HOST, "twitter.com");
        future.addListener(new HttpRequestFutureListener<String>() {
            @Override
            public void operationComplete(HttpRequestFuture<String> future) throws Exception {
                System.out.println("\nTwitter request: " + future);
                if (future.isSuccess()) {
                    System.out.println(future.getResponse());
                } else {
                    System.out.println(future.getResponse());
                    future.getCause().printStackTrace();
                }
                if (future.isSuccessfulResponse()) {
                    System.out.println(future.getProcessedResult());
                }
                latch.countDown();
            }
        });

        try {
            latch.await();
        } catch (InterruptedException e) {
            e.printStackTrace();
        }

        client.terminate();
    }

    public static void example5() {
        // Pipelining
        DefaultHttpClient client = new DefaultHttpClient();
        client.setPipelining(true);

        client.setRequestTimeoutInMillis(5000);
        client.init();

        HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
        request.headers().add(HttpHeaderNames.HOST, "hotpotato.biasedbit.com");
        HttpRequestFuture<String> future = client
                .execute("hotpotato.biasedbit.com", 80, request, new BodyAsStringProcessor());

        future.awaitUninterruptibly();
        if (future.isSuccess()) {
            System.out.println(future.getResponse());
        } else {
            if (future.getResponse() != null) {
                System.out.println(future.getResponse());
            }
            future.getCause().printStackTrace();
        }

        client.terminate();
    }

    public static void example6() {
        DefaultHttpClient httpClient = new DefaultHttpClient();
        httpClient.setConnectionTimeoutInMillis(20000);
        if (!httpClient.init()) {
            return;
        }

        DefaultHttpSession session = new DefaultHttpSession(httpClient);
        // Setup a proxy
        session.setProxy("41.190.16.17", 8080);
        // And add cookie handling capabilities
        session.addHandler(new CookieStoringResponseHandler());

        HttpRequestFuture f = session.execute("http://google.com", HttpVersion.HTTP_1_1, HttpMethod.GET,
                                              new BodyAsStringProcessor(200));
        f.awaitUninterruptibly();
        System.out.println(f);
        if (f.isSuccessfulResponse()) {
            System.out.println(f.getProcessedResult());
        }

        for (Map.Entry<String, String> entry : session.getHeaders()) {
            System.err.println(entry);
        }

        httpClient.terminate();
    }

    public static void main(String[] args) {
        example6();
    }
}
