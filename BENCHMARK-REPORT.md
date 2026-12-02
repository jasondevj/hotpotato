# HTTP/1.1 client benchmark: hotpotato vs C vs Rust (Linux)

December 2026 · hotpotato 2.1, as in the commit that adds this report · 402 runs, no failures, no hangs

Raw results, one JSON line per run: [`src/benchmark/results/2026-12-linux-docker.jsonl`](src/benchmark/results/2026-12-linux-docker.jsonl).

## Summary

* **Against hand-written C and Rust clients, hotpotato reaches 80-90% of their throughput with persistent
  connections (keep-alive)** (16 and 64 connections), 84% sequentially, and 88% when pipelining 16 KB responses.
  Those native clients are minimal event loops with no client features, so they mark the ceiling.
* **The gap is biggest when pipelining small responses:** 61-68% of C's throughput, at 2.8x C's CPU per request
  (0.33 against 0.12 us). With 16 KB responses it shrinks to 88%, so the gap is a fixed cost per request, not a cost
  per byte.
* **Among HTTP client libraries, hotpotato is the fastest measured.** It does 1.4-1.9x the throughput of hyper (Rust,
  the stack under reqwest) with 16-64 connections, at 40-60% of its CPU per request, and ties it sequentially. It
  does 22-33x the throughput of the JDK's `java.net.http` client with 16-64 connections. hyper cannot pipeline.
* **Rust matches C, but only with one runtime per thread.** On tokio's default work-stealing runtime, the same Rust
  client is 4.9x slower with 16 connections and 2.8x slower when pipelining. Adding threads made it slower still.
* **Busy polling buys 2.7x sequential throughput.** `HttpExchange` with `busyPollIo` did 109k req/s at a 7 us median
  latency, against C's 41k and 23 us, by spinning one core. C doesn't busy-poll here, so this shows what the option
  buys, not a like-for-like win.
* **Weak spots:**
  * Chunked responses cost hotpotato up to 30%, but not in every run.
  * Blocking callers get 35-62% of the throughput of the async APIs.
  * Tail latency is about 2-3x C's with 16 connections (p99 27 against 11 us).

## Setup

| | |
|---|---|
| Machine | Docker Desktop's Linux VM on an Apple M4 Pro: linux/arm64, kernel 7.0.14-linuxkit, 8 vCPUs, 12 GB |
| Java | OpenJDK 25.0.5.1 (Temurin), `-Xms2g -Xmx2g`, no other flags (so Netty runs without `sun.misc.Unsafe`) |
| C | gcc 15.2.0, `-O3` |
| Rust | rustc 1.100.1; tokio 1, hyper 1, httparse 1; release profile with fat LTO and `codegen-units = 1` |
| I/O | hotpotato: io_uring (`Transport.AUTO`); C and Rust: epoll |
| Server | `BenchmarkServer`: a minimal Java HTTP/1.1 server, one blocking thread per connection, with pipelined responses coalesced. It runs in the same VM, so client and server share the 8 vCPUs. |

### Method

* **Runs:**
  * Each run is a fresh process: 3 s of warm-up, then 5 s measured, as a closed loop. Every client sends its next
    request when a response completes.
  * Every client ran 3 times per workload. Runs were interleaved across clients, with the order reversed on
    alternate rounds to spread drift.
  * All figures are medians of the 3 runs.
* **Metrics:**
  * **CPU per request:** the client process's user plus system CPU time during measurement, divided by completed
    requests. With client and server sharing the VM, this is the cleanest efficiency figure.
  * **Latency:** per request, from send until the whole response is in.
  * **Allocation:** heap bytes allocated per request, JVM clients only.
  * **Spread:** (max - min) / median of throughput across the 3 runs.
* **Thread counts:** native clients ran with 4 and 8 threads (never more than the connection count), and the best
  result counts. hotpotato used its default of one I/O thread per core (8).
* **hotpotato configuration:** defaults, plus:
  * the workload's connection count;
  * pipelining with requests in the pipeline set to the workload's depth;
  * a 2 s request timeout.
* **Three passes:**
  1. Everything except the two additions below.
  2. Rust with one runtime per thread, plus C picohttpparser with 8 threads as a check. That check came within
     0.1-2.3% of pass 1 on each of the 7 workloads it ran.
  3. The JDK's `sendAsync`.

### Clients

