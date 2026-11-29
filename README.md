hotpotato
=========

**hotpotato** - or hptt, from the common misspelling of http - is a Java high performance and throughput oriented HTTP client library, with support for HTTP 1.1 pipelining.
It was developed mostly towards server-side usage, where speed and low resource usage are the key factors, but can be used to build client applications as well.

Built on top of Netty and designed for high concurrency scenarios where multiple threads can use the same instance of a client without any worries for external or internal synchronization, **hotpotato** helps you reduce initialization and/or preparation times and resource squandering.
Among many small optimizations, connections are reused whenever possible, which results in a severe reduction of total request execution times by cutting connection establishment overhead.

Project page: [https://github.com/jasondevj/hotpotato](https://github.com/jasondevj/hotpotato)

Maintained by Jason. hotpotato was created by Bruno de Carvalho in 2010 (0.x releases); 2.0 is a rewrite of its core,
released under the same Apache 2.0 license.

Dependencies
------------

* JDK 25
* [Netty 4.2](https://netty.io/) (`netty-codec-http`, `netty-handler`, plus the native kqueue/epoll/io_uring
  transports, picked automatically at runtime)
* [SLF4J 2.0](https://www.slf4j.org/download.html)

Getting it
----------

hotpotato is on Maven Central:

```xml
<dependency>
    <groupId>com.jasondevj</groupId>
    <artifactId>hotpotato</artifactId>
    <version>2.0.0</version>
</dependency>
```

Gradle: `implementation("com.jasondevj:hotpotato:2.0.0")`

Upgrading from 0.8
------------------

2.0 is a rewrite of the client core on Netty 4.2, so code using it needs a few changes:

* The project moved: Maven coordinates are `com.jasondevj:hotpotato` (was `org.factor45.hotpotato:hotpotato`) and packages
  are `com.jasondevj.hotpotato.*` (was `com.biasedbit.hotpotato.*`).

* Netty types move from `org.jboss.netty.*` to `io.netty.*`: requests are `io.netty.handler.codec.http.HttpRequest`
  (use `DefaultFullHttpRequest` for requests with a body), header names are `HttpHeaderNames.*`.
* `HttpResponseProcessor.addData()`/`addLastData()` receive a `ByteBuf` that is only valid during the call.
* Pipelining is a flag (`setPipelining(true)`) instead of `PipeliningHttpConnectionFactory` +
  `EagerDrainHostContextFactory`.
* `setUseNio()`/OIO are gone (`setTransport()`, default: fastest native transport), as are the pluggable
  `HostContext`, `HttpConnection`, `TimeoutManager` and future factories, `StatsGatheringHttpClient` and
  `VerboseHttpClient`: the event-queue architecture they plugged into no longer exists.
* `HttpRequestFuture.isSuccess()` is now `false` for `setFailure(response, cause)` (the processor failed), as
  documented.
* HTTPS verifies certificates against the JDK trust store and checks the host name by default (0.8 trusted any
  certificate). Use `setSslContext()` / `setVerifyHostname(false)` to change that.

Performance notes
-----------------

* Issue follow-up requests from a future's listener when you can: it runs on the I/O thread that owns the connection,
  so the next request goes straight to that connection (no queue, no thread wake-up). That is the fastest way to drive
  the client, and the closest to what hand-written native clients do.
* Blocking callers (`awaitUninterruptibly()`) pay a thread wake-up per request. If latency matters more than CPU and
  you have idle cores, `setAwaitSpinMicros(...)` (a bit above your typical response time) makes waiters spin briefly
  instead of parking. Don't use it with more spinning callers than spare cores: tail latency gets much worse.
* On Linux, `setBusyPollIo(true)` with a small `setIoThreads(...)` makes the I/O threads spin in epoll instead of
  sleeping. Together with `setAwaitSpinMicros(...)` it took a single blocking caller from 19k to 64k requests/s
  (p50 51 µs to 16 µs) in our tests, but it burns a core per I/O thread, and with more spinning threads than cores it
  was four times slower. Measure it on your own hardware first.
* If something upstream already bounds your load, `setMaxQueuedRequests(Integer.MAX_VALUE)` turns off the queue
  limit and its shared counter: 4-10% more pipelined throughput in our tests.
* `setIoThreads(...)` matters more than most settings, and the best value depends on the platform and workload. For
  pipelining, one I/O thread per connection gave the most throughput everywhere we measured (fewer threads used much
  less CPU per request but capped throughput). For keep-alive traffic, macOS did best with very few threads (2 for 16
  connections) while Linux did best with about one per core and fell off sharply below that. The default (Netty's
  two per core) is never far off; measure before changing it.
* Run on Java 25 with `-XX:+UseCompactObjectHeaders`: about 10% less memory allocated per request, and a few percent
  more pipelined throughput. G1 (the default) was the best collector overall; ZGC was faster for some pipelined
  workloads and slower for keep-alive traffic, so test it with yours.
* `src/benchmark/native/compare-native.sh` runs the same workloads against hand-written C (epoll/kqueue), Rust
  (raw tokio, hyper) and the JDK's `java.net.http` client for reference.

Building and benchmarking
-------------------------

    mvn package                        # compile, unit tests, jar + sources jar
    mvn -Pfunctional test              # also run the functional tests against a local server
    mvn -Pdocs package                 # javadoc, xref and distribution archives
    src/benchmark/compare.sh HEAD      # A/B benchmark: a git ref against the working tree

The DocBook user guide in `src/docbook` describes the 0.8 architecture and is no longer built: its 2010 JBoss
toolchain is no longer published.

License
-------

**hotpotato** is licensed under the [Apache License version 2.0](http://www.apache.org/licenses/LICENSE-2.0) as published by the Apache Software Foundation.

Quick & Dirty examples
----------------------

### Synchronous mode

This example contains all the steps to execute a request, from creation to cleanup.
This is the synchronous mode, which means that the calling thread will block until the request completes.

    // Create & initialise the client
    HttpClient client = new DefaultHttpClient();
    client.init();

    // Setup the request
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_0,
                                                 HttpMethod.GET, "/");

    // Execute the request, turning the result into a String
    HttpRequestFuture future = client.execute("example.com", 80, request,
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

### Asynchronous mode

In asynchronous mode, an event listener is attached to the object returned by the http client when a request execution is submitted. Attaching this listener allows the programmer to define some computation to occur when the request finishes.

Only the relevant parts are shown here.

    // Execute the request
    HttpRequestFuture<String> future = client.execute("example.com", 80, request,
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

Note that you should **never** perform non-CPU bound operations in the listeners.

Using the **HttpClient API** directly you may need to add extra headers manually.
You'll also need to handle redirect codes and authentication manually.
This is the API to use when you want absolute control over each and every request.

    request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                                     "/webhp?hl=pt-PT&tab=iw");
    request.headers().add(HttpHeaderNames.HOST, "www.google.pt");
    future = client.execute("www.google.pt", 80, request, new BodyAsStringProcessor());

Using the **HttpSession API**, everything is simpler and the library handles redirects automatically.
Proxy support is also included, as well as Digest/Basic auth and optionally Cookie storage!
This is the API to use when you just want to get things done and avoid repetitive task hassles.

    DefaultHttpSession session = new DefaultHttpSession(httpClient);
    // Setup a proxy
    session.setProxy("41.190.16.17", 8080);
    // And add cookie handling capabilities
    session.addHandler(new CookieStoringResponseHandler());

    session.execute("http://google.com", HttpVersion.HTTP_1_1, HttpMethod.GET,
                    new BodyAsStringProcessor());

The following is a comprehensive example of request to three distinct servers.

    final DefaultHttpClient client = new DefaultHttpClient();
    client.setRequestTimeoutInMillis(5000);
    client.init();

    final CountDownLatch latch = new CountDownLatch(3);

    HttpRequest request;
    HttpRequestFuture<String> future;

    request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().add(HttpHeaderNames.HOST, "example.com");
    future = client.execute("example.com", 80, request, new BodyAsStringProcessor());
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

### Integration with IoC containers

**hotpotato** was developed to be fully IoC compliant.

Here's a simple example of how to configure a client in [Spring](http://www.springsource.org/):

    <bean id="httpClient" class="com.jasondevj.hotpotato.client.DefaultHttpClient"
          init-method="init" destroy-method="terminate">
      <property ... />
    </bean>

Or using a client factory, in case you want multiple clients:

    <bean id="httpClientFactory" class="com.jasondevj.hotpotato.client.factory.DefaultHttpClientFactory">
      <property ... />
    </bean>

HttpClientFactories will configure each client produced exactly how they were configured - they have the same options as (or more than) the HttpClients they generate.
Instead of having some sort of Configuration object, you configure the factory and then call getClient() in it to obtain a pre-configured client.

You can also create a client for a component, based on a predefined factory:

    <bean id="someBean" class="com.example.SomeComponent">
      <property name="httpClient">
        <bean factory-bean="httpClientFactory" factory-method="getClient" />
      </property>
      <property ... />
    </bean>

Note that you can accomplish the same effect as the factory example by simply using an abstract definition of a HttpClient bean and then using Spring inheritance.