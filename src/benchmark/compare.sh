#!/usr/bin/env bash
#
# A/B benchmark: a git ref (default: HEAD) against the working tree.
#
#   src/benchmark/compare.sh [baseline-ref] [forks] [warmup-seconds] [measure-seconds]
#
# Both builds run the same workloads against the same BenchmarkServer process, forks are interleaved (ABAB...) to
# cancel out thermal and background drift, and the summary reports per-scenario medians. Each build uses the
# ClientBenchmark from its own tree; refs that predate it (pre-2.0, Netty 3) use src/benchmark/legacy.
# Scenarios a build doesn't support (burst-oio needs the pre-2.0 OIO transport) are skipped for it.
#
# Environment: SCENARIOS (space separated), JVM_OPTS, PORT, WORK_DIR.
set -euo pipefail

BASE_REF=${1:-HEAD}
FORKS=${2:-5}
WARMUP=${3:-4}
MEASURE=${4:-8}
SCENARIOS=${SCENARIOS:-"burst-pipelined async-pipelined burst-default concurrent sequential"}
JVM_OPTS=${JVM_OPTS:-"-Xms2g -Xmx2g"}
PORT=${PORT:-18080}

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=${WORK_DIR:-$(mktemp -d -t hotpotato-bench)}
BENCH_SRC=$ROOT/src/benchmark/java/com/jasondevj/hotpotato/benchmark
HARNESS_PATH=src/benchmark/java/com/jasondevj/hotpotato/benchmark/ClientBenchmark.java
RESULTS=$WORK/results.jsonl
echo "work dir: $WORK"

build_tree() {
    local tree=$1 out=$2
    # Releases older than 0.9 declare -source 1.6, which current JDKs refuse to compile.
    sed -i.bak -e 's#<source>1.6</source>#<source>8</source>#' -e 's#<target>1.6</target>#<target>8</target>#' \
        "$tree/pom.xml"
    (cd "$tree" && mvn -q -B compile dependency:build-classpath -Dmdep.outputFile="$out/deps.txt" >/dev/null)
    mkdir -p "$out/harness"
    cp -R "$tree/target/classes" "$out/classes"
    local harness="$tree/$HARNESS_PATH"
    if grep -q "org.jboss.netty" "$out/deps.txt" || [[ ! -f $harness ]]; then
        harness="$ROOT/src/benchmark/legacy/ClientBenchmark.java"
    fi
    javac --release 25 -nowarn -d "$out/harness" -cp "$out/classes:$(cat "$out/deps.txt")" "$harness"
}

echo "building baseline ($BASE_REF)..."
mkdir -p "$WORK/baseline-src" "$WORK/baseline" "$WORK/current" "$WORK/server"
git -C "$ROOT" archive "$BASE_REF" | tar -x -C "$WORK/baseline-src"
build_tree "$WORK/baseline-src" "$WORK/baseline"

echo "building working tree..."
rsync -a --exclude target --exclude .git "$ROOT/" "$WORK/current-src/"
build_tree "$WORK/current-src" "$WORK/current"

javac --release 25 -d "$WORK/server" "$BENCH_SRC/BenchmarkServer.java"
java -Xms1g -Xmx1g -cp "$WORK/server" com.jasondevj.hotpotato.benchmark.BenchmarkServer "$PORT" 1024 \
     > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT
sleep 1

run_fork() {
    local label=$1 scenario=$2
    # Builds from before the move to com.jasondevj are driven by the legacy harness, still in the old package.
    local main=com.jasondevj.hotpotato.benchmark.ClientBenchmark
    if [[ ! -f $WORK/$label/harness/com/jasondevj/hotpotato/benchmark/ClientBenchmark.class ]]; then
        main=com.biasedbit.hotpotato.benchmark.ClientBenchmark
    fi
    # shellcheck disable=SC2086
    java $JVM_OPTS -cp "$WORK/$label/harness:$WORK/$label/classes:$(cat "$WORK/$label/deps.txt")" \
         "$main" "$label" "$scenario" 127.0.0.1 "$PORT" \
         "$WARMUP" "$MEASURE" 2>/dev/null | sed -n 's/^RESULT //p' >> "$RESULTS"
}

for fork in $(seq 1 "$FORKS"); do
    for scenario in $SCENARIOS; do
        if (( fork % 2 )); then order="baseline current"; else order="current baseline"; fi
        for label in $order; do
            echo "fork $fork/$FORKS  $scenario  $label"
            run_fork "$label" "$scenario"
        done
    done
done

python3 - "$RESULTS" <<'EOF'
import json, statistics, sys
rows = [json.loads(line) for line in open(sys.argv[1]) if line.strip()]
metrics = [("throughput", "req/s", True), ("cpuUsPerReq", "cpu us/req", False),
           ("allocBytesPerReq", "alloc B/req", False), ("gcMs", "gc ms", False),
           ("p50us", "p50 us", False), ("p99us", "p99 us", False), ("p999us", "p99.9 us", False)]
scenarios = list(dict.fromkeys(r["scenario"] for r in rows))
for scenario in scenarios:
    print(f"\n== {scenario}")
    print(f"  {'metric':<12} {'baseline':>14} {'current':>14} {'change':>9}")
    for key, name, higher_is_better in metrics:
        def med(label):
            values = [r[key] for r in rows if r["scenario"] == scenario and r["label"] == label]
            return statistics.median(values) if values else float("nan")
        b, c = med("baseline"), med("current")
        change = (c - b) / b * 100 if b else float("nan")
        print(f"  {name:<12} {b:>14,.1f} {c:>14,.1f} {change:>+8.1f}%")
    failures = {l: sum(r["failures"] for r in rows if r["scenario"] == scenario and r["label"] == l)
                for l in ("baseline", "current")}
    print(f"  {'failures':<12} {failures['baseline']:>14} {failures['current']:>14}")
EOF
echo
echo "raw results: $RESULTS"
