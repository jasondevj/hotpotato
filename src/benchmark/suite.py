#!/usr/bin/env python3
"""
Cross-language client benchmark: hotpotato (listeners, HttpExchange, blocking callers), the JDK's java.net.http
client, hand-written C (epoll/kqueue: raw parse and picohttpparser) and Rust (tokio: raw parse and httparse; hyper),
all against the same BenchmarkServer, over a matrix of workloads.

    suite.py <dir> [--forks 3] [--warmup 3] [--measure 5] [--threads 4,8] [--platform NAME] [--workloads a,b]
             [--impls REGEX] [--out FILE]

<dir> holds what the clients need, missing ones are skipped:
    server/            BenchmarkServer classes
    harness/           ClientBenchmark classes, with hotpotato.cp (one line: hotpotato's classpath)
    hpbench            C client      (cc -O3 -pthread native/c/hpbench.c native/c/third_party/picohttpparser.c)
    raw, hyper         Rust clients  (cargo build --release in native/rust)

Every run is one process measured for <measure> seconds after <warmup>; runs of a workload are interleaved across
forks, in alternating order, to spread drift evenly. Results are appended to <dir>/suite-results.jsonl (or --out), one
RESULT line per run with "workload", "impl", "family" and "platform" added; report.py turns them into markdown.
"""

import argparse
import json
import os
import platform as host_platform
import re
import shutil
import subprocess
import sys
import time

WORKLOADS = [
    # name, body mode, connections, depth
    ("sequential", "1k", 1, 1),
    ("keepalive-16", "1k", 16, 1),
    ("keepalive-64", "1k", 64, 1),
    ("pipelined-10x50", "1k", 10, 50),
    ("pipelined-10x200", "1k", 10, 200),
    ("keepalive-16 (16 KB)", "16k", 16, 1),
    ("pipelined-10x50 (16 KB)", "16k", 10, 50),
    ("keepalive-16 (chunked)", "chunked", 16, 1),
]

BODIES = {"1k": (1024, False), "16k": (16384, False), "chunked": (1024, True)}


def java_runs(connections, depth, workload):
    """(impl, family, harness scenario, extra JVM flags) for the Java clients that can run the workload."""
    if depth > 1:
        flags = [f"-Dhotpotato.pipelineDepth={depth}"]
        return [("hotpotato (listeners)", "Java", "chained-pipelined", flags),
                ("hotpotato (HttpExchange)", "Java", "exchange-pipelined", flags)]
    if connections == 1:
        return [("hotpotato (listeners)", "Java", "chained-sequential", []),
                ("hotpotato (HttpExchange)", "Java", "exchange-sequential", []),
                ("hotpotato (HttpExchange, busy poll)", "Java", "exchange-sequential",
                 ["-Dhotpotato.busyPollIo=true", "-Dhotpotato.ioThreads=1"]),
                ("hotpotato (blocking callers)", "Java", "sequential", []),
                ("JDK HttpClient (async)", "JDK", "jdk-async-sequential", []),
                ("JDK HttpClient (blocking callers)", "JDK", "jdk-sequential", [])]
    n = connections
    return [("hotpotato (listeners)", "Java", f"chained-keepalive-{n}", []),
            ("hotpotato (HttpExchange)", "Java", f"exchange-keepalive-{n}", []),
            ("hotpotato (blocking callers)", "Java", f"keepalive-{n}", []),
            ("JDK HttpClient (async)", "JDK", f"jdk-async-keepalive-{n}", []),
            ("JDK HttpClient (blocking callers)", "JDK", f"jdk-keepalive-{n}", [])]


def native_runs(d, connections, depth, body, threads):
    """(impl, family, binary, trailing arguments, thread count) for the native clients that can run the workload."""
    counts = sorted({min(t, connections) for t in threads})
    chunked = BODIES[body][1]
    tokio = [("shared", ""), ("per-thread", ", runtime per thread")]
    runs = []
    for binary, name, family, modes, layouts in (
            ("hpbench", "C", "C", [("raw", "raw parse"), ("full", "picohttpparser")], [(None, "")]),
            ("raw", "Rust tokio", "Rust", [("raw", "raw parse"), ("full", "httparse")], tokio),
            ("hyper", "Rust hyper", "Rust", [("full", None)], tokio)):
        path = os.path.join(d, binary)
        if not os.access(path, os.X_OK):
            continue
        if binary == "hyper" and depth > 1:
            continue
        for mode, parser in modes:
            if chunked and mode == "raw":
                # The raw parsers only find Content-Length.
                continue
            for layout, suffix in layouts:
                for t in counts:
                    label = f"{name} + {parser}" if parser else name
                    tail = [mode] + ([layout] if layout else [])
                    runs.append((f"{label}, {t} thread{'s' if t > 1 else ''}{suffix}", family, path, tail, t))
    return runs


