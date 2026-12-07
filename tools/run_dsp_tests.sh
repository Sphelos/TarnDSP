#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JDSP_DIR="$ROOT/app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp"
OUT="/tmp/dsp_regression_test"

mapfile -t SRCS < <(find "$JDSP_DIR" -name '*.c' | sort)
gcc -O2 -std=gnu11 -Wno-incompatible-pointer-types -Wno-implicit-int -Wno-implicit-function-declaration \
    -I"$JDSP_DIR" \
    "$ROOT/tools/dsp_regression_test.c" \
    "${SRCS[@]}" \
    -lm -lpthread -o "$OUT"

cd "$ROOT"
"$OUT"
