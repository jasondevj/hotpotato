#!/usr/bin/env python3
"""
Markdown tables from suite.py results, per platform: the fastest client of each language, the HTTP client libraries
side by side, then every client's medians per workload.

    report.py results.jsonl [more.jsonl ...] > tables.md
"""

import json
import statistics
import sys
from collections import OrderedDict, defaultdict

LANGUAGES = [("C", "C"), ("Rust", "Rust"), ("Java", "Java (hotpotato)")]
LIBRARIES = [("hotpotato", "hotpotato"), ("Rust hyper", "Rust hyper"), ("JDK HttpClient", "JDK HttpClient")]


def rate(value):
    if value >= 1e6:
        return f"{value / 1e6:.2f}M"
    if value >= 1e3:
        return f"{value / 1e3:.1f}k"
    return f"{value:.0f}"


def load(paths):
    rows = []
    for path in paths:
        with open(path) as f:
            rows.extend(json.loads(line) for line in f if line.strip())
    return rows


def summarize(runs):
    good = [r for r in runs if not r.get("hung") and "throughput" in r]
    if not good:
        return None
    med = lambda key: statistics.median(r[key] for r in good)
    throughputs = [r["throughput"] for r in good]
    return {
        "throughput": med("throughput"),
        "cpu": med("cpuUsPerReq"),
        "p50": med("p50us"),
        "p99": med("p99us"),
        "p999": med("p999us"),
        "alloc": med("allocBytesPerReq"),
        "spread": (max(throughputs) - min(throughputs)) / statistics.median(throughputs) * 100,
        "runs": len(good),
        "hung": sum(1 for r in runs if r.get("hung")),
        "failures": sum(r.get("failures", 0) for r in good),
        "family": good[0]["family"],
    }


def comparable(impl):
    # Busy polling trades a whole core for latency; no other client here does it.
    return "busy poll" not in impl


def best(stats, accept):
    candidates = [(impl, s) for impl, s in stats.items() if accept(impl, s) and comparable(impl)]
    return max(candidates, key=lambda kv: kv[1]["throughput"]) if candidates else (None, None)


def cell(s):
    return f"{rate(s['throughput'])} · {s['cpu']:.2f} us" if s else "n/a"


def ratio(a, b):
    return f"{a['throughput'] / b['throughput'] * 100:.0f}%" if a and b else "n/a"


def summary(workloads, title, groups, accept, ratios):
    out = [f"### {title}\n",
           "| workload | " + " | ".join(name for _, name in groups) + " | " + " | ".join(r[0] for r in ratios) + " |",
           "|---|" + "---:|" * (len(groups) + len(ratios))]
    winners = []
    for workload, impls in workloads.items():
        stats = {impl: s for impl, s in ((i, summarize(r)) for i, r in impls.items()) if s}
        picked = {key: best(stats, lambda impl, s, key=key: accept(key, impl, s)) for key, _ in groups}
        cells = [cell(picked[key][1]) for key, _ in groups]
        cells += [ratio(picked[a][1], picked[b][1]) for _, a, b in ratios]
        out.append(f"| {workload} | " + " | ".join(cells) + " |")
        winners.append((workload, [picked[key][0] for key, _ in groups]))
    out.append("\nMedian requests/s · client CPU time per request. Fastest configuration in each column:\n")
    for workload, names in winners:
        out.append(f"* {workload}: " + "; ".join(n for n in names if n))
    out.append("")
    return out


def main():
    rows = load(sys.argv[1:])
    by_platform = OrderedDict()
    for r in rows:
        by_platform.setdefault(r["platform"], OrderedDict()).setdefault(r["workload"], defaultdict(list))[
            r["impl"]].append(r)

    out = []
    for platform, workloads in by_platform.items():
        out.append(f"## {platform}\n")
        languages = [(k, n) for k, n in LANGUAGES if any(r["family"] == k and r["platform"] == platform for r in rows)]
        out += summary(workloads, "Fastest client per language", languages,
                       lambda key, impl, s: s["family"] == key,
                       [("Java vs C", "Java", "C")] + ([("Java vs Rust", "Java", "Rust")]
                                                       if any(k == "Rust" for k, _ in languages) else []))
        libraries = [(k, n) for k, n in LIBRARIES if any(r["impl"].startswith(k) and r["platform"] == platform
                                                          for r in rows)]
        out += summary(workloads, "HTTP client libraries", libraries,
                       lambda key, impl, s: impl.startswith(key),
                       [(f"hotpotato vs {n}", "hotpotato", k) for k, n in libraries if k != "hotpotato"])

        for workload, impls in workloads.items():
            out.append(f"### {workload}\n")
            out.append("| client | req/s | CPU us/req | p50 us | p99 us | p99.9 us | alloc B/req | spread | runs |")
            out.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
            stats = [(impl, summarize(runs)) for impl, runs in impls.items()]
            for impl, s in sorted([(i, s) for i, s in stats if s], key=lambda x: -x[1]["throughput"]):
                alloc = f"{s['alloc']:.0f}" if s["family"] in ("Java", "JDK") else "-"
                notes = (f" ({s['failures']} failed)" if s["failures"] else "") + \
                        (f" ({s['hung']} hung)" if s["hung"] else "")
                out.append(f"| {impl}{notes} | {rate(s['throughput'])} | {s['cpu']:.2f} | {s['p50']:.0f} | "
                           f"{s['p99']:.0f} | {s['p999']:.0f} | {alloc} | {s['spread']:.0f}% | {s['runs']} |")
            for impl, s in stats:
                if not s:
                    out.append(f"| {impl} (no result) | | | | | | | | |")
            out.append("")
    print("\n".join(out))


if __name__ == "__main__":
    main()