| client | what it is |
|---|---|
| C + picohttpparser | `native/c/hpbench.c`: one epoll loop per thread, with connections spread across threads. It pre-encodes requests, makes one write per batch of responses read, and parses every response with picohttpparser (Content-Length or chunked). |
| C + raw parse | The same loop, but it finds the end of the headers and Content-Length by substring search. That isn't a valid HTTP parser; it's a lower bound on parsing cost. |
| Rust tokio + httparse / raw parse | `native/rust/src/bin/raw.rs`: the same algorithm on tokio. By default it uses tokio's work-stealing runtime. The "runtime per thread" variants give each thread its own single-threaded runtime, with connections spread across them like C. |
| Rust hyper | hyper 1's pooled client (`hyper-util` legacy `Client`), in either runtime layout. It doesn't pipeline. |
| hotpotato (listeners) | `execute()` with a listener that sends the next request from its callback. |
| hotpotato (HttpExchange) | The allocation-free `HttpExchange` API, which sends again from `onComplete`. |
| hotpotato (blocking callers) | One thread per connection, each waiting for its response before sending the next. |
| JDK HttpClient | `java.net.http` with HTTP/1.1 and the default executor, as chained `sendAsync` calls or one blocking `send` caller per connection. |

The C and Rust "raw" clients are benchmark loops, not libraries. They have no request objects, header maps, timeouts,
retries, connection pooling or validation beyond framing. hyper and the JDK client are the like-for-like comparisons
for hotpotato.

### Workloads

| workload | connections | requests in flight per connection | response |
|---|---:|---:|---|
| sequential | 1 | 1 | 1 KB, Content-Length |
| keepalive-16 | 16 | 1 | 1 KB |
| keepalive-64 | 64 | 1 | 1 KB |
| pipelined-10x50 | 10 | 50 | 1 KB |
| pipelined-10x200 | 10 | 200 | 1 KB |
| keepalive-16 (16 KB) | 16 | 1 | 16 KB |
| pipelined-10x50 (16 KB) | 10 | 50 | 16 KB |
| keepalive-16 (chunked) | 16 | 1 | 1 KB in two chunks plus the last chunk |

## Results

### Fastest client per language

Each cell shows median requests/s and the client's CPU time per request. C and Rust columns take the fastest variant;
busy polling is left out, since no other client here busy-polls.

| workload | C | Rust | Java (hotpotato) | hotpotato vs C | hotpotato vs Rust |
|---|---:|---:|---:|---:|---:|
| sequential | 40.8k · 7.71 us | 40.1k · 7.92 us | 34.5k · 11.84 us | 84% | 86% |
| keepalive-16 | 1.81M · 2.33 us | 1.82M · 2.38 us | 1.45M · 3.29 us | 80% | 80% |
| keepalive-64 | 1.12M · 3.58 us | 1.09M · 3.70 us | 983k · 4.30 us | 88% | 90% |
| pipelined-10x50 | 26.7M · 0.12 us | 25.0M · 0.14 us | 16.4M · 0.33 us | 61% | 65% |
| pipelined-10x200 | 29.3M · 0.10 us | 28.8M · 0.12 us | 20.0M · 0.28 us | 68% | 70% |
| keepalive-16 (16 KB) | 1.35M · 2.80 us | 1.31M · 2.90 us | 1.03M · 4.51 us | 76% | 78% |
| pipelined-10x50 (16 KB) | 3.04M · 0.91 us | 3.08M · 0.92 us | 2.69M · 1.18 us | 88% | 87% |
| keepalive-16 (chunked) | 1.78M · 2.40 us | 1.80M · 2.42 us | 1.03M · 4.15 us | 58% | 57% |

Which variants won:
* **C:** picohttpparser everywhere except sequential, where raw parse was 3% faster. 8 threads whenever there were 8
  or more connections.
* **Rust:** always one runtime per thread, with 8 threads (1 for sequential).
* **hotpotato:**
  * With 16-64 connections and 1 KB responses, listeners won, within 1.5% of `HttpExchange`.
  * Sequentially, listeners won by 0.3%.
  * `HttpExchange` won everything else: pipelining, 16 KB and chunked.

### HTTP client libraries

The fastest configuration of each library:

| workload | hotpotato | Rust hyper | JDK HttpClient | hotpotato vs hyper | hotpotato vs JDK |
|---|---:|---:|---:|---:|---:|
| sequential | 34.5k · 11.84 us | 34.1k · 10.72 us | 13.4k · 82.27 us | 101% | 257% |
| keepalive-16 | 1.45M · 3.29 us | 782k · 8.04 us | 44.5k · 80.40 us | 186% | 3260% |
| keepalive-64 | 983k · 4.30 us | 689k · 8.03 us | 44.6k · 81.74 us | 143% | 2203% |
| keepalive-16 (16 KB) | 1.03M · 4.51 us | 745k · 7.31 us | 39.2k · 89.08 us | 138% | 2622% |
| keepalive-16 (chunked) | 1.03M · 4.15 us | 754k · 8.18 us | 44.3k · 80.84 us | 136% | 2318% |
| pipelined (all three) | 2.69M-20.0M | can't pipeline | can't pipeline | | |

