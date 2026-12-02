hotpotato Roadmap
=================

Done since 0.8: 1xx responses, TLS with certificate and host name verification, HTTP/2, a lock-free core on Netty 4.2.

Under consideration
-------------------
* Streaming request bodies (`HttpContent` chunks after a non-full `HttpRequest`), for uploads that don't fit in memory.
* An API for response trailers (HTTP/1.1 chunked trailers and HTTP/2 trailing HEADERS are parsed and dropped today).
* HTTP/2: fewer allocations per stream (most of what is left is Netty's per-stream state), PING-based liveness checks
  for idle connections, `Upgrade: h2c` for cleartext servers that don't accept prior knowledge.
* Retrying non-idempotent requests that failed on a reused connection before any byte of the response arrived (what
  browsers do), as an opt-in.
* Hooks for metrics: connection churn, queue wait, time to first byte.