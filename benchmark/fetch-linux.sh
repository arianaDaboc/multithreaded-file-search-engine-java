#!/usr/bin/env bash
# Downloads and extracts the Linux 6.8 source tree used as the benchmark corpus.
# Usage: benchmark/fetch-linux.sh [target-dir]   (default: ./corpus)
set -euo pipefail
target=${1:-corpus}
mkdir -p "$target"
curl -fL --progress-bar https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-6.8.tar.xz | tar -xJ -C "$target"
echo "Corpus ready: $target/linux-6.8"