* **hyper:** fastest with one runtime per thread in every row. On tokio's default runtime it did 34k, 291k, 392k,
  299k and 256k for the same five workloads, a fifth to two fifths of hotpotato's throughput with 16 or 64 connections.
* **JDK HttpClient:** blocking callers were fastest sequentially; `sendAsync` was 3-7% ahead everywhere else.
* **Blocking against blocking:** hotpotato's blocking callers did 18.6k sequentially, 513k with 16 connections and
  613k with 64. The JDK's blocking callers did 13.4k, 41.9k and 43.0k.

### Latency (microseconds: p50 / p99 / p99.9)

| workload | C | Rust (runtime per thread) | hotpotato `HttpExchange` | hyper (runtime per thread) | JDK (async) |
|---|---|---|---|---|---|
| sequential | 23 / 31 / 35 | 23 / 32 / 39 | 29 / 36 / 55 (busy poll: 7 / 18 / 20) | 29 / 34 / 38 | 114 / 139 / 246 |
| keepalive-16 | 8 / 11 / 18 | 8 / 12 / 26 | 10 / 27 / 55 | 19 / 37 / 46 | 342 / 737 / 1104 |
| keepalive-64 | 45 / 218 / 1677 | 49 / 199 / 1357 | 56 / 191 / 1401 | 86 / 228 / 617 | 1327 / 3257 / 3751 |
| pipelined-10x50 | 13 / 41 / 46 | 12 / 46 / 53 | 21 / 68 / 171 | | |

The C and Rust latencies are from the configurations in the first table; with 1 connection, that means 1 thread.

## Findings

### 1. Where hotpotato stands against native code

* **With 16 and 64 connections**, hotpotato does 80-88% of C's throughput.
  * It uses 20-40% more CPU per request: 3.29 against 2.33 us with 16 connections, 4.30 against 3.58 us with 64.
  * Medians are close (10 against 8 us). Tails are wider: p99 27 against 11 us, p99.9 55 against 18 us.
  * With 64 connections the server's queueing dominates, and hotpotato's p99 and p99.9 are slightly better than C's.
* **Sequentially (1 connection)**, hotpotato reaches 84% of C: 34.5k against 40.8k. It spends 11.8 us of CPU per
  request against 7.7. hyper sits at the same point (34.1k).
* **Pipelining is the biggest gap.**
  * C does 26.7M req/s at 0.12 us per request, and hotpotato does 16.4M at 0.33 us.
  * With 200 requests in flight per connection it is 20.0M against 29.3M (68%).
  * With 16 KB responses the gap closes to 88%, because reading the data costs the same in every language and only
    the per-request overhead differs.
  * This per-request cost is what's left after the 2.1 work. Earlier profiling put it in Netty's channel and
    event-loop layers, not in hotpotato's own code.
* **Thread count matters as much as language in this VM.** C with 4 threads did 622k with 16 connections and 12.0M
  pipelined, both below hotpotato. C only pulls ahead with 8 threads, one per vCPU, which is what hotpotato uses by
  default.

### 2. Rust needs one runtime per thread to match C

The same Rust client, on its two runtime layouts:

| workload | tokio default (4 / 8 threads) | runtime per thread (8 threads) | factor |
|---|---:|---:|---:|
| keepalive-16 | 373k / 279k | 1.82M | 4.9x |
| keepalive-64 | 528k / 452k | 1.09M | 2.1x |
| pipelined-10x50 | 8.8M / 7.9M | 25.0M | 2.8x |
| pipelined-10x200 | 19.8M / 16.1M | 28.8M | 1.5x |
| hyper, keepalive-16 | 291k / 239k | 782k | 2.7x |

* **Why the default runtime is slow:** tokio's work-stealing runtime makes threads take turns at one I/O driver and
  moves tasks between threads. A client sending many small requests pays a cross-thread wake-up per request, so more
  threads make it slower.
* **With one runtime per thread**, the Rust client is the same program as the C one, and runs within 0-6% of it.
  It was ahead on three workloads.
* **httparse versus substring search** made at most 4% difference to Rust, in either direction. For C, picohttpparser was faster than
  its raw-parse mode on everything except sequential.

### 3. Allocation