def start_servers(d, base_port):
    servers, ports = [], {}
    for i, (body, (size, chunked)) in enumerate(BODIES.items()):
        port = base_port + i
        args = ["java", "-Xms1g", "-Xmx1g", "-cp", os.path.join(d, "server"),
                "com.jasondevj.hotpotato.benchmark.BenchmarkServer", str(port), str(size)]
        if chunked:
            args.append("chunked")
        servers.append(subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
        ports[body] = port
    time.sleep(1.5)
    return servers, ports


def run(argv, timeout, dump_dir, name):
    proc = subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    try:
        out, _ = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        if argv[0] == "java" and shutil.which("jcmd"):
            dump = os.path.join(dump_dir, f"hang-{int(time.time())}.txt")
            with open(dump, "w") as f:
                subprocess.run(["jcmd", str(proc.pid), "Thread.print"], stdout=f, stderr=subprocess.STDOUT)
            print(f"  HUNG: {name} (thread dump: {dump})", flush=True)
        else:
            print(f"  HUNG: {name}", flush=True)
        proc.kill()
        proc.communicate()
        return None
    for line in out.splitlines():
        if line.startswith("RESULT "):
            return json.loads(line[len("RESULT "):])
    print(f"  NO RESULT: {name}", flush=True)
    return None


def main():
    p = argparse.ArgumentParser()
    p.add_argument("dir")
    p.add_argument("--forks", type=int, default=3)
    p.add_argument("--warmup", type=int, default=3)
    p.add_argument("--measure", type=int, default=5)
    p.add_argument("--threads", default="4,8")
    p.add_argument("--platform", default=f"{host_platform.system()} {host_platform.machine()}")
    p.add_argument("--port", type=int, default=18100)
    p.add_argument("--workloads", default=None)
    p.add_argument("--impls", default=None, help="only clients whose name matches this regular expression")
    p.add_argument("--out", default="suite-results.jsonl")
    a = p.parse_args()

    d = os.path.abspath(a.dir)
    threads = [int(t) for t in a.threads.split(",")]
    selected = [w for w in WORKLOADS if (a.workloads is None) or (w[0] in a.workloads.split(","))]
    have_java = os.path.isdir(os.path.join(d, "harness"))
    classpath = open(os.path.join(d, "hotpotato.cp")).read().strip() if have_java else None
    results = os.path.join(d, a.out)
    wanted = re.compile(a.impls) if a.impls else None
    timeout = a.warmup + a.measure + 60

    servers, ports = start_servers(d, a.port)
    try:
        for fork in range(1, a.forks + 1):
            for name, body, connections, depth in selected:
                port = ports[body]
                runs = []
                for impl, family, path, tail, t in native_runs(d, connections, depth, body, threads):
                    argv = [path, impl, name, "127.0.0.1", str(port), str(connections), str(depth), str(t),
                            str(a.warmup), str(a.measure)] + tail
                    runs.append((impl, family, argv))
                if have_java:
                    for impl, family, scenario, flags in java_runs(connections, depth, name):
                        argv = (["java", "-Xms2g", "-Xmx2g"] + flags +
                                ["-cp", os.path.join(d, "harness") + os.pathsep + classpath,
                                 "com.jasondevj.hotpotato.benchmark.ClientBenchmark", impl, scenario, "127.0.0.1",
                                 str(port), str(a.warmup), str(a.measure)])
                        runs.append((impl, family, argv))
                if wanted:
                    runs = [r for r in runs if wanted.search(r[0])]
                if fork % 2 == 0:
                    runs.reverse()
                for impl, family, argv in runs:
                    print(f"fork {fork}/{a.forks}  {name:<24} {impl}", flush=True)
                    result = run(argv, timeout, d, f"{name} / {impl}")
                    if result is None:
                        result = {"label": impl, "hung": True}
                    result.update({"workload": name, "impl": impl, "family": family, "platform": a.platform,
                                   "fork": fork, "connections": connections, "depth": depth, "body": body})
                    with open(results, "a") as f:
                        f.write(json.dumps(result) + "\n")
    finally:
        for s in servers:
            s.terminate()
    print(f"results: {results}")


if __name__ == "__main__":
    sys.exit(main())
