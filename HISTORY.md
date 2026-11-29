hotpotato History
=================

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