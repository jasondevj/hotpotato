#!/usr/bin/env bash
#
# hotpotato vs native clients (C, Rust/tokio, Rust/hyper) and the JDK's java.net.http client, on the same three
# closed-loop workloads against the same BenchmarkServer. The C and tokio clients run twice: with a raw parse (substring
# search for the end of headers and Content-Length, nothing else) and with a real parser (picohttpparser / httparse)
# framing bodies like a full HTTP/1.1 client:
#
#   sequential       1 connection, 1 request in flight
#   keepalive-16     16 connections, 1 request in flight each (16 callers)
#   pipelined-10x50  10 connections, 50 requests in flight each (hotpotato: 500-512 in flight, pipelining on)
#
# hotpotato runs each workload twice: as blocking callers / a submitting thread, and "listeners", where each response's
# listener issues the next request on the I/O thread, the way the native clients' loops work.
#
#   compare-native.sh <out-dir> [forks] [warmup-s] [measure-s]
#
# Expects these to already be built (missing ones are skipped):
#   $OUT/hpbench                       C client         (cc -O3 -pthread src/benchmark/native/c/hpbench.c
#                                                         src/benchmark/native/c/third_party/picohttpparser/picohttpparser.c)
#   $OUT/raw, $OUT/hyper               Rust clients     (cargo build --release in src/benchmark/native/rust)
#   $OUT/server, $OUT/harness + $OUT/hotpotato.cp   BenchmarkServer, ClientBenchmark and hotpotato's classpath
set -uo pipefail

OUT=$1
FORKS=${2:-3}
WARMUP=${3:-3}
MEASURE=${4:-6}
PORT=${PORT:-18090}
# Native clients run once per thread count (capped at the connection count) so each gets its best configuration.
NATIVE_THREADS=${NATIVE_THREADS:-"4 8 16"}
TRANSPORTS=${TRANSPORTS:-AUTO}
RESULTS=$OUT/native-results.jsonl
: > "$RESULTS"

java -Xms1g -Xmx1g -cp "$OUT/server" com.jasondevj.hotpotato.benchmark.BenchmarkServer "$PORT" 1024 \
     > "$OUT/server.log" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT
sleep 1

native() { # binary label scenario connections depth [raw|full]
    local binary=$1 label=$2 scenario=$3 connections=$4 depth=$5 parser=${6:-raw} seen="" threads
    [[ -x $binary ]] || return 0
    for requested in $NATIVE_THREADS; do
        threads=$(( connections < requested ? connections : requested ))
        [[ " $seen " == *" $threads "* ]] && continue
        seen="$seen $threads"
        timeout 120 "$binary" "$label, $threads threads" "$scenario" 127.0.0.1 "$PORT" "$connections" "$depth" \
            "$threads" "$WARMUP" "$MEASURE" "$parser" 2>/dev/null | sed -n 's/^RESULT //p' >> "$RESULTS"
    done
}

harness() { # label scenario reported-as [jvm args]
    local label=$1 scenario=$2 reported=$3
    shift 3
    timeout 120 java -Xms2g -Xmx2g "$@" -cp "$OUT/harness:$(cat "$OUT/hotpotato.cp")" \
        com.jasondevj.hotpotato.benchmark.ClientBenchmark "$label" "$scenario" 127.0.0.1 "$PORT" \
        "$WARMUP" "$MEASURE" 2>/dev/null | sed -n 's/^RESULT //p' | sed "s/\"scenario\":\"$scenario\"/\"scenario\":\"$reported\"/" \
        >> "$RESULTS"
}

for fork in $(seq 1 "$FORKS"); do
    echo "fork $fork/$FORKS"
    native "$OUT/hpbench" "C, raw parse" sequential 1 1
    native "$OUT/hpbench" "C + picohttpparser" sequential 1 1 full
    native "$OUT/raw" "Rust tokio, raw parse" sequential 1 1
    native "$OUT/raw" "Rust tokio + httparse" sequential 1 1 full
    native "$OUT/hyper" "Rust hyper" sequential 1 1
    harness "JDK HttpClient" jdk-sequential sequential
    for transport in $TRANSPORTS; do
        harness "hotpotato $transport (blocking)" sequential sequential -Dhotpotato.transport="$transport"
        harness "hotpotato $transport (listeners)" chained-sequential sequential -Dhotpotato.transport="$transport"
    done

    native "$OUT/hpbench" "C, raw parse" keepalive-16 16 1
    native "$OUT/hpbench" "C + picohttpparser" keepalive-16 16 1 full
    native "$OUT/raw" "Rust tokio, raw parse" keepalive-16 16 1
    native "$OUT/raw" "Rust tokio + httparse" keepalive-16 16 1 full
    native "$OUT/hyper" "Rust hyper" keepalive-16 16 1
    harness "JDK HttpClient" jdk-keepalive-16 keepalive-16
    for transport in $TRANSPORTS; do
        harness "hotpotato $transport (blocking)" keepalive-16 keepalive-16 -Dhotpotato.transport="$transport"
        harness "hotpotato $transport (listeners)" chained-keepalive-16 keepalive-16 -Dhotpotato.transport="$transport"
    done

    native "$OUT/hpbench" "C, raw parse" pipelined-10x50 10 50
    native "$OUT/hpbench" "C + picohttpparser" pipelined-10x50 10 50 full
    native "$OUT/raw" "Rust tokio, raw parse" pipelined-10x50 10 50
    native "$OUT/raw" "Rust tokio + httparse" pipelined-10x50 10 50 full
    for transport in $TRANSPORTS; do
        harness "hotpotato $transport (submitter)" async-pipelined pipelined-10x50 -Dhotpotato.transport="$transport"
        harness "hotpotato $transport (listeners)" chained-pipelined pipelined-10x50 -Dhotpotato.transport="$transport"
    done
done

if ! command -v python3 >/dev/null; then
    echo "python3 not found: raw results are in $RESULTS"
    exit 0
fi

python3 - "$RESULTS" <<'EOF'
import json, statistics, sys
rows = [json.loads(line) for line in open(sys.argv[1]) if line.strip()]
for scenario in dict.fromkeys(r["scenario"] for r in rows):
    print(f"\n== {scenario}")
    print(f"  {'client':<22} {'req/s':>12} {'cpu us/req':>11} {'p50 us':>8} {'p99 us':>8} {'failures':>9}")
    labels = list(dict.fromkeys(r["label"] for r in rows if r["scenario"] == scenario))
    medians = []
    for label in labels:
        runs = [r for r in rows if r["scenario"] == scenario and r["label"] == label]
        med = lambda key: statistics.median(r[key] for r in runs)
        medians.append((med("throughput"), label, med("cpuUsPerReq"), med("p50us"), med("p99us"),
                        sum(r["failures"] for r in runs)))
    for throughput, label, cpu, p50, p99, failures in sorted(medians, reverse=True):
        print(f"  {label:<22} {throughput:>12,.0f} {cpu:>11.2f} {p50:>8.0f} {p99:>8.0f} {failures:>9}")
EOF