| client | bytes allocated per request |
|---|---|
| hotpotato `HttpExchange`, pipelining | 1-10 |
| hotpotato `HttpExchange`, one request in flight per connection | about 90-100 |
| hotpotato listeners | 265-365 |
| hotpotato blocking callers | 424-442 |
| JDK HttpClient | 14 KB (30 KB with 16 KB responses) |

* **The 90-100 bytes for `HttpExchange`** come from a buffer view Netty allocates on every socket read when it runs
  without `sun.misc.Unsafe`, which is Netty's default on Java 25. Running with
  `--sun-misc-unsafe-memory-access=allow` removes it; this run didn't use that flag.
* **GC pressure:** `HttpExchange` runs had at most one young collection in 5 s. Listener runs had up to 15 when
  pipelining, where 266 bytes per request at 11M req/s comes to about 3 GB/s of short-lived garbage.

### 4. Chunked responses

| keepalive-16 | plain Content-Length | chunked |
|---|---|---|
| C | 1.78-1.84M req/s | 1.53-1.82M req/s |
| hotpotato `HttpExchange` | 1.39-1.50M req/s, 3.2-3.4 us | run 2: 1.37M req/s, 3.6 us; runs 1 and 3: 1.03M req/s, 4.2-4.4 us |

* **The chunked slowdown is bimodal.** One run was nearly as fast as Content-Length; two lost 30%. CPU per request
  rose with throughput lost, so the extra cost sits in the client.
* **Likely cause:** something in the chunked decoding path, or in how it gets JIT-compiled.
* **Next step:** profile it with JFR. It's the clearest open lead for hotpotato itself.

### 5. Blocking callers and the JDK client

* **hotpotato's blocking callers** do 35-62% of the throughput of its async APIs: 18.6k against 34.5k sequentially,
  513k against 1.45M with 16 connections, and 613k against 983k with 64. Each request pays a thread hand-off and wake-up, at 26 us of CPU
  sequentially. Use listeners or `HttpExchange` for throughput.
* **The JDK client** costs 75-100 us of CPU and 14 KB of garbage per request in every configuration. Its throughput
  stops at about 44k req/s whether 16 or 64 connections are busy, and `sendAsync` is no faster than blocking `send`.

### 6. Variance

* **Native clients** mostly stayed within 0-6% between runs, with a few at 8-12% and C at 16% on chunked responses.
* **hotpotato** varied:
  * 1-7% with one request in flight per connection, apart from chunked responses (12-44%, see finding 4);
  * 14-19% when pipelining 1 KB responses, so those medians are good to about ±10%;
  * 1% when pipelining 16 KB responses;
  * 18% with busy polling.
* **Likely causes** are JIT compilation, GC and thread placement, in a VM where client and server compete for 8
  vCPUs.

## What would close the remaining gap

1. **Per-request CPU when pipelining** (0.33 against 0.12 us): the largest gap, and mostly in Netty's channel and
   event-loop path. Closing it means bypassing parts of that path for the HTTP/1.1 fast path, not more tuning in
   hotpotato's own code.
2. **The chunked path**, from finding 4: up to 30% lost, inconsistently.
3. **Tail latency with 16 connections** (p99 27 against 11 us): worth a look with the per-thread hand-offs in mind.
4. **For blocking callers**, `awaitSpinMicros` exists but collapsed in this VM in earlier measurements. A cheaper
   hand-off would help code that can't go async.

## Caveats

* **The machine:** a Docker Desktop VM on a laptop, not bare-metal Linux, with client and server sharing 8 vCPUs.
  Treat the absolute numbers as relative to each other. Clients that use less CPU leave more for the server, which
  is why CPU per request is reported alongside throughput.
* **The server** is a thread-per-connection Java server, so it is part of what's measured with one request in flight
  per connection.
* **The C and Rust raw clients** are lower bounds, not usable HTTP clients; see "Clients" above.
* **macOS** isn't included; that run was stopped.

## Reproducing

Build an image `hotpotato-bench` from `eclipse-temurin:25` plus `gcc libc6-dev python3 procps util-linux`. Collect
into one directory, `$DIR`:

* `server/` and `harness/`: the compiled `BenchmarkServer` and `ClientBenchmark`.
* `hotpotato.cp`: hotpotato's classpath (its classes plus the Netty jars from `~/.m2`), as absolute paths. That's
  why the Docker command below mounts `~/.m2` at the same path.
* `hpbench`, built inside the image:
  `cc -O3 -pthread src/benchmark/native/c/hpbench.c src/benchmark/native/c/third_party/picohttpparser.c -o hpbench`
* `raw` and `hyper`, built with `cargo build --release` in `src/benchmark/native/rust` (in a `rust:1` container).

Then:

