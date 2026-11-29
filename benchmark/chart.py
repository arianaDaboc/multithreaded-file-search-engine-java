#!/usr/bin/env python3
"""Draws docs/benchmark.svg from the JMH results (median per thread count) and the grep/ripgrep runs.

Usage: chart.py RESULTS_DIR OUTPUT_SVG
RESULTS_DIR holds jmh.json (from the JMH run) and compare.json (from compare.py).
Throughput is the size of the text the tools actually search (regular files outside .git, minus binary files,
which all three tools skip after their first block) divided by the median search time.
"""
import json
import os
import statistics
import sys
from html import escape

W, H = 960, 440
PANEL_W, PANEL_H = 360, 270
LEFT, TOP, GAP = 84, 96, 104
TITLES = {"literal": "Literal: EXPORT_SYMBOL_GPL", "regex": "Regex: \\b[a-z_]+_lock_irq(save)?\\("}


def corpus_bytes(root):
    total = files = 0
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d != ".git"]
        for name in filenames:
            path = os.path.join(dirpath, name)
            if os.path.isfile(path) and not os.path.islink(path):
                with open(path, "rb") as f:
                    if b"\0" in f.read(8192):  # same binary test as the engine
                        continue
                total += os.path.getsize(path)
                files += 1
    return total, files


def jmh_medians(jmh):
    """{query: {threads: median seconds}} from the raw single-shot samples."""
    out = {}
    for b in jmh:
        p = b["params"]
        samples = [s for fork in b["primaryMetric"]["rawData"] for s in fork]  # milliseconds
        out.setdefault(p["query"], {})[int(p["threads"])] = statistics.median(samples) / 1000.0
    return out


def nice_max(v):
    for step in (100, 200, 250, 500, 1000, 2000, 2500, 5000):
        if v <= step * 5:
            return step * ((int(v / step)) + 1), step
    return v * 1.1, v / 5


