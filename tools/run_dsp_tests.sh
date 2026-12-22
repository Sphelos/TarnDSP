#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JDSP_DIR="$ROOT/app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp"
mapfile -t SRCS < <(find "$JDSP_DIR" -name '*.c' | sort)

RUN_DEFAULT=1
RUN_SANITIZERS=0
RUN_RTSAN=0

for arg in "$@"; do
    case "$arg" in
        --sanitizers)
            RUN_SANITIZERS=1
            RUN_DEFAULT=0
            ;;
        --rtsan)
            RUN_RTSAN=1
            RUN_DEFAULT=0
            ;;
        -h|--help)
            echo "Usage: $0 [--sanitizers] [--rtsan]"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            echo "Usage: $0 [--sanitizers] [--rtsan]" >&2
            exit 1
            ;;
    esac
done

TMP_FILES=()
cleanup() {
    if ((${#TMP_FILES[@]})); then
        rm -rf "${TMP_FILES[@]}"
    fi
}
trap cleanup EXIT

COMMON_WARN_FLAGS=(
    -Wno-incompatible-pointer-types
    -Wno-implicit-int
    -Wno-implicit-function-declaration
)

cd "$ROOT"

if ((RUN_DEFAULT)); then
    OUT="/tmp/dsp_regression_test"
    gcc -O2 -std=gnu11 "${COMMON_WARN_FLAGS[@]}" \
        -I"$JDSP_DIR" \
        "$ROOT/tools/dsp_regression_test.c" \
        "${SRCS[@]}" \
        -lm -lpthread -o "$OUT"
    "$OUT"
fi

if ((RUN_SANITIZERS)); then
    if ! command -v clang >/dev/null 2>&1; then
        echo "ERROR: clang is required for --sanitizers" >&2
        exit 1
    fi

    ASAN_BIN="/tmp/dsp_regression_test_asan"
    TSAN_BIN="/tmp/dsp_regression_test_tsan"
    TMP_FILES+=("$ASAN_BIN" "$TSAN_BIN")

    echo "=== Building & running Clang ASan + UBSan + LSan ==="
    clang -O1 -g -fno-omit-frame-pointer -std=gnu11 "${COMMON_WARN_FLAGS[@]}" \
        -fsanitize=address,undefined \
        -I"$JDSP_DIR" \
        "$ROOT/tools/dsp_regression_test.c" \
        "${SRCS[@]}" \
        -lm -lpthread -o "$ASAN_BIN"
    ASAN_OPTIONS=detect_leaks=1:halt_on_error=1 \
    UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1 \
        "$ASAN_BIN"

    echo "=== Building & running Clang TSan ==="
    clang -O1 -g -fno-omit-frame-pointer -std=gnu11 "${COMMON_WARN_FLAGS[@]}" \
        -fsanitize=thread \
        -I"$JDSP_DIR" \
        "$ROOT/tools/dsp_regression_test.c" \
        "${SRCS[@]}" \
        -lm -lpthread -o "$TSAN_BIN"
    TSAN_OPTIONS=halt_on_error=1:second_deadlock_stack=1 \
        "$TSAN_BIN"
fi

if ((RUN_RTSAN)); then
    if ! command -v clang++ >/dev/null 2>&1; then
        echo "ERROR: clang++ is required for --rtsan" >&2
        exit 1
    fi
    if ! echo 'int f() [[clang::nonblocking]] { return 0; } int main(){return f();}' \
        | clang++ -x c++ -std=c++20 -fsanitize=realtime - -o /tmp/rtsan_probe_$$ >/dev/null 2>&1; then
        rm -f "/tmp/rtsan_probe_$$"
        echo "SKIP: Clang does not support -fsanitize=realtime on this host"
        exit 0
    fi
    rm -f "/tmp/rtsan_probe_$$"

    RTSAN_SRC="/tmp/rtsan_smoke_$$.cpp"
    RTSAN_BIN="/tmp/rtsan_smoke_$$"
    RTSAN_SUPP="/tmp/rtsan_supp_$$.txt"
    TMP_FILES+=("$RTSAN_SRC" "$RTSAN_BIN" "$RTSAN_SUPP")

    cat >"$RTSAN_SRC" <<'EOF'
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
extern "C" {
#include "jdsp_header.h"
extern void JamesDSPProcess(JamesDSPLib *jdsp, size_t n);
}

static void process_steady_state(JamesDSPLib *jdsp, size_t n) [[clang::nonblocking]] {
    JamesDSPProcess(jdsp, n);
}

int main() {
    constexpr int BLOCK = 1024;
    constexpr float SR = 48000.0f;
    JamesDSPGlobalMemoryAllocation();
    JamesDSPLib jdsp;
    JamesDSPInit(&jdsp, BLOCK, SR);
    JLimiterSetTruePeak(&jdsp, 1);
    JLimiterSetCoefficients(&jdsp, -1.0, 40.0);

    double pf[3] = {80.0, 1000.0, 8000.0};
    double pg[3] = {2.5, -1.5, 2.0};
    double pq[3] = {0.71, 1.4, 0.71};
    int pt[3] = {1, 0, 2};
    ParametricEqSetBands(&jdsp, -2.5, 3, pf, pg, pq, pt);
    ParametricEqEnable(&jdsp);
    DynamicLoudnessSetParams(&jdsp, 80.0, 0.8);
    DynamicLoudnessSetVolumeAttenuation(&jdsp, 18.0);
    DynamicLoudnessEnable(&jdsp);
    VacuumTubeSetGain(&jdsp, 2.0);
    VacuumTubeEnable(&jdsp);
    BassBoostSetParam(&jdsp, 4.0f);
    BassBoostEnable(&jdsp);
    VirtualBassSetParams(&jdsp, 0.5f, 85.0f);
    VirtualBassEnable(&jdsp);
    float hmL[HEARING_MATCH_BANDS] = {0.0f, 1.5f, 2.0f, 4.5f, 1.0f};
    float hmR[HEARING_MATCH_BANDS] = {0.5f, 0.0f, 1.0f, 0.0f, 2.5f};
    HearingMatchSetParams(&jdsp, 0.75f, hmL, hmR);
    HearingMatchEnable(&jdsp);
    EarSafetySetParams(&jdsp, 1, 1, 100.0, 82.0);
    EarSafetyEnable(&jdsp);

    for (int i = 0; i < BLOCK; i++) {
        float s = 0.25f * std::sin(2.0f * 3.14159265f * 440.0f * i / SR);
        jdsp.tmpBuffer[0][i] = s;
        jdsp.tmpBuffer[1][i] = s;
    }

    // Warm up outside nonblocking region so one-time setup is already settled
    JamesDSPProcess(&jdsp, BLOCK);
    JamesDSPProcess(&jdsp, BLOCK);

    // Steady-state call checked under RTSan
    for (int b = 0; b < 8; b++) {
        process_steady_state(&jdsp, BLOCK);
    }

    int ok = 1;
    for (int i = 0; i < BLOCK; i++) {
        if (!std::isfinite(jdsp.tmpBuffer[0][i]) || !std::isfinite(jdsp.tmpBuffer[1][i])) {
            ok = 0;
            break;
        }
    }

    JamesDSPFree(&jdsp);
    JamesDSPGlobalMemoryDeallocation();
    if (!ok) {
        std::fprintf(stderr, "FAIL: non-finite output in RTSan smoke test\n");
        return 1;
    }
    std::printf("[PASS] rtsan_steady_state_zero_alloc\n");
    return 0;
}
EOF

    # jdsp_lock/jdsp_unlock wrap the recursive pthread_mutex_t protecting UI<->audio state.
    # Suppress only pthread_mutex_{lock,unlock} so RTSan still fails on any heap allocation
    # (malloc/calloc/realloc/free) or other RT-unsafe call in steady-state JamesDSPProcess.
    cat >"$RTSAN_SUPP" <<'EOF'
function-name-matches:pthread_mutex_lock
function-name-matches:pthread_mutex_unlock
EOF

    echo "=== Building & running Clang RTSan smoke check ==="
    clang++ -O1 -g -fno-omit-frame-pointer -std=c++20 -fsanitize=realtime \
        -I"$JDSP_DIR" \
        "$RTSAN_SRC" \
        -c -o "${RTSAN_BIN}.o"
    TMP_FILES+=("${RTSAN_BIN}.o")

    RTSAN_OBJS=()
    idx=0
    for src in "${SRCS[@]}"; do
        obj="/tmp/rtsan_jdsp_${idx}_$$.o"
        clang -O1 -g -fno-omit-frame-pointer -std=gnu11 "${COMMON_WARN_FLAGS[@]}" \
            -fsanitize=realtime \
            -I"$JDSP_DIR" \
            -c "$src" -o "$obj"
        RTSAN_OBJS+=("$obj")
        TMP_FILES+=("$obj")
        idx=$((idx + 1))
    done

    clang++ -O1 -g -fsanitize=realtime "${RTSAN_BIN}.o" "${RTSAN_OBJS[@]}" -lm -lpthread -o "$RTSAN_BIN"
    RTSAN_OPTIONS="halt_on_error=1:suppressions=$RTSAN_SUPP" "$RTSAN_BIN"
fi
