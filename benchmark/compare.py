#!/usr/bin/env python3
"""End-to-end comparison of this engine's CLI against GNU grep and ripgrep on the same directory tree.

Every tool is run as a separate process and timed by wall clock, with output (file, line number and
text of each match) written to a file so no tool can take the "output is /dev/null" shortcut. Each
command gets warm-up runs first (JIT is irrelevant here, but the OS page cache is filled), then the
median of the measured runs is reported. The same runs also record how many matching lines each tool
found, so the table shows the tools did the same work.

Usage: compare.py CORPUS --classes target/classes --out results/compare.json [--runs 10] [--warmup 3]
"""
import argparse
import json
import os
import platform
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

# Keep in sync with benchmark/src/main/java/search/bench/Queries.java
QUERIES = {
    "literal": {"pattern": "EXPORT_SYMBOL_GPL", "regex": False},
    "regex": {"pattern": r"\b[a-z_]+_lock_irq(save)?\(", "regex": True},
}


def commands(corpus, classes, query, threads):
    q = QUERIES[query]
    java = ["java", "-Xms2g", "-Xmx2g", "-XX:+UseParallelGC", "-cp", classes, "search.Main", corpus, q["pattern"],
            "--threads", str(threads), "--exclude", ".git"] + (["--regex"] if q["regex"] else [])
    # -I skips binary files, like the engine (NUL byte in the first block). LC_ALL=C keeps grep from
    # treating files with invalid UTF-8 as binary; \b and [a-z] mean the same thing in both modes here.
    grep = ["grep", "-r", "-n", "-I", "--exclude-dir=.git"] + (["-E"] if q["regex"] else ["-F"]) + [q["pattern"], corpus]
    # -uu: do not skip .gitignored or hidden files (the engine and grep do not); binary files are skipped.
    rg_base = ["rg", "--no-config", "-uu", "-n", "--no-heading", "-g", "!.git"] + ([] if q["regex"] else ["-F"])
    return {
        f"engine CLI ({threads} threads)": java,
        "grep -r (1 thread)": grep,
        "ripgrep (1 thread)": rg_base + ["-j", "1", q["pattern"], corpus],
        f"ripgrep ({threads} threads)": rg_base + ["-j", str(threads), q["pattern"], corpus],
    }


def run_once(cmd, out_path, env):
    with open(out_path, "wb") as out:
        started = time.perf_counter()
        proc = subprocess.run(cmd, stdout=out, stderr=subprocess.DEVNULL, env=env)
        elapsed = time.perf_counter() - started
    # 1 means "no match"; 2 means some file could not be read, which is reported but not fatal.
    if proc.returncode not in (0, 1, 2):
        raise RuntimeError(f"{' '.join(cmd[:3])} exited with {proc.returncode}")
    return elapsed


def matching_lines(cmd, out_path):
    with open(out_path, "r", encoding="utf-8", errors="replace") as f:
        text = f.read()
    if cmd[0] == "java":
        return sum(1 for line in text.splitlines() if re.match(r"^  line \d+ \(\d+\): ", line))
    return text.count("\n")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("corpus")
    parser.add_argument("--classes", required=True, help="compiled engine classes (target/classes)")
    parser.add_argument("--out", required=True)
    parser.add_argument("--threads", type=int, default=os.cpu_count())
    parser.add_argument("--runs", type=int, default=10)
    parser.add_argument("--warmup", type=int, default=3)
    args = parser.parse_args()

    for tool in ("java", "grep", "rg"):
        if shutil.which(tool) is None:
            sys.exit(f"{tool} is not on PATH")
    env = dict(os.environ, LC_ALL="C")
    results = []
    with tempfile.TemporaryDirectory() as tmp:
        out_path = os.path.join(tmp, "out.txt")
        for query in QUERIES:
            for name, cmd in commands(args.corpus, args.classes, query, args.threads).items():
                for _ in range(args.warmup):
                    run_once(cmd, out_path, env)
                times = [run_once(cmd, out_path, env) for _ in range(args.runs)]
                lines = matching_lines(cmd, out_path)
                row = {"query": query, "tool": name, "median_s": statistics.median(times),
                       "min_s": min(times), "max_s": max(times), "runs": len(times), "matching_lines": lines}
                results.append(row)
                print(f"{query:8} {name:26} median {row['median_s']:.3f}s  "
                      f"(min {row['min_s']:.3f}, max {row['max_s']:.3f})  {lines} lines", flush=True)

    versions = {
        "grep": subprocess.run(["grep", "--version"], capture_output=True, text=True).stdout.splitlines()[0],
        "rg": subprocess.run(["rg", "--version"], capture_output=True, text=True).stdout.splitlines()[0],
        "java": subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.strip().splitlines()[-2],
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w") as f:
        json.dump({"corpus": args.corpus, "threads": args.threads, "cpus": os.cpu_count(),
                   "machine": platform.platform(), "versions": versions, "results": results}, f, indent=2)


if __name__ == "__main__":
    main()