def main():
    results_dir, output = sys.argv[1], sys.argv[2]
    jmh = json.load(open(os.path.join(results_dir, "jmh.json")))
    compare = json.load(open(os.path.join(results_dir, "compare.json")))
    corpus = compare["corpus"]
    size, files = corpus_bytes(corpus)
    mb = size / 1e6
    medians = jmh_medians(jmh)
    ref = {}
    for r in compare["results"]:
        if r["tool"].startswith("grep"):
            ref.setdefault(r["query"], {})["grep -r, 1 thread"] = mb / r["median_s"]
        elif r["tool"].startswith("ripgrep") and "1 thread" not in r["tool"]:
            ref.setdefault(r["query"], {})[f"ripgrep, {compare['threads']} threads"] = mb / r["median_s"]

    # One shared y scale so the two panels compare directly; ripgrep may exceed it and is then
    # noted at the top edge instead of flattening the engine's curve.
    engine_max = max(mb / t for q in medians.values() for t in q.values())
    grep_max = max(v for q in ref.values() for k, v in q.items() if k.startswith("grep"))
    y_max, y_step = nice_max(max(engine_max, grep_max) * 1.08)

    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}" '
             f'font-family="-apple-system, Segoe UI, Helvetica, Arial, sans-serif" role="img" '
             f'aria-labelledby="t d">',
             "<style>",
             ".bg{fill:#ffffff}.t1{fill:#191919}.t2{fill:#666666}.grid{stroke:#e6e6e6}.axis{stroke:#bdbdbd}"
             ".s1{stroke:#257de0}.f1{fill:#257de0}.ring{stroke:#ffffff}.ref{stroke:#8a8a8a}",
             "@media (prefers-color-scheme: dark){.bg{fill:#191919}.t1{fill:#efefef}.t2{fill:#9c9c9c}"
             ".grid{stroke:#2e2e2e}.axis{stroke:#4a4a4a}.s1{stroke:#338ced}.f1{fill:#338ced}"
             ".ring{stroke:#191919}.ref{stroke:#7a7a7a}}",
             "</style>",
             f'<title id="t">Search throughput by worker threads</title>',
             f'<desc id="d">Median throughput in MB/s of the Java engine at 1 to 16 threads on the Linux kernel '
             f'source, with GNU grep and ripgrep as reference lines.</desc>',
             f'<rect class="bg" width="{W}" height="{H}" rx="8"/>',
             f'<text class="t1" x="{LEFT - 60}" y="34" font-size="18" font-weight="600">'
             f'Search throughput vs. worker threads</text>',
             f'<text class="t2" x="{LEFT - 60}" y="56" font-size="13">'
             f'Linux 6.8 source: {files:,} text files, {mb / 1000:.2f} GB · '
             f'{compare["cpus"]} CPUs · median of 10 JMH single-shot runs after 5 warm-ups · warm page cache</text>']

    for i, query in enumerate(("literal", "regex")):
        x0 = LEFT + i * (PANEL_W + GAP)
        y0 = TOP
        threads = sorted(medians[query])
        xs = {t: x0 + PANEL_W * k / (len(threads) - 1) for k, t in enumerate(threads)}
        ypos = lambda v: y0 + PANEL_H - PANEL_H * min(v, y_max) / y_max
        parts.append(f'<text class="t1" x="{x0}" y="{y0 - 16}" font-size="14" font-weight="600">'
                     f'{escape(TITLES[query])}</text>')
        v = 0
        while v <= y_max + 1e-9:
            y = ypos(v)
            parts.append(f'<line class="grid" x1="{x0}" x2="{x0 + PANEL_W}" y1="{y:.1f}" y2="{y:.1f}" stroke-width="1"/>')
            parts.append(f'<text class="t2" x="{x0 - 8}" y="{y + 4:.1f}" font-size="12" text-anchor="end">{int(v):,}</text>')
            v += y_step
        parts.append(f'<line class="axis" x1="{x0}" x2="{x0 + PANEL_W}" y1="{ypos(0):.1f}" y2="{ypos(0):.1f}" stroke-width="1"/>')
        for t in threads:
            parts.append(f'<text class="t2" x="{xs[t]:.1f}" y="{y0 + PANEL_H + 20}" font-size="12" text-anchor="middle">{t}</text>')
        parts.append(f'<text class="t2" x="{x0 + PANEL_W / 2}" y="{y0 + PANEL_H + 42}" font-size="12" '
                     f'text-anchor="middle">worker threads</text>')
        if i == 0:
            parts.append(f'<text class="t2" font-size="12" text-anchor="middle" '
                         f'transform="translate({x0 - 58},{y0 + PANEL_H / 2}) rotate(-90)">MB/s (higher is better)</text>')

        # Reference lines: dashed, gray, labelled directly.
        for name, value in sorted(ref.get(query, {}).items(), key=lambda kv: kv[1]):
            if value > y_max:
                parts.append(f'<text class="t2" x="{x0 + PANEL_W}" y="{y0 - 2}" font-size="12" text-anchor="end">'
                             f'{escape(name)}: {value:,.0f} MB/s (off scale) ↑</text>')
                continue
            y = ypos(value)
            parts.append(f'<line class="ref" x1="{x0}" x2="{x0 + PANEL_W}" y1="{y:.1f}" y2="{y:.1f}" '
                         f'stroke-width="1.5" stroke-dasharray="5 4"/>')
            parts.append(f'<text class="t2" x="{x0 + 6}" y="{y - 6:.1f}" font-size="12">'
                         f'{escape(name)}: {value:,.0f} MB/s</text>')

        points = [(xs[t], ypos(mb / medians[query][t])) for t in threads]
        parts.append('<polyline class="s1" fill="none" stroke-width="2" stroke-linejoin="round" points="'
                     + " ".join(f"{x:.1f},{y:.1f}" for x, y in points) + '"/>')
        best = max(threads, key=lambda t: mb / medians[query][t])
        for t, (x, y) in zip(threads, points):
            parts.append(f'<circle class="f1 ring" cx="{x:.1f}" cy="{y:.1f}" r="4.5" stroke-width="2">'
                         f'<title>{t} threads: {mb / medians[query][t]:,.0f} MB/s '
                         f'(median {medians[query][t]:.2f} s)</title></circle>')
        bx, by = points[threads.index(best)]
        speedup = medians[query][threads[0]] / medians[query][best]
        anchor = "end" if bx > x0 + PANEL_W * 0.75 else "middle"
        parts.append(f'<text class="t1" x="{bx + (6 if anchor == "end" else 0):.1f}" y="{by - 12:.1f}" font-size="12" text-anchor="{anchor}">'
                     f'{mb / medians[query][best]:,.0f} MB/s · {speedup:.1f}× vs 1 thread</text>')

    parts.append("</svg>")
    with open(output, "w") as f:
        f.write("\n".join(parts) + "\n")
    print(f"wrote {output} (corpus {mb:,.0f} MB)")


if __name__ == "__main__":
    main()