```
docker run --rm --security-opt seccomp=unconfined -v $HOME/.m2/repository:$HOME/.m2/repository:ro -v $DIR:$DIR \
    -v $PWD:$PWD -w $PWD hotpotato-bench python3 src/benchmark/suite.py $DIR --forks 3 --warmup 3 --measure 5 --threads 4,8 \
    --platform "Linux (Docker VM, 8 vCPU, arm64, io_uring)"
python3 src/benchmark/report.py $DIR/suite-results.jsonl
```

`report.py` takes one or more result files; `python3 src/benchmark/report.py
src/benchmark/results/2026-12-linux-docker.jsonl` rebuilds this report's appendix.
`--security-opt seccomp=unconfined` is needed for io_uring inside Docker. To run a subset, use `--workloads` (comma
separated) or `--impls` (a regular expression over client names).

## Appendix: every client on every workload

Medians of 3 runs. "spread" is how far the 3 runs' throughputs varied; "-" means not measured, as allocation is only
measured for JVM clients.

### sequential

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| hotpotato (HttpExchange, busy poll) | 109.3k | 9.50 | 7 | 18 | 20 | 98 | 18% | 3 |
| C + raw parse, 1 thread | 40.8k | 7.71 | 23 | 31 | 35 | - | 3% | 3 |
| Rust tokio + raw parse, 1 thread, runtime per thread | 40.1k | 7.92 | 23 | 32 | 39 | - | 4% | 3 |
| C + picohttpparser, 1 thread | 39.6k | 7.78 | 25 | 31 | 35 | - | 4% | 3 |
| Rust tokio + httparse, 1 thread, runtime per thread | 39.5k | 8.06 | 25 | 32 | 39 | - | 4% | 3 |
| Rust tokio + httparse, 1 thread | 38.4k | 8.14 | 26 | 32 | 35 | - | 6% | 3 |
| Rust tokio + raw parse, 1 thread | 38.4k | 8.24 | 26 | 32 | 35 | - | 1% | 3 |
| hotpotato (listeners) | 34.5k | 11.84 | 29 | 35 | 53 | 363 | 2% | 3 |
| hotpotato (HttpExchange) | 34.4k | 11.92 | 29 | 36 | 55 | 99 | 1% | 3 |
| Rust hyper, 1 thread, runtime per thread | 34.1k | 10.72 | 29 | 34 | 38 | - | 2% | 3 |
| Rust hyper, 1 thread | 33.9k | 10.97 | 30 | 35 | 40 | - | 2% | 3 |
| hotpotato (blocking callers) | 18.6k | 26.23 | 53 | 65 | 97 | 442 | 1% | 3 |
| JDK HttpClient (blocking callers) | 13.4k | 82.27 | 73 | 109 | 189 | 14303 | 3% | 3 |
| JDK HttpClient (async) | 8.8k | 97.39 | 114 | 139 | 246 | 14523 | 1% | 3 |

### keepalive-16

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Rust tokio + httparse, 8 threads, runtime per thread | 1.82M | 2.38 | 8 | 12 | 26 | - | 4% | 3 |
| Rust tokio + raw parse, 8 threads, runtime per thread | 1.82M | 2.36 | 8 | 17 | 24 | - | 6% | 3 |
| C + picohttpparser, 8 threads | 1.81M | 2.33 | 8 | 11 | 18 | - | 3% | 3 |
| C + raw parse, 8 threads | 1.67M | 2.50 | 8 | 22 | 33 | - | 12% | 3 |
| hotpotato (listeners) | 1.45M | 3.29 | 10 | 25 | 53 | 354 | 4% | 3 |
| hotpotato (HttpExchange) | 1.43M | 3.37 | 10 | 27 | 55 | 90 | 7% | 3 |
| Rust hyper, 8 threads, runtime per thread | 782.3k | 8.04 | 19 | 37 | 46 | - | 1% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 632.9k | 4.56 | 22 | 65 | 127 | - | 2% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 622.4k | 4.62 | 22 | 66 | 137 | - | 1% | 3 |
| C + picohttpparser, 4 threads | 621.9k | 4.56 | 22 | 70 | 105 | - | 3% | 3 |
| C + raw parse, 4 threads | 612.1k | 4.64 | 22 | 71 | 120 | - | 4% | 3 |
| hotpotato (blocking callers) | 512.7k | 11.03 | 29 | 71 | 101 | 424 | 2% | 3 |
| Rust hyper, 4 threads, runtime per thread | 428.8k | 7.63 | 32 | 94 | 171 | - | 0% | 3 |
| Rust tokio + httparse, 4 threads | 373.2k | 7.81 | 39 | 108 | 208 | - | 1% | 3 |
| Rust tokio + raw parse, 4 threads | 371.6k | 7.79 | 39 | 109 | 207 | - | 1% | 3 |
| Rust hyper, 4 threads | 290.8k | 12.22 | 51 | 130 | 302 | - | 2% | 3 |
| Rust tokio + httparse, 8 threads | 279.4k | 8.15 | 50 | 142 | 568 | - | 0% | 3 |
| Rust tokio + raw parse, 8 threads | 279.2k | 8.12 | 50 | 142 | 576 | - | 1% | 3 |
| Rust hyper, 8 threads | 239.2k | 12.40 | 57 | 189 | 643 | - | 1% | 3 |
| JDK HttpClient (async) | 44.5k | 80.40 | 342 | 737 | 1104 | 14187 | 3% | 3 |
| JDK HttpClient (blocking callers) | 41.9k | 77.88 | 362 | 755 | 1169 | 14165 | 1% | 3 |

