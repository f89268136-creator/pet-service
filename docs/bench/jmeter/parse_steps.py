#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""解析 JMeter JTL（CSV），按阶梯输出稳态吞吐与分位时延。"""
import sys
from collections import defaultdict


def pct(xs, p):
    if not xs:
        return 0.0
    xs = sorted(xs)
    k = max(0, min(len(xs) - 1, int(round((p / 100.0) * (len(xs) - 1)))))
    return xs[k]


def load(path):
    rows = []
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        header = f.readline().strip().split(",")
        idx = {k: i for i, k in enumerate(header)}
        for line in f:
            parts = line.rstrip("\n").split(",")
            if len(parts) < len(header):
                continue
            try:
                ts = int(parts[idx["timeStamp"]])
                el = int(parts[idx["elapsed"]])
            except ValueError:
                continue
            rows.append((ts, el, parts[idx["success"]] == "true",
                         parts[idx["responseCode"]]))
    return rows


def summarize(rows, warm_ms=15000):
    if not rows:
        return None
    t0 = min(r[0] for r in rows)
    t1 = max(r[0] + r[1] for r in rows)
    start = t0 + warm_ms
    win = [r for r in rows if r[0] >= start]
    if not win:
        win = rows
        start = t0
    span = max(1.0, (t1 - start) / 1000.0)
    lat = [r[1] for r in win]
    err = sum(1 for r in win if not r[2])
    return {
        "n": len(win),
        "qps": len(win) / span,
        "avg": sum(lat) / len(lat),
        "p50": pct(lat, 50), "p90": pct(lat, 90),
        "p95": pct(lat, 95), "p99": pct(lat, 99),
        "max": max(lat),
        "err": err, "errrate": 100.0 * err / len(win),
        "span": span,
    }


def main():
    pairs = []
    for a in sys.argv[1:]:
        path, threads = a.rsplit(":", 1)
        pairs.append((path, int(threads)))

    out = ["| 并发线程 | 稳态 QPS | P50 | P90 | P95 | P99 | 错误率 |",
           "| --- | --- | --- | --- | --- | --- | --- |"]
    prev = None
    print("%6s %9s %8s %8s %8s %8s %8s" % ("线程", "QPS", "P50", "P95", "P99", "错误%", "增幅"))
    for path, threads in pairs:
        s = summarize(load(path))
        if not s:
            print("%6d  <无数据>" % threads)
            continue
        gain = "" if prev is None else "%+.0f%%" % (100.0 * (s["qps"] / prev - 1))
        print("%6d %9.0f %8.1f %8.1f %8.1f %8.1f %8.2f %8s"
              % (threads, s["qps"], s["p50"], s["p90"], s["p95"], s["p99"],
                 s["errrate"], gain))
        out.append("| %d | **%.0f** | %.1f | %.1f | %.1f | %.1f | %.2f%% |"
                   % (threads, s["qps"], s["p50"], s["p90"], s["p95"], s["p99"], s["errrate"]))
        prev = s["qps"]

    print()
    print("\n".join(out))


if __name__ == "__main__":
    main()
