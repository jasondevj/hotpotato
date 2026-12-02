hotpotato History
=================

2.1.0 (unreleased)
------------
* HTTP/2: `setHttp2Mode(Http2Mode.NEGOTIATED)` (ALPN over TLS, HTTP/1.1 otherwise) or `Http2Mode.PRIOR_KNOWLEDGE`
  (h2c, or h2-only ALPN). Multiplexed connections that pull queued requests like HTTP/1.1 ones; a request that times
  out or is cancelled resets only its stream; requests the server refused or never processed (REFUSED_STREAM, above a
  GOAWAY's last stream) are retried whatever their method. Adds a dependency on `netty-codec-http2`.
* New HTTP/1.1 codec in place of Netty's HttpClientCodec, HttpContentDecompressor and HttpObjectAggregator: responses
  are parsed straight out of the socket buffers (header block kept as bytes until `headers()` is called, bodies handed
  over as slices) and requests are encoded into one buffer per write batch without touching the caller's request.
  Accepts and rejects what Netty's codec did (differential tests over every split point). Pipelined workloads: 38-56%
  less CPU and 74-79% less allocation per request, 21-22% more throughput when submitting from a thread.
* Idle connections are closed after `setIdleConnectionTimeoutInMillis()` (default 30s, 0 disables), or after half of a
  server's `Keep-Alive: timeout`, so requests are not sent on connections the server or a NAT is about to drop.
* The queue limit (`setMaxQueuedRequests`) no longer costs a contended counter update per request: I/O threads reserve
  slots in batches. Pipelined CPU per request dropped another 25%.
* Requests chained from a listener reuse the thread's last host pool (no map lookup or key allocation).
* `DefaultHttpClient.send(host, port, request, HttpExchange)`: an allocation-free alternative to `execute()`. A reusable
  `HttpExchange` gets the response head, the body as (buffer, index, length) and the completion through callbacks, all
  only valid during the call. Sent again from its own callback over HTTP/1.1 it allocates nothing per request, and
  pipelined loops use about 30% less CPU than with futures and listeners.
* `setBusyPollIo()` now works with kqueue and NIO as well as epoll (Netty treats busy-waiting as a blocking wait on
  those, so the client polls without blocking instead). io_uring still refuses it.
* The default number of I/O threads is one per core instead of Netty's two: up to 10% more keep-alive throughput on
  Linux, no change on macOS.
* A request sent from a response callback goes to the connection that delivered the response, even when its thread
  serves several connections, instead of through the host's shared queue; a connection also counts the slot of the
  response it is delivering as free. Linux, `HttpExchange` pipelining: 18% more throughput, 24% less CPU.
* Response heads are scanned in one pass over a single copy, field values eight bytes at a time: 10% more pipelined
  throughput on Linux, 9-12% less CPU on macOS.
* `setMaxReadSize()`, default 256 KB (Netty's default is 64 KB): with 200 requests in flight per connection, a third
  more throughput and less CPU per request on Linux.
* Fixed: `setVerifyHostname(false)` was ignored, since Netty 4.2 client TLS contexts verify host names by default.
* Fixed: a malformed response was handed to the processor as a successful response (Netty reports decoding failures
  in a decoder result the client never checked) and could stall the requests pipelined behind it; it now fails the
  request and closes the connection.
* Fixed: a CONNECT tunnel or 101 Switching Protocols response left the connection in the pool.
* Fixed: an exception thrown by `HttpResponseProcessor.getProcessedResponse()` failed the next request in the pipeline
  and left its own request unfinished forever.

2.0.0
------------
* New maintainer (Jason) and namespace: published as com.jasondevj:hotpotato, packages moved from com.biasedbit.hotpotato
  to com.jasondevj.hotpotato.
* Rewritten on Netty 4.2 (pooled buffers, native kqueue/epoll/io_uring transports). Breaks the public API, see the
  README's upgrade notes.
* No more event-dispatcher thread: each host has a lock-free request queue that connections pull from on their own
  event loop, so a connection that just read responses writes the next requests itself, in one flush.
* Lock-free HttpRequestFuture (one CAS to complete, waiters parked only if someone waits, no monitor inflation).
* Request timeouts are checked per connection from a deadline stored with the request (no timer entry per request);
  a connection with an expired request is closed and its other idempotent requests are retried elsewhere.
* Retries after a lost connection are capped (setMaxRequestRetries, default 3).
* 1xx informational responses are skipped.
* Non-idempotent requests on a pipelining client are sent alone instead of failing with EXECUTION_REJECTED.
* Requests submitted from an I/O thread (e.g. chained from a future listener) go straight to a connection on that
  thread, bypassing the host queue.
* `setAwaitSpinMicros()`: opt-in brief spinning before parking in the futures' await methods, for low latency.
* `setBusyPollIo()`: opt-in busy polling of epoll I/O threads on Linux, for low latency.
* `setMaxQueuedRequests(Integer.MAX_VALUE)` now disables the queue limit's bookkeeping too (a counter shared by all
  threads), which is measurably faster when something upstream already bounds the load.
* DNS lookups run on virtual threads instead of blocking an I/O thread.
* HTTPS verifies certificates and host names by default; custom SslContext supported.
* Fixed Basic authentication (header lacked the "Basic " scheme) and session headers (e.g. stored cookies) not being
  sent on a session's first request.
* Problems of the 0.8 core that the rewrite removes: every finished request stayed reachable until its timeout
  (back-to-back full GCs at high request rates), terminate() threw ClassCastException (leaking its threads) when
  requests were still queued, `done` in DefaultHttpRequestFuture was read without synchronization, and an NPE in
  PipeliningHttpConnection with disconnectIfNonKeepAliveRequest.
* DummyHttpServer rewritten on Netty 4, with options to misbehave (chunked bodies, 1xx responses, closing after N
  responses) for tests.

0.8.1
------------
* Fixed Digest auth challenge bug where opaque was not being included in the challenge response (thanks to @nmcampos for the heads up).

0.8.0
------------
* Fixed bug in DefaultHttpConnection where HttpHeaders.isKeepAlive was being used on request, rather than response.
* Added support for HTTP Sessions: way simpler API, perfect for client-side usage (package com.biasedbit.hotpotato.session)
  - cookie storage;
  - authentication (still needs proper validation, but it's hard to find systems which use Digest auth nowadays...);
  - automatic redirection;
  - proxy support.
* Removed dependency on Netty's internal logging and added SLF4J
* HTTP 1.1 pipelining support
* Requests no longer fail if connection goes down while executing them (they can be returned to the queue so that they can be retried in another connection).
* Added ConcurrentHttpRequestFuture (using Atomics/CAS to avoid synchronized() blocks) 
* Concurrency small fixes & improvements
* Fixed bug where HttpClient.terminate() would hang (in ChannelFactory.releaseExternalResources()) due to rare race condition.

0.7.0
-----
* First release!