### keepalive-64

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| C + picohttpparser, 8 threads | 1.12M | 3.58 | 45 | 218 | 1677 | - | 6% | 3 |
| C + raw parse, 8 threads | 1.10M | 3.65 | 46 | 228 | 1464 | - | 4% | 3 |
| Rust tokio + raw parse, 8 threads, runtime per thread | 1.09M | 3.70 | 49 | 199 | 1357 | - | 4% | 3 |
| Rust tokio + httparse, 8 threads, runtime per thread | 1.05M | 3.83 | 48 | 227 | 1657 | - | 11% | 3 |
| hotpotato (listeners) | 982.6k | 4.30 | 56 | 196 | 1288 | 356 | 5% | 3 |
| hotpotato (HttpExchange) | 979.6k | 4.31 | 56 | 191 | 1401 | 92 | 1% | 3 |
| C + raw parse, 4 threads | 819.8k | 4.02 | 66 | 167 | 229 | - | 4% | 3 |
| C + picohttpparser, 4 threads | 798.8k | 4.05 | 68 | 179 | 249 | - | 2% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 787.3k | 4.21 | 78 | 136 | 189 | - | 8% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 787.1k | 4.20 | 78 | 134 | 184 | - | 5% | 3 |
| Rust hyper, 8 threads, runtime per thread | 689.1k | 8.03 | 86 | 228 | 617 | - | 4% | 3 |
| hotpotato (blocking callers) | 612.7k | 9.11 | 88 | 367 | 1910 | 436 | 5% | 3 |
| Rust hyper, 4 threads, runtime per thread | 566.5k | 6.59 | 107 | 227 | 295 | - | 2% | 3 |
| Rust tokio + raw parse, 4 threads | 527.5k | 5.68 | 113 | 328 | 576 | - | 1% | 3 |
| Rust tokio + httparse, 4 threads | 522.8k | 5.74 | 114 | 332 | 586 | - | 0% | 3 |
| Rust tokio + httparse, 8 threads | 451.8k | 6.16 | 115 | 501 | 823 | - | 1% | 3 |
| Rust tokio + raw parse, 8 threads | 448.2k | 6.12 | 116 | 499 | 821 | - | 2% | 3 |
| Rust hyper, 8 threads | 391.6k | 10.98 | 148 | 457 | 768 | - | 1% | 3 |
| Rust hyper, 4 threads | 348.0k | 10.42 | 175 | 406 | 743 | - | 1% | 3 |
| JDK HttpClient (async) | 44.6k | 81.74 | 1327 | 3257 | 3751 | 14557 | 1% | 3 |
| JDK HttpClient (blocking callers) | 43.0k | 75.54 | 1350 | 3333 | 3775 | 14482 | 2% | 3 |

### pipelined-10x50

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| C + picohttpparser, 8 threads | 26.71M | 0.12 | 13 | 41 | 46 | - | 2% | 3 |
| Rust tokio + httparse, 8 threads, runtime per thread | 25.00M | 0.14 | 12 | 46 | 53 | - | 3% | 3 |
| Rust tokio + raw parse, 8 threads, runtime per thread | 24.41M | 0.15 | 13 | 46 | 49 | - | 2% | 3 |
| C + raw parse, 8 threads | 22.41M | 0.18 | 12 | 34 | 46 | - | 2% | 3 |
| hotpotato (HttpExchange) | 16.35M | 0.33 | 21 | 68 | 171 | 2 | 14% | 3 |
| C + picohttpparser, 4 threads | 11.99M | 0.20 | 37 | 88 | 117 | - | 3% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 11.57M | 0.23 | 39 | 78 | 102 | - | 6% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 11.25M | 0.24 | 39 | 81 | 109 | - | 1% | 3 |
| hotpotato (listeners) | 11.02M | 0.57 | 35 | 110 | 315 | 266 | 17% | 3 |
| C + raw parse, 4 threads | 10.39M | 0.27 | 40 | 97 | 133 | - | 2% | 3 |
| Rust tokio + raw parse, 4 threads | 8.82M | 0.31 | 48 | 112 | 158 | - | 2% | 3 |
| Rust tokio + httparse, 4 threads | 8.81M | 0.30 | 49 | 112 | 156 | - | 0% | 3 |
| Rust tokio + httparse, 8 threads | 7.94M | 0.30 | 55 | 136 | 445 | - | 0% | 3 |
| Rust tokio + raw parse, 8 threads | 7.84M | 0.31 | 55 | 139 | 481 | - | 1% | 3 |

