hotpotato
=========

**hotpotato** - or hptt, from the common misspelling of http - is a Java high performance and throughput oriented HTTP client library, with support for HTTP/1.1 pipelining and HTTP/2.
It was developed mostly towards server-side usage, where speed and low resource usage are the key factors, but can be used to build client applications as well.

Built on top of Netty and designed for high concurrency scenarios where multiple threads can use the same instance of a client without any worries for external or internal synchronization, **hotpotato** helps you reduce initialization and/or preparation times and resource squandering.
Among many small optimizations, connections are reused whenever possible, which results in a severe reduction of total request execution times by cutting connection establishment overhead.

Project page: [https://github.com/jasondevj/hotpotato](https://github.com/jasondevj/hotpotato)

Maintained by Jason. hotpotato was created by Bruno de Carvalho in 2010 (0.x releases); 2.0 is a rewrite of its core,
released under the same Apache 2.0 license.

Dependencies
------------

* JDK 25
* [Netty 4.2](https://netty.io/) (`netty-codec-http`, `netty-codec-http2`, `netty-handler`, plus the native
  kqueue/epoll/io_uring transports, picked automatically at runtime)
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

HTTP/2
------

    DefaultHttpClient client = new DefaultHttpClient();
    client.setUseSsl(true);
    client.setHttp2Mode(Http2Mode.NEGOTIATED);   // h2 if the server agrees during the TLS handshake, HTTP/1.1 otherwise
    client.init();

* `NEGOTIATED` offers h2 and http/1.1 through ALPN; cleartext connections stay on HTTP/1.1. `PRIOR_KNOWLEDGE` speaks
  HTTP/2 from the first byte (h2c in cleartext, h2-only ALPN over TLS) and fails against servers that don't.
* A connection carries as many concurrent requests as the server allows (its `SETTINGS_MAX_CONCURRENT_STREAMS`, at most
  1000), and `setMaxConnectionsPerHost()` still bounds the connections. Pipelining settings don't apply.
* A request that times out or is cancelled resets only its own stream. Requests the server refused (`REFUSED_STREAM`) or
  never processed (streams above a GOAWAY's last stream id) are retried whatever their method, as RFC 9113 allows.
* Responses report `HTTP/2.0` as their protocol version; their headers are presented as `HttpHeaders` (pseudo-headers
  dropped, cookies joined).
* With your own `setSslContext()`, configure ALPN on it (see `Http2Mode`).
* Not supported yet: the cleartext `Upgrade: h2c` dance, server push (disabled), streaming request bodies.

Allocation-free requests
------------------------

`execute()` returns a new future for every request. `DefaultHttpClient.send()` takes a reusable `HttpExchange`
instead, whose callbacks get the response:

    final class Poller extends HttpExchange {
        final HttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/status");

        void send() {
            client.send("example.com", 80, request, this);
        }

        @Override
        protected void onBody(ByteBuf buffer, int index, int length) {
            // length bytes of buffer from index; copy what you want to keep
        }

        @Override
        protected void onComplete(HttpResponse response) {
            send();   // reuse the exchange for the next request
        }

        @Override
        protected void onFailure(Throwable cause) {
            send();
        }
    }

* An exchange carries one request at a time; `send()` throws `IllegalStateException` while it is in flight.
  Callbacks run on an I/O thread, so a request sent from `onComplete()` goes straight to a connection on that thread.
* Everything the callbacks receive is only valid during the call: the response head is reused for the connection's
  next response and the buffers are recycled.
* `onHead()` returns whether to receive the body; `onComplete()` follows the whole response either way.
* Over HTTP/1.1, requests sent this way from the callbacks allocate next to nothing: 1-5 bytes per request when
  pipelining, against 267 with `execute()` and a listener, for a third less CPU. HTTP/2 still allocates Netty's
  per-stream state. On Java 25 Netty doesn't use `sun.misc.Unsafe` unless the JVM runs with
  `--sun-misc-unsafe-memory-access=allow`; without it, every socket read costs one small buffer view (about 64
  bytes, which is per request when each read holds one response). Netty's leak detector also samples buffers with a
  stack trace; `-Dio.netty.leakDetection.level=disabled` turns it off.

Performance notes
-----------------

* Issue follow-up requests from a future's listener when you can: it runs on the I/O thread that owns the connection,
  so the next request goes straight to that connection (no queue, no thread wake-up). That is the fastest way to drive
  the client, and the closest to what hand-written native clients do.
* Blocking callers (`awaitUninterruptibly()`) pay a thread wake-up per request. If latency matters more than CPU and
  you have idle cores, `setAwaitSpinMicros(...)` (a bit above your typical response time) makes waiters spin briefly
  instead of parking. Don't use it with more spinning callers than spare cores: tail latency gets much worse.
* `setBusyPollIo(true)` with a small `setIoThreads(...)` makes the I/O threads poll for events without sleeping. On
  Linux (epoll) it took a request loop driven from exchange callbacks over one connection from 35k to 88k requests/s
  (p50 28 µs to 9 µs); together with `setAwaitSpinMicros(...)` it took a single blocking caller from 19k to 64k
  requests/s on bare metal. It burns a core per I/O thread, and with more spinning threads than cores it was four
  times slower (in a VM, spinning blocking callers were three times slower). On macOS the kernel still naps inside
  each kqueue poll, so it costs little and gains little (p50 19 µs to 17 µs). io_uring doesn't support it. Measure it
  on your own hardware first.
* Responses are parsed straight out of the socket buffers: no HTTP message objects in between, the header block stays
  as bytes until something calls `headers()`, and body pieces are slices of the buffer they arrived in. Processors that
  don't need the body (`willProcessResponse()` returning false, as `DiscardProcessor` does) skip it without a copy.
* Requests are only read, never retained, so one request object can be shared by any number of threads. All the
  requests a connection writes at once (a pipelined batch) go out as one buffer.
* `setMaxReadSize()` (256 KB by default) caps how much one read from a connection takes in. Deep pipelines and large
  responses benefit from big reads: with 200 requests in flight per connection, 256 KB reads gave a third more
  throughput on Linux than Netty's 64 KB.
* `--sun-misc-unsafe-memory-access=allow` lets Netty use `sun.misc.Unsafe` again on Java 25 (it doesn't by default),
  saving bounds checks on every buffer access: up to 5% less CPU in our measurements.
* The queue limit (`setMaxQueuedRequests()`) is cheap: I/O threads reserve slots from it in batches. If something
  upstream already bounds your load, `Integer.MAX_VALUE` turns it off for a few percent less CPU when pipelining.
* Idle connections are closed after `setIdleConnectionTimeoutInMillis()` (30 seconds by default, or half of a server's
  `Keep-Alive: timeout`), before a server, load balancer or NAT drops them under a request. Lower it if something on
  the way drops idle connections sooner.
* `setIoThreads(...)` matters more than most settings. The default is one I/O thread per core (Netty's two per core
  was up to 10% slower on Linux). On Linux, don't let busy connections share threads: 10 pipelining connections did
  11.6M requests/s on 8 threads and 4.5M on 4. On macOS it went the other way: two pipelining connections per thread
  gave the most throughput (3.25M against 2.64M with a thread each), and fewer threads the least CPU per request.
* Run on Java 25 with `-XX:+UseCompactObjectHeaders`: about 10% less memory allocated per request, and a few percent
  more pipelined throughput. G1 (the default) was the best collector overall; ZGC was faster for some pipelined
  workloads and slower for keep-alive traffic, so test it with yours.
* `src/benchmark/native/compare-native.sh` runs the same workloads against hand-written C (epoll/kqueue), Rust
  (raw tokio, hyper) and the JDK's `java.net.http` client for reference.
* `src/benchmark/suite.py` runs the whole matrix (hotpotato, C, Rust and the JDK client over eight workloads), and
  `src/benchmark/report.py` turns its results into tables. The latest Linux run is written up in
  [BENCHMARK-REPORT.md](BENCHMARK-REPORT.md).

Benchmarks
----------

Closed-loop workloads against `BenchmarkServer` (1 KB responses) on an Apple M4 Pro (14 cores, macOS, kqueue) and
Java 25, medians of 3 runs of `src/benchmark/native/compare-native.sh`. hotpotato issues each next request from the
previous one's listener, as the C client does from its event loop. CPU is the client process's, per request.

| workload                       | C + picohttpparser (best thread count) | hotpotato 2.1        | hotpotato 2.0.0      |
|--------------------------------|----------------------------------------|----------------------|----------------------|
| sequential, 1 connection       | 56.7k req/s, 5.9 us                    | 50.8k req/s, 8.4 us  | 49.7k req/s, 10.2 us |
| keep-alive, 16 connections     | 153k req/s, 9.0 us                     | 139k req/s, 13.1 us  | 134k req/s, 14.9 us  |
| pipelined, 10 connections x 50 | 3.60M req/s, 0.35 us                   | 2.73M req/s, 1.18 us | 2.53M req/s, 3.0 us  |

The 2.0.0 column comes from `src/benchmark/compare.sh` runs on the same machine. Through `HttpExchange` instead of
listeners, the pipelined workload did 3.06M req/s at 0.79 us per request. Blocking callers pay a thread wake-up per
request on top (34k req/s sequential); the JDK's `java.net.http` client did 20k sequential and 52k with 16
connections.

Linux (Docker on the same Mac: linux/arm64 VM with 8 cores, io_uring), medians of 3 alternating runs per build:

| workload                       | C + picohttpparser | hotpotato 2.1 listeners | hotpotato 2.1 `HttpExchange` | hotpotato 2.0.0 |
|--------------------------------|--------------------|-------------------------|------------------------------|-----------------|
| sequential, 1 connection       | 39.2k req/s        | 34.8k req/s             | 34.1k (98k busy polling)     | 33.6k req/s     |
| keep-alive, 16 connections     | 969k req/s         | 1.42M req/s             | 1.44M req/s                  | 1.07M req/s     |
| pipelined, 10 connections x 50 | 25.7M req/s        | 12.9M req/s             | 17.3M req/s                  | 4.67M req/s     |
| pipelined, 10 x 200            |                    | 12.9M req/s             | 20.8M req/s                  |                 |

CPU per request when pipelining 10 x 50: C 0.12 us, `HttpExchange` 0.33 us, listeners 0.49 us, 2.0.0 1.58 us.

On Linux, 2.1 also served 16 blocking callers 21% faster than 2.0.0 (516k against 424k requests/s) and 64 of them 16%
faster.

Building and benchmarking
-------------------------

    mvn package                        # compile, unit tests, jar + sources jar
    mvn -Pfunctional test              # also run the functional tests against a local server
    mvn -Pdocs package                 # javadoc, xref and distribution archives
    src/benchmark/compare.sh HEAD      # A/B benchmark: a git ref against the working tree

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
