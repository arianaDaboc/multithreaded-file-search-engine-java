#!/usr/bin/env bash
# Reproduces the benchmark in the README:
#   1. JMH: in-process search time at 1, 2, 4, 8 and 16 threads (5 warm-ups, median of 10 runs)
#   2. compare.py: end-to-end wall clock of the engine CLI vs GNU grep and ripgrep
#   3. chart.py: docs/benchmark.svg
#
# Usage: benchmark/run.sh /path/to/linux-6.8
# Needs: JDK 17+, Maven, Python 3, grep, ripgrep. Get the corpus with benchmark/fetch-linux.sh.
# Takes about 20 minutes on a 4-core machine. Close other heavy programs while it runs.
set -euo pipefail

corpus=${1:?usage: benchmark/run.sh /path/to/corpus}
corpus=$(cd "$corpus" && pwd)
cd "$(dirname "$0")/.."
results=benchmark/results
mkdir -p "$results"

mvn -B -q -ntp -DskipTests package
mvn -B -q -ntp -f benchmark/pom.xml package

java -jar benchmark/target/benchmarks.jar -p corpus="$corpus" -rf json -rff "$results/jmh.json"
python3 benchmark/compare.py "$corpus" --classes target/classes --out "$results/compare.json"
python3 benchmark/chart.py "$results" docs/benchmark.svg