### pipelined-10x200

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| C + picohttpparser, 8 threads | 29.28M | 0.10 | 51 | 147 | 184 | - | 2% | 3 |
| Rust tokio + httparse, 8 threads, runtime per thread | 28.76M | 0.12 | 50 | 101 | 151 | - | 3% | 3 |
| Rust tokio + raw parse, 8 threads, runtime per thread | 27.70M | 0.13 | 52 | 154 | 163 | - | 1% | 3 |
| C + raw parse, 8 threads | 24.06M | 0.16 | 52 | 161 | 180 | - | 2% | 3 |
| hotpotato (HttpExchange) | 20.02M | 0.28 | 82 | 219 | 317 | 1 | 14% | 3 |
| Rust tokio + httparse, 4 threads | 19.75M | 0.15 | 81 | 249 | 484 | - | 0% | 3 |
| C + picohttpparser, 4 threads | 19.69M | 0.12 | 76 | 206 | 276 | - | 2% | 3 |
| Rust tokio + raw parse, 4 threads | 19.55M | 0.16 | 81 | 240 | 541 | - | 0% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 18.54M | 0.14 | 91 | 199 | 291 | - | 2% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 18.01M | 0.14 | 89 | 215 | 318 | - | 3% | 3 |
| C + raw parse, 4 threads | 16.07M | 0.18 | 86 | 269 | 600 | - | 0% | 3 |
| Rust tokio + httparse, 8 threads | 16.05M | 0.15 | 102 | 305 | 960 | - | 0% | 3 |
| Rust tokio + raw parse, 8 threads | 15.70M | 0.16 | 102 | 321 | 990 | - | 1% | 3 |
| hotpotato (listeners) | 14.11M | 0.45 | 114 | 334 | 601 | 265 | 19% | 3 |

### keepalive-16 (16 KB)

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| C + picohttpparser, 8 threads | 1.35M | 2.80 | 11 | 22 | 30 | - | 5% | 3 |
| Rust tokio + raw parse, 8 threads, runtime per thread | 1.31M | 2.90 | 11 | 25 | 36 | - | 11% | 3 |
| C + raw parse, 8 threads | 1.31M | 2.92 | 11 | 27 | 40 | - | 10% | 3 |
| Rust tokio + httparse, 8 threads, runtime per thread | 1.30M | 2.96 | 11 | 24 | 32 | - | 5% | 3 |
| hotpotato (HttpExchange) | 1.03M | 4.51 | 14 | 34 | 59 | 91 | 7% | 3 |
| hotpotato (listeners) | 1.00M | 4.70 | 14 | 33 | 71 | 355 | 3% | 3 |
| Rust hyper, 8 threads, runtime per thread | 745.1k | 7.31 | 19 | 40 | 54 | - | 2% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 524.2k | 5.29 | 28 | 69 | 102 | - | 5% | 3 |
| C + picohttpparser, 4 threads | 518.6k | 5.23 | 27 | 75 | 107 | - | 3% | 3 |
| C + raw parse, 4 threads | 511.2k | 5.30 | 28 | 76 | 103 | - | 8% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 509.7k | 5.31 | 29 | 70 | 102 | - | 8% | 3 |
| hotpotato (blocking callers) | 449.8k | 11.89 | 33 | 77 | 104 | 424 | 1% | 3 |
| Rust hyper, 4 threads, runtime per thread | 391.2k | 7.84 | 36 | 97 | 175 | - | 2% | 3 |
| Rust tokio + httparse, 4 threads | 370.6k | 7.86 | 38 | 112 | 207 | - | 1% | 3 |
| Rust tokio + raw parse, 4 threads | 369.8k | 7.79 | 39 | 112 | 206 | - | 0% | 3 |
| Rust hyper, 4 threads | 299.4k | 11.76 | 50 | 114 | 297 | - | 1% | 3 |
| Rust tokio + raw parse, 8 threads | 266.8k | 8.49 | 52 | 152 | 591 | - | 1% | 3 |
| Rust tokio + httparse, 8 threads | 266.1k | 8.54 | 52 | 152 | 592 | - | 0% | 3 |
| Rust hyper, 8 threads | 231.0k | 12.57 | 59 | 201 | 656 | - | 0% | 3 |
| JDK HttpClient (async) | 39.2k | 89.08 | 387 | 820 | 1321 | 29835 | 2% | 3 |
| JDK HttpClient (blocking callers) | 38.0k | 78.56 | 395 | 792 | 1008 | 29772 | 1% | 3 |

