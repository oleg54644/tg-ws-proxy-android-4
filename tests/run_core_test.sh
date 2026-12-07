#!/usr/bin/env bash
# Compiles the pure-Java proxy core and runs the end-to-end protocol test against it.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
javac -Xlint:all -d "$OUT" app/src/main/java/io/github/tgwsproxy/core/*.java tests/TestProxyMain.java
python3 tests/test_core.py "$OUT"