### pipelined-10x50 (16 KB)

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Rust tokio + raw parse, 8 threads, runtime per thread | 3.08M | 0.92 | 131 | 389 | 659 | - | 1% | 3 |
| Rust tokio + httparse, 8 threads, runtime per thread | 3.06M | 0.92 | 131 | 395 | 757 | - | 2% | 3 |
| C + picohttpparser, 8 threads | 3.04M | 0.91 | 133 | 389 | 757 | - | 3% | 3 |
| C + raw parse, 8 threads | 3.01M | 0.95 | 134 | 394 | 663 | - | 1% | 3 |
| C + picohttpparser, 4 threads | 2.73M | 0.89 | 119 | 681 | 3538 | - | 2% | 3 |
| C + raw parse, 4 threads | 2.71M | 0.92 | 115 | 673 | 3820 | - | 0% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 2.71M | 0.91 | 119 | 1091 | 3146 | - | 1% | 3 |
| Rust tokio + raw parse, 4 threads, runtime per thread | 2.70M | 0.91 | 118 | 705 | 3145 | - | 3% | 3 |
| hotpotato (HttpExchange) | 2.69M | 1.18 | 152 | 464 | 1057 | 10 | 1% | 3 |
| hotpotato (listeners) | 2.60M | 1.29 | 165 | 445 | 1090 | 274 | 1% | 3 |
| Rust tokio + httparse, 4 threads | 2.46M | 1.02 | 123 | 1272 | 2216 | - | 0% | 3 |
| Rust tokio + raw parse, 4 threads | 2.45M | 1.02 | 124 | 1265 | 2175 | - | 1% | 3 |
| Rust tokio + httparse, 8 threads | 2.26M | 0.96 | 156 | 1231 | 3191 | - | 0% | 3 |
| Rust tokio + raw parse, 8 threads | 2.26M | 0.97 | 157 | 1228 | 3177 | - | 0% | 3 |

### keepalive-16 (chunked)

| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Rust tokio + httparse, 8 threads, runtime per thread | 1.80M | 2.42 | 8 | 14 | 25 | - | 2% | 3 |
| C + picohttpparser, 8 threads | 1.78M | 2.40 | 8 | 16 | 22 | - | 16% | 3 |
| hotpotato (HttpExchange) | 1.03M | 4.15 | 11 | 55 | 92 | 91 | 34% | 3 |
| hotpotato (listeners) | 958.8k | 4.52 | 11 | 62 | 98 | 364 | 44% | 3 |
| Rust hyper, 8 threads, runtime per thread | 753.8k | 8.18 | 20 | 40 | 59 | - | 5% | 3 |
| C + picohttpparser, 4 threads | 637.1k | 4.58 | 21 | 69 | 122 | - | 4% | 3 |
| Rust tokio + httparse, 4 threads, runtime per thread | 635.4k | 4.58 | 22 | 65 | 134 | - | 2% | 3 |
| hotpotato (blocking callers) | 468.2k | 11.78 | 30 | 90 | 131 | 432 | 12% | 3 |
| Rust hyper, 4 threads, runtime per thread | 412.8k | 8.14 | 34 | 96 | 173 | - | 2% | 3 |
| Rust tokio + httparse, 4 threads | 371.5k | 7.86 | 39 | 109 | 207 | - | 3% | 3 |
| Rust tokio + httparse, 8 threads | 278.7k | 8.23 | 50 | 143 | 575 | - | 1% | 3 |
| Rust hyper, 4 threads | 255.8k | 14.22 | 59 | 131 | 301 | - | 3% | 3 |
| Rust hyper, 8 threads | 223.4k | 13.72 | 60 | 220 | 648 | - | 1% | 3 |
| JDK HttpClient (async) | 44.3k | 80.84 | 343 | 750 | 1251 | 14684 | 2% | 3 |
| JDK HttpClient (blocking callers) | 41.4k | 76.12 | 366 | 742 | 1013 | 14593 | 1% | 3 |

